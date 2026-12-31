package xyz.doikki.videoplayer.mpv;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.util.Map;

import com.orhanobut.hawk.Hawk;

import dev.jdtech.mpv.MPVLib;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.AudioFxManager;
import xyz.doikki.videoplayer.player.PlaybackEventLog;

/**
 * mpv 内核（libmpv client API 适配 AbstractPlayer）。
 * 内挂字幕由 mpv/libass 渲染；宿主选外挂/在线字幕时经 {@link #setEmbeddedSubtitleEnabled}
 * 关内挂轨（sid=no）防双字幕，选内挂轨时宿主关外挂渲染。
 */
public class MpvPlayer extends AbstractPlayer
        implements MPVLib.EventObserver, MPVLib.LogObserver {

    private final Context mAppContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private MPVLib mMpv;
    private String mPath;
    private Map<String, String> mHeaders;
    private Surface mSurface;
    private boolean mPrepared;
    private boolean mPlaying;
    private boolean mRenderingStarted;
    private boolean mBuffering;
    private boolean mCompletionFired;
    private boolean mLooping;
    private float mSpeed = 1f;
    private volatile long mPositionMs;
    private volatile long mDurationMs;
    private volatile int mBufferedPercent;
    private volatile long mTcpSpeed;
    private volatile boolean mSeekable;
    private int mVideoWidth;
    private int mVideoHeight;
    private boolean mLavfOptionsApplied;
    // 用户选的渲染器（gpu/gpu-next）；attachSurface 恢复 vo 时必须用它，
    // 此前写死 gpu，用户选 gpu-next 会被 attach 写回（HDR/libplacebo 不生效）
    private String mVo = "gpu";
    // 起播/缓冲计时（真机与 EXO 对比用，日志见 MPV 起播/缓冲行）
    private volatile long mLoadStartElapsedMs;
    private volatile long mBufferingStartElapsedMs;
    private volatile int mBufferingCount;
    private volatile double mCacheDurationSec;
    // 系统 audiofx 六档（与 lavfi 音效互斥，见 AudioFxManager）
    private final AudioFxManager mAudioFx = new AudioFxManager();
    // 我们生成并下发给 audiotrack AO 的 sessionId（0=未生成/下发失败，audiofx 跳过）
    private int mAudioFxSessionId;
    private boolean mAudioFxSessionOptionOk;
    private boolean mAudioFxSkipLogged;
    // GPU context 失败回退（真机：gpu-next+vulkan 初始化失败→Video:no video 黑屏，
    // 音频照播不报错）。阶段：0 原配置 → 1 gpu-next+opengl → 2 gpu+opengl；
    // 进程内记住失败，切集/重建不再重复试坏路径（重启进程才重试 vulkan）。
    private static volatile boolean sForceOpenGl;
    private static volatile boolean sForceGpuVo;
    private volatile int mGpuFallbackStage;
    private volatile boolean mGpuFallbackPending;
    private volatile boolean mSuppressNextPrepared;

    public MpvPlayer(Context context) {
        mAppContext = context.getApplicationContext();
    }

    private static volatile boolean sNativePreloaded;

    /**
     * 插件 native 库解压在 capabilities/plugin-v2/lib，classloader 能找到 libmpv.so 本身，
     * 但 linker namespace 的 DT_NEEDED 搜索路径不含该目录：libmpv.so 依赖的
     * libmvcodec.so 等重命名库找不到，MPVLib.<clinit> 直接 UnsatisfiedLinkError 闪退
     * （Xiaomi Android 17 实测）。必须在触碰 MPVLib 前按依赖顺序用绝对路径预加载，
     * SONAME 注册进 namespace 后 DT_NEEDED 才能命中（同 OptionalFfmpegPreloader 先例）。
     */
    private static synchronized boolean preloadNative() {
        if (sNativePreloaded) return true;
        String[] order = {"mpvcxx_shr", "mvutil", "mwresample", "mwscale",
                "mvcodec", "mvformat", "mvfilter", "mvdevice", "mpv", "mpvjni"};
        java.lang.reflect.Method libraryPath = null;
        try {
            libraryPath = Class.forName("com.github.tvbox.osc.mobile.bootstrap.CapabilityBootstrap")
                    .getMethod("libraryPath", String.class);
        } catch (Throwable ignored) {
        }
        for (String name : order) {
            try {
                String path = libraryPath != null ? (String) libraryPath.invoke(null, name) : null;
                if (path != null) System.load(path);
                else System.loadLibrary(name);
            } catch (Throwable error) {
                PlaybackEventLog.log("MPV native 预加载失败 " + name + ": " + error);
                return false;
            }
        }
        sNativePreloaded = true;
        return true;
    }

    @Override
    public void initPlayer() {
        try {
            if (!preloadNative()) throw new UnsatisfiedLinkError("mpv native preload failed");
            // 新 core 必须重新下发 lavf 放行选项，旧实例的 applied 标记不能带过来
            mLavfOptionsApplied = false;
            mMpv = MPVLib.create(mAppContext);
            if (mMpv == null) throw new IllegalStateException("MPVLib.create returned null");
            setOptions();
            mMpv.addObserver(this);
            // 转发 mpv warn+ 日志进诊断流水（此前完全没接，lavf 报错无从定位）
            mMpv.addLogObserver(this);
            mMpv.requestLogMessages("info");
            mMpv.init();
            PlaybackEventLog.log("MPV 版本 mpv=" + mMpv.getPropertyString("mpv-version")
                    + " ffmpeg=" + mMpv.getPropertyString("ffmpeg-version"));
            observe();
            if (mSurface != null) attachSurfaceSync(mSurface);
        } catch (Throwable error) {
            // 初始化失败只报播放错误（宿主回退 EXO），绝不闪退
            PlaybackEventLog.log("MPV 初始化失败: " + error);
            mMpv = null;
            if (mPlayerEventListener != null) mPlayerEventListener.onError();
        }
    }

    @Override
    public void setOptions() {
        if (mMpv == null) return;
        // Options must be set before init(); setOptions is also called on reset,
        // where setOptionString on a live core is harmless for these keys.
        // 优先级：内置默认/设置 < 用户 mpv.conf < 运行时必需项（下）
        applyUserOptions();
        applyPictureOptions();
        applyShaderChain();
        applyAudioEnhance();
        applyUserConf();
        if (sForceOpenGl) {
            // 本进程已实证 GPU context 失败（如 mpv.conf 的 vulkan 在此设备建不起来），
            // 覆盖 conf 强制 OpenGL，避免每集先黑屏再回退
            int rcApi = mMpv.setOptionString("gpu-api", "opengl");
            PlaybackEventLog.log("MPV gpu-api 强制 opengl（本进程曾 context 失败）rc=" + rcApi);
        }
        // 必需项最后下发，mpv.conf 改不动：音频输出/窗口/keep-open（自动连播靠它）/
        // cache 与起播策略/TLS 系统CA/headers（起播时）/HLS lavf 放行
        applyAudioFxSessionOption();
        mMpv.setOptionString("ao", "audiotrack,opensles");
        mMpv.setOptionString("force-window", "no");
        mMpv.setOptionString("keep-open", "yes");
        mMpv.setOptionString("cache", "yes");
        mMpv.setOptionString("cache-pause-initial", "no");
        mMpv.setOptionString("prefetch-playlist", "yes");
        mMpv.setOptionString("ytdl", "no");
        mMpv.setOptionString("config", "no");
        mMpv.setOptionString("load-scripts", "no");
        applyTlsOptions();
        applyLavfOptions();
    }

    /**
     * 播放设置 → MPV 分组（键名与 PlaybackPrefs 一致，Hawk 持久化，下次起播生效）。
     * 默认值保持现状：gpu / 自动硬解链 / 默认缩放 / 去色带关 / 插值关 / 64MiB 缓存。
     * libmpv 1.5.1 实测编译含 gpu-next（libplacebo）；设值失败回退 gpu，不让起播挂掉。
     */
    private void applyUserOptions() {
        int renderer = prefInt("mobile_mpv_renderer", 0);
        mVo = renderer == 1 && !sForceGpuVo ? "gpu-next" : "gpu";
        if (sForceGpuVo && renderer == 1) {
            PlaybackEventLog.log("MPV vo 强制 gpu（本进程 gpu-next context 曾失败）");
        }
        int rcVo = mMpv.setOptionString("vo", mVo);
        if (rcVo < 0 && renderer == 1) {
            PlaybackEventLog.log("MPV gpu-next 不可用 rc=" + rcVo + "，回退 gpu");
            mVo = "gpu";
            mMpv.setOptionString("vo", mVo);
        }
        mMpv.setOptionString("gpu-context", "android");
        if ("gpu-next".equals(mVo)) {
            // 自编译 libmpv 带 Vulkan 后 gpu-api=auto 可能选 androidvk 上下文，
            // 与旧裁剪版（无 Vulkan、自动 OpenGL）行为不一致且真机未验；
            // 默认显式 OpenGL 回到已验证路径，mpv.conf 写 gpu-api=vulkan 仍可覆盖试
            int rcApi = mMpv.setOptionString("gpu-api", "opengl");
            PlaybackEventLog.log("MPV gpu-next gpu-api=opengl rc=" + rcApi);
        }

        String hwdec;
        switch (prefInt("mobile_mpv_hwdec", 0)) {
            case 1: hwdec = "mediacodec"; break;
            case 2: hwdec = "mediacodec-copy"; break;
            case 3: hwdec = "no"; break;
            default: hwdec = "mediacodec,mediacodec-copy,no"; break;
        }
        mMpv.setOptionString("hwdec", hwdec);

        String scale = null;
        switch (prefInt("mobile_mpv_scale", 0)) {
            case 1: scale = "bilinear"; break;
            case 2: scale = "mitchell"; break;
            case 3: scale = "lanczos"; break;
            case 4: scale = "ewa_lanczossharp"; break;
            default: break;
        }
        if (scale != null) {
            mMpv.setOptionString("scale", scale);
            mMpv.setOptionString("cscale", scale);
        }

        // 去色带档位：0 关 / 1 标准（内置）/ 2 强（hdeband shader，内置须关，见 shader 头）
        int debandLevel = debandLevel();
        mMpv.setOptionString("deband", debandLevel == 1 ? "yes" : "no");

        boolean interpolation = prefBool("mobile_mpv_interpolation", false);
        mMpv.setOptionString("interpolation", interpolation ? "yes" : "no");
        // 插值必须配 display-resample 才生效；关时恢复默认 audio 同步
        mMpv.setOptionString("video-sync", interpolation ? "display-resample" : "audio");

        int cacheMiB;
        switch (prefInt("mobile_mpv_cache", 1)) {
            case 0: cacheMiB = 32; break;
            case 2: cacheMiB = 128; break;
            case 3: cacheMiB = 256; break;
            default: cacheMiB = 64; break;
        }
        mMpv.setOptionString("demuxer-max-bytes", cacheMiB + "MiB");
        // EXO backBuffer=0；mpv 回退缓存占总预算一半会挤压前向预读，压到 1/4（上限 16MiB）
        mMpv.setOptionString("demuxer-max-back-bytes",
                Math.min(16, cacheMiB / 4) + "MiB");
        // 缓冲调优（对照 EXO LoadControl：起播 1s、再缓冲 2-3s、min 15s/max 30s+）：
        // mpv 默认 cache-secs/readahead 偏小、stream-buffer 128KiB、lavf 探测 5MiB/5s，
        // 中转/代理 HLS 上表现为起播慢、缓冲一截一截。按缓存档位放大预读秒数，
        // 探测降到 2MiB/2s（仍够识别 TS/音频轨），读缓冲 512KiB 减少小包往返。
        int cacheSecs = cacheMiB; // 32/64/128/256 MiB ≈ 同数值秒数预读（字节上限仍兜底）
        mMpv.setOptionString("cache-secs", String.valueOf(cacheSecs));
        mMpv.setOptionString("demuxer-readahead-secs", String.valueOf(cacheSecs));
        mMpv.setOptionString("stream-buffer-size", "512KiB");
        mMpv.setOptionString("demuxer-lavf-probesize", "2MiB");
        mMpv.setOptionString("demuxer-lavf-analyzeduration", "2");
        // 再缓冲等待对齐 EXO bufferMode（0 标准 1 快速起播 2 流畅优先），与 EXO 共用同一设置
        int bufferMode = prefInt("exo_buffer_mode", 0);
        String pauseWait = bufferMode == 1 ? "0.5" : bufferMode == 2 ? "3" : "1";
        mMpv.setOptionString("cache-pause-wait", pauseWait);
        PlaybackEventLog.log("MPV 设置 renderer=" + renderer + " hwdec=" + hwdec
                + " scale=" + (scale == null ? "default" : scale)
                + " debandLevel=" + debandLevel
                + " interpolation=" + interpolation + " cacheMiB=" + cacheMiB
                + " cacheSecs=" + cacheSecs + " pauseWait=" + pauseWait
                + " bufferMode=" + bufferMode);
    }


    /** 画面调节：mpv brightness/contrast/saturation/hue/gamma（-100..100） */
    private void applyPictureOptions() {
        String[][] map = {{"brightness","mobile_mpv_brightness"},{"contrast","mobile_mpv_contrast"},
                {"saturation","mobile_mpv_saturation"},{"hue","mobile_mpv_hue"},{"gamma","mobile_mpv_gamma"}};
        for (String[] e : map) {
            int v = Math.max(-100, Math.min(100, prefInt(e[1], 0)));
            if (v != 0) mMpv.setOptionString(e[0], String.valueOf(v));
        }
    }

    /** 去色带档位（新键优先，旧开关迁移：开=标准） */
    private int debandLevel() {
        int stored = prefInt("mobile_mpv_deband_level", -1);
        if (stored >= 0) return Math.max(0, Math.min(2, stored));
        return prefBool("mobile_mpv_deband", false) ? 1 : 0;
    }

    /** 超分模式（新键优先，旧 Anime4K 档位迁移：快速=3，均衡=4） */
    private int upscaleMode() {
        int stored = prefInt("mobile_mpv_upscale", -1);
        if (stored >= 0) return Math.max(0, Math.min(4, stored));
        int anime = prefInt("mobile_mpv_anime4k", 0);
        return anime == 1 ? 3 : anime == 2 ? 4 : 0;
    }

    /**
     * 画质 shader 链（顺序：hdeband 强去色带 → KrigBilateral 色度 → 超分 → CAS 锐化）。
     * 超分单选：1 SGSR（Qualcomm BSD-3，真人省电）/ 2 ArtCNN C4F16_DS（MIT，真人画质）/
     * 3 Anime4K 快速 S / 4 Anime4K 均衡 M（bloc97 MIT）。CAS（AMD MIT）强度滑杆，
     * KrigBilateral（Shiandow LGPL-3）色度开关，hdeband（an3223 LGPL-2.1+）强去色带档。
     * 许可头保留在各 shader 文件内。shader 从 assets 解到 filesDir（按长度校验更新），
     * 仅 gpu/gpu-next 有效；下发失败清链回退普通渲染，日志可见。
     */
    private void applyShaderChain() {
        int upscale = upscaleMode();
        int cas = Math.max(0, Math.min(100, prefInt("mobile_mpv_cas", 0)));
        boolean chroma = prefBool("mobile_mpv_chroma", false);
        boolean strongDeband = debandLevel() == 2;
        if (upscale == 0 && cas == 0 && !chroma && !strongDeband) return;
        java.util.List<String[]> chain = new java.util.ArrayList<>(); // {assetDir, file}
        if (strongDeband) chain.add(new String[]{"shaders", "hdeband.glsl"});
        if (chroma) chain.add(new String[]{"shaders", "KrigBilateral.glsl"});
        switch (upscale) {
            case 1: chain.add(new String[]{"shaders", "SGSR.glsl"}); break;
            case 2: chain.add(new String[]{"shaders", "ArtCNN_C4F16_DS.glsl"}); break;
            case 3: case 4: {
                String grade = upscale == 4 ? "M" : "S";
                String[] anime = {"Anime4K_Clamp_Highlights.glsl",
                        "Anime4K_Restore_CNN_" + grade + ".glsl",
                        "Anime4K_Upscale_CNN_x2_" + grade + ".glsl",
                        "Anime4K_AutoDownscalePre_x2.glsl",
                        "Anime4K_AutoDownscalePre_x4.glsl",
                        "Anime4K_Upscale_CNN_x2_S.glsl"};
                for (String name : anime) chain.add(new String[]{"anime4k", name});
                break;
            }
            default: break;
        }
        if (cas > 0) chain.add(new String[]{"shaders", "CAS.glsl"});
        try {
            StringBuilder sb = new StringBuilder();
            for (String[] e : chain) {
                java.io.File out = extractShader(e[0], e[1]);
                if (sb.length() > 0) sb.append(':');
                sb.append(out.getAbsolutePath());
            }
            if (cas > 0) {
                int rcOpt = mMpv.setOptionString("glsl-shader-opts",
                        "Sharpness=" + String.format(java.util.Locale.US, "%.2f", cas / 100.0));
                PlaybackEventLog.log("MPV CAS Sharpness=" + cas + " rc=" + rcOpt);
            }
            int rc = mMpv.setOptionString("glsl-shaders", sb.toString());
            PlaybackEventLog.log("MPV shader链 upscale=" + upscale + " cas=" + cas
                    + " chroma=" + chroma + " strongDeband=" + strongDeband
                    + " files=" + chain.size() + " rc=" + rc);
            if (rc < 0) mMpv.setOptionString("glsl-shaders", "");
        } catch (Throwable error) {
            PlaybackEventLog.log("MPV shader链下发失败，回退普通渲染: " + error);
            try { mMpv.setOptionString("glsl-shaders", ""); } catch (Throwable ignored) {}
        }
    }

    /** asset shader 解到 filesDir/shaders-v1，长度与 asset 不符时重写（防旧版残留）。 */
    private java.io.File extractShader(String assetDir, String name) throws java.io.IOException {
        java.io.File dir = new java.io.File(mAppContext.getFilesDir(), "shaders-v1");
        if (!dir.exists()) dir.mkdirs();
        java.io.File out = new java.io.File(dir, name);
        long assetLen = -1;
        try (android.content.res.AssetFileDescriptor fd =
                     mAppContext.getAssets().openFd(assetDir + "/" + name)) {
            assetLen = fd.getLength();
        } catch (Throwable ignored) {
        }
        if (out.isFile() && assetLen > 0 && out.length() == assetLen) return out;
        try (java.io.InputStream in = mAppContext.getAssets().open(assetDir + "/" + name);
             java.io.OutputStream os = new java.io.FileOutputStream(out)) {
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        return out;
    }

    /**
     * 音效增强（MPV 侧）：自编译 libmpv（tools/libmpv，完整 lavfi 滤镜）后
     * 夜间/响度/EQ 走 af=lavfi 滤镜链，与 EXO DSP 同设置键、同预设增益；
     * 对白增强仍用原生 downmix（强制立体声+归一，抬中置）。
     * 旧裁剪版 libmpv 上 lavfi 链会在起播时报错——设置 af 本身 rc 只反映
     * 选项合法性，滤镜缺失在日志里可见；正式包已换自编译版。
     * 处理顺序与 EXO 一致：EQ → 动态（压缩/响度）→ 限幅。
     */
    private void applyAudioEnhance() {
        // 与系统 audiofx 互斥：audiofx 档位非 0 时 lavfi 链与对白 downmix 都不下发
        // （设置值保留，audiofx 选回关闭后下次起播自动恢复），避免叠两遍
        if (AudioFxManager.currentPreset() != AudioFxManager.PRESET_OFF) {
            PlaybackEventLog.log("MPV lavfi 音效已让位于系统 audiofx（互斥），本次不生效");
            return;
        }
        int mode = prefInt("mobile_audio_mode", 0);
        boolean dialogue = prefBool("mobile_audio_dialogue", false);
        int eq = prefInt("mobile_audio_eq_preset", 0);
        if (mode == 0 && !dialogue && eq == 0) return;
        if (dialogue) {
            int rcCh = mMpv.setOptionString("audio-channels", "stereo");
            int rcNorm = mMpv.setOptionString("audio-normalize-downmix", "yes");
            PlaybackEventLog.log("MPV 对白增强 downmix stereo rc=" + rcCh + "/" + rcNorm);
        }
        java.util.List<String> chain = new java.util.ArrayList<>();
        int[] gains = eqGains(eq);
        if (gains != null) {
            int[] freqs = {60, 230, 910, 3600, 14000};
            for (int i = 0; i < freqs.length; i++) {
                if (gains[i] == 0) continue;
                chain.add("equalizer=f=" + freqs[i] + ":width_type=o:width=1.1:g=" + gains[i]);
            }
        }
        if (mode == 1) {
            // 夜间对白：-24dB 阈值 4:1 压缩 + 约 6dB 补偿（同 EXO 参数口径）
            chain.add("acompressor=threshold=0.063:ratio=4:attack=5:release=250:makeup=2");
        } else if (mode == 2) {
            // 响度归一：EBU R128 单遍动态，目标 -18 LUFS（同 EXO -18dBFS 口径）
            chain.add("loudnorm=I=-18:TP=-1.5:LRA=11");
        }
        if (!chain.isEmpty()) {
            chain.add("alimiter=limit=0.95");
            String af = "lavfi=[" + String.join(",", chain) + "]";
            int rc = mMpv.setOptionString("af", af);
            PlaybackEventLog.log("MPV 音效 lavfi mode=" + mode + " eq=" + eq
                    + " rc=" + rc + " af=" + af);
        }
    }

    /**
     * 系统 audiofx 的 session 获取（MPV 侧）：mpv/JDTech 均不暴露 audiotrack AO
     * 内部 AudioTrack 的 sessionId，只能反过来由我们生成 sessionId 并经
     * audiotrack AO 的 session-id 选项下发，让 mpv 建轨时加入该 session，
     * 效果器再挂同一 session。选项名在不同 libmpv 构建里有带/不带 ao- 前缀
     * 两种形态，逐个试、rc&gt;=0 才算下发成功；都失败（或系统太旧生成不了
     * session）就静默跳过 audiofx 并记日志，播放与 lavfi 互斥逻辑不受影响
     * 之外不做任何兜底（挂到 mpv 没在用的 session 上只会假装生效）。
     * sessionId 实例内只生成一次，reset/切集复用，避免效果器孤儿。
     */
    private void applyAudioFxSessionOption() {
        if (AudioFxManager.currentPreset() == AudioFxManager.PRESET_OFF) {
            mAudioFx.release();
            return;
        }
        if (mAudioFxSessionId <= 0) {
            if (android.os.Build.VERSION.SDK_INT < 21) {
                PlaybackEventLog.log("MPV 系统 audiofx 跳过：Android <21 无法生成 audioSessionId");
                return;
            }
            try {
                android.media.AudioManager am = (android.media.AudioManager)
                        mAppContext.getSystemService(Context.AUDIO_SERVICE);
                mAudioFxSessionId = am != null ? am.generateAudioSessionId() : 0;
            } catch (Throwable error) {
                PlaybackEventLog.log("MPV 系统 audiofx 跳过：生成 audioSessionId 失败 " + error);
                return;
            }
        }
        if (mAudioFxSessionId <= 0) {
            PlaybackEventLog.log("MPV 系统 audiofx 跳过：audioSessionId 生成无效");
            return;
        }
        String value = String.valueOf(mAudioFxSessionId);
        int rc = mMpv.setOptionString("audiotrack-session-id", value);
        String used = "audiotrack-session-id";
        if (rc < 0) {
            rc = mMpv.setOptionString("ao-audiotrack-session-id", value);
            used = "ao-audiotrack-session-id";
        }
        mAudioFxSessionOptionOk = rc >= 0;
        if (mAudioFxSessionOptionOk) mAudioFxSkipLogged = false;
        PlaybackEventLog.log("MPV 系统 audiofx session=" + mAudioFxSessionId
                + " 选项=" + used + " rc=" + rc
                + (mAudioFxSessionOptionOk ? "" : "，下发失败静默跳过挂载"));
    }

    /**
     * 把 audiofx 挂到下发的 session。prepare 时预挂（效果器可先于 AudioTrack
     * 存在），FILE_LOADED 时再补挂并核对 current-ao：若实际走 opensles
     * 回退，session 不在那条链上，释放并跳过，不假装生效。
     */
    private void attachAudioFx(boolean checkAo) {
        if (AudioFxManager.currentPreset() == AudioFxManager.PRESET_OFF) {
            mAudioFx.release();
            return;
        }
        if (!mAudioFxSessionOptionOk || mAudioFxSessionId <= 0) {
            // 下发失败已记过日志；档位在播放器初始化后才打开时下发没跑过，这里补记一次
            if (!mAudioFxSkipLogged) {
                mAudioFxSkipLogged = true;
                PlaybackEventLog.log("MPV 系统 audiofx 跳过：session 未下发成功，下次重建播放器时重试");
            }
            return;
        }
        if (checkAo && mMpv != null) {
            String ao = null;
            try { ao = mMpv.getPropertyString("current-ao"); } catch (Throwable ignored) {}
            if (ao != null && !ao.isEmpty() && !ao.contains("audiotrack")) {
                PlaybackEventLog.log("MPV 系统 audiofx 跳过：current-ao=" + ao + " 非 audiotrack");
                mAudioFx.release();
                return;
            }
        }
        mAudioFx.attach(mAudioFxSessionId, "MPV");
    }

    /** EQ 预设增益（与 EXO AudioEnhanceProcessor 同表）；null = EQ 关。 */
    private static int[] eqGains(int preset) {
        switch (preset) {
            case 1: return new int[]{6, 3, 0, 0, 0};       // 低音
            case 2: return new int[]{-2, 0, 3, 4, 1};      // 人声
            case 3: return new int[]{0, 0, 1, 3, 5};       // 明亮
            case 4: {                                       // 自定义五段
                int[] gains = new int[5];
                String stored;
                try {
                    stored = Hawk.get("mobile_audio_eq_gains", "0,0,0,0,0");
                } catch (Throwable ignored) {
                    stored = "0,0,0,0,0";
                }
                String[] parts = (stored == null ? "" : stored).split(",");
                for (int i = 0; i < 5; i++) {
                    int v = 0;
                    if (i < parts.length) {
                        try { v = Integer.parseInt(parts[i].trim()); } catch (Throwable ignored) {}
                    }
                    gains[i] = Math.max(-12, Math.min(12, v));
                }
                return gains;
            }
            default: return null;
        }
    }

    /**
     * 用户 mpv.conf（filesDir/mpv.conf，设置页编辑/导入）。
     * 逐行 key=value 下发，优先级高于内置默认、低于其后必需项；
     * 危险/必需键跳过并记日志，坏行记行号不中断（设置页保存时已校验并 toast）。
     */
    private void applyUserConf() {
        java.io.File conf = new java.io.File(mAppContext.getFilesDir(), "mpv.conf");
        if (!conf.isFile() || conf.length() == 0) return;
        java.util.Set<String> blocked = new java.util.HashSet<>(java.util.Arrays.asList(
                "ao","force-window","keep-open","cache","cache-pause-initial","config",
                "load-scripts","ytdl","tls-verify","tls-ca-file","http-header-fields",
                "user-agent","referrer","demuxer-lavf-o","demuxer-lavf-format","vo","gpu-context",
                "audiotrack-session-id","ao-audiotrack-session-id"));
        int applied = 0;
        try {
            java.util.List<String> lines = java.nio.file.Files.readAllLines(conf.toPath(),
                    java.nio.charset.StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("[")) continue;
                int eq = line.indexOf('=');
                String key = (eq > 0 ? line.substring(0, eq) : line).trim();
                String value = eq > 0 ? line.substring(eq + 1).trim() : "yes";
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
                    value = value.substring(1, value.length() - 1);
                if (blocked.contains(key)) {
                    PlaybackEventLog.log("MPV mpv.conf 第" + (i+1) + "行 " + key + " 为必需项，已忽略");
                    continue;
                }
                int rc = mMpv.setOptionString(key, value);
                if (rc < 0) PlaybackEventLog.log("MPV mpv.conf 第" + (i+1) + "行无效 " + key + " rc=" + rc);
                else applied++;
            }
            PlaybackEventLog.log("MPV mpv.conf 已加载 applied=" + applied);
        } catch (Throwable error) {
            PlaybackEventLog.log("MPV mpv.conf 读取失败: " + error);
        }
    }

    /**
     * TLS 验证：libmpv 内置 curl 不认 Android 系统 CA，中转等自有域名证书
     * 被判 "SSL peer certificate was not OK"（EXO 走系统 CA 正常）。
     * 优先把系统 CA 目录拼成 bundle 文件喂 tls-ca-file（curl CAINFO 要文件
     * 不要目录）；用户在 MPV 设置打开跳过验证时才 tls-verify=no（默认关，
     * 开了有中间人风险，只作自签/私有 CA 源的兜底）。
     */
    private void applyTlsOptions() {
        boolean skipVerify = prefBool("mobile_mpv_tls_skip_verify", false);
        if (skipVerify) {
            int rc = mMpv.setOptionString("tls-verify", "no");
            PlaybackEventLog.log("MPV TLS 跳过验证（用户设置）rc=" + rc);
            return;
        }
        mMpv.setOptionString("tls-verify", "yes");
        String bundle = systemCaBundlePath();
        int rc = bundle != null ? mMpv.setOptionString("tls-ca-file", bundle) : -1;
        PlaybackEventLog.log("MPV TLS 系统CA bundle=" + (bundle != null)
                + " certs=" + sCaCertCount + " rc=" + rc);
    }

    private static volatile String sCaBundlePath;
    private static volatile int sCaCertCount;

    /** 系统 CA 目录（Conscrypt APEX 优先）拼 bundle，进程内只生成一次。 */
    private String systemCaBundlePath() {
        if (sCaBundlePath != null) return sCaBundlePath;
        String[] dirs = {"/apex/com.android.conscrypt/cacerts",
                "/system/etc/security/cacerts",
                "/data/misc/user/0/cacerts-added"};
        try {
            java.io.File out = new java.io.File(mAppContext.getFilesDir(), "mpv-ca-bundle.pem");
            long staleMs = 7L * 24 * 3600 * 1000;
            if (out.isFile() && out.length() > 50_000
                    && System.currentTimeMillis() - out.lastModified() < staleMs) {
                sCaBundlePath = out.getAbsolutePath();
                return sCaBundlePath;
            }
            StringBuilder sb = new StringBuilder(256 * 1024);
            int count = 0;
            for (String dirPath : dirs) {
                java.io.File[] files = new java.io.File(dirPath).listFiles();
                if (files == null) continue;
                java.util.Arrays.sort(files);
                for (java.io.File f : files) {
                    if (!f.isFile()) continue;
                    String pem = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                            java.nio.charset.StandardCharsets.US_ASCII);
                    if (!pem.contains("BEGIN CERTIFICATE")) continue;
                    sb.append(pem);
                    if (!pem.endsWith("\n")) sb.append('\n');
                    count++;
                }
                if (count > 50) break; // 系统目录命中即可，用户目录只作无系统时的兜底
            }
            if (count == 0) return null;
            java.io.File tmp = new java.io.File(out.getParent(), out.getName() + ".tmp");
            java.nio.file.Files.write(tmp.toPath(),
                    sb.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            if (!tmp.renameTo(out)) {
                java.nio.file.Files.copy(tmp.toPath(), out.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                tmp.delete();
            }
            sCaCertCount = count;
            sCaBundlePath = out.getAbsolutePath();
            return sCaBundlePath;
        } catch (Throwable error) {
            PlaybackEventLog.log("MPV 系统CA bundle 生成失败: " + error);
            return null;
        }
    }

    private static int prefInt(String key, int fallback) {
        try {
            Integer value = Hawk.get(key, fallback);
            return value == null ? fallback : value;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean prefBool(String key, boolean fallback) {
        try {
            Boolean value = Hawk.get(key, fallback);
            return value == null ? fallback : value;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    /**
     * HLS 嵌套资源放行（18AV 等本地代理源 mpv 播不了、EXO 能播的根因）：
     * 这类源 playerContent 给的是本地代理地址，清单里分片/密钥/子清单全被改写成
     * 无扩展名的 /proxy?do=py&type=ts|key|m3u8&url=...。ffmpeg hls demuxer 默认
     * allowed_segment_extensions/allowed_extensions 白名单 + extension_picky 会直接
     * 拒绝无扩展名分片（"is not in allowed_segment_extensions" / "detected format
     * mpegts extension none mismatches"），EXO 的 HlsMediaSource 无此限制。
     * 另：去广告清洗后的 file:// 本地清单嵌 http(s) 分片时，hls 默认
     * protocol_whitelist 退化为 file,crypto,data，会拦 http 分片/密钥，一并放行。
     * protocol_whitelist 的值本身带逗号，kv 列表解析会拆碎：先用 -append 单对
     * 追加（不拆逗号），不支持时退回引号写法整串重设，再失败则恢复三件套，
     * 最差也只是维持现状（file:// 清洗清单仍受限），不会比修前更差。
     */
    private void applyLavfOptions() {
        if (mLavfOptionsApplied) return;
        mLavfOptionsApplied = true;
        String base = "allowed_extensions=ALL,allowed_segment_extensions=ALL,extension_picky=0";
        int rc = mMpv.setOptionString("demuxer-lavf-o", base);
        int rcAppend = mMpv.setOptionString("demuxer-lavf-o-append",
                "protocol_whitelist=file,http,https,tcp,tls,crypto,data");
        int rcQuoted = 0;
        if (rcAppend < 0) {
            rcQuoted = mMpv.setOptionString("demuxer-lavf-o", base
                    + ",protocol_whitelist=\"file,http,https,tcp,tls,crypto,data\"");
            if (rcQuoted < 0) mMpv.setOptionString("demuxer-lavf-o", base);
        }
        PlaybackEventLog.log("MPV lavf HLS 放行 rc=" + rc + " append=" + rcAppend
                + (rcAppend < 0 ? " quoted=" + rcQuoted : ""));
    }

    private void observe() {
        mMpv.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE);
        mMpv.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE);
        mMpv.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG);
        mMpv.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG);
        mMpv.observeProperty("cache-buffering-state", MPVLib.MpvFormat.MPV_FORMAT_INT64);
        mMpv.observeProperty("cache-speed", MPVLib.MpvFormat.MPV_FORMAT_INT64);
        mMpv.observeProperty("demuxer-cache-duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE);
        mMpv.observeProperty("seekable", MPVLib.MpvFormat.MPV_FORMAT_FLAG);
        // keep-open=yes 时 mpv 到 EOF 只暂停、不发 end-file，靠 eof-reached 报完成
        mMpv.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG);
        mMpv.observeProperty("speed", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE);
        mMpv.observeProperty("video-params/w", MPVLib.MpvFormat.MPV_FORMAT_INT64);
        mMpv.observeProperty("video-params/h", MPVLib.MpvFormat.MPV_FORMAT_INT64);
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        PlaybackEventLog.clear();
        PlaybackEventLog.log("设置播放源（MPV 内核）");
        mPath = path;
        mHeaders = headers;
    }

    @Override
    public void setDataSource(AssetFileDescriptor fd) {
        // mpv has no fd source in this wrapper; host never uses it for network VOD.
        if (mPlayerEventListener != null) mPlayerEventListener.onError();
    }

    @Override
    public void prepareAsync() {
        if (mMpv == null || mPath == null) {
            if (mPlayerEventListener != null) mPlayerEventListener.onError();
            return;
        }
        mPrepared = false;
        mRenderingStarted = false;
        mCompletionFired = false;
        mGpuFallbackStage = sForceGpuVo ? 2 : sForceOpenGl ? 1 : 0;
        mGpuFallbackPending = false;
        mSuppressNextPrepared = false;
        mLoadStartElapsedMs = android.os.SystemClock.elapsedRealtime();
        mBufferingCount = 0;
        mBufferingStartElapsedMs = 0;
        try { applyHeaders(); } catch (Throwable ignored) {}
        mMpv.setPropertyBoolean("pause", false);
        long start = getStartPosition();
        // 只记地址形态与头名，不记 query（中转 token）和头值
        boolean hls = isHlsSource();
        PlaybackEventLog.log("MPV loadfile " + urlShape(mPath)
                + " startMs=" + start + " live=" + isLive() + " hls=" + hls
                + " headers=" + headerNames());
        // 中转/代理地址 path 无 .m3u8 扩展名（清单藏在 query 里），mpv 不像 EXO
        // 那样 contains("m3u8") 判 HLS，会把清单当普通播放列表/未知格式打开失败
        // （18AV-中转 EXO 能播 mpv 播不了）。识别为 HLS 时 per-file 强制 lavf hls。
        // 全局选项兜底：per-file 选项语法若被 libmpv 版本忽略，格式强制仍生效；
        // 非 HLS 时显式清空，防上一集残留把 mp4 按 hls 打开
        int rcFormat = mMpv.setOptionString("demuxer-lavf-format", hls ? "hls" : "");
        java.util.List<String> fileOptions = new java.util.ArrayList<>();
        if (hls) fileOptions.add("demuxer-lavf-format=hls");
        if (start > 0 && !isLive()) fileOptions.add("start=" + (start / 1000.0));
        int rcLoad;
        if (!fileOptions.isEmpty()) {
            rcLoad = mMpv.commandWithResult(new String[]{"loadfile", mPath, "replace", "-1",
                    String.join(",", fileOptions)});
        } else {
            rcLoad = mMpv.commandWithResult(new String[]{"loadfile", mPath, "replace"});
        }
        PlaybackEventLog.log("MPV loadfile rc=" + rcLoad + " formatRc=" + rcFormat
                + " fileOptions=" + fileOptions);
        attachAudioFx(false);
        markStartPositionApplied();
    }

    private void applyHeaders() {
        java.util.List<String> fields = new java.util.ArrayList<>();
        String userAgent = "";
        String referer = "";
        if (mHeaders != null) {
            for (Map.Entry<String, String> e : mHeaders.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String key = e.getKey().trim();
                // 去 CR/LF 防头注入/解析错位；空值跳过
                String value = e.getValue().replace('\r', ' ').replace('\n', ' ').trim();
                if (key.isEmpty() || value.isEmpty()) continue;
                // 宿主内部头（格式提示/预缓存键）不是 HTTP 头，EXO 侧同样剔除
                if ("TVBox-Format".equalsIgnoreCase(key)
                        || "X-Koreplay-Preload-Key".equalsIgnoreCase(key)) continue;
                if ("User-Agent".equalsIgnoreCase(key)) {
                    userAgent = value;
                    continue;
                }
                if ("Referer".equalsIgnoreCase(key)) {
                    // 只走 referrer 选项，避免与 http-header-fields 重复发两个 Referer
                    referer = value;
                    continue;
                }
                fields.add(key + ": " + value);
            }
        }
        // 先清空防上一集残留；逐条 -append 追加，值里的逗号（Cookie/Accept-Language）
        // 不会被字符串列表解析拆碎；append 不被支持时退回逗号拼接（旧行为）。
        mMpv.setOptionString("http-header-fields", "");
        boolean appendOk = true;
        for (String field : fields) {
            if (mMpv.setOptionString("http-header-fields-append", field) < 0) {
                appendOk = false;
                break;
            }
        }
        if (!appendOk) {
            mMpv.setOptionString("http-header-fields", String.join(",", fields));
        }
        // 无 UA/Referer 时也要显式清空，避免复用实例时串到上一集
        mMpv.setOptionString("user-agent", userAgent);
        mMpv.setOptionString("referrer", referer);
    }

    /** 与 EXO inferContentType 同口径：TVBox-Format 提示优先，其次 URL 含 m3u8 标记。 */
    private boolean isHlsSource() {
        if (mHeaders != null) {
            for (Map.Entry<String, String> e : mHeaders.entrySet()) {
                if ("TVBox-Format".equalsIgnoreCase(e.getKey()) && e.getValue() != null) {
                    String format = e.getValue().trim().toLowerCase(java.util.Locale.ROOT);
                    if (format.equals("hls") || format.contains("mpegurl")) return true;
                    if (!format.isEmpty()) return false;
                }
            }
        }
        if (mPath == null) return false;
        String lower = mPath.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("m3u8") || lower.contains("type=hls")
                || lower.contains("format=hls");
    }

    private String headerNames() {
        if (mHeaders == null || mHeaders.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (String key : mHeaders.keySet()) {
            if (sb.length() > 1) sb.append(',');
            sb.append(key);
        }
        return sb.append(']').toString();
    }

    /** 地址形态：scheme://host/path（去 query，防中转 token 进诊断日志）。 */
    private static String urlShape(String url) {
        if (url == null) return "null";
        int q = url.indexOf('?');
        String shape = q >= 0 ? url.substring(0, q) + "?<…>" : url;
        return shape.length() > 160 ? shape.substring(0, 160) + "…" : shape;
    }

    @Override
    public void start() {
        mPlaying = true;
        if (mMpv != null) mMpv.setPropertyBoolean("pause", false);
    }

    @Override
    public void pause() {
        mPlaying = false;
        if (mMpv != null) mMpv.setPropertyBoolean("pause", true);
    }

    @Override
    public void stop() {
        mPlaying = false;
        if (mMpv != null) mMpv.command(new String[]{"stop"});
    }

    @Override
    public void reset() {
        mPrepared = false;
        mPlaying = false;
        mRenderingStarted = false;
        mPositionMs = 0;
        mDurationMs = 0;
        if (mMpv != null) {
            mMpv.command(new String[]{"stop"});
            mMpv.setPropertyString("sid", "auto");
        }
    }

    @Override
    public boolean keepRenderViewOnReset() {
        return true;
    }

    @Override
    public boolean isPlaying() {
        return mPlaying && mPrepared;
    }

    @Override
    public boolean isSeekable() {
        return super.isSeekable() && mSeekable && mDurationMs > 0;
    }

    @Override
    public void seekTo(long time) {
        if (mMpv == null || !isSeekable()) return;
        mMpv.command(new String[]{"seek", String.valueOf(Math.max(0, time) / 1000.0), "absolute"});
    }

    @Override
    public void release() {
        mAudioFx.release();
        final MPVLib mpv = mMpv;
        mMpv = null;
        mPlaying = false;
        mPrepared = false;
        if (mpv == null) return;
        // Synchronous detach barrier: mpv must stop rendering into the Surface
        // before it can be destroyed, otherwise the gpu vo crashes natively.
        try {
            mpv.removeObserver(this);
            mpv.removeLogObserver(this);
            mpv.setPropertyString("vo", "null");
            mpv.detachSurface();
        } catch (Throwable ignored) {
        }
        // 同步 destroy：切内核时旧实例异步销毁与新实例 create 并发会 native 崩溃
        try {
            mpv.destroy();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public long getCurrentPosition() {
        return mPositionMs;
    }

    @Override
    public long getDuration() {
        return mDurationMs;
    }

    @Override
    public int getBufferedPercentage() {
        return mBufferedPercent;
    }

    private void attachSurfaceSync(Surface surface) {
        if (mMpv == null || surface == null || !surface.isValid()) return;
        try {
            mMpv.attachSurface(surface);
            // 恢复用户选的渲染器（此前写死 gpu，gpu-next 被写回）
            mMpv.setPropertyString("vo", mVo);
            PlaybackEventLog.log("MPV attachSurface vo=" + mVo
                    + " actual=" + mMpv.getPropertyString("vo")
                    + " gpu-api=" + mMpv.getPropertyString("gpu-api"));
        } catch (Throwable error) {
            PlaybackEventLog.log("MPV attachSurface 失败: " + error);
        }
    }

    @Override
    public void setSurface(Surface surface) {
        mSurface = surface;
        if (mMpv == null) return;
        if (surface != null) {
            attachSurfaceSync(surface);
        } else {
            // Synchronous detach barrier (see release()).
            try {
                mMpv.setPropertyString("vo", "null");
                mMpv.detachSurface();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        setSurface(holder != null ? holder.getSurface() : null);
    }

    @Override
    public void setVolume(float v1, float v2) {
        if (mMpv != null) mMpv.setPropertyDouble("volume", Math.max(v1, v2) * 100.0);
    }

    @Override
    public void setLooping(boolean isLooping) {
        mLooping = isLooping;
        if (mMpv != null) mMpv.setPropertyString("loop-file", isLooping ? "inf" : "no");
    }

    @Override
    public void setSpeed(float speed) {
        mSpeed = speed;
        if (mMpv != null) mMpv.setPropertyDouble("speed", speed);
    }

    @Override
    public float getSpeed() {
        return mSpeed;
    }

    @Override
    public long getTcpSpeed() {
        return mTcpSpeed;
    }

    /** 内挂字幕开关：宿主选外挂/在线字幕时关（sid=no）防双字幕。 */
    @Override
    public void setEmbeddedSubtitleEnabled(boolean enabled) {
        if (mMpv != null) mMpv.setPropertyString("sid", enabled ? "auto" : "no");
    }

    public boolean isEmbeddedSubtitleEnabled() {
        if (mMpv == null) return false;
        String sid = mMpv.getPropertyString("sid");
        return sid != null && !"no".equals(sid);
    }

    /** 音轨详情，诊断报告用 */
    public String describeAudioTracks() {
        return "MPV";
    }

    public String describePlayerMeta() {
        return "MPV (libmpv)";
    }

    // --- MPVLib.LogObserver (called on mpv event thread) ---

    @Override
    public void logMessage(String prefix, int level, String text) {
        if (text == null) return;
        String clean = text.trim()
                // 去掉 URL 的 query（中转 token/签名参数不进诊断日志）
                .replaceAll("(https?://[^?\\s'\"]+)\\?[^\\s'\"]*", "$1?<…>");
        if (clean.isEmpty()) return;
        if (clean.length() > 300) clean = clean.substring(0, 300) + "…";
        PlaybackEventLog.log("MPV日志[" + prefix + "/" + level + "] " + clean);
        if (clean.contains("Failed initializing any suitable GPU context")
                || clean.contains("Error opening/initializing the selected video_out")) {
            scheduleGpuFallback(clean);
        }
    }

    /**
     * GPU context/VO 初始化失败自动回退：mpv 此时只丢视频轨（Video:no video），
     * 音频继续、宿主收不到错误，表现为黑屏有声。切 opengl（再失败切 gpu vo）
     * 后按当前位置重载同一文件恢复视频轨；两行失败日志只触发一次。
     */
    private void scheduleGpuFallback(String reason) {
        if (mGpuFallbackPending || mMpv == null || mPath == null) return;
        if (mGpuFallbackStage >= 2) {
            PlaybackEventLog.log("MPV GPU 回退已到 gpu+opengl 仍失败，报播放错误: " + reason);
            mMain.post(() -> {
                if (mPlayerEventListener != null) mPlayerEventListener.onError();
            });
            return;
        }
        mGpuFallbackPending = true;
        mMain.post(() -> {
            try {
                if (mMpv == null || mPath == null) return;
                String api = null;
                try { api = mMpv.getPropertyString("gpu-api"); } catch (Throwable ignored) {}
                mGpuFallbackStage++;
                sForceOpenGl = true;
                if (mGpuFallbackStage >= 2) sForceGpuVo = true;
                if (mGpuFallbackStage >= 2) mVo = "gpu"; // stage1 只切 api 保留用户 vo
                long posMs = Math.max(0, mPositionMs);
                PlaybackEventLog.log("MPV GPU context 失败自动回退 stage=" + mGpuFallbackStage
                        + " fromApi=" + api + " to vo=" + mVo + " gpu-api=opengl"
                        + " posMs=" + posMs + " reason=" + reason);
                int rcApi = mMpv.setOptionString("gpu-api", "opengl");
                mMpv.setPropertyString("gpu-api", "opengl");
                mMpv.setPropertyString("vo", "null");
                if (mSurface != null && mSurface.isValid()) {
                    try { mMpv.attachSurface(mSurface); } catch (Throwable ignored) {}
                }
                mMpv.setPropertyString("vo", mVo);
                mMpv.setPropertyString("vid", "auto");
                PlaybackEventLog.log("MPV GPU 回退已切 vo=" + mMpv.getPropertyString("vo")
                        + " gpu-api=" + mMpv.getPropertyString("gpu-api")
                        + " rcApi=" + rcApi + "，按位置重载恢复视频轨");
                // 视频轨已被 mpv 丢弃（vid=no），只切 vo 不一定重新选轨，重载最稳
                mSuppressNextPrepared = true;
                mRenderingStarted = false;
                mCompletionFired = false;
                mLoadStartElapsedMs = android.os.SystemClock.elapsedRealtime();
                boolean hls = isHlsSource();
                mMpv.setOptionString("demuxer-lavf-format", hls ? "hls" : "");
                java.util.List<String> opts = new java.util.ArrayList<>();
                if (hls) opts.add("demuxer-lavf-format=hls");
                if (posMs > 0 && !isLive()) opts.add("start=" + (posMs / 1000.0));
                int rcLoad = opts.isEmpty()
                        ? mMpv.commandWithResult(new String[]{"loadfile", mPath, "replace"})
                        : mMpv.commandWithResult(new String[]{"loadfile", mPath, "replace", "-1",
                                String.join(",", opts)});
                mMpv.setPropertyBoolean("pause", false);
                PlaybackEventLog.log("MPV GPU 回退重载 rc=" + rcLoad + " opts=" + opts);
            } catch (Throwable error) {
                PlaybackEventLog.log("MPV GPU 回退失败: " + error);
                if (mPlayerEventListener != null) mPlayerEventListener.onError();
            } finally {
                mGpuFallbackPending = false;
            }
        });
    }

    // --- MPVLib.EventObserver (called on mpv event thread) ---

    @Override
    public void event(int eventId) {
        switch (eventId) {
            case MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED:
                mMain.post(() -> {
                    attachAudioFx(true);
                    mPrepared = true;
                    mPlaying = true;
                    if (mLooping) setLooping(true);
                    if (mSpeed != 1f) setSpeed(mSpeed);
                    PlaybackEventLog.log("MPV 起播就绪 fileLoadedMs="
                            + (android.os.SystemClock.elapsedRealtime() - mLoadStartElapsedMs));
                    if (mSuppressNextPrepared) {
                        mSuppressNextPrepared = false;
                        PlaybackEventLog.log("MPV GPU 回退重载就绪（不重复报 onPrepared）vo="
                                + mMpv.getPropertyString("vo")
                                + " gpu-api=" + mMpv.getPropertyString("gpu-api")
                                + " vid=" + mMpv.getPropertyString("vid"));
                    } else if (mPlayerEventListener != null) {
                        mPlayerEventListener.onPrepared();
                    }
                });
                break;
            case MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART:
                mMain.post(() -> {
                    if (!mRenderingStarted) {
                        mRenderingStarted = true;
                        PlaybackEventLog.log("MPV 首帧 firstFrameMs="
                                + (android.os.SystemClock.elapsedRealtime() - mLoadStartElapsedMs)
                                + " cacheSec=" + String.format(java.util.Locale.US, "%.1f", mCacheDurationSec)
                                + " speedKBs=" + (mTcpSpeed / 1024));
                        if (mPlayerEventListener != null) {
                            mPlayerEventListener.onInfo(MEDIA_INFO_RENDERING_START, 0);
                        }
                    }
                    if (mBuffering) {
                        mBuffering = false;
                        if (mPlayerEventListener != null) {
                            mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, 0);
                        }
                    }
                });
                break;
            case MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG:
                mMain.post(this::notifyVideoSize);
                break;
            default:
                break;
        }
    }

    @Override
    public void eventEndFile(int reason, int error) {
        mMain.post(() -> {
            mPlaying = false;
            PlaybackEventLog.log("MPV end-file reason=" + reason + " error=" + error);
            if (mPlayerEventListener == null) return;
            if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF) {
                fireCompletion();
            } else if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR) {
                PlaybackEventLog.log("MPV 错误 reason=" + reason + " error=" + error);
                mPlayerEventListener.onError();
            }
        });
    }

    /** 完成只报一次（end-file 与 eof-reached 可能都到）；宿主据此自动连播下一集。 */
    private void fireCompletion() {
        if (mCompletionFired) return;
        mCompletionFired = true;
        mPlaying = false;
        PlaybackEventLog.log("MPV 播放完成");
        if (mPlayerEventListener != null) mPlayerEventListener.onCompletion();
    }

    @Override
    public void eventProperty(String name, long value) {
        switch (name) {
            case "cache-buffering-state":
                mBufferedPercent = (int) Math.max(0, Math.min(100, value));
                break;
            case "cache-speed":
                mTcpSpeed = value;
                break;
            case "video-params/w":
                mVideoWidth = (int) value;
                mMain.post(this::notifyVideoSize);
                break;
            case "video-params/h":
                mVideoHeight = (int) value;
                mMain.post(this::notifyVideoSize);
                break;
            default:
                break;
        }
    }

    @Override
    public void eventProperty(String name, double value) {
        switch (name) {
            case "time-pos":
                mPositionMs = (long) (value * 1000);
                break;
            case "duration":
                mDurationMs = (long) (value * 1000);
                break;
            case "demuxer-cache-duration":
                mCacheDurationSec = value;
                break;
            case "speed":
                mSpeed = (float) value;
                break;
            default:
                break;
        }
    }

    @Override
    public void eventProperty(String name, boolean value) {
        switch (name) {
            case "pause":
                mPlaying = !value;
                break;
            case "seekable":
                mSeekable = value;
                break;
            case "eof-reached":
                if (value) {
                    mMain.post(this::fireCompletion);
                } else {
                    mCompletionFired = false;
                }
                break;
            case "paused-for-cache":
                if (value && !mBuffering) {
                    mBuffering = true;
                    mBufferingCount++;
                    mBufferingStartElapsedMs = android.os.SystemClock.elapsedRealtime();
                    PlaybackEventLog.log("MPV 缓冲开始 #" + mBufferingCount
                            + " atMs=" + (mBufferingStartElapsedMs - mLoadStartElapsedMs)
                            + " cacheSec=" + String.format(java.util.Locale.US, "%.1f", mCacheDurationSec)
                            + " speedKBs=" + (mTcpSpeed / 1024));
                    mMain.post(() -> {
                        if (mPlayerEventListener != null) {
                            mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_START, 0);
                        }
                    });
                } else if (!value && mBuffering) {
                    mBuffering = false;
                    PlaybackEventLog.log("MPV 缓冲结束 #" + mBufferingCount
                            + " durMs=" + (android.os.SystemClock.elapsedRealtime()
                                    - mBufferingStartElapsedMs)
                            + " cacheSec=" + String.format(java.util.Locale.US, "%.1f", mCacheDurationSec)
                            + " speedKBs=" + (mTcpSpeed / 1024));
                    mMain.post(() -> {
                        if (mPlayerEventListener != null) {
                            mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, 0);
                        }
                    });
                }
                break;
            default:
                break;
        }
    }

    @Override
    public void eventProperty(String name) {
    }

    @Override
    public void eventProperty(String name, String value) {
    }

    private void notifyVideoSize() {
        if (mVideoWidth > 0 && mVideoHeight > 0 && mPlayerEventListener != null) {
            mPlayerEventListener.onVideoSizeChanged(mVideoWidth, mVideoHeight);
        }
    }
}
