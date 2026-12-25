package chneau.openhours;

import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import com.sun.management.ThreadMXBean;
import java.time.Duration;
import java.time.LocalDateTime;

public class OpenHoursBenchmarks {

    private static final double TARGET_MS = 500.0;
    private static volatile long blackhole;

    private record Measurement(double ms, long alloc, long total) {}

    /**
     * One full batch of {@code baseCount} operations. The runner owns its inner loop
     * so the measured region calls the API directly, like the Go/C++/Rust harnesses,
     * instead of paying an indirect {@code IntConsumer.accept(i)} dispatch on every
     * operation. The returned checksum keeps results live without adding per-op work.
     */
    @FunctionalInterface
    private interface BlockRunner {
        long run();
    }

    // Runs block.run() repeatedly until a batch runs for at least TARGET_MS, then
    // keeps taking batches until the measured region reaches TARGET_MS. Returns
    // measured ms, bytes allocated, and total op count, so per-op numbers are not
    // dominated by clock granularity.
    private static Measurement measure(int baseCount, ThreadMXBean threadBean, BlockRunner block) {
        long reps = 1;
        long sink = 0;
        while (true) {
            long t0 = System.nanoTime();
            for (long r = 0; r < reps; r++) {
                sink += block.run();
            }
            double el = (System.nanoTime() - t0) / 1_000_000.0;
            if (el >= TARGET_MS || reps > (1L << 34) / baseCount) {
                break;
            }
            long next = (long) (reps * TARGET_MS / el) + 1;
            if (next <= reps) {
                next = reps + 1;
            }
            reps = next;
        }

        long allocBefore = threadBean.getThreadAllocatedBytes(Thread.currentThread().threadId());
        long t0 = System.nanoTime();
        long total = 0;
        while (true) {
            for (long r = 0; r < reps; r++) {
                sink += block.run();
            }
            total += reps * baseCount;
            if ((System.nanoTime() - t0) / 1_000_000.0 >= TARGET_MS) {
                break;
            }
        }
        double ms = (System.nanoTime() - t0) / 1_000_000.0;
        long allocAfter = threadBean.getThreadAllocatedBytes(Thread.currentThread().threadId());
        blackhole ^= sink;
        return new Measurement(ms, allocAfter - allocBefore, total);
    }

    public static void main(String[] args) throws Exception {
        runBenchmarks(System.out);
    }

