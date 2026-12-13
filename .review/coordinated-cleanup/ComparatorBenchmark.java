import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Isolated comparison of CleanUpRefactoring.createCoordinatedChange's two rank
 * lookups, using already-resolved compilation-unit keys. This is not a native
 * Eclipse benchmark: AST work, getPrimary(), resource I/O and UI work are absent.
 * The indexed variant includes constructing its rank map on every invocation.
 */
public final class ComparatorBenchmark {
    private record Unit(String handle) {}
    private record Change(Unit unit, String name, int sequence) {}
    private record Input(List<Unit> units, List<Change> changes) {}
    private record Counts(long comparisons, long linearPositions) {}
    private record Sample(long nanos, List<Change> result) {}

    private static volatile long sink;

    private static List<Change> original(Input input) {
        List<Unit> units = input.units();
        List<Change> orderedChanges = new ArrayList<>(input.changes());
        orderedChanges.sort((left, right) -> {
            int leftIndex = units.indexOf(left.unit());
            int rightIndex = units.indexOf(right.unit());
            int unitOrder = Integer.compare(leftIndex, rightIndex);
            if (unitOrder != 0) {
                return unitOrder;
            }
            return left.name().compareTo(right.name());
        });
        return orderedChanges;
    }

    private static List<Change> indexed(Input input) {
        Map<Unit, Integer> unitOrder = new HashMap<>();
        for (int i = 0; i < input.units().size(); i++) {
            unitOrder.put(input.units().get(i), i);
        }
        List<Change> orderedChanges = new ArrayList<>(input.changes());
        orderedChanges.sort((left, right) -> {
            int leftIndex = unitOrder.getOrDefault(left.unit(), -1);
            int rightIndex = unitOrder.getOrDefault(right.unit(), -1);
            int order = Integer.compare(leftIndex, rightIndex);
            if (order != 0) {
                return order;
            }
            return left.name().compareTo(right.name());
        });
        return orderedChanges;
    }

