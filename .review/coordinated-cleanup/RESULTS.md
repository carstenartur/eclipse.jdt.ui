# Coordinated cleanup comparator: measured lookup cost

## Decision

The repeated `List.indexOf` lookups have a reproducible cost for large components.
A local compilation-unit-to-rank map is justified. Keep the existing units list,
the `-1` rank for absent keys, and the name comparison for equal ranks. No cache,
different grouping algorithm, or public API is needed.

This check concerns `CleanUpRefactoring.createCoordinatedChange` at fork PR #110
commit `3e99eccee359dcf4c8cf571b7a005398857967ad`, and the performance observation
in Copilot review 6318829346. The measurements were completed before the small
production/test change described below was authorized and applied.

## What was measured

`ComparatorBenchmark.java` reproduces the comparator with already-resolved,
value-based compilation-unit keys. The baseline uses `List.copyOf`, two
`List.indexOf` calls for each comparison, and `ArrayList.sort`. The alternative
creates a fresh `HashMap<Unit,Integer>` for each sort and uses
`getOrDefault(key, -1)`. It preserves the same tie-break by change name.

Both timings include copying the change list. The indexed timing also includes
building the complete rank map. Fixture generation and result validation occur
outside the measured interval. Half the change keys are equal but distinct
objects, so the comparison does not rely on identity equality.

This is an isolated comparator benchmark, **not an end-to-end Eclipse latency
measurement**. The keys are small Java value objects, not workspace-backed JDT
handles. AST work, `getPrimary()`, workspace I/O, native widgets and JDT's own
handle hashing/equality costs are not measured. Millisecond values are specific
to this host/JVM; the scan counts and ordering equivalence are deterministic.

## Setup and reproducibility

- Java: OpenJDK `25.0.5.1+2-LTS`, 64-bit Server VM.
- Host: Linux `6.18.64`, x86_64, AMD EPYC 9V74.
- Heap: `-Xms256m -Xmx256m`.
- Two separate JVM processes, five measured samples per case.
- Thirty initial warmup iterations at 1,000 shuffled units, then two warmups
  per case. The order of baseline/indexed calls alternates between samples.
- Sizes: 100, 1,000, 5,000 and 10,000 compilation units, with one change per unit.
- Inputs: already in preview order, reverse order, and deterministic shuffle
  with seed `0x4_42_2026L + size`.
- Each input includes `module-info.java` in the middle of the preview order.

From this directory:

```bash
/workspace/scratch/439a01492006/tooling/jdk-25.0.5.1+2/bin/javac -d classes ComparatorBenchmark.java
/workspace/scratch/439a01492006/tooling/jdk-25.0.5.1+2/bin/java -Xms256m -Xmx256m -cp classes ComparatorBenchmark 5 > fork-1.csv
/workspace/scratch/439a01492006/tooling/jdk-25.0.5.1+2/bin/java -Xms256m -Xmx256m -cp classes ComparatorBenchmark 5 > fork-2.csv
```

The raw per-process output is in `fork-1.csv` and `fork-2.csv`. Lines beginning
with `#` describe the setup and successful semantic checks.

## Results

Values below are the medians from each of the two independent JVM processes.

| Units | Input order | List, fork 1 (ms) | List, fork 2 (ms) | Index, fork 1 (ms) | Index, fork 2 (ms) |
| ---: | --- | ---: | ---: | ---: | ---: |
| 100 | Ordered | 0.028 | 0.042 | 0.028 | 0.053 |
| 100 | Shuffled | 0.180 | 0.297 | 0.081 | 0.114 |
| 1,000 | Ordered | 2.892 | 2.840 | 0.379 | 0.399 |
| 1,000 | Shuffled | 24.207 | 23.062 | 0.710 | 0.725 |
| 5,000 | Ordered | 71.901 | 70.474 | 1.500 | 1.455 |
| 5,000 | Shuffled | 824.597 | 812.026 | 3.477 | 2.827 |
| 10,000 | Ordered | 350.743 | 349.663 | 1.986 | 2.590 |
| 10,000 | Shuffled | 4,293.377 | 4,261.735 | 7.092 | 6.823 |

For 10,000 shuffled changes the sorter makes 120,445 comparisons. Those same
comparisons imply **1,203,437,121 positions visited by the linear rank searches**.
The indexed variant uses 240,890 map lookups, plus 10,000 insertions while
building the map. Even an already ordered 10,000-unit input implies 99,999,999
linear search positions because each of its 9,999 comparisons still searches
for both ranks.

At 100 units the additional map setup can cost more than the ordered baseline;
the absolute difference in these measurements is about 0.01 ms. A size threshold
would add a second implementation for little benefit. The observed large-input
cost justifies the single local map without a broader optimization.

For N preview units and M changes, the current rank searches can add
O(N * M * log M) work. The indexed version normally needs O(N + M * log M)
work and O(N) additional temporary space. No claim is made that this is the only
cost of constructing a large coordinated cleanup.

## Ordering checks

Every timed output exactly matched the baseline order. Separate assertions
also cover:

- Module descriptors use their original preview rank.
- Absent non-null keys retain rank `-1` and sort before known ranks.
- Equal ranks keep the lexicographic change-name tie-break.
- Equal-but-not-identical unit keys find the same rank.
- Equal ranks and equal names retain stable input order.
- Empty units and empty changes retain their baseline behavior.

The production units list comes from a `LinkedHashSet`, so there are no duplicate
units whose first/last occurrence would differ between list and map semantics.
`groupCoordinatedChanges` only assigns a change to a component when its non-null
primary unit is in that component. A null-key path is therefore outside this
comparator's current production inputs; this experiment does not claim to
preserve `List.copyOf(...).indexOf(null)` exception behavior.

## Minimal production and regression changes

After both benchmark processes completed, root authorized applying the following
change in the existing `jdt-viewer` worktree. `List<ICompilationUnit> units` stays
unchanged. One local rank map replaces only the two lookups:

```java
Map<ICompilationUnit, Integer> unitIndexes= new HashMap<>();
for (int i= 0; i < units.size(); i++) {
    unitIndexes.put(units.get(i), i);
}
// Existing sort comparator:
int leftIndex= unitIndexes.getOrDefault(getChangedCompilationUnit(left), -1);
int rightIndex= unitIndexes.getOrDefault(getChangedCompilationUnit(right), -1);
```

The existing `testCoordinatedFilesFollowPreviewOrderRatherThanChangeOrder`
already checks a preview order different from the original change order.
For the module path, the existing Java-25 integration test
`testGeneratedModuleChangeJoinsSourceOnlyPreviewAndUndoesEveryFile` was extended
with an assertion that the CU sequence from `atomic.getChanges()` equals
`[test.source(), test.module()]`. That test already checks the same sequence in
`atomic.getCompilationUnits()` and applies/undoes both files. This adds coverage
at the actual ordering boundary without introducing a new test method or API.

The two frozen files contain only the authorized rank-map change and the module
order assertion relative to the reviewed baseline (plus the required imports).
`git diff --check` passes. No new test method was introduced: the native
selection still comprises 113 test executions. The changed assertion has not
been run natively here. No native rebuild, commit, push or other remote write
was performed by this agent.