    public static void runBenchmarks(PrintStream out) throws Exception {
        out.println("========================================================");
        out.println("Running OpenHours Benchmarks (Java 26 Standard Suite)");
        out.println("========================================================");

        ThreadMXBean threadBean = (ThreadMXBean) ManagementFactory.getThreadMXBean();

        String complexExpr = "Mo-Fr 08:00-12:00, 13:00-17:00; Sa 08:00-12:00";
        var oh = OpenHours.parse(complexExpr);
        var start = LocalDateTime.of(2026, 5, 18, 0, 0, 0);
        var fixedTime = LocalDateTime.of(2026, 5, 18, 10, 0, 0);
        var fourHours = Duration.ofHours(4);

        // Warm-up C2 JIT Compilation
        String jsonStr = "\"" + complexExpr + "\"";
        for (int i = 0; i < 20000; i++) {
            oh.isOpen(start.plusMinutes(i % 168));
            oh.getTimeToOpen(start.plusHours(i % 168));
            OpenHours.parse(complexExpr);
            OpenHours.decodeJson(jsonStr);
        }

        // Precompute the rolling timelines once, OUTSIDE the measured region
        // (matching the Go/Rust/C++/Zig harnesses). LocalDateTime is immutable,
        // so building it inside the timed loop would charge java.time object
        // allocation to the library; the queries must be measured on their own.
        final int rollingCount = 100_000;
        LocalDateTime[] minuteTimeline = new LocalDateTime[rollingCount];
        for (int i = 0; i < rollingCount; i++) {
            minuteTimeline[i] = start.plusMinutes(i);
        }
        LocalDateTime[] hourTimeline = new LocalDateTime[168];
        for (int i = 0; i < 168; i++) {
            hourTimeline[i] = start.plusHours(i);
        }

        // 1. Benchmark IsOpen (Rolling 100k calls)
        Measurement m1 = measure(rollingCount, threadBean, () -> {
            long sum = 0;
            for (int i = 0; i < rollingCount; i++) {
                if (oh.isOpen(minuteTimeline[i])) sum++;
            }
            return sum;
        });
        out.printf("1. IsOpen (100k rolling calls):            %4.0f ms (%.5f us/op, %.1f B/op)%n",
                m1.ms(), m1.ms() * 1000.0 / m1.total(), (double) m1.alloc() / m1.total());

        // 2. Benchmark IsOpen (Pure 1M calls with fixed timestamp)
        Measurement m2 = measure(1_000_000, threadBean, () -> {
            long sum = 0;
            for (int i = 0; i < 1_000_000; i++) {
                if (oh.isOpen(fixedTime)) sum++;
            }
            return sum;
        });
        out.printf("2. IsOpen (1M pure calls):                 %4.0f ms (%.5f us/op, %.1f B/op)%n",
                m2.ms(), m2.ms() * 1000.0 / m2.total(), (double) m2.alloc() / m2.total());

        // 3. Benchmark GetTimeToOpen (10k calls)
        Measurement m3 = measure(10000, threadBean, () -> {
            long sum = 0;
            int idx = 0;
            for (int i = 0; i < 10000; i++) {
                Duration d = oh.getTimeToOpen(hourTimeline[idx]);
                if (d != null) sum += d.getSeconds();
                if (++idx == 168) idx = 0;
            }
            return sum;
        });
        out.printf("3. GetTimeToOpen (10k calls):              %4.0f ms (%.5f us/op, %.1f B/op)%n",
                m3.ms(), m3.ms() * 1000.0 / m3.total(), (double) m3.alloc() / m3.total());

        // 4. Benchmark GetTimeToOpenForDuration 4h (10k calls)
        Measurement m4 = measure(10000, threadBean, () -> {
            long sum = 0;
            int idx = 0;
            for (int i = 0; i < 10000; i++) {
                Duration d = oh.getTimeToOpenForDuration(hourTimeline[idx], fourHours);
                if (d != null) sum += d.getSeconds();
                if (++idx == 168) idx = 0;
            }
            return sum;
        });
        out.printf("4. GetTimeToOpenForDuration 4h (10k calls):%4.0f ms (%.5f us/op, %.1f B/op)%n",
                m4.ms(), m4.ms() * 1000.0 / m4.total(), (double) m4.alloc() / m4.total());

        // 5. Benchmark When 4h (10k calls)
        Measurement m5 = measure(10000, threadBean, () -> {
            long sum = 0;
            int idx = 0;
            for (int i = 0; i < 10000; i++) {
                LocalDateTime r = oh.when(hourTimeline[idx], fourHours);
                if (r != null) sum += r.getHour();
                if (++idx == 168) idx = 0;
            }
            return sum;
        });
        out.printf("5. When 4h (10k calls):                    %4.0f ms (%.5f us/op, %.1f B/op)%n",
                m5.ms(), m5.ms() * 1000.0 / m5.total(), (double) m5.alloc() / m5.total());

        // 6. Benchmark NextDur (10k calls)
        Measurement m6 = measure(10000, threadBean, () -> {
            long sum = 0;
            int idx = 0;
            for (int i = 0; i < 10000; i++) {
                var r = oh.nextDur(hourTimeline[idx]);
                sum += r.isOpen() ? 1 : 0;
                sum += r.duration().getSeconds();
                if (++idx == 168) idx = 0;
            }
            return sum;
        });
        out.printf("6. NextDur (10k calls):                    %4.0f ms (%.5f us/op, %.1f B/op)%n",
                m6.ms(), m6.ms() * 1000.0 / m6.total(), (double) m6.alloc() / m6.total());

        // 7. Benchmark NextDate (10k calls)
        Measurement m7 = measure(10000, threadBean, () -> {
            long sum = 0;
            int idx = 0;
            for (int i = 0; i < 10000; i++) {
                var r = oh.nextDate(hourTimeline[idx]);
                sum += r.isOpen() ? 1 : 0;
                sum += r.nextDate().getHour();
                if (++idx == 168) idx = 0;
            }
            return sum;
        });
        out.printf("7. NextDate (10k calls):                   %4.0f ms (%.5f us/op, %.1f B/op)%n",
                m7.ms(), m7.ms() * 1000.0 / m7.total(), (double) m7.alloc() / m7.total());

        // 8. Benchmark Parse Cached (1k calls)
        Measurement m8 = measure(10000, threadBean, () -> {
            long sum = 0;
            for (int i = 0; i < 10000; i++) {
                sum += OpenHours.parse(complexExpr).getRaw().length();
            }
            return sum;
        });
        out.printf("8. Parse Cached (1k calls):                %4.0f ms (%.5f us/op, %.1f B/op)%n",
                m8.ms(), m8.ms() * 1000.0 / m8.total(), (double) m8.alloc() / m8.total());

        // 9. Benchmark JSON Deserialization (1k calls). Other ports call their
        // documented direct decoder (DecodeJSON / deserialize_json / DecodeJson);
        // Java's equivalent entry point is OpenHours.decodeJson. Jackson
        // serialization/deserialization remains supported and covered by tests.
        Measurement m9 = measure(10000, threadBean, () -> {
            long sum = 0;
            for (int i = 0; i < 10000; i++) {
                sum += OpenHours.decodeJson(jsonStr).getRaw().length();
            }
            return sum;
        });
        out.printf("9. JSON Deserialize (1k calls):            %4.0f ms (%.5f us/op, %.1f B/op)%n",
                m9.ms(), m9.ms() * 1000.0 / m9.total(), (double) m9.alloc() / m9.total());

        // 10. Simulation Stress Test (5,000 unique objects): precomputed distinct
        // expressions parsed through the uncached parser, each followed by one
        // representative isOpen query at the fixed Monday 10:00 timestamp.
        String[] stressPool = new String[5000];
        for (int i = 0; i < stressPool.length; i++) {
            int hStart = 6 + (i % 12);
            int mStart = (i / 12) % 60;
            int hEnd = 18 + (i / 720) % 5;
            int mEnd = (i / 3600) % 60;
            stressPool[i] = String.format("Mo-Fr %02d:%02d-%02d:%02d", hStart, mStart, hEnd, mEnd);
        }
        Measurement m10 = measure(5000, threadBean, () -> {
            long sum = 0;
            for (int i = 0; i < 5000; i++) {
                var parsed = OpenHours.parseUncached(stressPool[i]);
                if (parsed.isOpen(fixedTime)) sum++;
            }
            return sum;
        });
        out.printf("10. Stress Test (5,000 unique objects):    %4.0f ms (%.3f us/obj, %.1f B/obj)%n",
                m10.ms(), m10.ms() * 1000.0 / m10.total(), (double) m10.alloc() / m10.total());
        out.println("========================================================");
    }
}
