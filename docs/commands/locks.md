# locks

![A waiter’s previous owner can be a brief intermediary, while an earlier hand-off reveals the thread that held the monitor for most of the wait.](../images/jfrq-locks-evidence.svg)

## In one paragraph

Find who waited to acquire a lock and which thread held it. A convoy is a chain in which one holder is itself waiting for another lock. Read the holder and waiting code together to decide which critical section to inspect.

## 1. When to use it

Use this to investigate a long contended acquisition or many short waits accumulating on the same lock. For time spent waiting on notifications, use [waits](waits.md).

## 2. Run it and read the answer

Use `info` to find the waiting thread or family. Replace the quoted selector with yours.

```sh
jfrq locks my.jfr --thread 'event-loop-*-*' --lines --sites 2 --bucket 1s --top 4
```

<!-- Final-build capture: locks and locks-buckets. -->

Start with the locks ranked by total wait time. A lock's sites show where waiters tried to acquire it. Use `--app` to choose an application frame and `--lines` to distinguish waits from different lines of one method. Use `--by-site` to group instances whose longest waits share a printed stack. Read the longest waits and convoys next.

## 3. Options

| Option | What it does |
|---|---|
| `--min D` | Keep waits of at least D (default 0, e.g. 10ms). With a window, compare only the time inside it. A duration crossing the recording's start counts from the start. Time past the recording's end still counts. |
| `--thread GLOB` | only waits by threads matching GLOB (e.g. 'event-loop-*,worker-?') |
| `--idle REGEX` | Name methods that wait for work with comma-separated regular expressions. The report separates parks under those methods and repeated parks on an unheld lock where one thread spends most of the window. By default the patterns cover JDK pools, Netty and logback. Use 'none' to include both groups with contention. |
| `--class GLOB` | Filter by class, for example '*Registry', or copy a lock's printed CLASS@ADDRESS to select that instance. |
| `--by-site` | Group lock instances by the recorded waiter stack. --app and --lines leave this grouping unchanged. |
| `--bucket D\|auto` | Group the window into intervals of D, for example 10s. The default auto divides the window length by 24 and rounds up to a standard width: 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, capped at 1h. The intervals start at the window's start, and the report marks a shorter final interval. If the width makes more than 1,000 intervals, the report uses its smallest multiple that fits and shows the width used. A duration contributes its overlap to each interval. Show each lock's contended wait time after --min, --class and the --idle split. |
| `--app PREFIX` | Choose the innermost method in one of these comma-separated packages or classes, for example 'com.example,org.example'. A prefix matches a whole package or class name and its subpackages or nested classes. By default, use the innermost method outside the JDK. JFR supplies the waiter's stack for each site. |
| `--sites N` | Show N waiter sites per lock in text and HTML (default 4). Combine remaining sites in one row. JSON limits sites with --top, which also ranks the locks. |
| `--lines` | Show source line numbers where JFR recorded them, for example 'com.example.Handler.run:123'. Frames without a recorded line keep their plain names. This applies to waiter sites. |
| `--top N` | Limit ranked tables to N rows (default 15). A shortened table shows how many rows it had before the limit. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | End the window just before TIME. Use the same time formats as --from. |
| `--html FILE` | Also save a self-contained HTML report to FILE. Choose an output file separate from the input recordings. |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | Print reading and analysis times to standard error. |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

Counts and elapsed times come from contended entries (`jdk.JavaMonitorEnter`) and parks with a blocker object (`jdk.ThreadPark`). The JDK 25 `default` template sets a 20 ms threshold for both types. The `profile` template sets a 10 ms threshold for both. The query minimum applies to time inside the selected window. For a monitor, the tool follows recorded hand-offs backwards to find the thread that held it longest during the wait. It separates parks that look like workers waiting for work, by stack or an otherwise unheld lock one thread parks on for most of the recording.

## 5. Limits

A park or a monitor with no usable previous-owner data can show an unknown holder. JFR supplies the waiter's stack. Total wait adds elapsed time across threads, so overlapping waits can put the total above the length of the recording. Several addresses under `MOVED BY THE COLLECTOR` can describe one object. That inference comes from GC timing and the waits still contribute to the total.

## Where next

- [How time buckets are chosen](../USAGE.md#time-buckets)
- [All waits from the waiter’s side](waits.md)
- [Explain one thread’s stall](stalls.md)
- [Shared options and recording windows](../USAGE.md#5-arguments)
- [How locks reaches its answer](../design/locks.md)
