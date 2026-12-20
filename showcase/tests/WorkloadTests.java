import java.util.Arrays;
import java.util.Random;

/** Independent functional checks. Only showcase/src is passed to the analyzer. */
public class WorkloadTests {
    private static final Random random = new Random(0x51A0C0DEL);

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void same(int[] got, int[] expected, String operation) {
        if (!Arrays.equals(got, expected)) throw new AssertionError(operation
                + " expected " + Arrays.toString(expected) + ", got " + Arrays.toString(got));
    }

    private static int clamp(int x) { return Math.max(-32768, Math.min(32767, x)); }

    private static void audio(int n) {
        int[] pcm = random.ints(n, -40000, 40001).toArray();
        int frames = n / 2;
        int[] left = new int[frames], right = new int[frames];
        check(StereoMixer.split(pcm, left, right, frames) == frames, "split length");
        check(StereoMixer.split(pcm, left, right, frames + 1) == -1, "short split");
        int[] swapped = pcm.clone(), expected = pcm.clone();
        int[] meter = new int[frames];
        int[] compact = pcm.clone();
        int kept = 0;
        for (int i = 0; i < frames; i++) {
            int l = pcm[2 * i], r = pcm[2 * i + 1];
            check(l == left[i] && r == right[i], "channels");
            expected[2 * i] = clamp(r) / 2;
            expected[2 * i + 1] = clamp(2 * clamp(l));
            meter[i] = Math.max(Math.abs(clamp(l)), Math.abs(clamp(r)));
            if (meter[i] > 20000) {
                compact[2 * kept] = l;
                compact[2 * kept + 1] = r;
                kept++;
            }
        }
        check(StereoMixer.render(swapped, swapped, 512, 128, true) == frames, "render length");
        same(swapped, expected, "in-place render");
        same(StereoMixer.peaks(pcm), meter, "meter");
        int[] scan = new int[frames];
        check(StereoMixer.scanPeaks(pcm, scan) == frames, "meter length");
        same(scan, meter, "streaming meter");
        int[] trimmed = pcm.clone();
        check(StereoMixer.trimSilence(trimmed, 20000) == kept, "trim length");
        same(trimmed, compact, "trim");
        int[] preview = new int[2 * (n / 4)];
        check(StereoMixer.preview(pcm, preview) == n / 4, "preview length");
        for (int i = 0; i < preview.length; i++) {
            int p = i / 2 * 4 + i % 2;
            check(preview[i] == (clamp(pcm[p]) + clamp(pcm[p + 2])) / 2, "box filter");
        }
        // A silent voice track must not change the music preview.
        same(StereoMixer.waveform(pcm, new int[n], 256), StereoMixer.peaks(preview), "waveform");
    }

    private static void journal(int capacity) {
        int stream = random.nextInt();
        int[] first = random.ints(random.nextInt(20), -1, 9).toArray();
        int[] second = random.ints(random.nextInt(20), -1, 9).toArray();
        int[] page = EventJournal.encode(capacity, stream, first, second);
        if (capacity < 3) {
            check(page.length == 0 && !EventJournal.valid(page), "short page");
            return;
        }
        // Build expected batches by validating a complete prefix before committing.
        int[] records = new int[capacity - 3];
        int count = 0;
        for (int[] batch : new int[][]{first, second}) {
            int take = Math.min(batch.length, records.length - count);
            if (Arrays.stream(batch, 0, take).allMatch(x -> x >= 0)) {
                System.arraycopy(batch, 0, records, count, take);
                count += take;
            }
        }
        check(page.length == capacity && page[1] == stream && EventJournal.valid(page), "page header");
        same(EventJournal.decode(page), Arrays.copyOf(records, count), "framed decode");
        int[] small = new int[count + 1];
        small[0] = count;
        System.arraycopy(records, 0, small, 1, count);
        same(EventJournal.decodeCompact(small), Arrays.copyOf(records, count), "compact decode");
        int[] before = page.clone();
        if (count > 0) {
            int at = random.nextInt(count);
            int[] updated = EventJournal.redact(page, at);
            check(updated[2 + at] == 0 && EventJournal.valid(updated), "redaction checksum");
        }
        var snapshot = new EventJournal.Checkpoint(page);
        var history = new EventJournal.Checkpoint[]{snapshot, snapshot};
        check(EventJournal.sameTrailer(history), "trailer");
        same(EventJournal.mask(history, -1, capacity + 1), new int[capacity], "mask");
        same(page, before, "snapshot isolation");
        page[count + 2] ^= 1;
        check(!EventJournal.valid(page) && EventJournal.decode(page).length == 0, "corrupt page");
    }

