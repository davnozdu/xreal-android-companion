package org.xrealstream;

import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;
import java.nio.ByteBuffer;

/** Amplifies quiet PCM and smoothly limits peaks near full scale. */
final class PcmGain extends BaseAudioProcessor {
    private static final float[] MULTIPLIERS = {1f, 1.9952623f, 3.9810717f, 7.9432823f};
    private static final float KNEE = 28672f, HEADROOM = 32767f - KNEE;
    private volatile float target = 1f;
    private float current = 1f;

    void setLevel(int level) {
        target = MULTIPLIERS[level];
    }

    @Override protected AudioFormat onConfigure(AudioFormat format) throws UnhandledAudioFormatException {
        if (format.encoding != C.ENCODING_PCM_16BIT) throw new UnhandledAudioFormatException(format);
        return format;
    }

    @Override public void queueInput(ByteBuffer input) {
        if (!input.hasRemaining()) return;
        ByteBuffer output = replaceOutputBuffer(input.remaining());
        float requested = target;
        if (current == 1f && requested == 1f) {
            output.put(input);
        } else {
            int frames = input.remaining() / inputAudioFormat.bytesPerFrame;
            int rampFrames = Math.min(frames, Math.max(1, inputAudioFormat.sampleRate / 100));
            float initial = current;
            for (int frame = 0; frame < frames; frame++) {
                float gain = frame < rampFrames ? initial + (requested - initial) * (frame + 1) / rampFrames : requested;
                for (int ch = 0; ch < inputAudioFormat.channelCount; ch++) {
                    float sample = input.getShort() * gain;
                    float excess = Math.abs(sample) - KNEE;
                    if (gain > 1f && excess > 0) {
                        sample = Math.copySign(KNEE + HEADROOM * excess / (HEADROOM + excess), sample);
                    }
                    output.putShort((short)Math.round(sample));
                }
            }
            current = requested;
        }
        output.flip();
    }
}
