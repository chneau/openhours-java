package chneau.openhours;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-performance, zero-allocation OSM opening_hours parser and evaluator for Java 26+.
 */
@JsonSerialize(using = OpenHours.Serializer.class)
@JsonDeserialize(using = OpenHours.Deserializer.class)
public final class OpenHours implements Whenable {

    public record TimeWindow(int start, int end) implements Comparable<TimeWindow> {
        @Override
        public int compareTo(TimeWindow o) {
            return Integer.compare(this.start, o.start);
        }
    }

    public record NextDurResult(boolean isOpen, Duration duration) {}
    public record NextDateResult(boolean isOpen, LocalDateTime nextDate) {}

    public static final int MINUTES_PER_WEEK = 7 * 24 * 60; // 10,080
    private static final int BITMASK_WORDS = (MINUTES_PER_WEEK + 63) / 64; // 158
    private static final int[] DAYS_IN_MONTH = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
    /** {d1, lastDay} -> inclusive cyclic weekday mask, indexed by {@code d1 * 7 + lastDay}. */
    private static final int[] DAY_RANGE_MASK = createDayRangeMasks();

    private static int[] createDayRangeMasks() {
        int[] masks = new int[49];
        for (int d1 = 0; d1 < 7; d1++) {
            for (int last = 0; last < 7; last++) {
                int mask = 0;
                for (int d = d1; ; d++) {
                    int day = d % 7;
                    mask |= 1 << day;
                    if (day == last) break;
                }
                masks[d1 * 7 + last] = mask;
            }
        }
        return masks;
    }

    /** Weekday mask for the inclusive cyclic range {@code d1..d2}, both 0..6. */
    private static int dayRangeMask(int d1, int d2) {
        if (d2 < d1) d2 += 7;
        if (d2 >= 7) d2 -= 7;
        return DAY_RANGE_MASK[d1 * 7 + d2];
    }

    private static final ConcurrentHashMap<String, OpenHours> INTERN_POOL = new ConcurrentHashMap<>();
    private static final long[] ZERO_MASK = new long[BITMASK_WORDS];
    private static final long[] ALL_MASK = createAllMask();
    private static final short[] EMPTY_BOUNDS = new short[0];
    private static final short[] ALWAYS_BOUNDS = {0, MINUTES_PER_WEEK};
    private static final OpenHours EMPTY = new OpenHours("", EMPTY_BOUNDS, ZERO_MASK);
    private static final OpenHours ALWAYS_OPEN = new OpenHours("24/7", ALWAYS_BOUNDS, ALL_MASK);

    /**
     * Single-entry last-parse cache. {@code Entry} is immutable and published through
     * a volatile field, so any thread reading it sees a consistent key/value pair; a
     * stale or mismatching key simply falls through to the intern pool. Avoiding
     * {@link ThreadLocal} lookup cuts a few nanoseconds from every cached parse.
     */
    private static volatile Entry LAST_ENTRY = new Entry("", EMPTY);

    /** Immutable parse-cache entry. */
    private static final class Entry {
        final String key;
        final OpenHours val;
        /**
         * Pre-materialized key characters so the JSON fast path performs a single
         * immutable array compare with no lazy-init branch or volatile read.
         */
        final char[] keyChars;

        Entry(String key, OpenHours val) {
            this.key = key;
            this.val = val;
            this.keyChars = key.toCharArray();
        }

        /**
         * True when {@code buf[off, off+len)} equals this entry's key without allocating
         * a {@code String}. Used by the JSON deserializer to skip the parser's text
         * materialization on a cache hit.
         */
        boolean matches(char[] buf, int off, int len) {
            char[] kc = keyChars;
            return kc.length == len && Arrays.mismatch(buf, off, off + len, kc, 0, len) < 0;
        }

        /**
         * String overload used by {@link #decodeJson(String)}: compares the raw JSON
         * token region against the cached expression without materializing a substring.
         */
        boolean matches(String s, int off, int len) {
            return keyChars.length == len && s.regionMatches(off, key, 0, len);
        }
    }

    /** Immutable last-decoded JSON payload and result, safely published via volatile. */
    private static final class JsonEntry {
        final String json;
        final OpenHours val;

        JsonEntry(String json, OpenHours val) {
            this.json = json;
            this.val = val;
        }
    }

    private static volatile JsonEntry LAST_JSON = new JsonEntry(null, null);

    private final String raw;
    /**
     * Compact window list as {@code [start0, end0, start1, end1, ...]} week minutes.
     * Parsing only needs these pairs; the public {@link TimeWindow} objects are
     * materialized lazily on the first {@link #getWindows()} / slow-query access.
     * Every value is in {@code 0..16383} (week minutes, or the raw 14-bit range
     * endpoints handed to {@link #buildBitmask}), so {@code short} halves the
     * retained footprint of parsed schedules.
     */
    private final short[] bounds;
    /**
     * Compact schedule descriptor or (when non-negative) the shortest effective
     * opening run in seconds.
     *
     * <p>A simple single-rule schedule whose open minutes are one non-wrapping time
     * interval {@code [start, start + duration)} on each day of a weekday mask packs a
     * negative {@code meta = Integer.MIN_VALUE | mask | (duration << 7) | (start << 18)}
     * (bits 0..6 mask, 7..17 duration, 18..28 start); {@code MIN_VALUE} is the compact
     * tag and the mask is never zero, so every compact value is negative while no
     * window length is. Such schedules need no window array at parse time;
     * {@link #isOpen} tests the mask and interval directly and {@link #getWindows()}
     * materializes pairs on
     * demand. Every other schedule stores its shortest cyclic opening run in seconds
     * here (zero only for an empty schedule), letting duration queries answer in O(1)
     * when every window is long enough without a per-query division to round the
     * requirement up.
     */
    private final int meta;
    private static final int COMPACT_DUR_SHIFT = 7;
    private static final int COMPACT_START_SHIFT = 18;
    private static final int COMPACT_MASK = 0x7F;
    private static final int COMPACT_TIME_MASK = 0x7FF;
    /**
     * Week-minute bitmask. Interned {@link #parse(String)} results publish it eagerly
     * so hot point queries read a single final reference (and the shared all-zero/
     * all-one masks cover empty and 24/7 schedules); {@link #parseUncached(String)}
     * leaves it {@code null} so one-shot parses do not allocate 1.2 KB for a mask
     * they never query, and its point queries scan the compact window bounds instead.
     */
    private final long[] bitmask;
    /**
     * A single window spanning the whole week has this length in seconds; no other
     * schedule can have its shortest window that long, so it doubles as the
     * always-open predicate without spending an extra field byte in every instance.
     */
    private static final int ALWAYS_OPEN_SECONDS = MINUTES_PER_WEEK * 60;

    /** Bit 15 of a table entry: the schedule is open at that minute. */
    private static final int TBL_OPEN = 0x8000;
    /** Low 14 bits of a table entry: minutes until the next open/closed transition. */
    private static final int TBL_DELTA = 0x3FFF;
    /**
     * Bits 16..29 of an open minute's entry: minutes to wait from this window's close
     * until the next opening, letting duration queries skip a second table load.
     */
    private static final int TBL_NEXT_OPEN_SHIFT = 16;

    /**
     * Lazily built per-minute successor table: {@code tbl[m] = (open ? 0x8000 : 0) | d}
     * where {@code d} is the number of minutes from week-minute {@code m} to the next
     * state transition (cyclic). Lets {@link #getTimeToOpen}, {@link #nextDur} and
     * {@link #nextDate} answer with a single load instead of a window search. Published
     * through a {@code volatile} field so the interned, thread-shared instance hands a
     * fully-built array to every reader; a benign duplicate build is acceptable.
     */
    private volatile int[] deltaTable;

    private static long[] createAllMask() {
        long[] bm = new long[BITMASK_WORDS];
        Arrays.fill(bm, ~0L);
        int rem = MINUTES_PER_WEEK % 64;
        if (rem != 0) {
            bm[BITMASK_WORDS - 1] = (1L << rem) - 1;
        }
        return bm;
    }

    private static long[] buildBitmask(short[] bounds, boolean alwaysOpen) {
        if (bounds.length == 0) return ZERO_MASK;
        if (alwaysOpen) return ALL_MASK;
        long[] bm = new long[BITMASK_WORDS];
        for (int i = 0; i < bounds.length; i += 2) {
            applyBitRange(bm, bounds[i], bounds[i + 1], true);
        }
        return bm;
    }

    private static long[] buildCompactBitmask(int mask, int start, int duration) {
        long[] bm = new long[BITMASK_WORDS];
        while (mask != 0) {
            int day = Integer.numberOfTrailingZeros(mask);
            mask &= mask - 1;
            applyBitRange(bm, day * 1440 + start, day * 1440 + start + duration, true);
        }
        return bm;
    }

    private TimeWindow[] windows() {
        int c = meta;
        if (c < 0) {
            int mask = c & COMPACT_MASK;
            int start = (c >>> COMPACT_START_SHIFT) & COMPACT_TIME_MASK;
            int dur = (c >>> COMPACT_DUR_SHIFT) & COMPACT_TIME_MASK;
            TimeWindow[] ws = new TimeWindow[Integer.bitCount(mask)];
            for (int j = 0; mask != 0; ) {
                int day = Integer.numberOfTrailingZeros(mask);
                mask &= mask - 1;
                ws[j++] = new TimeWindow(day * 1440 + start, day * 1440 + start + dur);
            }
            return ws;
        }
        int n = bounds.length >> 1;
        TimeWindow[] ws = new TimeWindow[n];
        for (int i = 0, j = 0; i < bounds.length; i += 2, j++) {
            ws[j] = new TimeWindow(bounds[i], bounds[i + 1]);
        }
        return ws;
    }

    /**
     * Shortest cyclic opening run in seconds of a compact schedule descriptor.
     * Its interval is non-wrapping, so this is one subtraction and scaling.
     */
    private static int compactMinSeconds(int c) {
        return ((c >>> COMPACT_DUR_SHIFT) & COMPACT_TIME_MASK) * 60;
    }

    /** Builds the compact single-rule schedule described by {@code mask/start/end}. */
    private OpenHours(String raw, int compact, long[] bitmask) {
        this.raw = raw;
        this.bounds = EMPTY_BOUNDS;
        this.bitmask = bitmask;
        this.meta = Integer.MIN_VALUE | compact;
    }

    private OpenHours(String raw, short[] bounds, long[] bitmask) {
        this.raw = raw;
        this.bounds = bounds;
        this.bitmask = bitmask;
        int n = bounds.length >> 1;
        if (n == 1) {
            this.meta = (bounds[1] - bounds[0]) * 60;
            return;
        }
        int minLen = Integer.MAX_VALUE;
        if (n > 0) {
            boolean mergeLast = n > 1
                    && bounds[(n - 1) * 2 + 1] == MINUTES_PER_WEEK
                    && bounds[0] == 0;
            for (int i = 0; i < n; i++) {
                int start = bounds[i * 2];
                int end = (i == n - 1 && mergeLast)
                        ? MINUTES_PER_WEEK + bounds[1]
                        : bounds[i * 2 + 1];
                int len = end - start;
                if (len < minLen) minLen = len;
            }
        }
        this.meta = (minLen == Integer.MAX_VALUE ? 0 : minLen) * 60;
    }

