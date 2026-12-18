# waits

![A monitor wait and a park are grouped separately, and a wait crossing the selected boundary contributes only its overlap.](../images/jfrq-waits-evidence.svg)

## In one paragraph

Find what threads waited on and where the wait began. An `Object.wait` waits for notification on a monitor. A park suspends a thread, often until another thread makes work available. The report groups waits by the object they used and the method that called the wait.

## 1. When to use it

Start from the waiting thread when you want to locate a notification wait or park in its own code. For lock holders and convoys, go to [locks](locks.md).

## 2. Run it and read the answer

<!-- Final-build capture: waits and waits-buckets. -->

Start with total wait time by class. Follow a class down to its call sites and the methods below them, using the same rule as [hot](hot.md). The text and HTML tables list three methods below each site and sum the rest. Use a thread selector to focus on one workload, or a class selector to follow one kind of blocker.

## 3. Options

| Option | What it does |
|---|---|
| `--thread GLOB` | only waits by threads matching GLOB (e.g. 'AWT-EventQueue-*') |
| `--class GLOB` | only waits on these classes: the monitor's class for a wait, the blocker's for a park (e.g. '*QueueFlusher,*ReentrantLock*'); a park with no blocker is '(no blocker object)' |
| `--app PREFIX` | name each site by the innermost frame under one of these comma-separated class or package prefixes, e.g. 'com.example,org.example', instead of the innermost frame outside the JDK; a prefix ends at a '.' or '$', so 'io.nett' is not 'io.netty' and 'com.x.Handler' covers 'com.x.Handler$Inner'; under each site, the code below it as hot splits it. A wait that began before the recording counts from its start, and one that runs past its end counts whole |
| `--sites N` | sites listed per class (default 4); the rest are summed on one line. --top ranks the classes; --json lists --top sites |
| `--min D` | ignore waits shorter than D (default 0; e.g. 10ms); a wait that began before the recording counts from its start, and one that runs past its end counts whole |
| `--bucket D\|auto` | the timeline's resolution (default auto: the window over 24, rounded up to the next of 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, at most 1h). Buckets start at the window's start (--from, else the recording's), the last one cut short by its end and marked so; a width that would make more than 1,000 buckets is widened to the smallest multiple of it that does not, and the report says the width it used. An event that spans buckets counts in each for its part; each class's wait time per bucket |
| `--lines` | name each frame a site is named by with its line number, e.g. 'com.example.Handler.run:123'; a frame with no line number (native, hidden) keeps its plain name; the code below a site too |
| `--top N` | rows per table (default 15); a table cut short says how many rows it has |
| `--from TIME` | answer for the recording from TIME on: +D after its start, -D before its end, HH:MM[:SS] (UTC) or an instant such as 2026-09-22T15:15:00Z; an event that crosses the edge counts for its part inside. Either --from or --to makes the read a window cut at both edges, even one as long as the recording |
| `--to TIME` | answer for the recording up to TIME, not included; the same forms as --from, and a window as it says |
| `--html FILE` | also write a self-contained HTML report (never over a recording read) |
| `--json` | print the answer as one JSON document instead of text: stable field names, units in the names, UTC instants (docs/JSON.md) |
| `--timing` | print how long reading and analysing took, to stderr |
| `--help` | print this help and exit |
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
