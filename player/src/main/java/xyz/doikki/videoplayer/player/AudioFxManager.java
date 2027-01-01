package xyz.doikki.videoplayer.player;

import android.content.Context;
import android.media.AudioManager;
import android.media.audiofx.BassBoost;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.audiofx.Virtualizer;

import com.orhanobut.hawk.Hawk;

/**
 * 系统音效 audiofx 六档（参照 tvbox-mobile AudioFxManager 的形态）：
 * Android audiofx 的 Equalizer + BassBoost + Virtualizer + LoudnessEnhancer
 * 一起挂到播放器的 audioSessionId 上，系统音频框架在 AudioTrack 输出端处理，
 * 与解码/渲染无关，EXO、MPV（audiotrack AO）共用这一套。
 *
 * <p>档位（设置键 mobile_audio_fx_preset，与 PlaybackPrefs 一致）：
 * 0 关闭 / 1 影院 / 2 重低音 / 3 3D 环绕 / 4 HiFi / 5 人声。
 *
 * <p>与现有音效互斥：本档非 0 时，EXO 的 AudioEnhanceProcessor（DSP）与
 * MPV 的 lavfi 链都不生效（各自读同一键跳过，设置值保留，选回关闭即恢复），
 * 避免 EQ/响度叠两遍爆音。
 *
 * <p>容错：每个效果器独立 try/catch——个别机型缺 BassBoost/Virtualizer
 * 或 session 尚未就绪时只跳过该件并记日志，不影响播放与其余效果器。
 * sessionId &lt;= 0（未就绪/取不到）静默跳过并记日志，调用方在起播就绪后重试。
 * 进程级单例 + 共享 session：跨集/跨内核复用同一 session 与效果器，
 * 避免每集释放重建、在已出声的 AudioTrack 上瞬间全增益插入造成起播破音。
 * 新挂载（换 session/档位）时增益从 0 用 400ms 斜坡升到目标；
 * EQ 正增益按最大段归一化留余量防削波。播放器 release 不释放共享效果器，
 * 档位关/换档时由 attach 处理。
 */
public class AudioFxManager {

    public static final String KEY_PRESET = "mobile_audio_fx_preset";

    public static final int PRESET_OFF = 0;
    public static final int PRESET_CINEMA = 1;
    public static final int PRESET_BASS = 2;
    public static final int PRESET_SURROUND = 3;
    public static final int PRESET_HIFI = 4;
    public static final int PRESET_VOICE = 5;

    private static final String[] PRESET_NAMES = {"关闭", "影院", "重低音", "3D环绕", "HiFi", "人声"};

    /** EQ 目标频点（Hz），与 EXO DSP 五段同频点；设备频段不同时按对数频率就近映射 */
    private static final int[] EQ_FREQS = {60, 230, 910, 3600, 14000};

    /** 每档参数：EQ 五段增益 dB / BassBoost 强度 0..1000 / Virtualizer 强度 0..1000 / 响度增益 mB */
    private static class Preset {
        final int[] eqDb;
        final short bassStrength;
        final short virtualizerStrength;
        final int loudnessGainMb;

        Preset(int[] eqDb, int bass, int virtualizer, int loudnessMb) {
            this.eqDb = eqDb;
            this.bassStrength = (short) bass;
            this.virtualizerStrength = (short) virtualizer;
            this.loudnessGainMb = loudnessMb;
        }
    }

    private static final Preset[] PRESETS = {
            null,                                                        // 0 关闭
            new Preset(new int[]{4, 2, 0, 1, 2}, 600, 500, 200),        // 1 影院：低频垫底+轻环绕
            new Preset(new int[]{7, 4, 0, -1, 0}, 900, 0, 0),           // 2 重低音：EQ 低段+BassBoost 拉满，不再加响度防破音
            new Preset(new int[]{2, 0, 0, 2, 3}, 300, 900, 100),        // 3 3D 环绕：Virtualizer 为主
            new Preset(new int[]{2, 1, 0, 1, 3}, 200, 0, 0),            // 4 HiFi：温和 V 形，不加环绕/响度
            new Preset(new int[]{-3, -1, 3, 4, 1}, 0, 0, 300),          // 5 人声：压低频抬中高频+响度
    };

    private static final AudioFxManager SHARED = new AudioFxManager();
    private static volatile int sSharedSessionId;

    /** 进程级单例：EXO/MPV 共用，跨集不重建效果器 */
    public static AudioFxManager shared() { return SHARED; }

    /** 进程级共享 audioSessionId（只生成一次）；生成不了返回 0 */
    public static int sharedSessionId(Context context) {
        int id = sSharedSessionId;
        if (id > 0) return id;
        if (context == null || Build.VERSION.SDK_INT < 21) return 0;
        try {
            AudioManager am = (AudioManager) context.getApplicationContext()
                    .getSystemService(Context.AUDIO_SERVICE);
            id = am != null ? am.generateAudioSessionId() : 0;
        } catch (Throwable ignored) { id = 0; }
        if (id > 0) sSharedSessionId = id;
        return id;
    }

