/**
 * Offline stereo processor. Each int holds one signed 16-bit PCM sample.
 * Input and output buffers may differ in length. Counts are in stereo frames,
 * incomplete input frames and unused output tails are left alone.
 */
public final class StereoMixer {
    private StereoMixer() {}

    private static int clip(int sample) {
        if (sample < -32768) return -32768;
        if (sample > 32767) return 32767;
        return sample;
    }

    // Gain is in Q8 fixed point. Keep both operands small enough for int.
    private static int scale(int sample, int gain) {
        if (gain < 0) return 0;
        if (gain > 1024) gain = 1024;
        return clip(clip(sample) * gain / 256);
    }

    private static int magnitude(int sample) {
        int value = clip(sample);
        return value < 0 ? -value : value;
    }

    /** Apply a separate gain per channel, optionally exchanging the speakers.
     * Reading both channels first makes in-place rendering possible. */
    public static int render(int[] pcm, int[] out, int leftGain, int rightGain, boolean swap) {
        int frame = 0, src = 0;
        while (frame < pcm.length / 2 && frame < out.length / 2) {
            int left = scale(pcm[src], leftGain);
            int right = scale(pcm[src + 1], rightGain);
            if (swap) writeFrame(out, frame, right, left);
            else writeFrame(out, frame, left, right);
            frame++;
            src += 2;
        }
        return frame;
    }

    private static void writeFrame(int[] out, int frame, int left, int right) {
        int start = 2 * frame;
        out[start] = left;
        out[start + 1] = right;
    }

    /** Split a requested prefix. Reject a short input or either short output. */
    public static int split(int[] pcm, int[] left, int[] right, int frames) {
        if (frames < 0 || frames > pcm.length / 2) return -1;
        if (frames > left.length || frames > right.length) return -1;
        int p = 0;
        for (int i = 0; i < frames; i++, p += 2) {
            left[i] = pcm[p];
            right[i] = pcm[p + 1];
        }
        return frames;
    }

    /** Mix two tracks using saturating addition. Missing samples are silence. */
    public static int[] mix(int[] first, int[] second) {
        int length = first.length;
        if (second.length > length) length = second.length;
        int[] out = new int[length];
        for (int i = 0; i < length; i++) {
            int a = i < first.length ? clip(first[i]) : 0;
            int b = i < second.length ? clip(second[i]) : 0;
            out[i] = clip(a + b);
        }
        return out;
    }

    /** One preview frame per pair of input frames, using a box filter. */
    public static int preview(int[] pcm, int[] out) {
        int count = 0, read = 0, write = 0;
        while (count < pcm.length / 4 && count < out.length / 2) {
            int a = clip(pcm[read]);
            int b = clip(pcm[read + 1]);
            int c = clip(pcm[read + 2]);
            int d = clip(pcm[read + 3]);
            out[write] = (a + c) / 2;
            out[write + 1] = (b + d) / 2;
            count++;
            read += 4;
            write += 2;
        }
        return count;
    }

    /** Peak meter used for the waveform display. The bound comes from the
     * allocated array's length, not a comparison with pcm.length / 2. */
    public static int[] peaks(int[] pcm) {
        int[] peaks = new int[pcm.length / 2];
        for (int i = 0; i < peaks.length; i++) {
            int l = magnitude(pcm[2 * i]);
            int r = magnitude(pcm[2 * i + 1]);
            peaks[i] = l > r ? l : r;
        }
        return peaks;
    }

    /** Allocation-free display update for a caller-provided buffer. */
    public static int scanPeaks(int[] pcm, int[] out) {
        int i = 0;
        while (i < pcm.length / 2 && i < out.length) {
            int l = magnitude(pcm[2 * i]);
            int r = magnitude(pcm[2 * i + 1]);
            out[i++] = l > r ? l : r;
        }
        return i;
    }

    /** Compact non-silent frames in place. The two cursors can drift apart. */
    public static int trimSilence(int[] pcm, int threshold) {
        int kept = 0;
        for (int frame = 0; frame < pcm.length / 2; frame++) {
            int left = pcm[frame * 2];
            int right = pcm[frame * 2 + 1];
            if (magnitude(left) > threshold || magnitude(right) > threshold) {
                writeFrame(pcm, kept, left, right);
                kept++;
            }
        }
        return kept;
    }

    /** Produce a mono waveform from two stereo sources, one level per output frame. */
    public static int[] waveform(int[] music, int[] voice, int voiceGain) {
        int[] adjusted = new int[voice.length];
        render(voice, adjusted, voiceGain, voiceGain, false);
        int[] combined = mix(music, adjusted);
        int[] reduced = new int[(combined.length / 4) * 2];
        preview(combined, reduced);
        return peaks(reduced);
    }

    /** Old importer's peak scan accepts a dangling left channel. */
    public static int legacyPeak(int[] pcm) {
        int max = 0;
        for (int i = 0; i < pcm.length; i += 2) {
            int l = magnitude(pcm[i]);
            int r = magnitude(pcm[i + 1]); // BUG: odd sample count
            if (l > max) max = l;
            if (r > max) max = r;
        }
        return max;
    }
}
