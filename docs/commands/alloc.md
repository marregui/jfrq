# alloc

![Allocation weights rank rows, while the difference between platform-thread counter readings checks the estimate over the same interval.](../images/jfrq-alloc-evidence.svg)

## In one paragraph

Find the threads, classes and code sites associated with allocation pressure. `alloc` ranks weighted samples and checks the estimate against platform-thread counter readings where it can. Compare rates against a baseline to decide which allocation site deserves inspection.

## 1. When to use it

Use this to find allocation pressure even when the heap stays steady between collections. Compare recordings to investigate a change in allocation rate.

## 2. Run it and read the answer

<!-- Final-build capture: alloc and alloc-baseline. -->

Check the allocation source before interpreting the estimate. Then read the thread, class and site rankings. The site table combines paths that allocate at the same method and shows the number of samples and stacks behind each row. A comparison reports the two rates over their respective spans. A large change based on a handful of samples is a lead to check, even when the percentage is large.

## 3. Options

| Option | What it does |
|---|---|
| `--baseline F` | compare against recording F (rates, so lengths may differ) |
| `--sites N` | allocation sites listed with their stacks (default 4), one row per allocating method with every path through it summed; --json lists --top sites |
| `--app PREFIX` | name each site by the innermost frame under one of these comma-separated class or package prefixes, e.g. 'com.example,org.example', instead of the innermost frame outside the JDK; a prefix ends at a '.' or '$', so 'io.nett' is not 'io.netty' and 'com.x.Handler' covers 'com.x.Handler$Inner'; the report names the packages it saw |
| `--thread GLOB` | only allocation by threads matching GLOB, in the estimate and in the JVM's counters |
| `--class GLOB` | only objects of these classes, by JVM name or as printed (e.g. 'byte[]', 'java.lang.String'); the JVM's counters are per thread and cover every class, so they are not shown |
| `--lines` | name each frame a site is named by with its line number, e.g. 'com.example.Handler.run:123'; a frame with no line number (native, hidden) keeps its plain name |
| `--top N` | rows per table (default 15); a table cut short says how many rows it has |
| `--from TIME` | answer for the recording from TIME on: +D after its start, -D before its end, HH:MM[:SS] (UTC) or an instant such as 2026-09-22T15:15:00Z; an event that crosses the edge counts for its part inside. Either --from or --to makes the read a window cut at both edges, even one as long as the recording |
| `--to TIME` | answer for the recording up to TIME, not included; the same forms as --from, and a window as it says |
| `--html FILE` | also write a self-contained HTML report (never over a recording read) |
| `--json` | print the answer as one JSON document instead of text: stable field names, units in the names, UTC instants (docs/JSON.md) |
| `--timing` | print how long reading and analysing took, to stderr |
| `--help` | print this help and exit |
| `--version` | print the version and exit |

## 4. What the numbers rest on

`jdk.ObjectAllocationSample` is throttled. Its weight estimates bytes, and the report can discard a first weight that includes allocation before the selected span. If sampled allocation is absent, `jdk.ObjectAllocationInNewTLAB` and `jdk.ObjectAllocationOutsideTLAB` give the fallback, weighted by buffer and object size respectively. A thread-local allocation buffer (TLAB) can hold many objects. `jdk.ThreadAllocationStatistics` provides exact differences between platform-thread counter readings. Where both sources cover the same interval, the report compares the estimate with the counter difference. Under `--class` the report shows the estimate because the counters include every class.

## 5. Limits

A short window can miss the counter readings at JFR chunk boundaries. When the event was enabled, the report can say the window had no readings. A virtual thread runs on a platform thread called its carrier. The virtual share in a row describes the proportion of estimated bytes from samples on virtual threads, whose weights can include other work on the same carrier.

## Where next

- [Check GC and heap trends](health.md)
- [Inspect the available events](info.md)
- [Shared options and recording windows](../USAGE.md#5-arguments)
- [How alloc reaches its answer](../design/alloc.md)