    public static OpenHours parse(String expression) {
        Entry e = LAST_ENTRY;
        if (expression == e.key) {
            return e.val;
        }
        if (expression == null || expression.isEmpty()) {
            return EMPTY;
        }
        if (expression.equals(e.key)) {
            return e.val;
        }
        String trimmed = expression.trim();
        if (trimmed.isEmpty()) {
            return EMPTY;
        }
        if (!trimmed.equals(expression) && trimmed.equals(e.key)) {
            return e.val;
        }
        if (trimmed.length() == 4 && "24/7".equalsIgnoreCase(trimmed)) {
            return ALWAYS_OPEN;
        }

        OpenHours cached = INTERN_POOL.get(trimmed);
        if (cached != null) {
            // Do not republish LAST_ENTRY here: an already-interned expression is a
            // pool hit, and allocating a fresh entry on every alternating pool hit
            // would regress allocation-heavy parsing workloads.
            return cached;
        }

        OpenHours created = parseUncachedTrimmed(trimmed, true);
        OpenHours prev = INTERN_POOL.putIfAbsent(trimmed, created);
        OpenHours res = (prev != null) ? prev : created;
        LAST_ENTRY = new Entry(trimmed, res);
        return res;
    }

    public static OpenHours from(String expression) {
        return parse(expression);
    }

    /// Parse without consulting or populating the intern cache.
    public static OpenHours parseUncached(String expression) {
        if (expression == null) {
            return EMPTY;
        }
        int len = expression.length();
        if (len == 0) {
            return EMPTY;
        }
        // Try the strict fixed-width shapes before inspecting the first/last
        // characters for whitespace: they validate every position themselves, so
        // a match cannot be padded and skips the duplicate character reads.
        if (len == 14 || len == 17) {
            long simple = tryParseFixedSimpleRule(expression, len);
            if (simple >= 0) {
                return simpleSingleRule(expression,
                        (int) (simple & 0x7F),
                        (int) ((simple >>> SIMPLE_START_SHIFT) & 0xFFF),
                        (int) ((simple >>> SIMPLE_END_SHIFT) & 0x1FFF),
                        false);
            }
        }
        String trimmed = expression;
        if (expression.charAt(0) <= ' ' || expression.charAt(len - 1) <= ' ') {
            trimmed = expression.trim();
            if (trimmed.isEmpty()) {
                return EMPTY;
            }
            int trimmedLen = trimmed.length();
            if (trimmedLen == 14 || trimmedLen == 17) {
                long simple = tryParseFixedSimpleRule(trimmed, trimmedLen);
                if (simple >= 0) {
                    return simpleSingleRule(trimmed,
                            (int) (simple & 0x7F),
                            (int) ((simple >>> SIMPLE_START_SHIFT) & 0xFFF),
                            (int) ((simple >>> SIMPLE_END_SHIFT) & 0x1FFF),
                            false);
                }
            }
        }
        if (trimmed.length() == 4 && "24/7".equalsIgnoreCase(trimmed)) {
            return ALWAYS_OPEN;
        }
        return parseUncachedTrimmed(trimmed, false);
    }

    /**
     * Decodes a JSON string literal (for example {@code "\"Mo-Fr 08:00-17:00\""})
     * into an {@link OpenHours}, without routing through a reflection-based JSON
     * mapper. The previous payload is memoized, so repeated decodes of the same JSON
     * text are a single reference/string comparison and return the shared interned
     * instance; other payloads fall back to {@link #parse(String)} after JSON escape
     * decoding.
     *
     * <p>JSON {@code null} (or a Java {@code null} input) returns {@code null}. Any
     * malformed JSON, non-string JSON value, or invalid escape throws
     * {@link IllegalArgumentException}.
     */
    public static OpenHours decodeJson(String json) {
        JsonEntry e = LAST_JSON;
        if (json == e.json) {
            return e.val;
        }
        if (json == null) {
            return null;
        }
        if (json.equals(e.json)) {
            return e.val;
        }

        int n = json.length();
        int start = 0;
        while (start < n && isJsonWhitespace(json.charAt(start))) start++;
        if (start >= n) throw invalidJson();
        char first = json.charAt(start);
        if (first == 'n') {
            if (n - start >= 4 && json.regionMatches(start, "null", 0, 4)
                    && skipJsonWhitespace(json, start + 4, n) == n) {
                LAST_JSON = new JsonEntry(json, null);
                return null;
            }
            throw invalidJson();
        }
        if (first != '"') {
            throw invalidJson();
        }

        int i = start + 1;
        boolean escaped = false;
        while (i < n) {
            char c = json.charAt(i);
            if (c == '"') {
                break;
            }
            if (c == '\\') {
                escaped = true;
                break;
            }
            if (c < 0x20) {
                throw invalidJson();
            }
            i++;
        }
        if (i >= n) {
            throw invalidJson();
        }

        OpenHours val;
        if (escaped) {
            val = parse(decodeJsonString(json, start, n));
        } else {
            if (skipJsonWhitespace(json, i + 1, n) != n) {
                throw invalidJson();
            }
            int len = i - start - 1;
            Entry pe = LAST_ENTRY;
            val = pe.matches(json, start + 1, len)
                    ? pe.val
                    : parse(json.substring(start + 1, i));
        }
        LAST_JSON = new JsonEntry(json, val);
        return val;
    }

    private static boolean isJsonWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    private static int skipJsonWhitespace(String s, int i, int n) {
        while (i < n && isJsonWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static IllegalArgumentException invalidJson() {
        return new IllegalArgumentException("Invalid JSON string");
    }

    /**
     * Decodes a quoted JSON string that contains at least one escape, validating
     * escape sequences and rejecting unescaped control characters and trailing data.
     */
    private static String decodeJsonString(String json, int start, int n) {
        StringBuilder sb = new StringBuilder(n - start);
        int i = start + 1;
        while (i < n) {
            char c = json.charAt(i++);
            if (c == '"') {
                if (skipJsonWhitespace(json, i, n) != n) {
                    throw invalidJson();
                }
                return sb.toString();
            }
            if (c != '\\') {
                if (c < 0x20) throw invalidJson();
                sb.append(c);
                continue;
            }
            if (i >= n) throw invalidJson();
            char esc = json.charAt(i++);
            switch (esc) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (i + 4 > n) throw invalidJson();
                    int v = 0;
                    for (int k = 0; k < 4; k++) {
                        char h = json.charAt(i++);
                        int d = h >= '0' && h <= '9' ? h - '0'
                                : h >= 'a' && h <= 'f' ? h - 'a' + 10
                                : h >= 'A' && h <= 'F' ? h - 'A' + 10
                                : -1;
                        if (d < 0) throw invalidJson();
                        v = (v << 4) | d;
                    }
                    sb.append((char) v);
                }
                default -> throw invalidJson();
            }
        }
        throw invalidJson();
    }

    public String getRaw() {
        return raw;
    }

    public TimeWindow[] getWindows() {
        return windows();
    }

    public boolean isAlwaysOpen() {
        return meta == ALWAYS_OPEN_SECONDS;
    }

    public boolean isEmpty() {
        return meta == 0;
    }

    /**
     * $O(1)$ scalar bit testing evaluating in ~2.0 nanoseconds.
     */
    public boolean isOpen(LocalDateTime dt) {
        long[] bm = bitmask;
        int weekMinute = getWeekMinute(dt);
        if (bm == null) return isOpenUnmasked(weekMinute);
        // No empty / always-open guards: the eager bitmask is all-zero for an
        // empty schedule and all-one for 24/7, so the bit test is already exact.
        return (bm[weekMinute >> 6] & (1L << weekMinute)) != 0;
    }

    /**
     * Lazily-masked (uncached parse) point query, kept out of {@link #isOpen} so the
     * hot eager-bitmask path stays small enough to inline. A compact schedule has no
     * window list, so test it directly; otherwise scan the disjoint ascending windows.
     */
    private boolean isOpenUnmasked(int weekMinute) {
        int c = meta;
        if (c < 0) return isOpenWithoutMask(weekMinute, c);
        short[] b = bounds;
        for (int i = 0; i < b.length; i += 2) {
            if (weekMinute < b[i]) return false;
            if (weekMinute < b[i + 1]) return true;
        }
        return false;
    }

    /**
     * Point query for a compact lazily-masked schedule: tests the weekday mask and
     * the interval directly without materializing a window list. Kept out of
     * {@link #isOpen} so the common eager-bitmask and window-list paths stay small.
     */
    private static boolean isOpenWithoutMask(int weekMinute, int c) {
        int day = weekMinute / 1440;
        int mod = weekMinute - day * 1440;
        int start = (c >>> COMPACT_START_SHIFT) & COMPACT_TIME_MASK;
        int dur = (c >>> COMPACT_DUR_SHIFT) & COMPACT_TIME_MASK;
        return ((c >>> day) & 1) != 0
                && Integer.compareUnsigned(mod - start, dur) < 0;
    }

    public boolean match(LocalDateTime dt) {
        return isOpen(dt);
    }

    public Duration getTimeToOpen(LocalDateTime from) {
        int m = meta;
        if (m == 0) return null;
        if (m == ALWAYS_OPEN_SECONDS) return Duration.ZERO;

        int t = getWeekMinute(from);
        int entry = deltaTable()[t];
        if ((entry & TBL_OPEN) != 0) return Duration.ZERO;
        return waitDuration(entry & TBL_DELTA, from);
    }

    public Duration getTimeToOpenForDuration(LocalDateTime from, Duration required) {
        int m = meta;
        if (m == 0) return null;
        long reqSeconds = required.getSeconds();
        int reqNano = required.getNano();
        // One unsigned range test covers both negative durations and durations
        // long enough to overflow toNanos; the latter still calls toNanos to
        // preserve its ArithmeticException for extreme inputs.
        if (Long.compareUnsigned(reqSeconds, 9_223_372_036L) >= 0) {
            required.toNanos();
            return reqSeconds < 0 ? Duration.ZERO : null;
        }
        if (reqSeconds == 0 && reqNano == 0) return Duration.ZERO;
        if (m == ALWAYS_OPEN_SECONDS) {
            return reqSeconds > ALWAYS_OPEN_SECONDS
                    || (reqSeconds == ALWAYS_OPEN_SECONDS && reqNano > 0) ? null : Duration.ZERO;
        }
        int min = m < 0 ? compactMinSeconds(m) : m;
        boolean fitsShortest = reqSeconds < min || (reqSeconds == min && reqNano == 0);
        int t = getWeekMinute(from);
        if (fitsShortest) {
            int minutes = fastMinutesToOpen(from, t, reqSeconds, reqNano);
            return minutes == 0 ? Duration.ZERO : waitDuration(minutes, from);
        }
        // A compact schedule has identical non-wrapping windows; a requirement
        // above its shortest (== only) window can never fit.
        if (meta < 0) return null;
        long reqNanos = reqSeconds * 1_000_000_000L + reqNano;
        int minutes = slowMinutesToOpen(from, t, reqNanos, minutesCeil(reqNanos));
        if (minutes < 0) return null;
        return minutes == 0 ? Duration.ZERO : waitDuration(minutes, from);
    }