    private static final int RAMP_STEPS = 8;
    private static final long RAMP_STEP_MS = 50; // 8*50=400ms
    private final Handler mRampHandler = new Handler(Looper.getMainLooper());
    private int mRampGeneration;
    // 斜坡目标（归一化后）
    private short[] mTargetEqLevels;
    private short mTargetBass;
    private short mTargetVirt;
    private int mTargetLoudMb;

    private Equalizer mEqualizer;
    private BassBoost mBassBoost;
    private Virtualizer mVirtualizer;
    private LoudnessEnhancer mLoudness;
    private int mAttachedSessionId = 0;
    private int mAttachedPreset = PRESET_OFF;
    // session 未就绪的跳过日志只记一次（调用方会在就绪/轨道变化时反复补调）
    private int mLoggedInvalidPreset = PRESET_OFF;

    /** 当前设置档位（0..5，读不到按关闭） */
    public static int currentPreset() {
        try {
            Integer value = Hawk.get(KEY_PRESET, PRESET_OFF);
            int preset = value == null ? PRESET_OFF : value;
            return Math.max(0, Math.min(PRESETS.length - 1, preset));
        } catch (Throwable ignored) {
            return PRESET_OFF;
        }
    }

    public static String presetName(int preset) {
        return preset >= 0 && preset < PRESET_NAMES.length ? PRESET_NAMES[preset] : String.valueOf(preset);
    }

    /**
     * 按当前设置档位挂载到 sessionId。幂等：同 session 同档位重复调用无操作，
     * 调用方可在 prepare/就绪/轨道变化时都调，session 晚到也能补挂；
     * session 或档位变了先释放旧的再重挂。档位为关闭时释放全部。
     *
     * @param source 日志来源（EXO/MPV），定位是哪条内核挂的
     * @return 是否已按档位挂载（关闭档视为成功；session 无效/全部效果器失败为 false）
     */
    public synchronized boolean attach(int sessionId, String source) {
        int preset = currentPreset();
        if (preset == PRESET_OFF) {
            releaseLocked();
            return true;
        }
        if (sessionId <= 0) {
            if (mLoggedInvalidPreset != preset) {
                mLoggedInvalidPreset = preset;
                PlaybackEventLog.log("系统音效 " + source + " 档位=" + presetName(preset)
                        + " audioSessionId 无效(" + sessionId + ")，跳过挂载（就绪后补挂）");
            }
            return false;
        }
        mLoggedInvalidPreset = PRESET_OFF;
        if (sessionId == mAttachedSessionId && preset == mAttachedPreset
                && (mEqualizer != null || mBassBoost != null || mVirtualizer != null || mLoudness != null)) {
            return true;
        }
        releaseLocked();
        Preset p = PRESETS[preset];
        boolean any = false;
        any |= attachEqualizer(sessionId, p);
        any |= attachBassBoost(sessionId, p);
        any |= attachVirtualizer(sessionId, p);
        any |= attachLoudness(sessionId, p);
        if (any) {
            mAttachedSessionId = sessionId;
            mAttachedPreset = preset;
            startRampLocked();
        }
        PlaybackEventLog.log("系统音效 " + source + " 档位=" + presetName(preset)
                + " session=" + sessionId + " 挂载=" + (any ? "成功" : "全部失败，静默跳过")
                + " eq=" + (mEqualizer != null) + " bass=" + (mBassBoost != null)
                + " virt=" + (mVirtualizer != null) + " loud=" + (mLoudness != null));
        return any;
    }

    private boolean attachEqualizer(int sessionId, Preset p) {
        try {
            Equalizer eq = new Equalizer(0, sessionId);
            short bands = eq.getNumberOfBands();
            short[] range = eq.getBandLevelRange(); // [min, max] mB
            // 正增益归一化：整体下移最大正段（如 HiFi +3dB -> 最高段 0dB），留余量防削波
            int headroomDb = 0;
            for (int db : p.eqDb) headroomDb = Math.max(headroomDb, db);
            mTargetEqLevels = new short[bands];
            for (short band = 0; band < bands; band++) {
                int centerHz = eq.getCenterFreq(band) / 1000; // API 返回 mHz
                int gainMb = (p.eqDb[nearestBand(centerHz)] - headroomDb) * 100;
                gainMb = Math.max(range[0], Math.min(range[1], gainMb));
                mTargetEqLevels[band] = (short) gainMb;
                eq.setBandLevel(band, (short) 0); // 斜坡起点，防插入瞬态
            }
            eq.setEnabled(true);
            mEqualizer = eq;
            return true;
        } catch (Throwable error) {
            PlaybackEventLog.log("系统音效 Equalizer 挂载失败，跳过: " + error);
            return false;
        }
    }

