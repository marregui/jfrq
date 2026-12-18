# stalls

![A recorded block gives a duration, nearby stacks support a busy verdict and a long silence can remain unexplained.](../images/jfrq-stalls-evidence.svg)

## In one paragraph

Explain why an event loop or another chosen thread was slow to return to its idle point. `stalls` combines recorded blocking events, JVM pauses and stack samples. Use the verdict to decide whether to inspect a lock, I/O peer, pause or busy code path.

## 1. When to use it

Use this when a thread missed a latency target. An idle point is where that thread waits for its next task, such as an event loop blocked in a network selector.

## 2. Run it and read the answer

<!-- Final-build capture: stalls and stalls-buckets. -->

Find the thread selector with [info](info.md). Read each stall's time, duration and verdict. `[samples]` marks a run of observations. `[silence]` marks a gap in observations explained by other events. A blocking event gives a measured interval. When the holder is unknown, `Seen running meanwhile` lists up to three other threads observed running during the stall. That list gives leads about overlapping activity.

## 3. Options

| Option | What it does |
|---|---|
| `--thread GLOB` | Watch threads whose names match GLOB (required). Run 'jfrq info FILE' to find a thread or family pattern. |
| `--gap D` | Report a delay of at least D between waits for work (default 50ms). With a window, a block crossing its edge contributes only its time inside the window. A duration crossing the recording's start counts from the start. Time past the recording's end still counts. |
| `--bucket D\|auto` | the timeline's resolution (default auto: the window over 24, rounded up to the next of 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, at most 1h). Buckets start at the window's start (--from, else the recording's), the last one cut short by its end and marked so; a width that would make more than 1,000 buckets is widened to the smallest multiple of it that does not, and the report says the width it used. An event that spans buckets counts in each for its part; each stalled thread's stalled time per bucket |
| `--idle REGEX` | comma-separated regexes that mean "idle", each matching a whole 'pkg.Class.method' (so no commas inside one); replaces the defaults (JDK selectors, Netty transports, park, Object.wait). A sleep, wait or park under a frame you name is idle too. Workers waiting for their own queue (thread pools, the AWT event thread) and timer loops waiting out their own timeout stay apart whatever you name; 'none' turns that off too |
| `--app PREFIX` | Choose the innermost method under one of these comma-separated package or class prefixes to name busy work. The default uses the innermost method outside the JDK. |
| `--lines` | name a busy thread's culprit frame with its line number, e.g. 'com.example.Handler.run:123'; a frame with no line number keeps its plain name |
| `--top N` | Limit ranked tables to N rows (default 15). A shortened table shows how many rows it had before the limit. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | answer for the recording up to TIME, not included; the same forms as --from, and a window as it says |
| `--html FILE` | also write a self-contained HTML report (never over a recording read) |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | print how long reading and analysing took, to stderr |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

Thread-pool workers and the AWT event thread can wait for work even when you supply an `--idle` pattern. The timer-loop rule also sets aside repeated waits from one place that use up their own timeouts and occupy most of the thread's life. Use `--idle none` to turn both rules off. See the [idle evidence rules](../design/stalls.md).

`jdk.JavaMonitorEnter`, `jdk.JavaMonitorWait`, `jdk.ThreadPark`, `jdk.ThreadSleep` and file and socket events give recorded blocking intervals. Their JFR thresholds can hide shorter waits, and I/O throttles can drop events. `jdk.GCPhasePause` and safepoint events provide JVM pauses. `jdk.ExecutionSample` and `jdk.NativeMethodSample` provide observed stacks. The report uses the measured spacing of the samples to assess gaps in visibility.

## 5. Limits

A sampler that sees a thread only every few hundred milliseconds can miss a shorter delay with no recorded blocking event. Check `Unseen` and the per-thread `Unseen below` bound even when the report finds zero stalls. A long gap without evidence for a cause can appear as `UNEXPLAINED`. A busy or saturated stretch from a thread never seen idle may reflect ordinary work on a batch thread or a delay on an event loop.

## Where next

- [How time buckets are chosen](../USAGE.md#time-buckets)
- [Find a thread selector](info.md)
- [Follow a held lock](locks.md)
- [Shared options and recording windows](../USAGE.md#5-arguments)
- [How stalls reaches its answer](../design/stalls.md)