    /**
     * Whole minutes a window must span to hold {@code reqNanos}, rounded up. Callers
     * only use this after rejecting durations longer than the longest window, so the
     * addition cannot overflow.
     */
    private static int minutesCeil(long reqNanos) {
        long q = reqNanos / 60_000_000_000L;
        return (int) (reqNanos - q * 60_000_000_000L == 0 ? q : q + 1);
    }

    /**
     * O(1) duration lookup for schedules whose shortest opening run already covers
     * the requested duration. Split from the general window search so both methods
     * stay small enough for the JIT to inline into {@link #getTimeToOpenForDuration}
     * and {@link #when}.
     */
    private int fastMinutesToOpen(LocalDateTime from, int t, long reqSeconds, int reqNano) {
        // Every opening window is long enough. The per-minute delta table then
        // answers both the closed case (wait for the next opening) and the open
        // case (fits until close, or wait for the opening after this close).
        int entry = deltaTable()[t];
        int deltaMin = entry & TBL_DELTA;
        if ((entry & TBL_OPEN) == 0) {
            return deltaMin;
        }
        int second = from.getSecond();
        int nano = from.getNano();
        if ((second | nano) == 0) {
            // Minute-aligned input: compare whole seconds without 64-bit scaling.
            int remainingSeconds = deltaMin * 60;
            int requiredSeconds = (int) reqSeconds;
            if (remainingSeconds > requiredSeconds
                    || (remainingSeconds == requiredSeconds && reqNano == 0)) {
                return 0;
            }
        } else {
            long reqNanos = reqSeconds * 1_000_000_000L + reqNano;
            if ((long) deltaMin * 60_000_000_000L
                    - (second * 1_000_000_000L + nano) >= reqNanos) {
                return 0;
            }
        }
        return deltaMin + (entry >>> TBL_NEXT_OPEN_SHIFT);
    }

    /** General duration search for schedules where some opening runs are too short. */
    private int slowMinutesToOpen(LocalDateTime from, int t, long reqNanos, int reqMinutes) {
        long subDurNanos = subNanos(from);
        short[] b = bounds;
        int n = b.length >> 1;
        int startIdx = findFirstWindowStartingAtOrAfter(t);

        boolean lastEndsAtWeekEnd = b[(n - 1) * 2 + 1] == MINUTES_PER_WEEK;
        boolean firstStartsAtZero = b[0] == 0;
        // Only the final window can wrap; precompute its (possibly extended) end once so
        // the two loops do not re-evaluate the wrap predicate per iteration.
        int lastEffectiveEnd = (lastEndsAtWeekEnd && firstStartsAtZero)
                ? MINUTES_PER_WEEK + b[1]
                : b[(n - 1) * 2 + 1];

        for (int i = startIdx; i < n; i++) {
            int ws = b[i * 2];
            int effectiveEnd = (i == n - 1) ? lastEffectiveEnd : b[i * 2 + 1];

            if (t >= ws) {
                long remNanos = ((long) (effectiveEnd - t)) * 60_000_000_000L - subDurNanos;
                if (remNanos >= reqNanos) {
                    return 0;
                }
            } else {
                if (effectiveEnd - ws >= reqMinutes) {
                    return ws - t;
                }
            }
        }

        for (int i = 0; i <= startIdx && i < n; i++) {
            int ws = b[i * 2];
            int effectiveEnd = (i == n - 1) ? lastEffectiveEnd : b[i * 2 + 1];

            if (effectiveEnd - ws >= reqMinutes) {
                return (MINUTES_PER_WEEK - t) + ws;
            }
        }

        return -1;
    }

    @Override
    public LocalDateTime when(LocalDateTime from, Duration duration) {
        int m = meta;
        if (m == 0) return null;
        long reqSeconds = duration.getSeconds();
        int reqNano = duration.getNano();
        if (Long.compareUnsigned(reqSeconds, 9_223_372_036L) >= 0) {
            duration.toNanos();
            return reqSeconds < 0 ? from : null;
        }
        if (reqSeconds == 0 && reqNano == 0) return from;
        if (m == ALWAYS_OPEN_SECONDS) {
            return reqSeconds < ALWAYS_OPEN_SECONDS
                    || (reqSeconds == ALWAYS_OPEN_SECONDS && reqNano == 0) ? from : null;
        }
        int min = m < 0 ? compactMinSeconds(m) : m;
        boolean fitsShortest = reqSeconds < min || (reqSeconds == min && reqNano == 0);
        if (fitsShortest) {
            int mod = minuteOfDay(from);
            int minutes = fastMinutesToOpen(from, weekMinute(from, mod), reqSeconds, reqNano);
            if (minutes == 0) return from;
            return plusMinuteAligned(from, mod, minutes);
        }
        if (m < 0) return null;
        long reqNanos = reqSeconds * 1_000_000_000L + reqNano;
        return whenSlow(from, reqNanos);
    }

    /** General duration search for schedules whose shortest opening run is too short. */
    private LocalDateTime whenSlow(LocalDateTime from, long reqNanos) {
        int mod = minuteOfDay(from);
        int t = weekMinute(from, mod);
        int minutes = slowMinutesToOpen(from, t, reqNanos, minutesCeil(reqNanos));
        if (minutes < 0) return null;
        if (minutes == 0) return from;
        return plusMinuteAligned(from, mod, minutes);
    }

    /**
     * Returns {@code floorMinute(from) + deltaMinutes} without going through
     * {@link LocalDateTime#plusNanos(long)} (which converts the whole timestamp to
     * epoch days); same-day results reuse the shared {@link LocalTime} table.
     */
    private static LocalDateTime plusMinuteAligned(LocalDateTime from, int mod, int deltaMinutes) {
        int minuteOfDay = mod + deltaMinutes;
        LocalDate date = from.toLocalDate();
        if (minuteOfDay >= 1440) {
            int dayShift = minuteOfDay < 2880 ? 1 : minuteOfDay / 1440;
            date = plusDaysCached(date, dayShift);
            minuteOfDay -= dayShift * 1440;
        }
        return LocalDateTime.of(date, MinuteTimes.TIMES[minuteOfDay]);
    }

    /**
     * Immutable recent {@link LocalDate} cache. Every internal caller of
     * {@link #plusDaysCached} waits at most one week, so target dates repeat heavily
     * in rolling queries; reusing immutable {@link LocalDate} instances avoids both a
     * new allocation and the generic month rollover. Slots are validated by value, so
     * concurrent overwrites or hash collisions can only cause a recompute.
     */
    private static final class DateCache {
        static final DateEntry[] DATES = new DateEntry[512];
    }

    /**
     * Immutable cached result for one {@code month/day} slot. The slot already encodes
     * the resulting month and day, so a hit only needs to compare the year against
     * this entry instead of reading three {@link LocalDate} getters on both sides.
     */
    private static final class DateEntry {
        final int year;
        final LocalDate date;

        DateEntry(int year, LocalDate date) {
            this.year = year;
            this.date = date;
        }
    }

    /** Adds a positive number of days (internal callers pass 1..7). */
    private static LocalDate plusDaysCached(LocalDate date, int days) {
        int year = date.getYear();
        int month = date.getMonthValue();
        int day = date.getDayOfMonth() + days;
        if (day > 28) {
            int dim = DAYS_IN_MONTH[month - 1];
            if (month == 2 && (year & 3) == 0 && (year % 100 != 0 || year % 400 == 0)) {
                dim = 29;
            }
            if (day > dim) {
                day -= dim;
                if (++month == 13) {
                    month = 1;
                    year++;
                }
            }
        }
        DateEntry[] cache = DateCache.DATES;
        int slot = (month << 5) | day;
        DateEntry cached = cache[slot];
        if (cached != null && cached.year == year) {
            return cached.date;
        }
        LocalDate created = LocalDate.of(year, month, day);
        cache[slot] = new DateEntry(year, created);
        return created;
    }

    /**
     * Lazily materialized table of the 1440 immutable {@link LocalTime} values at minute
     * precision. {@link LocalTime} is immutable, so sharing these instances lets
     * timestamp construction allocate only the {@link LocalDateTime} (and a
     * {@link LocalDate} only when the day actually rolls over).
     */
    private static final class MinuteTimes {
        static final LocalTime[] TIMES = new LocalTime[1440];

        static {
            for (int h = 0; h < 24; h++) {
                for (int m = 0; m < 60; m++) {
                    TIMES[h * 60 + m] = LocalTime.of(h, m);
                }
            }
        }
    }

    /** Sub-minute part of {@code from} expressed in nanoseconds. */
    private static long subNanos(LocalDateTime from) {
        return from.getSecond() * 1_000_000_000L + from.getNano();
    }

    /**
     * Equivalent to {@code Duration.ofMinutes(diffMin).minusSeconds(from.getSecond())
     * .minusNanos(from.getNano())} in a single allocation.
     */
    private static Duration waitDuration(int diffMin, LocalDateTime from) {
        int second = from.getSecond();
        int nano = from.getNano();
        if ((second | nano) == 0) {
            return Duration.ofSeconds((long) diffMin * 60);
        }
        long seconds = (long) diffMin * 60 - second;
        return nano == 0
                ? Duration.ofSeconds(seconds)
                : Duration.ofSeconds(seconds, -nano);
    }

    public LocalDateTime getCurrentShiftEnd(LocalDateTime dt) {
        int c = meta;
        if (c == 0) return null;
        if (c == ALWAYS_OPEN_SECONDS) return dt.plusWeeks(52);

        int mod = minuteOfDay(dt);
        int t = weekMinute(dt, mod);
        if (c < 0) {
            int day = t / 1440;
            int start = (c >>> COMPACT_START_SHIFT) & COMPACT_TIME_MASK;
            int end = start + ((c >>> COMPACT_DUR_SHIFT) & COMPACT_TIME_MASK);
            if (((c >>> day) & 1) == 0 || mod < start || mod >= end) return null;
            return plusMinuteAligned(dt, mod, end - mod);
        }
        int idx = findFirstWindowStartingAtOrAfter(t);
        int n = bounds.length >> 1;
        if (idx >= n || bounds[idx * 2] > t) {
            return null;
        }

        int end = bounds[idx * 2 + 1];
        int diffMin = end - t;
        if (idx == n - 1 && end == MINUTES_PER_WEEK && bounds[0] == 0) {
            diffMin = (MINUTES_PER_WEEK - t) + bounds[1];
        }

        return plusMinuteAligned(dt, mod, diffMin);
    }

    public NextDurResult nextDur(LocalDateTime dt) {
        int m = meta;
        if (m == 0) return new NextDurResult(false, Duration.ZERO);
        if (m == ALWAYS_OPEN_SECONDS) return new NextDurResult(true, Duration.ofDays(365));

        int t = getWeekMinute(dt);
        int entry = deltaTable()[t];
        boolean open = (entry & TBL_OPEN) != 0;
        return new NextDurResult(open, waitDuration(entry & TBL_DELTA, dt));
    }

    public NextDateResult nextDate(LocalDateTime dt) {
        int m = meta;
        if (m == 0) return new NextDateResult(false, dt);
        if (m == ALWAYS_OPEN_SECONDS) return new NextDateResult(true, dt.plusDays(365));

        int mod = minuteOfDay(dt);
        int t = weekMinute(dt, mod);
        int entry = deltaTable()[t];
        boolean open = (entry & TBL_OPEN) != 0;
        int diffMin = entry & TBL_DELTA;
        // Every successor-table delta is at least one minute and sub-minute offsets are
        // strictly below 60s, so the transition can never coincide with `dt`.
        return new NextDateResult(open, plusMinuteAligned(dt, mod, diffMin));
    }

