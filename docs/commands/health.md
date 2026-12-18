# health

![Health links JVM findings, trends, throwable paths, humongous allocation sites and VM operations to their recorded evidence.](../images/jfrq-health-evidence.svg)

## In one paragraph

Check a recording for JVM-wide findings in garbage collection (GC), memory, CPU, VM operations and exceptions or errors. `health` combines events and periodic readings from the JVM. Use the findings to choose a closer look at a pause, rising heap usage, large allocation or frequently created exception.

## 1. When to use it

Use this for a first JVM-wide assessment or to see whether a symptom is concentrated at startup or recurs throughout the recording.

## 2. Run it and read the answer

Start with the JVM-wide answer. The next command focuses on I/O exceptions. The last emits JSON.

```sh
jfrq health my.jfr --lines --top 4
jfrq health my.jfr --throwable java.io.IOException --lines --sites 1 --top 4
jfrq health my.jfr --json
```

<!-- Final-build capture: health, health-throwable and health-json. -->

Read the time span and findings first. In the GC section, compare pause time and heap readings. A throwable is a Java exception or error. For a single recording, `--throwable GLOB` lists the call paths that created matching classes, below the constructors. Use `--sites N` to set the length of those lists and the humongous allocation site list. Both options require one recording. With several recordings, read each comparison row with its own window.

## 3. Options

| Option | What it does |
|---|---|
| `--app PREFIX` | Choose the innermost method under one of these comma-separated package or class prefixes outside the exception or error's construction, including its own constructors. The default uses the first non-JDK frame there. The same prefixes name humongous allocation sites and the first frame of each creation path. |
| `--throwable GLOB` | Show the most frequent call paths that created exceptions or errors of matching classes, for example '*TimeoutException'. Match JVM names or the names in the report. Each short stack begins outside the throwable's construction, as for sites. Use with one recording. |
| `--sites N` | Show N humongous allocation sites and N creation paths per --throwable class (default 4). Combine remaining rows in one line. --top still limits every table, including the classes with creation paths. Use with one recording. |
| `--lines` | Show source line numbers where JFR recorded them, for example 'com.example.Handler.run:123'. Frames without a recorded line keep their plain names. This applies to throwable sites, humongous allocation sites and creation paths. |
| `--top N` | Limit ranked tables to N rows (default 15). A shortened table shows how many rows it had before the limit. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | End the window just before TIME. Use the same time formats as --from. |
| `--html FILE` | Also save a self-contained HTML report to FILE. Choose an output file separate from the input recordings. |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | Print reading and analysis times to standard error. |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

`jdk.GarbageCollection` and `jdk.GCPhasePause` describe collections and pauses, and `jdk.GCHeapSummary` supplies post-GC heap readings. Pause share uses the time inside the selected span. `jdk.CPULoad` and `jdk.JavaThreadStatistics` are periodic readings. `jdk.ExceptionStatistics` supplies a counter total over its reading span. The class and site rankings use `jdk.JavaExceptionThrow`, which can be throttled. The report uses `jdk.JavaErrorThrow` to count errors and correct the JVM counter where an error was counted twice. A site starts below the throwable's own construction, so a custom exception points to its caller. A late-wakeup finding needs a recorded sleep or timed park, whose recording threshold can hide events.

G1 calls an object humongous when it is larger than half a heap region. The report ranks these recorded allocations by bytes, using `jdk.ObjectAllocationOutsideTLAB` and the recorded region size. The VM-operation table counts `jdk.ExecuteVMOperation` events and ranks them by time inside the window. Its safepoint column counts operations that ran while the JVM had paused application threads.

## 5. Limits

The heap trend compares the lowest readings in the first and last thirds of the span. A rising floor after GC can reflect startup activity. Confirm that it persists before treating it as evidence of retention. Use a class histogram or heap dump to investigate what remains in memory. HotSpot can report heap exhaustion without constructing a Java throwable, so an exhausted heap can leave no out-of-memory throwable finding.

If the recording lacks the G1 region size, the report explains why it cannot classify the allocations. If outside-TLAB events were off, it gives the setting to turn them on. JDK 25 records VM operations such as `HandshakeAllThreads`. It has no separate event for individual thread handshakes, so the table cannot tell which threads took part or how long each took.

## Where next

- [Find allocation sites](alloc.md)
- [Inspect the available events](info.md)
- [Shared options and recording windows](../USAGE.md#5-arguments)
- [How health reaches its answer](../design/health.md)
- [Health JSON fields](../JSON.md#health)
