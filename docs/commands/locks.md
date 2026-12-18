# locks

![A waiter’s previous owner can be a brief intermediary, while an earlier hand-off reveals the thread that held the monitor for most of the wait.](../images/jfrq-locks-evidence.svg)

## In one paragraph

Find who waited to acquire a lock and which thread held it. A convoy is a chain in which one holder is itself waiting for another lock. Read the holder and waiting code together to decide which critical section to inspect.

## 1. When to use it

Use this to investigate a long contended acquisition or many short waits accumulating on the same lock. For time spent waiting on notifications, use [waits](waits.md).

## 2. Run it and read the answer

<!-- Final-build capture: locks and locks-buckets. -->

Start with the locks ranked by total wait time. A lock's sites show where waiters tried to acquire it. Use `--app` to choose an application frame and `--lines` to distinguish waits from different lines of one method. Use `--by-site` to group instances whose longest waits share a printed stack. Read the longest waits and convoys next.

## 3. Options

| Option | What it does |
|---|---|
| `--min D` | Keep waits of at least D (default 0, e.g. 10ms). With a window, compare only the time inside it. A duration crossing the recording's start counts from the start. Time past the recording's end still counts. |
| `--thread GLOB` | only waits by threads matching GLOB (e.g. 'event-loop-*,worker-?') |
| `--idle REGEX` | comma-separated regexes naming the frame of a pool waiting for work; those parks are reported apart from contention, as is any lock one thread sits on for most of the recording with nobody holding it. 'none' reports every park as contention (default: the JDK pools, Netty, logback) |
| `--class GLOB` | Filter by class, for example '*Registry', or copy a lock's printed CLASS@ADDRESS to select that instance. |
| `--by-site` | Group lock instances by the recorded waiter stack. --app and --lines leave this grouping unchanged. |
| `--bucket D\|auto` | the timeline's resolution (default auto: the window over 24, rounded up to the next of 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, at most 1h). Buckets start at the window's start (--from, else the recording's), the last one cut short by its end and marked so; a width that would make more than 1,000 buckets is widened to the smallest multiple of it that does not, and the report says the width it used. An event that spans buckets counts in each for its part; each lock's contended wait per bucket, after --min, --class and the --idle split |
| `--app PREFIX` | name each site by the innermost frame under one of these comma-separated class or package prefixes, e.g. 'com.example,org.example', instead of the innermost frame outside the JDK; a prefix ends at a '.' or '$', so 'io.nett' is not 'io.netty' and 'com.x.Handler' covers 'com.x.Handler$Inner', in the sites each lock was waited for from. Where the holder held it from is not listed: JFR records no holder stack |
| `--sites N` | Show N waiter sites per lock in text and HTML (default 4). Combine remaining sites in one row. JSON limits sites with --top, which also ranks the locks. |
| `--lines` | name each frame a site is named by with its line number, e.g. 'com.example.Handler.run:123'; a frame with no line number (native, hidden) keeps its plain name, in the sites each lock was waited for from |
| `--top N` | Limit ranked tables to N rows (default 15). A shortened table shows how many rows it had before the limit. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | answer for the recording up to TIME, not included; the same forms as --from, and a window as it says |
| `--html FILE` | also write a self-contained HTML report (never over a recording read) |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | print how long reading and analysing took, to stderr |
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