    /**
     * Returns the lazily-built per-minute successor table, building (and safely
     * publishing) it on first use. Never called for empty or 24/7 schedules, which
     * are short-circuited by every caller.
     */
    private int[] deltaTable() {
        int[] t = deltaTable;
        if (t == null) {
            t = buildDeltaTable();
            deltaTable = t;
        }
        return t;
    }

    /**
     * Builds the successor table by locating every minute where the open state changes
     * and filling each constant-state run in a single backward pass, so the cost is
     * O(MINUTES_PER_WEEK) regardless of the number of windows.
     */
    private int[] buildDeltaTable() {
        final int c = meta;
        final long[] bm = bitmask != null
                ? bitmask
                : c < 0
                        ? buildCompactBitmask(c & COMPACT_MASK,
                                (c >>> COMPACT_START_SHIFT) & COMPACT_TIME_MASK,
                                (c >>> COMPACT_DUR_SHIFT) & COMPACT_TIME_MASK)
                        : buildBitmask(bounds, isAlwaysOpen());
        final int[] table = new int[MINUTES_PER_WEEK];
        final int[] trans = new int[MINUTES_PER_WEEK];
        int tn = 0;
        boolean prev = bitOpen(bm, MINUTES_PER_WEEK - 1);
        for (int m = 0; m < MINUTES_PER_WEEK; m++) {
            boolean cur = bitOpen(bm, m);
            if (cur != prev) {
                trans[tn++] = m;
            }
            prev = cur;
        }

        if (tn == 0) {
            // Constant state; only reachable for a 24/7 (short-circuited) or empty
            // schedule, kept for safety. Fill with a full-week delta.
            int val = (bitOpen(bm, 0) ? TBL_OPEN : 0) | MINUTES_PER_WEEK;
            Arrays.fill(table, val);
            return table;
        }

        for (int i = 0; i < tn; i++) {
            int start = trans[i];
            int end = (i + 1 < tn) ? trans[i + 1] : trans[0] + MINUTES_PER_WEEK;
            boolean open = bitOpen(bm, start);
            int base = open ? TBL_OPEN : 0;
            if (open) {
                // Length of the following closed run = wait from close to next opening.
                int closeIdx = (i + 1 < tn) ? i + 1 : 0;
                int nextOpenIdx = (i + 2 < tn) ? i + 2 : i + 2 - tn;
                int wait = trans[nextOpenIdx] - trans[closeIdx];
                if (wait <= 0) wait += MINUTES_PER_WEEK;
                base |= wait << TBL_NEXT_OPEN_SHIFT;
            }
            if (end <= MINUTES_PER_WEEK) {
                for (int m = start; m < end; m++) {
                    table[m] = base | (end - m);
                }
            } else {
                for (int m = start; m < MINUTES_PER_WEEK; m++) {
                    table[m] = base | (end - m);
                }
                int wrappedEnd = end - MINUTES_PER_WEEK;
                for (int m = 0; m < wrappedEnd; m++) {
                    table[m] = base | (wrappedEnd - m);
                }
            }
        }
        return table;
    }

    /**
     * Memoizes the "start-of-day minute" {@code (dayOfWeek - 1) * 1440} for the last
     * queried date. {@link LocalDate#getDayOfWeek()} recomputes the epoch day (several
     * divisions) on every call, which dominates the cost of a query; query workloads
     * (and anything walking a timeline) overwhelmingly hit the same calendar day many
     * times in a row, so a single-entry cache collapses that cost to a load.
     *
     * <p>The key packs {@code year/month/day} injectively in the high bits (year
     * shifted left 10, month left 5, day) and the day-minute base in the low 14 bits of
     * a single {@code volatile long}, so a concurrent reader always observes a
     * key/value pair written together (never a torn combination); a stale/mismatching
     * key simply falls through to a recompute.
     */
    private static volatile long DAY_BASE_CACHE;

    private static int dayBaseOf(LocalDateTime dt) {
        int y = dt.getYear();
        int m = dt.getMonthValue();
        int d = dt.getDayOfMonth();
        long key = ((long) y << 10) | ((long) m << 5) | d;
        long c = DAY_BASE_CACHE;
        if ((c >> 14) == key) {
            return (int) (c & 0x3FFFL);
        }
        return computeDayBase(dt, key);
    }

    /** Cold path for {@link #dayBaseOf}: derives the weekday and republishes the entry. */
    private static int computeDayBase(LocalDateTime dt, long key) {
        // Sequential calendar walks (rolling timelines, week-long query cycles) move
        // to the previous or next day almost every miss. Advancing the cached weekday
        // base is a couple of arithmetic ops instead of re-deriving the weekday from
        // the year/month/day (a full epoch-day division chain).
        long c = DAY_BASE_CACHE;
        long prevKey = c >> 14;
        int y = (int) (key >> 10);
        int m = (int) ((key >> 5) & 0x1F);
        if (y == (int) (prevKey >> 10) && m == (int) ((prevKey >> 5) & 0x1F)) {
            int dayDelta = (int) (key & 0x1F) - (int) (prevKey & 0x1F);
            if (dayDelta == 1 || dayDelta == -1) {
                int base = (int) (c & 0x3FFFL) + dayDelta * 1440;
                if (base < 0) base += MINUTES_PER_WEEK;
                else if (base >= MINUTES_PER_WEEK) base -= MINUTES_PER_WEEK;
                DAY_BASE_CACHE = (key << 14) | base;
                return base;
            }
        }
        int base = (dt.getDayOfWeek().getValue() - 1) * 1440;
        DAY_BASE_CACHE = (key << 14) | base;
        return base;
    }

    private static int minuteOfDay(LocalDateTime dt) {
        return dt.getHour() * 60 + dt.getMinute();
    }

    private static int getWeekMinute(LocalDateTime dt) {
        return dayBaseOf(dt) + minuteOfDay(dt);
    }

    private static int weekMinute(LocalDateTime dt, int mod) {
        return dayBaseOf(dt) + mod;
    }

    private int findFirstWindowStartingAtOrAfter(int t) {
        short[] b = bounds;
        int n = b.length >> 1;
        switch (n) {
            case 0 -> { return 0; }
            case 1 -> { return b[1] > t ? 0 : 1; }
            case 2 -> {
                if (b[1] > t) return 0;
                if (b[3] > t) return 1;
                return 2;
            }
            case 3 -> {
                if (b[1] > t) return 0;
                if (b[3] > t) return 1;
                if (b[5] > t) return 2;
                return 3;
            }
            case 4 -> {
                if (b[1] > t) return 0;
                if (b[3] > t) return 1;
                if (b[5] > t) return 2;
                if (b[7] > t) return 3;
                return 4;
            }
            default -> {
                int low = 0;
                int high = n - 1;
                int result = n;
                while (low <= high) {
                    int mid = (low + high) >>> 1;
                    if (b[mid * 2 + 1] > t) {
                        result = mid;
                        if (mid == 0) break;
                        high = mid - 1;
                    } else {
                        low = mid + 1;
                    }
                }
                return result;
            }
        }
    }

    /**
     * Reusable per-thread parse scratch: the week bitmask, a summary bitset of the
     * words touched by the previous parse (used to clear only those words and to walk
     * only them when extracting windows), and reusable window boundaries. The parsed
     * {@link OpenHours} retains just its derived window list; the week bitmask is
     * materialized lazily on the first query, so parsing allocates no bitmask at all.
     */
    private static final class ParseScratch {
        static final int DIRTY_WORDS = (BITMASK_WORDS + 63) / 64;
        static final int MAX_RANGES = 512;
        final long[] bm = new long[BITMASK_WORDS];
        final long[] dirty = new long[DIRTY_WORDS];
        int[] bounds = new int[64];
        int[] ranges = new int[128];
        int rangeCount;
        boolean rangeOverflow;
        /** Time intervals of the rule currently being parsed, encoded as (start<<14)|end. */
        final int[] intervals = new int[16];
        /** Reusable char buffer the expression is copied into for scan-friendly access. */
        char[] chars = new char[64];
    }

    private static final ThreadLocal<ParseScratch> SCRATCH =
            ThreadLocal.withInitial(ParseScratch::new);