    /** 设备频段中心就近映射到五段目标频点（对数频率距离） */
    private static int nearestBand(int centerHz) {
        int best = 0;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < EQ_FREQS.length; i++) {
            double dist = Math.abs(Math.log(Math.max(1, centerHz)) - Math.log(EQ_FREQS[i]));
            if (dist < bestDist) {
                bestDist = dist;
                best = i;
            }
        }
        return best;
    }

    private boolean attachBassBoost(int sessionId, Preset p) {
        if (p.bassStrength <= 0) return false;
        try {
            BassBoost bass = new BassBoost(0, sessionId);
            if (bass.getStrengthSupported()) {
                mTargetBass = p.bassStrength;
                bass.setStrength((short) 0);
            }
            bass.setEnabled(true);
            mBassBoost = bass;
            return true;
        } catch (Throwable error) {
            PlaybackEventLog.log("系统音效 BassBoost 挂载失败，跳过: " + error);
            return false;
        }
    }

    private boolean attachVirtualizer(int sessionId, Preset p) {
        if (p.virtualizerStrength <= 0) return false;
        try {
            Virtualizer virt = new Virtualizer(0, sessionId);
            if (virt.getStrengthSupported()) {
                mTargetVirt = p.virtualizerStrength;
                virt.setStrength((short) 0);
            }
            virt.setEnabled(true);
            mVirtualizer = virt;
            return true;
        } catch (Throwable error) {
            PlaybackEventLog.log("系统音效 Virtualizer 挂载失败，跳过: " + error);
            return false;
        }
    }

    private boolean attachLoudness(int sessionId, Preset p) {
        if (p.loudnessGainMb <= 0) return false;
        try {
            LoudnessEnhancer loud = new LoudnessEnhancer(sessionId);
            mTargetLoudMb = p.loudnessGainMb;
            loud.setTargetGain(0);
            loud.setEnabled(true);
            mLoudness = loud;
            return true;
        } catch (Throwable error) {
            PlaybackEventLog.log("系统音效 LoudnessEnhancer 挂载失败，跳过: " + error);
            return false;
        }
    }

    /** 增益斜坡：0 -> 目标，400ms 分 8 步；换档/释放时 generation 作废旧斜坡 */
    private void startRampLocked() {
        final int generation = ++mRampGeneration;
        for (int step = 1; step <= RAMP_STEPS; step++) {
            final float fraction = step / (float) RAMP_STEPS;
            mRampHandler.postDelayed(() -> {
                synchronized (AudioFxManager.this) {
                    if (generation != mRampGeneration) return;
                    applyRampLocked(fraction);
                }
            }, step * RAMP_STEP_MS);
        }
    }

    private void applyRampLocked(float fraction) {
        try {
            if (mEqualizer != null && mTargetEqLevels != null) {
                for (short band = 0; band < mTargetEqLevels.length; band++) {
                    mEqualizer.setBandLevel(band, (short) Math.round(mTargetEqLevels[band] * fraction));
                }
            }
        } catch (Throwable ignored) {}
        try { if (mBassBoost != null && mBassBoost.getStrengthSupported()) mBassBoost.setStrength((short) Math.round(mTargetBass * fraction)); }
        catch (Throwable ignored) {}
        try { if (mVirtualizer != null && mVirtualizer.getStrengthSupported()) mVirtualizer.setStrength((short) Math.round(mTargetVirt * fraction)); }
        catch (Throwable ignored) {}
        try { if (mLoudness != null) mLoudness.setTargetGain(Math.round(mTargetLoudMb * fraction)); }
        catch (Throwable ignored) {}
    }

    /** 释放全部效果器（档位关闭 / 换 session / 换档时；播放器 release 不调用，跨集复用） */
    public synchronized void release() {
        releaseLocked();
    }

    private void releaseLocked() {
        mRampGeneration++;
        mTargetEqLevels = null;
        mTargetBass = 0;
        mTargetVirt = 0;
        mTargetLoudMb = 0;
        // 先 disable 再 release；任一失败不拦其余，防效果器残留在 session 上叠加
        try { if (mEqualizer != null) { mEqualizer.setEnabled(false); mEqualizer.release(); } }
        catch (Throwable ignored) {}
        try { if (mBassBoost != null) { mBassBoost.setEnabled(false); mBassBoost.release(); } }
        catch (Throwable ignored) {}
        try { if (mVirtualizer != null) { mVirtualizer.setEnabled(false); mVirtualizer.release(); } }
        catch (Throwable ignored) {}
        try { if (mLoudness != null) { mLoudness.setEnabled(false); mLoudness.release(); } }
        catch (Throwable ignored) {}
        mEqualizer = null;
        mBassBoost = null;
        mVirtualizer = null;
        mLoudness = null;
        mAttachedSessionId = 0;
        mAttachedPreset = PRESET_OFF;
    }
}
