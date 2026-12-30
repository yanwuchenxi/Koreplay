package xyz.doikki.videoplayer.exo;

import android.content.Context;

import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;

/**
 * 带音效增强处理器的 RenderersFactory：自定义处理器排在 Media3 默认链
 * （静音跳过 + Sonic 变速）之前，变速/音调修正不受影响。
 * 处理器全关时不激活，零开销。每次 buildAudioSink 新建处理器实例，
 * 设置改动在下次起播生效。
 */
@UnstableApi
public class AudioEnhanceRenderersFactory extends DefaultRenderersFactory {

    public AudioEnhanceRenderersFactory(Context context) {
        super(context);
    }

    @Override
    protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput,
                                       boolean enableAudioOutputPlaybackParams) {
        return new DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                .setAudioProcessors(new AudioProcessor[]{new AudioEnhanceProcessor()})
                .build();
    }
}
