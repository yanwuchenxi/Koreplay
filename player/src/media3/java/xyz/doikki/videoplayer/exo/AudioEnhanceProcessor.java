package xyz.doikki.videoplayer.exo;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import com.orhanobut.hawk.Hawk;

import java.nio.ByteBuffer;

import xyz.doikki.videoplayer.player.PlaybackEventLog;

/**
 * 音效增强 DSP（EXO/Media3 内核）：夜间对白压缩、响度归一 AGC、对白增强 downmix、五段 EQ。
 *
 * <p>为什么不用 mpv lavfi：探针确认 libmpv 1.5.1 的 libavfilter 被构建裁剪到仅
 * abuffer/abuffersink/aresample，dynaudnorm/loudnorm/firequalizer 等滤镜不存在。
 * 故音效在 EXO 侧自研 PCM 处理器实现（默认内核），MPV 侧仅原生 downmix。
 *
 * <p>全部默认关；全关时 onConfigure 返回 NOT_SET，处理器不激活、零开销。
 * 设置键与 PlaybackPrefs 一致，下次起播（新 sink）生效。仅处理 PCM16 / Float，
 * 其余编码直通不激活。处理顺序：downmix（对白）→ EQ → 动态（压缩/AGC）→ 限幅。
 */
@UnstableApi
public class AudioEnhanceProcessor extends BaseAudioProcessor {

    private static final double[] EQ_FREQS = {60, 230, 910, 3600, 14000};
    private static final double[] EQ_Q = {0.9, 1.1, 1.1, 1.1, 0.9};
    private static final int[][] EQ_PRESETS = {
            {0, 0, 0, 0, 0},      // 关
            {6, 3, 0, 0, 0},      // 低音
            {-2, 0, 3, 4, 1},     // 人声
            {0, 0, 1, 3, 5},      // 明亮
    };

    private int mode;          // 0 关 / 1 夜间对白 / 2 响度归一
    private boolean dialogue;
    private int[] eqGains;     // null = EQ 关
    private boolean active;

    // biquad 系数 [band][b0,b1,b2,a1,a2]，状态 [channel][band][x1,x2,y1,y2]
    private double[][] coeffs;
    private double[][][] state;
    private int outChannels;

    // 动态处理状态
    private double envDb = -60;      // 压缩器包络（dBFS 峰值估计）
    private double agcGainDb = 0;    // AGC 当前增益
    private double rmsDb = -60;      // AGC 慢速 RMS 估计
    private double limiterGain = 1;  // 限幅增益（线性）

    private void readPrefs() {
        // 与系统 audiofx 互斥：audiofx 档位非 0 时 DSP 整体不生效（设置值保留，
        // audiofx 选回关闭后下次起播自动恢复），避免 EQ/响度叠两遍
        if (xyz.doikki.videoplayer.player.AudioFxManager.currentPreset()
                != xyz.doikki.videoplayer.player.AudioFxManager.PRESET_OFF) {
            mode = 0;
            dialogue = false;
            eqGains = null;
            active = false;
            PlaybackEventLog.log("音效增强 EXO DSP 已让位于系统 audiofx（互斥），本次不生效");
            return;
        }
        mode = clamp(prefInt("mobile_audio_mode", 0), 0, 2);
        dialogue = prefBool("mobile_audio_dialogue", false);
        int preset = clamp(prefInt("mobile_audio_eq_preset", 0), 0, 4);
        if (preset == 0) {
            eqGains = null;
        } else if (preset == 4) {
            eqGains = new int[5];
            String[] parts = prefString("mobile_audio_eq_gains", "0,0,0,0,0").split(",");
            for (int i = 0; i < 5; i++) {
                int v = 0;
                if (i < parts.length) {
                    try { v = Integer.parseInt(parts[i].trim()); } catch (Throwable ignored) {}
                }
                eqGains[i] = clamp(v, -12, 12);
            }
        } else {
            eqGains = EQ_PRESETS[preset].clone();
        }
        active = mode != 0 || dialogue || eqGains != null;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat input) {
        readPrefs();
        if (!active) return AudioFormat.NOT_SET;
        if (input.encoding != C.ENCODING_PCM_16BIT && input.encoding != C.ENCODING_PCM_FLOAT) {
            PlaybackEventLog.log("音效增强：编码 " + input.encoding + " 不支持，直通");
            return AudioFormat.NOT_SET;
        }
        outChannels = (dialogue && input.channelCount > 2) ? 2 : input.channelCount;
        buildCoeffs(input.sampleRate);
        state = new double[outChannels][5][4];
        envDb = -60; agcGainDb = 0; rmsDb = -60; limiterGain = 1;
        PlaybackEventLog.log("音效增强 EXO mode=" + mode + " dialogue=" + dialogue
                + " eq=" + (eqGains != null) + " inCh=" + input.channelCount
                + " outCh=" + outChannels + " rate=" + input.sampleRate);
        return new AudioFormat(input.sampleRate, outChannels, input.encoding);
    }