    private static Input input(int size, String layout) {
        LinkedHashSet<Unit> units = new LinkedHashSet<>();
        List<Change> changes = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            String name = i == size / 2 ? "module-info.java"
                    : String.format(Locale.ROOT, "Type%06d.java", i);
            Unit unit = new Unit("=Project/src<bench{" + name);
            units.add(unit);
            // Half the keys are equal handles rather than the identical object.
            Unit changeUnit = i % 2 == 0 ? new Unit(unit.handle()) : unit;
            changes.add(new Change(changeUnit, "Cleanup " + name, i));
        }
        switch (layout) {
            case "ordered" -> {}
            case "reversed" -> Collections.reverse(changes);
            case "shuffled" -> Collections.shuffle(changes, new Random(0x4_42_2026L + size));
            default -> throw new IllegalArgumentException(layout);
        }
        return new Input(List.copyOf(units), List.copyOf(changes));
    }

    private static void verifySemantics() {
        Unit first = new Unit("=P/src<p{First.java");
        Unit second = new Unit("=P/src<p{Second.java");
        Unit module = new Unit("=P/src<{module-info.java");
        Input input = new Input(List.of(second, module, first), List.of(
                new Change(new Unit("unknown-z"), "z", 0),
                new Change(first, "beta", 1),
                new Change(new Unit(second.handle()), "same", 2),
                new Change(module, "module", 3),
                new Change(second, "alpha", 4),
                new Change(second, "same", 5),
                new Change(first, "alpha", 6),
                new Change(new Unit("unknown-a"), "a", 7)));
        List<Integer> expected = List.of(7, 0, 4, 2, 5, 3, 6, 1);
        List<Change> baseline = original(input);
        if (!baseline.stream().map(Change::sequence).toList().equals(expected)) {
            throw new AssertionError("Unexpected baseline semantics: " + baseline);
        }
        requireSame(baseline, indexed(input));
        requireSame(original(new Input(List.of(), input.changes())),
                indexed(new Input(List.of(), input.changes())));
        requireSame(original(new Input(input.units(), List.of())),
                indexed(new Input(input.units(), List.of())));
        System.out.println("# Semantics PASS: module rank; absent non-null unit -> -1;"
                + " name tie-break; equal handles; stable equal-name ties; empty inputs.");
        System.out.println("# Invariant: units are unique/non-null (LinkedHashSet -> List.copyOf);"
                + " grouped changes have a non-null primary CU. Null-key behavior is not benchmarked.");
    }

    private static void requireSame(List<Change> expected, List<Change> actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Order differs");
        }
        long value = 0;
        for (Change change : actual) {
            value = value * 31 + change.sequence();
        }
        sink ^= value;
    }

    private static Sample measure(Input input, boolean useIndex) {
        long started = System.nanoTime();
        List<Change> result = useIndex ? indexed(input) : original(input);
        long elapsed = System.nanoTime() - started;
        return new Sample(elapsed, result);
    }

    /** Counts the scan positions implied by the same comparisons, without timing instrumentation. */
    private static Counts counts(Input input) {
        Map<Unit, Integer> ranks = new HashMap<>();
        for (int i = 0; i < input.units().size(); i++) {
            ranks.put(input.units().get(i), i);
        }
        long[] counts = new long[2];
        List<Change> sorted = new ArrayList<>(input.changes());
        sorted.sort((left, right) -> {
            int a = ranks.getOrDefault(left.unit(), -1);
            int b = ranks.getOrDefault(right.unit(), -1);
            counts[0]++;
            counts[1] += (a < 0 ? input.units().size() : a + 1L)
                    + (b < 0 ? input.units().size() : b + 1L);
            int order = Integer.compare(a, b);
            return order != 0 ? order : left.name().compareTo(right.name());
        });
        return new Counts(counts[0], counts[1]);
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static void benchmark(int size, String layout, int warmup, int samples) {
        Input input = input(size, layout);
        List<Change> expected = original(input);
        requireSame(expected, indexed(input));
        for (int i = 0; i < warmup; i++) {
            requireSame(expected, original(input));
            requireSame(expected, indexed(input));
        }
        List<Long> oldTimes = new ArrayList<>();
        List<Long> newTimes = new ArrayList<>();
        for (int i = 0; i < samples; i++) {
            // Alternate invocation order to reduce systematic first/second bias.
            Sample first = measure(input, (i & 1) != 0);
            Sample second = measure(input, (i & 1) == 0);
            requireSame(expected, first.result());
            requireSame(expected, second.result());
            oldTimes.add((i & 1) == 0 ? first.nanos() : second.nanos());
            newTimes.add((i & 1) == 0 ? second.nanos() : first.nanos());
        }
        oldTimes.sort(Comparator.naturalOrder());
        newTimes.sort(Comparator.naturalOrder());
        Counts count = counts(input);
        long oldMedian = oldTimes.get(samples / 2);
        long newMedian = newTimes.get(samples / 2);
        System.out.printf(Locale.ROOT,
                "%s,%d,%d,%.6f,%.6f,%.2f,%.6f,%.6f,%.6f,%.6f,%d,%d,%d%n",
                layout, size, input.changes().size(), millis(oldMedian), millis(newMedian),
                (double) oldMedian / newMedian,
                millis(oldTimes.getFirst()), millis(oldTimes.getLast()),
                millis(newTimes.getFirst()), millis(newTimes.getLast()),
                count.comparisons(), count.linearPositions(), 2 * count.comparisons());
    }

    public static void main(String[] args) {
        int samples = args.length == 0 ? 5 : Integer.parseInt(args[0]);
        int warmup = 2;
        System.out.println("# Java " + System.getProperty("java.runtime.version")
                + "; VM=" + System.getProperty("java.vm.name")
                + "; samples=" + samples + "; warmup_per_case=" + warmup);
        System.out.println("# Map construction and list copy included; fixture generation and assertions excluded.");
        verifySemantics();
        Input jitWarmup = input(1000, "shuffled");
        for (int i = 0; i < 30; i++) {
            requireSame(original(jitWarmup), indexed(jitWarmup));
        }
        System.out.println("layout,units,changes,list_median_ms,index_median_ms,speedup,"
                + "list_min_ms,list_max_ms,index_min_ms,index_max_ms,comparisons,"
                + "list_scan_positions,index_lookups");
        for (int size : new int[] {100, 1000, 5000, 10000}) {
            for (String layout : List.of("ordered", "reversed", "shuffled")) {
                benchmark(size, layout, warmup, samples);
            }
        }
        System.out.println("# All timed outputs matched the baseline order; sink=" + sink);
    }
}