    private static void tile() {
        int[] pixels = random.ints(32, 0, 16).toArray();
        int[] palette = random.ints(16).toArray();
        int[] rows = TileCodec.pack(pixels);
        same(TileCodec.unpack(rows), pixels, "tile round trip");
        int[] stream = new int[7];
        System.arraycopy(rows, 0, stream, 3, 4);
        same(TileCodec.load(stream, 3), rows, "load");
        check(TileCodec.load(stream, Integer.MAX_VALUE).length == 0, "large offset");
        int[] edges = TileCodec.edges(rows, palette);
        for (int y = 0; y < 4; y++) {
            int[] scan = new int[8];
            check(TileCodec.blit(rows, palette, y, scan, 2) == 6, "clipping");
            for (int x = 0; x < 8; x++) {
                int expected = palette[pixels[8 * y + x]];
                check(TileCodec.sample(rows, palette, x, y) == expected, "sample");
                if (x < 6) check(scan[x + 2] == expected, "scanline");
                if (x == 0 || x == 7) check(edges[2 * y + x / 7] == expected, "edge");
            }
        }
        int first = random.nextInt(), offset = random.nextInt();
        int[] rotated = TileCodec.cycle(palette, first, offset);
        for (int i = 0; i < 16; i++)
            check(rotated[(offset + i) & 15] == palette[(first + i) & 15], "palette cycle");
        int x = random.nextInt(8), y = random.nextInt(4), color = random.nextInt();
        check(TileCodec.brushPreview(rows, palette, x, y, color) == palette[color & 15], "brush");
        same(TileCodec.unpack(rows), pixels, "unchanged original");
    }

    private static void session(int n) {
        int[] backing = random.ints(n, -40000, 40001).toArray();
        int[] voice = random.ints(random.nextInt(128), -40000, 40001).toArray();
        int[] palette = random.ints(16).toArray();
        int gain = random.nextInt(1300) - 100;
        boolean swap = random.nextBoolean();
        var result = LoopStation.export(backing, voice, gain, swap, palette, 11);
        int frames = Math.max(backing.length, voice.length) / 2;
        int[] audio = new int[2 * frames], levels = new int[frames];
        int[] events = new int[11];
        events[0] = frames;
        for (int i = 0; i < audio.length; i++) {
            int a = i / 2 < backing.length / 2 ? clamp(backing[i]) : 0;
            int b = i / 2 < voice.length / 2 ? clamp(voice[swap ? i ^ 1 : i]) : 0;
            audio[i] = clamp(a + clamp(b * Math.min(1024, Math.max(0, gain)) / 256));
            levels[i / 2] = Math.max(levels[i / 2], Math.abs(audio[i]));
        }
        for (int i = 0; i < frames; i++) {
            events[1] = Math.max(events[1], levels[i]);
            if (levels[i] >= 32767) events[2]++;
        }
        int used = 3;
        for (int i = 0; i < frames && used < events.length; i++)
            if (levels[i] >= 32767) events[used++] = i;
        same(result.audio, audio, "session audio");
        same(EventJournal.decode(result.journal), Arrays.copyOf(events, used), "session events");
        check(result.journal[1] == 11, "track ID");
        int[] indices = TileCodec.unpack(result.thumbnail);
        for (int x = 0; x < 8; x++) {
            int lo = x * (frames / 8) + Math.min(x, frames % 8);
            int hi = (x + 1) * (frames / 8) + Math.min(x + 1, frames % 8);
            int peak = Arrays.stream(levels, lo, hi).max().orElse(0);
            for (int h = 1; h <= 4; h++) {
                int expected = peak > (h - 1) * 8192 ? h : 0;
                if (h == 4 && peak >= 32767) expected = 15;
                int pos = (4 - h) * 8 + x;
                check(indices[pos] == expected && result.colors[pos] == palette[expected], "session thumbnail");
            }
        }
    }

    private static void witness(String method, Runnable call) {
        try {
            call.run();
        } catch (ArrayIndexOutOfBoundsException ex) {
            check(ex.getStackTrace()[0].getMethodName().equals(method), "wrong failure site " + ex);
            return;
        }
        throw new AssertionError("Missing exception in " + method);
    }

    public static void main(String[] args) {
        for (int n = 0; n < 128; n++) {
            audio(n);
            journal(n % 32);
            tile();
            session(n);
        }
        check(LoopStation.export(new int[0], new int[0], 0, false, new int[15], 0) == null, "bad palette");
        same(EventJournal.decode(EventJournal.command(9, 3, 7)), new int[]{3, 7}, "command");
        same(EventJournal.decode(EventJournal.encode(8, 9, new int[]{1, -1}, new int[]{3})),
                new int[]{3}, "rollback");
        same(StereoMixer.mix(new int[]{32767, -32768, 3}, new int[]{1, -1}),
                new int[]{32767, -32768, 3}, "saturation");
        witness("legacyPeak", () -> StereoMixer.legacyPeak(new int[]{5}));
        witness("seal", () -> EventJournal.legacyEncode(3, 0, new int[]{1}));
        witness("legacyRight", () -> TileCodec.legacyRight(new int[]{0x80000000, 0, 0, 0}, new int[16], 0));
        witness("legacyLast", () -> TileCodec.legacyLast(new int[2], Integer.MAX_VALUE - 2));
        System.out.println("PASS: 128 rounds per workload, boundary cases and 4 independent JVM witnesses");
    }
}