    private void buildCoeffs(int sampleRate) {
        coeffs = null;
        if (eqGains == null) return;
        coeffs = new double[5][5];
        for (int i = 0; i < 5; i++) {
            double gainDb = eqGains[i];
            if (gainDb == 0 || EQ_FREQS[i] >= sampleRate / 2.0) {
                coeffs[i] = new double[]{1, 0, 0, 0, 0};
                continue;
            }
            // RBJ peaking biquad
            double a = Math.pow(10, gainDb / 40.0);
            double w = 2 * Math.PI * EQ_FREQS[i] / sampleRate;
            double alpha = Math.sin(w) / (2 * EQ_Q[i]);
            double cos = Math.cos(w);
            double b0 = 1 + alpha * a, b1 = -2 * cos, b2 = 1 - alpha * a;
            double a0 = 1 + alpha / a, a1 = -2 * cos, a2 = 1 - alpha / a;
            coeffs[i] = new double[]{b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
        }
    }

    @Override
    public void queueInput(ByteBuffer input) {
        int inCh = inputAudioFormat.channelCount;
        boolean isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
        int bytesPerSample = isFloat ? 4 : 2;
        int frames = input.remaining() / (bytesPerSample * inCh);
        ByteBuffer out = replaceOutputBuffer(frames * bytesPerSample * outChannels);
        int sampleRate = inputAudioFormat.sampleRate;
        // 动态系数（逐样本）
        double attackCoef = Math.exp(-1.0 / (0.005 * sampleRate));
        double releaseCoef = Math.exp(-1.0 / (0.250 * sampleRate));
        double rmsCoef = Math.exp(-1.0 / (1.5 * sampleRate));
        double agcCoef = Math.exp(-1.0 / (2.0 * sampleRate));
        double limiterRelease = Math.exp(-1.0 / (0.100 * sampleRate));

        float[] frame = new float[Math.max(inCh, 2)];
        float[] mixed = new float[outChannels];
        for (int f = 0; f < frames; f++) {
            for (int ch = 0; ch < inCh; ch++) {
                frame[ch] = isFloat ? input.getFloat() : input.getShort() / 32768f;
            }
            // 对白增强 downmix：标准声道序 FL FR FC LFE BL BR (SL SR)，抬高中置
            if (outChannels == 2 && inCh > 2) {
                double fc = frame[2] * 0.85;
                double lfe = inCh > 3 ? frame[3] * 0.15 : 0;
                double bl = inCh > 4 ? frame[4] * 0.35 : 0;
                double br = inCh > 5 ? frame[5] * 0.35 : 0;
                double sl = inCh > 6 ? frame[6] * 0.25 : 0;
                double sr = inCh > 7 ? frame[7] * 0.25 : 0;
                mixed[0] = (float) (frame[0] * 0.75 + fc + lfe + bl + sl);
                mixed[1] = (float) (frame[1] * 0.75 + fc + lfe + br + sr);
            } else {
                System.arraycopy(frame, 0, mixed, 0, outChannels);
            }
            // EQ
            if (coeffs != null) {
                for (int ch = 0; ch < outChannels; ch++) {
                    double x = mixed[ch];
                    for (int band = 0; band < 5; band++) {
                        double[] c = coeffs[band];
                        double[] s = state[ch][band];
                        double y = c[0] * x + c[1] * s[0] + c[2] * s[1] - c[3] * s[2] - c[4] * s[3];
                        s[1] = s[0]; s[0] = x; s[3] = s[2]; s[2] = y;
                        x = y;
                    }
                    mixed[ch] = (float) x;
                }
            }
            // 动态
            double peak = 0;
            for (int ch = 0; ch < outChannels; ch++) peak = Math.max(peak, Math.abs(mixed[ch]));
            double gain = 1;
            if (mode == 1) {
                // 夜间对白：阈值 -24dB、4:1 压缩 + 6dB 补偿，对白抬升、爆点压下
                double levelDb = 20 * Math.log10(Math.max(peak, 1e-6));
                double coef = levelDb > envDb ? attackCoef : releaseCoef;
                envDb = coef * envDb + (1 - coef) * levelDb;
                double over = envDb - (-24);
                double compDb = over > 0 ? -over * (1 - 1.0 / 4) : 0;
                gain = Math.pow(10, (compDb + 6) / 20.0);
            } else if (mode == 2) {
                // 响度归一：慢速 RMS 估计对齐 -18dBFS，增益钳 -12..+18dB
                double instDb = 20 * Math.log10(Math.max(peak, 1e-6)) - 3; // 峰值≈RMS+3 粗估
                rmsDb = rmsCoef * rmsDb + (1 - rmsCoef) * instDb;
                double target = clampD(-18 - rmsDb, -12, 18);
                agcGainDb = agcCoef * agcGainDb + (1 - agcCoef) * target;
                gain = Math.pow(10, agcGainDb / 20.0);
            }
            // 限幅：峰值超 -1dB 快速压增益，慢速释放，防 EQ/补偿破音
            double postPeak = peak * gain;
            double ceiling = 0.89;
            if (postPeak * limiterGain > ceiling) {
                limiterGain = ceiling / Math.max(postPeak, 1e-6);
            } else {
                limiterGain = limiterRelease * limiterGain + (1 - limiterRelease) * 1.0;
                if (limiterGain > 1) limiterGain = 1;
            }
            double total = gain * limiterGain;
            for (int ch = 0; ch < outChannels; ch++) {
                float v = (float) Math.max(-1, Math.min(1, mixed[ch] * total));
                if (isFloat) out.putFloat(v);
                else out.putShort((short) Math.round(v * 32767f));
            }
        }
        out.flip();
    }

    @Override
    protected void onFlush() {
        if (state != null) state = new double[outChannels][5][4];
        envDb = -60; limiterGain = 1;
        // AGC 增益跨 seek 保留，避免音量跳变
    }

    @Override
    protected void onReset() {
        active = false;
        coeffs = null;
        state = null;
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    private static double clampD(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    private static int prefInt(String key, int fallback) {
        try {
            Integer v = Hawk.get(key, fallback);
            return v == null ? fallback : v;
        } catch (Throwable ignored) { return fallback; }
    }

    private static boolean prefBool(String key, boolean fallback) {
        try {
            Boolean v = Hawk.get(key, fallback);
            return v == null ? fallback : v;
        } catch (Throwable ignored) { return fallback; }
    }

    private static String prefString(String key, String fallback) {
        try {
            String v = Hawk.get(key, fallback);
            return v == null ? fallback : v;
        } catch (Throwable ignored) { return fallback; }
    }
}