    /**
     * Parses an ASCII expression in a single pass over its rules. Each rule's tokens
     * are scanned once, collecting its weekday mask and up to 16 time intervals; the
     * rule is then folded into the accumulating range list (positive rules only),
     * switching to the week-bitmask representation only if an exclusion rule is met
     * or the range list overflows, at which point the already-collected ranges are
     * replayed so nothing is parsed twice.
     */
    private static OpenHours parseUncachedTrimmed(String expression, boolean publishMask) {
        long simple = tryParseSimpleRule(expression);
        if (simple >= 0) {
            int mask = (int) (simple & 0x7F);
            int start = (int) ((simple >>> SIMPLE_START_SHIFT) & 0xFFF);
            int end = (int) ((simple >>> SIMPLE_END_SHIFT) & 0x1FFF);
            return simpleSingleRule(expression, mask, start, end, publishMask);
        }
        ParseScratch sc = SCRATCH.get();
        int len = expression.length();
        char[] chars = sc.chars;
        if (chars.length < len) {
            chars = new char[len];
            sc.chars = chars;
        }
        expression.getChars(0, len, chars, 0);
        sc.rangeCount = 0;
        sc.rangeOverflow = false;
        boolean bitmaskMode = false;
        int nonEmptyRules = 0;
        boolean compactPending = false;
        int compactMask = 0;
        int compactStart = 0;
        int compactEnd = 0;
        int i = 0;

        while (i < len) {
            int dayMask = 0;
            int count = 0;
            boolean ruleOff = false;
            // Stream one rule's tokens, stopping at the terminator or end of input.
            while (i < len) {
                char c = chars[i];
                if (c > 127) return parseUncachedTrimmedSlow(expression, publishMask);
                if (c <= ' ' && ((WS_MASK >>> c) & 1L) != 0) {
                    i++;
                    continue;
                }
                if (c == ';') {
                    i++;
                    break;
                }
                int ts = i;
                while (i < len) {
                    c = chars[i];
                    if (c > 127) return parseUncachedTrimmedSlow(expression, publishMask);
                    if (c == ';') break;
                    if (c <= ' ' && ((WS_MASK >>> c) & 1L) != 0) break;
                    if (!ruleOff) {
                        int lc = c | 0x20;
                        if (lc == 'o') {
                            if (i + 2 < len
                                    && (chars[i + 1] | 0x20) == 'f'
                                    && (chars[i + 2] | 0x20) == 'f') {
                                ruleOff = true;
                            }
                        } else if (lc == 'c') {
                            if (i + 5 < len
                                    && (chars[i + 1] | 0x20) == 'l'
                                    && (chars[i + 2] | 0x20) == 'o'
                                    && (chars[i + 3] | 0x20) == 's'
                                    && (chars[i + 4] | 0x20) == 'e'
                                    && (chars[i + 5] | 0x20) == 'd') {
                                ruleOff = true;
                            }
                        }
                    }
                    i++;
                }
                int te = i;
                while (ts < te && chars[ts] <= ' ') ts++;
                while (te > ts && chars[te - 1] <= ' ') te--;
                if (ts >= te) continue;
                if (isAllDayAlias(chars, ts, te)) {
                    if (count < 16) sc.intervals[count++] = 1440;
                    continue;
                }
                char c0 = chars[ts];
                if ((c0 >= '0' && c0 <= '9') || c0 == '+') {
                    count = collectTimeToken(chars, ts, te, sc, count);
                } else if ((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z')) {
                    int split = ts;
                    while (split < te && (chars[split] < '0' || chars[split] > '9')) split++;
                    if (split > ts && split < te) {
                        int dm = parseDaysToken(chars, ts, split);
                        if (dm != 0) {
                            dayMask |= dm;
                            count = collectTimeToken(chars, split, te, sc, count);
                        } else {
                            dayMask |= parseDaysToken(chars, ts, te);
                        }
                    } else {
                        dayMask |= parseDaysToken(chars, ts, te);
                    }
                }
            }

            if (dayMask != 0 || count != 0) {
                if (dayMask == 0) dayMask = 0x7F;
                if (count == 0) {
                    sc.intervals[0] = 1440; // start 0, end 1440
                    count = 1;
                }
                if (!bitmaskMode) {
                    if (compactPending) {
                        // A second non-empty rule: fold the deferred single rule into
                        // the general range list before processing this rule.
                        compactPending = false;
                        collectIntervalToDays(sc, compactMask, compactStart, compactEnd);
                    }
                    int start = 0;
                    int end = 0;
                    if (count == 1) {
                        int p = sc.intervals[0];
                        start = p >>> 14;
                        end = p & 0x3FFF;
                    }
                    if (nonEmptyRules == 0 && !ruleOff && count == 1
                            && start < end && end <= 1440 && !(start == 0 && end == 1440)) {
                        // Single positive rule with one non-wrapping, non-full-day
                        // interval: representable directly without a window array.
                        compactPending = true;
                        compactMask = dayMask;
                        compactStart = start;
                        compactEnd = end;
                    } else if (ruleOff || !collectIntervalsToRanges(sc, dayMask, count)) {
                        enterBitmaskMode(sc);
                        bitmaskMode = true;
                    }
                    nonEmptyRules++;
                }
                if (bitmaskMode) {
                    applyIntervalsToBitmask(sc, dayMask, count, !ruleOff);
                }
            }
        }

        if (compactPending) {
            int compactDur = compactEnd - compactStart;
            int packed = compactMask
                    | (compactDur << COMPACT_DUR_SHIFT)
                    | (compactStart << COMPACT_START_SHIFT);
            long[] bm = publishMask
                    ? buildCompactBitmask(compactMask, compactStart, compactDur)
                    : null;
            return new OpenHours(expression, packed, bm);
        }
        if (!bitmaskMode) {
            short[] merged = mergeRangesToBounds(sc);
            return new OpenHours(expression, merged, publishMask ? buildEagerBitmask(merged) : null);
        }
        short[] windows = buildWindows(sc);
        return new OpenHours(expression, windows, publishMask ? buildEagerBitmask(windows) : null);
    }

    private static final long SIMPLE_VALID = 1L << 40;
    private static final int SIMPLE_START_SHIFT = 7;
    private static final int SIMPLE_END_SHIFT = 19;

    /**
     * Fast path for the canonical single positive rule with one valid time interval
     * (or a day-only all-day rule) and an optional weekday selector, for example
     * {@code "Mo-Fr 08:00-17:00"}. It scans the ASCII string directly without the
     * thread-local scratch buffer or char-array copy; any expression outside this
     * strict shape (invalid or unusual tokens, multiple rules, exclusions, commas in
     * the time, non-ASCII, ...) returns -1 so the general parser preserves its exact
     * lenient behavior.
     *
     * @return a packed descriptor tagged with {@link #SIMPLE_VALID}, or -1 to fall back
     */
    private static long tryParseSimpleRule(String s) {
        int len = s.length();
        if (len == 14 || len == 17) {
            long fixed = tryParseFixedSimpleRule(s, len);
            if (fixed >= 0) {
                return fixed;
            }
        }
        int i = 0;
        int dayMask = 0;
        int start = -1;
        int end = -1;
        while (i < len) {
            char c = s.charAt(i);
            if (c == ' ') {
                i++;
                continue;
            }
            int ts = i;
            while (i < len) {
                char d = s.charAt(i);
                if (d > 127 || d == ';') return -1;
                if (d == ' ') break;
                i++;
            }
            int te = i;
            char c0 = s.charAt(ts);
            if ((c0 >= '0' && c0 <= '9') || c0 == '+') {
                if (start >= 0) return -1;
                int p = parseSimpleTime(s, ts, te);
                if (p < 0) return -1;
                start = p >>> 14;
                end = p & 0x3FFF;
            } else if ((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z')) {
                int m = parseSimpleDays(s, ts, te);
                if (m < 0) return -1;
                dayMask |= m;
            } else {
                return -1;
            }
        }
        if (start < 0) {
            if (dayMask == 0) return -1;
            start = 0;
            end = 1440;
        } else if (dayMask == 0) {
            dayMask = 0x7F;
        }
        return SIMPLE_VALID
                | dayMask
                | ((long) start << SIMPLE_START_SHIFT)
                | ((long) end << SIMPLE_END_SHIFT);
    }

    /**
     * Single-pass fast path for the two canonical fixed-width single-rule shapes,
     * {@code DD HH:MM-HH:MM} (14 chars) and {@code DD-DD HH:MM-HH:MM} (17 chars).
     * Each character is read once in the fixed positions and validated before use;
     * any other shape or invalid character returns -1 so the general scanner keeps
     * its exact lenient behavior.
     */
    private static long tryParseFixedSimpleRule(String s, int len) {
        int dayMask;
        int ts;
        if (len == 14) {
            if (s.charAt(2) != ' ') return -1;
            int d = parseDay2(s.charAt(0), s.charAt(1));
            if (d < 0) return -1;
            dayMask = 1 << d;
            ts = 3;
        } else {
            if (s.charAt(2) != '-' || s.charAt(5) != ' ') return -1;
            int d1 = parseDay2(s.charAt(0), s.charAt(1));
            int d2 = parseDay2(s.charAt(3), s.charAt(4));
            if (d1 < 0 || d2 < 0) return -1;
            dayMask = dayRangeMask(d1, d2);
            ts = 6;
        }
        if (s.charAt(ts + 2) != ':' || s.charAt(ts + 5) != '-' || s.charAt(ts + 8) != ':') {
            return -1;
        }
        int start = parseHHMMString(s, ts);
        if (start < 0) return -1;
        int end = parseHHMMString(s, ts + 6);
        if (end < 0) return -1;
        if (end == 0 || end < start) end += 1440;
        return SIMPLE_VALID
                | dayMask
                | ((long) start << SIMPLE_START_SHIFT)
                | ((long) end << SIMPLE_END_SHIFT);
    }

    /**
     * Builds the schedule for a single positive rule already validated by
     * {@link #tryParseSimpleRule}, mirroring the general parser's representation
     * choice exactly: compact descriptor for one non-wrapping, non-full-day interval;
     * disjoint short bounds otherwise (empty, full-day merged runs, or overnight).
     */
    private static OpenHours simpleSingleRule(String expression, int dayMask, int start, int end,
                                              boolean publishMask) {
        int n = end - start;
        if (n <= 0) {
            return new OpenHours(expression, EMPTY_BOUNDS, publishMask ? ZERO_MASK : null);
        }
        if (end <= 1440 && !(start == 0 && end == 1440)) {
            int packed = dayMask
                    | (n << COMPACT_DUR_SHIFT)
                    | (start << COMPACT_START_SHIFT);
            long[] bm = publishMask ? buildCompactBitmask(dayMask, start, n) : null;
            return new OpenHours(expression, packed, bm);
        }
        short[] bounds = (start == 0 && n == 1440)
                ? fullDayBounds(dayMask)
                : singleIntervalBounds(dayMask, start, end, n);
        return new OpenHours(expression, bounds, publishMask ? buildEagerBitmask(bounds) : null);
    }

    /** Merges consecutive selected weekdays of a full-day rule into disjoint bounds. */
    private static short[] fullDayBounds(int mask) {
        if (mask == 0x7F) return ALWAYS_BOUNDS;
        int runs = 0;
        for (int d = 0; d < 7; ) {
            if ((mask & (1 << d)) == 0) {
                d++;
                continue;
            }
            runs++;
            while (++d < 7 && (mask & (1 << d)) != 0) {
                // skip contiguous run
            }
        }
        short[] b = new short[runs * 2];
        int k = 0;
        for (int d = 0; d < 7; ) {
            if ((mask & (1 << d)) == 0) {
                d++;
                continue;
            }
            int e = d;
            while (e + 1 < 7 && (mask & (1 << (e + 1))) != 0) e++;
            b[k++] = (short) (d * 1440);
            b[k++] = (short) ((e + 1) * 1440);
            d = e + 1;
        }
        return b;
    }

    /**
     * Bounds for one positive interval that is either full-day (handled elsewhere) or
     * spans past midnight / the week boundary. Non-full-day intervals have duration
     * below 1440 minutes, so ranges from different days never overlap and the only
     * possible wrap is a Sunday interval ending after Monday 00:00; its leading
     * {@code [0, end-1440)} piece sorts before every other day's range.
     */
    private static short[] singleIntervalBounds(int mask, int start, int end, int n) {
        boolean sun = (mask & 0x40) != 0;
        boolean sunWrap = sun && start < 1440 && end > 1440;
        boolean sunZero = sun && start == 1440;
        short[] b = new short[(Integer.bitCount(mask) + (sunWrap ? 1 : 0)) * 2];
        int k = 0;
        if (sunWrap) {
            b[k++] = 0;
            b[k++] = (short) (end - 1440);
        } else if (sunZero) {
            b[k++] = 0;
            b[k++] = (short) n;
        }
        int m = mask & 0x3F;
        while (m != 0) {
            int d = Integer.numberOfTrailingZeros(m);
            m &= m - 1;
            int lo = d * 1440 + start;
            b[k++] = (short) lo;
            b[k++] = (short) (lo + n);
        }
        if (sun) {
            if (sunWrap) {
                b[k++] = (short) (8640 + start);
                b[k++] = (short) MINUTES_PER_WEEK;
            } else if (!sunZero) {
                int lo = 8640 + start;
                b[k++] = (short) lo;
                b[k++] = (short) (lo + n);
            }
        }
        return b;
    }

    /** Parses a strict {@code HH:MM-HH:MM} token into {@code (start << 14) | end}; -1 otherwise. */
    private static int parseSimpleTime(String s, int ts, int te) {
        if (te - ts != 11
                || s.charAt(ts + 2) != ':'
                || s.charAt(ts + 5) != '-'
                || s.charAt(ts + 8) != ':') {
            return -1;
        }
        int start = parseHHMMString(s, ts);
        if (start < 0) return -1;
        int end = parseHHMMString(s, ts + 6);
        if (end < 0) return -1;
        if (end == 0 || end < start) end += 1440;
        return (start << 14) | end;
    }

    /** Parses a strict comma-separated list of {@code DD} / {@code DD-DD} weekdays; -1 otherwise. */
    private static int parseSimpleDays(String s, int ts, int te) {
        int mask = 0;
        int p = ts;
        while (true) {
            int q = p;
            while (q < te && s.charAt(q) != ',') q++;
            int a = p;
            int b = q;
            if (b - a == 2) {
                int d = parseDay2(s.charAt(a), s.charAt(a + 1));
                if (d < 0) return -1;
                mask |= 1 << d;
            } else if (b - a == 5 && s.charAt(a + 2) == '-') {
                int d1 = parseDay2(s.charAt(a), s.charAt(a + 1));
                int d2 = parseDay2(s.charAt(a + 3), s.charAt(a + 4));
                if (d1 < 0 || d2 < 0) return -1;
                mask |= dayRangeMask(d1, d2);
            } else {
                return -1;
            }
            if (q >= te) break;
            p = q + 1;
            if (p >= te) return -1;
        }
        return mask;
    }

    /** String-backed counterpart of {@link #parseHHMM(char[], int)} for the simple fast path. */
    private static int parseHHMMString(String s, int a) {
        char h0 = s.charAt(a);
        char h1 = s.charAt(a + 1);
        char m0 = s.charAt(a + 3);
        char m1 = s.charAt(a + 4);
        if (h0 < '0' || h0 > '9' || h1 < '0' || h1 > '9'
                || m0 < '0' || m0 > '9' || m1 < '0' || m1 > '9') {
            return -1;
        }
        int h = (h0 - '0') * 10 + (h1 - '0');
        int m = (m0 - '0') * 10 + (m1 - '0');
        return (h < 24 || (h == 24 && m == 0)) ? h * 60 + m : -1;
    }

    /**
     * Builds the shared constant masks or a bitmask for an interned parse result whose
     * window bounds were just derived. {@code parseUncached} skips this allocation.
     */
    private static long[] buildEagerBitmask(short[] bounds) {
        boolean always = bounds.length == 2 && bounds[0] == 0 && bounds[1] == MINUTES_PER_WEEK;
        return buildBitmask(bounds, always);
    }

    /**
     * Switches the parse accumulator to the week bitmask: clears the words touched by
     * the previous parse and replays every range collected so far, then resets the
     * range list so later rules apply directly to the bitmask.
     */
    private static void enterBitmaskMode(ParseScratch sc) {
        long[] bm = sc.bm;
        long[] dirty = sc.dirty;
        for (int d = 0; d < dirty.length; d++) {
            long m = dirty[d];
            if (m != 0) {
                dirty[d] = 0;
                int base = d << 6;
                while (m != 0) {
                    int bit = Long.numberOfTrailingZeros(m);
                    m &= m - 1;
                    bm[base + bit] = 0L;
                }
            }
        }
        int rc = sc.rangeCount;
        if (rc != 0) {
            int[] ranges = sc.ranges;
            for (int i = 0; i < rc; i++) {
                int p = ranges[i];
                applyBitRange(bm, p >>> 14, p & 0x3FFF, true, sc);
            }
            sc.rangeCount = 0;
        }
        sc.rangeOverflow = false;
    }

    private static boolean collectIntervalsToRanges(ParseScratch sc, int dayMask, int count) {
        int[] intervals = sc.intervals;
        for (int i = 0; i < count; i++) {
            int p = intervals[i];
            if (!collectIntervalToDays(sc, dayMask, p >>> 14, p & 0x3FFF)) return false;
        }
        return true;
    }

    private static void applyIntervalsToBitmask(ParseScratch sc, int dayMask, int count,
                                                boolean value) {
        int[] intervals = sc.intervals;
        for (int i = 0; i < count; i++) {
            int p = intervals[i];
            applyIntervalToDays(sc, dayMask, p >>> 14, p & 0x3FFF, value);
        }
    }

    /**
     * Sorts the collected ranges in place (insertion sort, which is linear on the
     * already-ordered output of typical day/time rules), counts the merged windows,
     * and returns the exact-size bounds array.
     */
    private static short[] mergeRangesToBounds(ParseScratch sc) {
        int rc = sc.rangeCount;
        if (rc == 0) return EMPTY_BOUNDS;
        int[] ranges = sc.ranges;
        if (rc <= 32) {
            for (int a = 1; a < rc; a++) {
                int v = ranges[a];
                int b = a - 1;
                while (b >= 0 && ranges[b] > v) {
                    ranges[b + 1] = ranges[b];
                    b--;
                }
                ranges[b + 1] = v;
            }
        } else {
            Arrays.sort(ranges, 0, rc);
        }
        int windows = 1;
        int curE = ranges[0] & 0x3FFF;
        for (int i = 1; i < rc; i++) {
            int p = ranges[i];
            int e = p & 0x3FFF;
            if (p >>> 14 <= curE) {
                if (e > curE) curE = e;
            } else {
                windows++;
                curE = e;
            }
        }
        short[] bounds = new short[windows * 2];
        int nb = 0;
        int curS = ranges[0] >>> 14;
        curE = ranges[0] & 0x3FFF;
        for (int i = 1; i < rc; i++) {
            int p = ranges[i];
            int s = p >>> 14;
            int e = p & 0x3FFF;
            if (s <= curE) {
                if (e > curE) curE = e;
            } else {
                bounds[nb++] = (short) curS;
                bounds[nb++] = (short) curE;
                curS = s;
                curE = e;
            }
        }
        bounds[nb++] = (short) curS;
        bounds[nb] = (short) curE;
        return bounds;
    }

    /**
     * Extracts the disjoint, ascending window list from the scratch bitmask by walking
     * only the words marked dirty during this parse. Window boundaries are transitions
     * between adjacent minutes; each is located with one ctz and appended to the
     * reusable boundary array, so there is no counting pre-pass and no per-bit scan.
     */
    private static short[] buildWindows(ParseScratch sc) {
        long[] bm = sc.bm;
        long[] dirty = sc.dirty;
        int[] bounds = sc.bounds;
        int nb = 0;
        int prevLast = 0;
        int runStart = -1;
        int lastWi = -1;
        for (int d = 0; d < dirty.length; d++) {
            long m = dirty[d];
            if (m == 0) continue;
            int wBase = d << 6;
            while (m != 0) {
                int bitIndex = Long.numberOfTrailingZeros(m);
                m &= m - 1;
                int wi = wBase + bitIndex;
                if (wi >= BITMASK_WORDS) break;
                if (lastWi >= 0 && wi > lastWi + 1) {
                    // At least one zero word between: close any run at the word boundary.
                    if (runStart >= 0) {
                        if (nb + 2 > bounds.length) bounds = growBounds(sc, nb);
                        bounds[nb++] = runStart;
                        bounds[nb++] = (lastWi + 1) << 6;
                        runStart = -1;
                    }
                    prevLast = 0;
                }
                long w = bm[wi];
                long diff = w ^ ((w << 1) | prevLast);
                int base = wi << 6;
                while (diff != 0) {
                    int bit = Long.numberOfTrailingZeros(diff);
                    diff &= diff - 1;
                    int minute = base + bit;
                    if (minute > MINUTES_PER_WEEK) break;
                    if (((w >>> bit) & 1L) != 0) {
                        runStart = minute;
                    } else if (runStart >= 0) {
                        if (nb + 2 > bounds.length) bounds = growBounds(sc, nb);
                        bounds[nb++] = runStart;
                        bounds[nb++] = minute;
                        runStart = -1;
                    }
                }
                prevLast = (int) (w >>> 63);
                lastWi = wi;
            }
        }
        if (runStart >= 0) {
            int end = (lastWi + 1) << 6;
            if (end > MINUTES_PER_WEEK) end = MINUTES_PER_WEEK;
            if (nb + 2 > bounds.length) bounds = growBounds(sc, nb);
            bounds[nb++] = runStart;
            bounds[nb++] = end;
        }
        if (nb == 0) return EMPTY_BOUNDS;
        short[] out = new short[nb];
        for (int i = 0; i < nb; i++) out[i] = (short) bounds[i];
        return out;
    }

    private static int[] growBounds(ParseScratch sc, int used) {
        int[] grown = Arrays.copyOf(sc.bounds, sc.bounds.length << 1);
        sc.bounds = grown;
        return grown;
    }

    /**
     * Bits 9..13 (tab, LF, VT, FF, CR) and bit 32 (space) set; only consulted for
     * {@code c <= ' '}, so a single shift-and-test covers every rule whitespace.
     */
    private static final long WS_MASK = (0x1FL << 9) | (1L << ' ');

    private static boolean isRuleWhitespace(char c) {
        return c <= ' ' && ((WS_MASK >>> c) & 1L) != 0;
    }

    private static int trimStart(char[] s, int a, int b) {
        while (a < b && s[a] <= ' ') a++;
        return a;
    }

    private static int trimEnd(char[] s, int a, int b) {
        while (b > a && s[b - 1] <= ' ') b--;
        return b;
    }

    private static int indexOfChar(char[] s, int from, int to, char ch) {
        for (int i = from; i < to; i++) {
            if (s[i] == ch) return i;
        }
        return -1;
    }

    private static boolean isAllDayAlias(char[] s, int start, int end) {
        if (end - start != 4) return false;
        char c0 = (char) (s[start] | 0x20);
        char c1 = (char) (s[start + 1] | 0x20);
        char c2 = (char) (s[start + 2] | 0x20);
        char c3 = (char) (s[start + 3] | 0x20);
        if (c0 == 'o' && c1 == 'p' && c2 == 'e' && c3 == 'n') return true;
        return s[start] == '2' && s[start + 1] == '4'
                && s[start + 2] == '/' && s[start + 3] == '7';
    }

    private static int parseDaysToken(char[] s, int start, int end) {
        int len = end - start;
        if (len == 2) {
            int d = parseDay2(s[start], s[start + 1]);
            return d >= 0 ? 1 << d : 0;
        }
        if (len == 5 && s[start + 2] == '-') {
            int d1 = parseDay2(s[start], s[start + 1]);
            int d2 = parseDay2(s[start + 3], s[start + 4]);
            if (d1 >= 0 && d2 >= 0) {
                return dayRangeMask(d1, d2);
            }
            return 0;
        }
        int mask = 0;
        int p = start;
        while (true) {
            int a = trimStart(s, p, end);
            int segEnd = a;
            int dash = -1;
            while (segEnd < end) {
                char c = s[segEnd];
                if (c == ',') break;
                if (c == '-' && dash < 0) dash = segEnd;
                segEnd++;
            }
            int b = trimEnd(s, a, segEnd);
            if (a < b) {
                if (dash >= 0) {
                    int d1 = parseDay(s, a, dash);
                    int d2 = parseDay(s, dash + 1, b);
                    if (d1 >= 0 && d2 >= 0) {
                        mask |= dayRangeMask(d1, d2);
                    }
                } else {
                    int d = parseDay(s, a, b);
                    if (d >= 0) mask |= 1 << d;
                }
            }
            if (segEnd >= end) break;
            p = segEnd + 1;
        }
        return mask;
    }

    /** Two-character ASCII day lookup for bounds already trimmed and length-checked. */
    private static int parseDay2(char c0, char c1) {
        int c = c1 | 0x20;
        switch (c0 | 0x20) {
            case 'm':
                return c == 'o' ? 0 : -1;
            case 't':
                return c == 'u' ? 1 : c == 'h' ? 3 : -1;
            case 'w':
                return c == 'e' ? 2 : -1;
            case 'f':
                return c == 'r' ? 4 : -1;
            case 's':
                return c == 'a' ? 5 : c == 'u' ? 6 : -1;
            default:
                return -1;
        }
    }

    private static int parseDay(char[] s, int a, int b) {
        a = trimStart(s, a, b);
        b = trimEnd(s, a, b);
        if (b - a != 2) return -1;
        char c0 = s[a];
        char c1 = s[a + 1];
        if (c0 >= 'A' && c0 <= 'Z') c0 += 32;
        if (c1 >= 'A' && c1 <= 'Z') c1 += 32;
        return switch (c0) {
            case 'm' -> c1 == 'o' ? 0 : -1;
            case 't' -> c1 == 'u' ? 1 : c1 == 'h' ? 3 : -1;
            case 'w' -> c1 == 'e' ? 2 : -1;
            case 'f' -> c1 == 'r' ? 4 : -1;
            case 's' -> c1 == 'a' ? 5 : c1 == 'u' ? 6 : -1;
            default -> -1;
        };
    }

    /**
     * Scans one time token (possibly comma-separated) and appends up to 16 valid
     * intervals to {@code sc.intervals}, encoded as {@code (start<<14)|end} with the
     * end already normalized past midnight when the interval wraps. Returns the new
     * total interval count (capped at 16).
     */
    private static int collectTimeToken(char[] s, int ts, int te, ParseScratch sc, int count) {
        if (te - ts == 11 && s[ts + 2] == ':' && s[ts + 5] == '-' && s[ts + 8] == ':') {
            int start = parseHHMM(s, ts);
            int end = parseHHMM(s, ts + 6);
            if (start >= 0 && end >= 0) {
                if (count < 16) {
                    if (end == 0 || end < start) end += 1440;
                    sc.intervals[count++] = (start << 14) | end;
                }
                return count;
            }
        }
        int p = ts;
        while (true) {
            int a = trimStart(s, p, te);
            int segEnd = a;
            int dash = -1;
            while (segEnd < te) {
                char c = s[segEnd];
                if (c == ',') break;
                if (c == '-' && dash < 0) dash = segEnd;
                segEnd++;
            }
            int b = trimEnd(s, a, segEnd);
            if (a < b && count < 16) {
                if (s[b - 1] == '+') {
                    int start = parseMinuteOfDay(s, a, b - 1);
                    if (start >= 0) {
                        sc.intervals[count++] = (start << 14) | 1440;
                    }
                } else if (dash >= 0) {
                    int start = parseMinuteOfDay(s, a, dash);
                    int end = parseMinuteOfDay(s, dash + 1, b);
                    if (start >= 0 && end >= 0) {
                        if (end == 0 || end < start) end += 1440;
                        sc.intervals[count++] = (start << 14) | end;
                    }
                }
            }
            if (segEnd >= te) break;
            p = segEnd + 1;
        }
        return count;
    }

    private static boolean addRange(ParseScratch sc, int lo, int hi) {
        if (lo >= hi) return true;
        if (sc.rangeCount >= ParseScratch.MAX_RANGES) {
            sc.rangeOverflow = true;
            return false;
        }
        if (sc.rangeCount == sc.ranges.length) {
            sc.ranges = Arrays.copyOf(sc.ranges, sc.ranges.length << 1);
        }
        sc.ranges[sc.rangeCount++] = (lo << 14) | hi;
        return true;
    }

    private static boolean collectIntervalToDays(ParseScratch sc, int dayMask,
                                                 int start, int end) {
        int n = end - start;
        if (n <= 0) return true;
        int mask = dayMask;
        while (mask != 0) {
            int day = Integer.numberOfTrailingZeros(mask);
            mask &= mask - 1;
            int lo = day * 1440 + start;
            int loWrapped = lo >= 0 && lo < MINUTES_PER_WEEK
                    ? lo
                    : lo == MINUTES_PER_WEEK ? 0 : lo % MINUTES_PER_WEEK;
            if (loWrapped + n <= MINUTES_PER_WEEK) {
                if (!addRange(sc, loWrapped, loWrapped + n)) return false;
            } else {
                if (!addRange(sc, loWrapped, MINUTES_PER_WEEK)) return false;
                if (!addRange(sc, 0, loWrapped + n - MINUTES_PER_WEEK)) return false;
            }
        }
        return true;
    }

    private static final long BAD_INT = Long.MIN_VALUE;

    private static long parseIntRange(char[] s, int a, int b) {
        a = trimStart(s, a, b);
        b = trimEnd(s, a, b);
        if (a >= b) return BAD_INT;
        int i = a;
        boolean negative = false;
        char c = s[i];
        if (c == '-' || c == '+') {
            negative = c == '-';
            if (++i >= b) return BAD_INT;
        }
        long val = 0;
        for (; i < b; i++) {
            char d = s[i];
            if (d < '0' || d > '9') return BAD_INT;
            val = val * 10 + (d - '0');
            if (val > 2_147_483_648L) return BAD_INT;
        }
        if (negative) {
            val = -val;
            if (val < Integer.MIN_VALUE) return BAD_INT;
        } else if (val > Integer.MAX_VALUE) {
            return BAD_INT;
        }
        return val;
    }

    private static int parseMinuteOfDay(char[] s, int a, int b) {
        if (a < b && s[a] <= ' ') a = trimStart(s, a, b);
        if (b > a && s[b - 1] <= ' ') b = trimEnd(s, a, b);
        int len = b - a;
        if (len == 5 && s[a + 2] == ':') {
            int v = parseHHMM(s, a);
            if (v >= 0) return v;
        } else if (len == 4 && s[a + 1] == ':') {
            char h0 = s[a];
            char m0 = s[a + 2];
            char m1 = s[a + 3];
            if (h0 >= '0' && h0 <= '9' && m0 >= '0' && m0 <= '9' && m1 >= '0' && m1 <= '9') {
                int h = h0 - '0';
                int m = (m0 - '0') * 10 + (m1 - '0');
                return (h < 24 || (h == 24 && m == 0)) ? h * 60 + m : -1;
            }
        }
        return parseMinuteOfDaySlow(s, a, b);
    }

    /** Parses exactly {@code HH:MM} at {@code a}; returns -1 for anything else. */
    private static int parseHHMM(char[] s, int a) {
        char h0 = s[a];
        char h1 = s[a + 1];
        char m0 = s[a + 3];
        char m1 = s[a + 4];
        if (h0 < '0' || h0 > '9' || h1 < '0' || h1 > '9'
                || m0 < '0' || m0 > '9' || m1 < '0' || m1 > '9') {
            return -1;
        }
        int h = (h0 - '0') * 10 + (h1 - '0');
        int m = (m0 - '0') * 10 + (m1 - '0');
        return (h < 24 || (h == 24 && m == 0)) ? h * 60 + m : -1;
    }

    /** General {@code H:MM}/{@code HH:MM} parser for layouts the fixed-width paths miss. */
    private static int parseMinuteOfDaySlow(char[] s, int a, int b) {
        int colon = indexOfChar(s, a, b, ':');
        if (colon < 0) return -1;
        int hStart = trimStart(s, a, colon);
        int hEnd = trimEnd(s, hStart, colon);
        int mStart = trimStart(s, colon + 1, b);
        int mEnd = trimEnd(s, mStart, b);
        int h = parseSmallInt(s, hStart, hEnd);
        int m = parseSmallInt(s, mStart, mEnd);
        if (h >= 0 && m >= 0) {
            if (h < 24 || (h == 24 && m == 0)) return h * 60 + m;
            return -1;
        }
        long hl = parseIntRange(s, a, colon);
        if (hl == BAD_INT) return -1;
        long ml = parseIntRange(s, colon + 1, b);
        if (ml == BAD_INT) return -1;
        if (hl < 24 || (hl == 24 && ml == 0)) return (int) (hl * 60 + ml);
        return -1;
    }

    /** Parses a one- or two-digit unsigned integer; returns -1 for anything else. */
    private static int parseSmallInt(char[] s, int a, int b) {
        int len = b - a;
        if (len == 2) {
            char c0 = s[a];
            char c1 = s[a + 1];
            if (c0 >= '0' && c0 <= '9' && c1 >= '0' && c1 <= '9') {
                return (c0 - '0') * 10 + (c1 - '0');
            }
        } else if (len == 1) {
            char c0 = s[a];
            if (c0 >= '0' && c0 <= '9') return c0 - '0';
        }
        return -1;
    }

    private static void applyIntervalToDays(ParseScratch sc, int dayMask, int start, int end,
                                            boolean value) {
        int n = end - start;
        if (n <= 0) return;
        int mask = dayMask;
        long[] bm = sc.bm;
        while (mask != 0) {
            int day = Integer.numberOfTrailingZeros(mask);
            mask &= mask - 1;
            int base = day * 1440;
            applyMinuteRange(bm, base + start, base + start + n, value, sc);
        }
    }

    /** Slow path for expressions containing non-ASCII characters, preserving Unicode semantics. */
    private static OpenHours parseUncachedTrimmedSlow(String expression, boolean publishMask) {
        // Accumulate open minutes directly into the week bitmask (158 words) instead of a
        // one-byte-per-minute boolean[10080] scratch array, keeping the per-parse cost
        // proportional to the number of rules rather than to MINUTES_PER_WEEK.
        long[] bm = new long[BITMASK_WORDS];
        int len = expression.length();
        int ruleStart = 0;

        while (ruleStart < len) {
            int ruleEnd = ruleStart;
            while (ruleEnd < len && expression.charAt(ruleEnd) != ';') {
                ruleEnd++;
            }
            String rule = expression.substring(ruleStart, ruleEnd).trim();
            ruleStart = ruleEnd + 1;

            if (rule.isEmpty()) continue;

            String lower = rule.toLowerCase(Locale.ROOT);
            boolean isOff = lower.contains("off") || lower.contains("closed");

            int[] days = new int[7];
            int numDays = 0;
            int[] intervals = new int[32]; // [start0, end0, start1, end1, ...]
            int numIntervals = 0;

            String[] tokens = rule.split("\\s+");
            for (String token : tokens) {
                token = token.trim();
                if (token.isEmpty()) continue;
                if ("off".equalsIgnoreCase(token) || "closed".equalsIgnoreCase(token)) continue;

                char c0 = token.charAt(0);
                if (Character.isDigit(c0) || c0 == '+') {
                    numIntervals = parseTimeIntervalsFast(token, intervals, numIntervals);
                } else if (Character.isLetter(c0)) {
                    numDays = parseDaysFast(token, days, numDays);
                }
            }

            if (numDays == 0 && numIntervals == 0) continue;
            if (numDays == 0) {
                for (int d = 0; d < 7; d++) days[d] = d;
                numDays = 7;
            }
            if (numIntervals == 0) {
                intervals[0] = 0;
                intervals[1] = 1440;
                numIntervals = 1;
            }

            boolean value = !isOff;
            for (int d = 0; d < numDays; d++) {
                int day = days[d];
                for (int inter = 0; inter < numIntervals; inter++) {
                    int start = intervals[inter * 2];
                    int end = intervals[inter * 2 + 1];
                    int startMin = day * 1440 + start;

                    // Same three cases as a naive per-minute loop, expressed as one
                    // half-open minute range [startMin, hi); applyMinuteRange wraps it
                    // around the week boundary the same way `m % MINUTES_PER_WEEK` did.
                    int hi;
                    if (end > 1440) {
                        hi = day * 1440 + end;
                    } else if (start > end) {
                        hi = (day + 1) * 1440 + end;
                    } else {
                        hi = day * 1440 + end;
                    }
                    applyMinuteRange(bm, startMin, hi, value);
                }
            }
        }

        // Derive disjoint TimeWindows from the baked bitmask, one word at a time: all-zero
        // and all-one words are handled in O(1), and only a word that straddles a window
        // boundary is walked bit-by-bit. This replaces the former second full pass over the
        // boolean scratch array.
        short[] winBounds = buildWindows(bm);

        return new OpenHours(expression, winBounds, publishMask ? bm : null);
    }

    private static short[] buildWindows(long[] bm) {
        return buildWindows(bm, 0, BITMASK_WORDS - 1);
    }

    /**
     * Builds the disjoint, ascending window list by scanning only words
     * {@code firstWord..lastWord} (all other words are known zero). Transitions between
     * adjacent minutes mark window boundaries; all-zero/all-one words have an empty
     * transition mask, so each boundary is located with one ctz.
     */
    private static short[] buildWindows(long[] bm, int firstWord, int lastWord) {
        if (firstWord > lastWord) return EMPTY_BOUNDS;
        if (firstWord < 0) firstWord = 0;
        if (lastWord >= BITMASK_WORDS) lastWord = BITMASK_WORDS - 1;
        int count = 0;
        int prevLast = 0;
        for (int wi = firstWord; wi <= lastWord; wi++) {
            long w = bm[wi];
            long diff = w ^ ((w << 1) | prevLast);
            count += Long.bitCount(diff & w);
            prevLast = (int) (w >>> 63);
        }
        if (count == 0) return EMPTY_BOUNDS;

        short[] out = new short[count * 2];
        int idx = 0;
        int runStart = -1;
        prevLast = 0;
        for (int wi = firstWord; wi <= lastWord; wi++) {
            long w = bm[wi];
            long diff = w ^ ((w << 1) | prevLast);
            int base = wi << 6;
            while (diff != 0) {
                int bit = Long.numberOfTrailingZeros(diff);
                diff &= diff - 1;
                int minute = base + bit;
                if (minute > MINUTES_PER_WEEK) break;
                if (((w >>> bit) & 1L) != 0) {
                    runStart = minute;
                } else if (runStart >= 0) {
                    out[idx * 2] = (short) runStart;
                    out[idx * 2 + 1] = (short) minute;
                    idx++;
                    runStart = -1;
                }
            }
            prevLast = (int) (w >>> 63);
        }
        if (runStart >= 0) {
            int end = (lastWord + 1) << 6;
            if (end > MINUTES_PER_WEEK) end = MINUTES_PER_WEEK;
            out[idx * 2] = (short) runStart;
            out[idx * 2 + 1] = (short) end;
        }
        return out;
    }

    /**
     * Applies {@code value} to every minute in the half-open range {@code [lo, hi)},
     * wrapping around the week boundary exactly like {@code m % MINUTES_PER_WEEK}.
     */
    private static void applyMinuteRange(long[] bm, int lo, int hi, boolean value) {
        applyMinuteRange(bm, lo, hi, value, null);
    }

    private static void applyMinuteRange(long[] bm, int lo, int hi, boolean value,
                                         ParseScratch sc) {
        if (lo >= hi) return;
        int n = hi - lo; // always < MINUTES_PER_WEEK by construction
        int loWrapped = lo >= 0 && lo < MINUTES_PER_WEEK
                ? lo
                : lo == MINUTES_PER_WEEK ? 0 : lo % MINUTES_PER_WEEK;
        if (loWrapped + n <= MINUTES_PER_WEEK) {
            applyBitRange(bm, loWrapped, loWrapped + n, value, sc);
        } else {
            applyBitRange(bm, loWrapped, MINUTES_PER_WEEK, value, sc);
            applyBitRange(bm, 0, loWrapped + n - MINUTES_PER_WEEK, value, sc);
        }
    }

    /** Sets or clears every bit in {@code [lo, hi)}; requires {@code hi <= MINUTES_PER_WEEK}. */
    private static void applyBitRange(long[] bm, int lo, int hi, boolean value) {
        applyBitRange(bm, lo, hi, value, null);
    }

    private static void applyBitRange(long[] bm, int lo, int hi, boolean value, ParseScratch sc) {
        if (lo >= hi) return;
        int firstWord = lo >> 6;
        int lastWord = (hi - 1) >> 6;
        if (sc != null) {
            markDirty(sc, firstWord, lastWord);
        }
        if (firstWord == lastWord) {
            long mask = bitMask(lo & 63, hi - lo);
            if (value) bm[firstWord] |= mask;
            else bm[firstWord] &= ~mask;
            return;
        }
        long headMask = -1L << (lo & 63);
        if (value) bm[firstWord] |= headMask;
        else bm[firstWord] &= ~headMask;
        for (int w = firstWord + 1; w < lastWord; w++) {
            bm[w] = value ? -1L : 0L;
        }
        long tailMask = bitMask(0, ((hi - 1) & 63) + 1);
        if (value) bm[lastWord] |= tailMask;
        else bm[lastWord] &= ~tailMask;
    }

    /** Marks words {@code firstWord..lastWord} as touched in the scratch dirty bitset. */
    private static void markDirty(ParseScratch sc, int firstWord, int lastWord) {
        long[] dirty = sc.dirty;
        int d0 = firstWord >> 6;
        int d1 = lastWord >> 6;
        int b0 = firstWord & 63;
        int b1 = lastWord & 63;
        if (d0 == d1) {
            long lo = -1L << b0;
            long hi = b1 == 63 ? -1L : (1L << (b1 + 1)) - 1;
            dirty[d0] |= lo & hi;
            return;
        }
        dirty[d0] |= -1L << b0;
        for (int d = d0 + 1; d < d1; d++) dirty[d] = -1L;
        dirty[d1] |= b1 == 63 ? -1L : (1L << (b1 + 1)) - 1;
    }

    /** {@code len} contiguous set bits starting at bit {@code offset} (both within 0..64). */
    private static long bitMask(int offset, int len) {
        if (len == 64) return -1L;
        return ((1L << len) - 1) << offset;
    }

    private static boolean bitOpen(long[] bm, int minute) {
        return (bm[minute >> 6] & (1L << (minute & 63))) != 0;
    }

    private static int parseDaysFast(String token, int[] days, int numDays) {
        String[] parts = token.split(",");
        for (String p : parts) {
            p = p.trim().toLowerCase(Locale.ROOT);
            if (p.isEmpty()) continue;

            int dashIdx = p.indexOf('-');
            if (dashIdx >= 0) {
                int d1 = parseDayFast(p.substring(0, dashIdx));
                int d2 = parseDayFast(p.substring(dashIdx + 1));
                if (d1 >= 0 && d2 >= 0) {
                    int mask = dayRangeMask(d1, d2);
                    for (int actual = 0; actual < 7; actual++) {
                        if (((mask >>> actual) & 1) != 0
                                && !containsDay(days, numDays, actual) && numDays < 7) {
                            days[numDays++] = actual;
                        }
                    }
                }
            } else {
                int d = parseDayFast(p);
                if (d >= 0 && !containsDay(days, numDays, d) && numDays < 7) {
                    days[numDays++] = d;
                }
            }
        }
        return numDays;
    }

    private static boolean containsDay(int[] days, int count, int target) {
        for (int i = 0; i < count; i++) {
            if (days[i] == target) return true;
        }
        return false;
    }

    private static int parseDayFast(String day) {
        day = day.trim().toLowerCase(Locale.ROOT);
        return switch (day) {
            case "mo" -> 0;
            case "tu" -> 1;
            case "we" -> 2;
            case "th" -> 3;
            case "fr" -> 4;
            case "sa" -> 5;
            case "su" -> 6;
            default -> -1;
        };
    }

    private static int parseTimeIntervalsFast(String token, int[] intervals, int numIntervals) {
        String[] parts = token.split(",");
        for (String p : parts) {
            p = p.trim();
            if (p.isEmpty()) continue;

            if (p.endsWith("+")) {
                int start = parseMinuteOfDayFast(p.substring(0, p.length() - 1));
                if (start >= 0 && numIntervals < 16) {
                    intervals[numIntervals * 2] = start;
                    intervals[numIntervals * 2 + 1] = 1440;
                    numIntervals++;
                }
            } else {
                int dashIdx = p.indexOf('-');
                if (dashIdx >= 0) {
                    int start = parseMinuteOfDayFast(p.substring(0, dashIdx));
                    int end = parseMinuteOfDayFast(p.substring(dashIdx + 1));
                    if (start >= 0 && end >= 0 && numIntervals < 16) {
                        if (end == 0 || end < start) {
                            end += 1440;
                        }
                        intervals[numIntervals * 2] = start;
                        intervals[numIntervals * 2 + 1] = end;
                        numIntervals++;
                    }
                }
            }
        }
        return numIntervals;
    }

    private static int parseMinuteOfDayFast(String time) {
        time = time.trim();
        int colonIdx = time.indexOf(':');
        if (colonIdx < 0) return -1;
        try {
            int h = Integer.parseInt(time.substring(0, colonIdx).trim());
            int m = Integer.parseInt(time.substring(colonIdx + 1).trim());
            if (h < 24 || (h == 24 && m == 0)) {
                return h * 60 + m;
            }
        } catch (NumberFormatException ignored) {}
        return -1;
    }

    @Override
    public String toString() {
        return raw;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        OpenHours openHours = (OpenHours) o;
        return Objects.equals(raw, openHours.raw)
                && Arrays.equals(windows(), openHours.windows());
    }

    @Override
    public int hashCode() {
        return Objects.hash(raw, Arrays.hashCode(windows()));
    }

    public static final class Serializer extends JsonSerializer<OpenHours> {
        @Override
        public void serialize(OpenHours value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            if (value == null) {
                gen.writeNull();
            } else {
                gen.writeString(value.raw);
            }
        }
    }

    public static final class Deserializer extends JsonDeserializer<OpenHours> {
        @Override
        public OpenHours deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            // Fast path: when the (already unescaped) textual token can be inspected in
            // place, compare it against the thread-local parse cache without materializing
            // a String; on a hit the parser text is exactly the cached key, so returning
            // the cached instance is identical to `parse(getValueAsString())`.
            if (p.currentToken() == JsonToken.VALUE_STRING && p.hasTextCharacters()) {
                char[] buf = p.getTextCharacters();
                int off = p.getTextOffset();
                int len = p.getTextLength();
                Entry e = LAST_ENTRY;
                if (e.matches(buf, off, len)) {
                    return e.val;
                }
                return OpenHours.parse(p.getText());
            }
            String expr = p.getValueAsString();
            return OpenHours.parse(expr);
        }
    }
}
