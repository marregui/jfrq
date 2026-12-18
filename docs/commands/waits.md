# waits

![A monitor wait and a park are grouped separately, and a wait crossing the selected boundary contributes only its overlap.](../images/jfrq-waits-evidence.svg)

## In one paragraph

Find what threads waited on and where the wait began. An `Object.wait` waits for notification on a monitor. A park suspends a thread, often until another thread makes work available. The report groups waits by the object they used and the method that called the wait.

## 1. When to use it

Start from the waiting thread when you want to locate a notification wait or park in its own code. For lock holders and convoys, go to [locks](locks.md).

## 2. Run it and read the answer

Use `info` to find a thread or family with waits. Replace the quoted selector with yours.

```sh
jfrq waits my.jfr --thread 'event-loop-*-*' --min 10ms --bucket 1s --top 4
```

<!-- Final-build capture: waits and waits-buckets. -->

Start with total wait time by class. Follow a class down to its call sites and the methods below them, using the same rule as [hot](hot.md). The text and HTML tables list three methods below each site and sum the rest. Use a thread selector to focus on one workload, or a class selector to follow one kind of blocker.

## 3. Options

| Option | What it does |
|---|---|
| `--thread GLOB` | only waits by threads matching GLOB (e.g. 'AWT-EventQueue-*') |
| `--class GLOB` | Filter by the class of the object on which the thread called Object.wait or by the recorded blocker class for a park, for example '*ReentrantLock*'. Parks with no recorded object appear as '(no blocker object)'. |
| `--app PREFIX` | Choose the innermost method in one of these comma-separated packages or classes, for example 'com.example,org.example'. A prefix matches a whole package or class name and its subpackages or nested classes. By default, use the innermost method outside the JDK. Below-site rows come from the recorded wait stacks. |
| `--sites N` | Show N sites per class in text and HTML (default 4). Combine remaining sites in one row. JSON limits sites with --top, which also ranks the classes. |
| `--min D` | Keep waits of at least D (default 0, e.g. 10ms). With a window, compare only the time inside it. A duration crossing the recording's start counts from the start. Time past the recording's end still counts. |
| `--bucket D\|auto` | Group the window into intervals of D, for example 10s. The default auto divides the window length by 24 and rounds up to a standard width: 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, capped at 1h. The intervals start at the window's start, and the report marks a shorter final interval. If the width makes more than 1,000 intervals, the report uses its smallest multiple that fits and shows the width used. A duration contributes its overlap to each interval. Show each class's wait time per interval. |
| `--lines` | Show source line numbers where JFR recorded them, for example 'com.example.Handler.run:123'. Frames without a recorded line keep their plain names. This includes calls below the chosen site. |
| `--top N` | Limit ranked tables to N rows (default 15). A shortened table shows how many rows it had before the limit. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | End the window just before TIME. Use the same time formats as --from. |
| `--html FILE` | Also save a self-contained HTML report to FILE. Choose an output file separate from the input recordings. |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | Print reading and analysis times to standard error. |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The JDK 25 `default` template sets a 20 ms threshold for both `jdk.JavaMonitorWait` and `jdk.ThreadPark`. The `profile` template sets a 10 ms threshold for both. Check the reported thresholds for your file. Counts and durations come from recorded events. A wait crossing a window edge contributes only its overlap. `--min` applies to that clipped duration. Rows distinguish monitor waits from parks even when their recorded classes match.

## 5. Limits

A park without a recorded blocker appears as `(no blocker object)`. A shallow or truncated stack can leave only a JDK frame as the site. Lowering a query filter cannot recover a wait the recording threshold suppressed.

## Where next

- [How time buckets are chosen](../USAGE.md#time-buckets)
- [Lock holders and convoys](locks.md)
- [Explain a thread stall](stalls.md)
- [Shared options and recording windows](../USAGE.md#5-arguments)
- [How waits reaches its answer](../design/waits.md)
