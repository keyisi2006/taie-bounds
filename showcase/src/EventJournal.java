/**
 * Batch encoder for an in-memory event journal. A page contains a count,
 * a stream identifier, zero or more event IDs and an XOR trailer.
 * A negative event ID cancels the pending batch.
 */
public final class EventJournal {
    private EventJournal() {}

    private static final class Page {
        final int[] words;
        int next;
        int checksum;

        Page(int capacity, int stream) {
            words = new int[capacity];
            words[0] = 0;
            words[1] = stream;
            next = 2;
            checksum = stream;
        }

        void append(int event) {
            words[next] = event;
            next++;
            checksum ^= event;
        }

        int[] seal() {
            words[0] = next - 2;
            words[next] = checksum; // legacy path can run out of trailer space
            return words;
        }

        boolean hasRoom() {
            return next < words.length - 1;
        }

        void rollback(int saved, int oldChecksum) {
            while (next > saved) {
                next--;
                words[next] = 0;
            }
            checksum = oldChecksum;
        }
    }

    /** Two views share a page. Writes through the appender advance Page.next. */
    private static final class Appender {
        final Page target;

        Appender(Page page) { target = page; }

        void accept(int event) {
            if (event < 0) throw new IllegalArgumentException();
            target.append(event);
        }

        void batch(int[] events) {
            int saved = target.next;
            int oldChecksum = target.checksum;
            try {
                for (int i = 0; i < events.length && target.hasRoom(); i++)
                    accept(events[i]);
            } catch (IllegalArgumentException invalid) {
                target.rollback(saved, oldChecksum);
            }
        }
    }

    /** Commit two batches independently. Tail records that do not fit are ignored. */
    public static int[] encode(int capacity, int stream, int[] first, int[] second) {
        if (capacity < 3) return new int[0];
        Page page = new Page(capacity, stream);
        Appender writer = new Appender(page);
        writer.batch(first);
        writer.batch(second);
        return page.seal();
    }

    /** A fixed-size command uses the same Page implementation as the bulk writer. */
    public static int[] command(int stream, int command, int argument) {
        Page page = new Page(5, stream);
        page.append(command);
        page.append(argument);
        return page.seal();
    }

    /** Earlier encoder compared the cursor with the entire page capacity. */
    public static int[] legacyEncode(int capacity, int stream, int[] events) {
        if (capacity < 3) return new int[0];
        Page page = new Page(capacity, stream);
        for (int i = 0; i < events.length && page.next < page.words.length; i++)
            page.append(events[i]); // BUG: no space reserved for seal()
        return page.seal();
    }

    /** Check the count before trusting it to locate the trailer. */
    public static boolean valid(int[] page) {
        if (page == null || page.length < 3) return false;
        int count = page[0];
        if (count < 0 || count > page.length - 3) return false;
        int checksum = page[1];
        for (int i = 0; i < count; i++) checksum ^= page[i + 2];
        return checksum == page[count + 2];
    }

    // An older on-disk format has just a count and the event IDs. Readers
    // choose the format once, then share the same dispatch and copy loop.
    private interface Format {
        int firstRecord();
    }

    private static final class Compact implements Format {
        public int firstRecord() { return 1; }
    }

    private static final class Framed implements Format {
        public int firstRecord() { return 2; }
    }

    private static int[] readRecords(int[] page, int count, Format format) {
        int offset = format.firstRecord();
        int[] events = new int[count];
        for (int i = 0; i < count; i++) events[i] = page[offset + i];
        return events;
    }

    /** Extract a framed batch after checking the length and checksum. */
    public static int[] decode(int[] page) {
        if (page.length < 3) return new int[0];
        int count = page[0];
        if (count < 0 || count > page.length - 3 || !valid(page)) return new int[0];
        return readRecords(page, count, new Framed());
    }

    /** Read a compact batch. There is no stream ID or checksum. */
    public static int[] decodeCompact(int[] page) {
        if (page.length < 1) return new int[0];
        int count = page[0];
        if (count < 0 || count > page.length - 1) return new int[0];
        return readRecords(page, count, new Compact());
    }

    /** Redact one record without changing the caller's copy of the journal. */
    public static int[] redact(int[] page, int index) {
        if (page.length < 3) return new int[0];
        int count = page[0];
        if (count < 0 || count > page.length - 3 || index < 0 || index >= count)
            return new int[0];
        int[] copy = page.clone();
        int removed = copy[index + 2];
        copy[index + 2] = 0;
        copy[count + 2] ^= removed;
        return copy;
    }

    /** A consumer may retain a checkpoint while the live buffer changes. */
    public static final class Checkpoint {
        final int[] words;

        public Checkpoint(int[] words) { this.words = words; }

        Checkpoint snapshot() { return new Checkpoint(words.clone()); }

        int last() { return words.length - 1; }
    }

    /** Mask a raw interval, including unused padding, in a detached checkpoint. */
    public static int[] mask(Checkpoint[] history, int start, int end) {
        if (history.length == 0) return new int[0];
        Checkpoint current = history[history.length - 1];
        if (current == null || current.words == null) return new int[0];
        Checkpoint copy = current.snapshot();
        if (start < 0) start = 0;
        if (end > current.words.length) end = current.words.length;
        for (int i = start; i < end; i++) copy.words[i] = 0;
        return copy.words;
    }

    /** Compare the last word of two full checkpoints. */
    public static boolean sameTrailer(Checkpoint[] history) {
        if (history.length < 2) return false;
        Checkpoint a = history[history.length - 2];
        Checkpoint b = history[history.length - 1];
        if (a == null || b == null || a.words == null || b.words == null) return false;
        int ai = a.last(), bi = b.last();
        if (a.words.length == 0 || b.words.length == 0) return false;
        return a.words[ai] == b.words[bi];
    }
}
