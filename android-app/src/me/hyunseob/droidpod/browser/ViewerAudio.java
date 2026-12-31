package me.hyunseob.droidpod.browser;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** One remote document. Mix the tab's interleaved floats to mono 16 kHz PCM.
 * Keep at most 200 ms so a slow viewer never accumulates old sound. */
public final class ViewerAudio {
    private final byte[] ring = new byte[6400];
    private int head, length, channels, rate, phase, samples;
    private double sum;

    public synchronized void start(int channels, int rate) {
        this.channels = channels;
        this.rate = rate >= 16000 && rate <= 384000 && channels > 0 && channels <= 32 ? rate : 0;
        head = length = samples = phase = 0;
        sum = 0;
    }

    public synchronized void packet(ByteBuffer data, int frames) {
        if (rate == 0 || frames <= 0 || frames > rate || frames * channels * 4 > data.remaining()) return;
        ByteBuffer in = data.duplicate().order(ByteOrder.nativeOrder());
        for (int i = 0; i < frames; i++) {
            for (int c = 0; c < channels; c++) sum += in.getFloat();
            samples += channels;
            phase += 16000;
            if (phase < rate) continue;
            phase -= rate;
            int pcm = (int) Math.max(-32768, Math.min(32767, sum * 32768 / samples));
            ring[head++] = (byte) pcm;
            ring[head++] = (byte) (pcm >> 8);
            if (head == ring.length) head = 0;
            length = Math.min(length + 2, ring.length);
            sum = samples = 0;
        }
    }

    synchronized byte[] drain() {
        if (length == 0) return null;
        byte[] out = new byte[length];
        int start = (head + ring.length - length) % ring.length;
        int first = Math.min(length, ring.length - start);
        System.arraycopy(ring, start, out, 0, first);
        System.arraycopy(ring, 0, out, first, length - first);
        length = 0;
        return out;
    }
}
