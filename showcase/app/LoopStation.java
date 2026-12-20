/**
 * A complete two-track export. The result contains the mixed audio, a small
 * waveform thumbnail and a journal page with statistics and clipping markers.
 * An odd trailing sample on either input is ignored.
 */
public final class LoopStation {
    private static final int COLUMNS = 8;
    private static final int HEIGHT = 4;
    private static final int MARKERS = 8;
    private static final int HEADER = 3;

    private LoopStation() {}

    public static final class Export {
        public final int[] audio;
        public final int[] thumbnail;
        public final int[] colors;
        public final int[] journal;

        private Export(int[] audio, int[] thumbnail, int[] colors, int[] journal) {
            this.audio = audio;
            this.thumbnail = thumbnail;
            this.colors = colors;
            this.journal = journal;
        }
    }

    /** A full-scale frame has at least one channel at or above the threshold. */
    private static final class Meter {
        private final int[] markers = new int[MARKERS];
        private int marked;
        private int fullScale;
        private int peak;

        void observe(int frame, int value) {
            if (value > peak) peak = value;
            if (value < 32767) return;
            fullScale++;
            if (marked < markers.length) {
                markers[marked] = frame;
                marked++;
            }
        }

        int[] finish(int track, int frames) {
            int[] header = new int[HEADER];
            header[0] = frames;
            header[1] = peak;
            header[2] = fullScale;
            int[] body = new int[marked];
            for (int i = 0; i < marked; i++) body[i] = markers[i];
            // Page metadata consumes three more words.
            return EventJournal.encode(HEADER + MARKERS + 3, track, header, body);
        }
    }

    private static int[] prepare(int[] input, int gain, boolean swap) {
        int[] output = new int[input.length - input.length % 2];
        StereoMixer.render(input, output, gain, gain, swap);
        return output;
    }

    /** Divide the frames into eight nearly equal spans. This also works
     * for short clips and avoids multiplying a large frame count by eight. */
    private static int[] summarize(int[] levels, Meter meter) {
        int[] maxima = new int[COLUMNS];
        int width = levels.length / COLUMNS;
        int extra = levels.length % COLUMNS;
        int frame = 0;
        for (int x = 0; x < COLUMNS; x++) {
            int size = width;
            if (x < extra) size++;
            int max = 0;
            for (int j = 0; j < size; j++) {
                int level = levels[frame];
                meter.observe(frame, level);
                if (level > max) max = level;
                frame++;
            }
            maxima[x] = max;
        }
        return maxima;
    }

    /** Color zero is the background. Indices 1..4 mark ordinary bars,
     * and index 15 marks the top of a clipped bar. */
    private static int[] thumbnail(int[] maxima) {
        int[] pixels = new int[COLUMNS * HEIGHT];
        for (int x = 0; x < COLUMNS; x++) {
            int level = maxima[x];
            int height = (level + 8191) / 8192;
            for (int y = 0; y < HEIGHT; y++) {
                int fromBottom = HEIGHT - y;
                if (fromBottom > height) continue;
                int index = fromBottom;
                if (y == 0 && level >= 32767) index = 15;
                pixels[y * COLUMNS + x] = index;
            }
        }
        return TileCodec.pack(pixels);
    }

    private static int[] colorize(int[] tile, int[] palette) {
        int[] colors = new int[COLUMNS * HEIGHT];
        for (int y = 0; y < HEIGHT; y++)
            TileCodec.blit(tile, palette, y, colors, y * COLUMNS);
        return colors;
    }

    /** The only root for the end-to-end analysis. Gains are measured in Q8.
     * An invalid palette cancels the export before processing the tracks. */
    public static Export export(int[] backing, int[] voice, int gain, boolean swap,
                                int[] palette, int track) {
        if (palette.length != 16) return null;
        int[] a = prepare(backing, 256, false);
        int[] b = prepare(voice, gain, swap);
        int[] audio = StereoMixer.mix(a, b);
        int[] levels = new int[audio.length / 2];
        StereoMixer.scanPeaks(audio, levels);
        Meter meter = new Meter();
        int[] maxima = summarize(levels, meter);
        int[] tile = thumbnail(maxima);
        int[] colors = colorize(tile, palette);
        int[] journal = meter.finish(track, levels.length);
        return new Export(audio, tile, colors, journal);
    }
}
