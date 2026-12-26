package com.zomdroid.agent.decorators;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.management.ObjectName;

/**
 * Prints which classes fill the Java heap, once in five minutes, together with the counters of
 * VramStats. {@code ZOMDROID_HEAP_STATS=0} leaves it out.
 *
 * <p>The JVM's own class histogram is used. It runs a full collection first, so only living objects
 * are counted; the game stands still for that long (the pause is printed), and the heap may give
 * memory back to the system. Leave this off when the total memory of a long run is measured.</p>
 */
public final class HeapClasses {
    private static final long PERIOD_NANOS = 300_000_000_000L;
    private static final int TOP = 25;

    private static long next;
    private static volatile boolean busy;
    private static volatile boolean broken;
    /** Bytes per class of the round before; only the counting thread uses it. */
    private static Map<String, Long> before = new HashMap<>();

    private HeapClasses() {
    }

    public static boolean enabled() {
        return !"0".equals(System.getenv("ZOMDROID_HEAP_STATS"));
    }

    /** Game thread, with VramStats on. The first round comes one period after the first frame. */
    static void onFrame(long now) {
        if (broken || busy || (next != 0 && now - next < 0)) return;
        boolean first = next == 0;
        next = now + PERIOD_NANOS;
        if (first) return;
        if (!enabled()) {
            broken = true;
            return;
        }
        busy = true;
        try {
            Thread thread = new Thread(HeapClasses::round, "zomdroid-heap-classes");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            off(t);
        }
    }

    private static void round() {
        try {
            long start = System.nanoTime();
            Object text = ManagementFactory.getPlatformMBeanServer().invoke(
                    new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
                    new Object[]{new String[0]}, new String[]{String[].class.getName()});
            long millis = (System.nanoTime() - start) / 1_000_000;
            Map<String, Long> sizes = new HashMap<>();
            for (String line : describe(String.valueOf(text), before, sizes, millis)) System.out.println(line);
            before = sizes;
        } catch (Throwable t) {
            off(t);
        } finally {
            busy = false;
        }
    }

    private static void off(Throwable t) {
        broken = true;
        busy = false;
        System.out.println("[heap] off: " + t);
    }

    /**
     * The lines for the log, biggest classes first, as the histogram has them:
     * {@code "   1:   1234   56789  java.lang.String (java.base@25)"}. Fills {@code sizes}.
     */
    static List<String> describe(String histogram, Map<String, Long> before, Map<String, Long> sizes, long millis) {
        List<String> lines = new ArrayList<>();
        long total = 0;
        for (String line : histogram.split("\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 4 || !parts[0].endsWith(":") || !Character.isDigit(parts[0].charAt(0))) continue;
            long count = Long.parseLong(parts[1]);
            long bytes = Long.parseLong(parts[2]);
            total += bytes;
            // Two loaders may hold classes of one name.
            sizes.merge(parts[3], bytes, Long::sum);
            if (lines.size() < TOP) lines.add(mb(bytes) + " MB" + "\0" + parts[3] + "\0 x" + count);
        }
        if (lines.isEmpty()) throw new IllegalStateException("no classes in the histogram");
        List<String> result = new ArrayList<>();
        result.add("[heap] living objects " + mb(total) + " MB, " + sizes.size() + " classes, took " + millis + " ms");
        for (String line : lines) {
            String[] parts = line.split("\0");
            Long old = before.get(parts[1]);
            String change = before.isEmpty() ? ""
                    : String.format(Locale.ROOT, " (%+.1f)", (sizes.get(parts[1]) - (old == null ? 0 : old)) / 1048576.0);
            result.add("[heap] " + parts[0] + change + " " + parts[1] + parts[2]);
        }
        return result;
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / 1048576.0);
    }
}
