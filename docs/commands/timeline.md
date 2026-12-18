# timeline

![Equal-width buckets begin at the selected window start. A sample on a bucket edge goes into the next bucket, a wait spans several buckets, and the final bucket is shorter.](../images/jfrq-timeline-evidence.svg)

## In one paragraph

When did the recorded activity occur? See when recorded Java execution, garbage collection pauses, allocation and lock waits occurred on the same time axis. Each row summarises one time interval, called a bucket. Find where a change begins, then use the offset from the file's start to focus the relevant command on that stretch.

## 1. When to use it

Use `timeline` to decide which part of a recording needs a closer look. A rise in lock wait next to a GC pause gives two leads to investigate in that window. Both series describe what JFR captured, so their timing alone cannot establish cause.

## 2. Run it and read the answer

Make `demo-lock.jfr` with the [lock scenario in the tutorial](../TUTORIAL.md). Use
a five-second window and two-second buckets to see activity on the server's event threads.

```sh
jfrq timeline demo-lock.jfr --from +2s --to +7s --bucket 2s --thread 'event-loop-*'
```

```text
Recording  demo-lock.jfr  15.3 s  starting 2026-12-18T09:11:48.194149Z
Window     +2.000s 09:11:50.194Z to +7.000s 09:11:55.194Z, 5.00 s of 15.3 s
Sampling   ExecutionSample 10.0 ms
Allocation ObjectAllocationSample 1000/s, ObjectAllocationInNewTLAB off
Locks      JavaMonitorEnter 1.00 ms, ThreadPark 1.00 ms
GC pause   JVM-wide: a collection stops every thread, so --thread does not select it

TIMELINE (per 2.00 s from the window's start, UTC)
  From                             CPU samples  GC pause  Allocation  Lock wait
  +2.000s 09:11:50.194Z                     11      0 ns         0 B     911 ms
  +4.000s 09:11:52.194Z                      3      0 ns         0 B     922 ms
  +6.000s 09:11:54.194Z (partial)            2      0 ns         0 B     298 ms
  Total                                     16      0 ns         0 B     2.13 s
```

Read the bucket offset and duration first. Then compare the Java sample count, GC pause time, allocation estimate and lock-wait time across rows. In this run, the final row covers one second and is marked partial. That row has 298 ms of lock wait, and the five-second window has 2.13 s in total. If a column is unavailable, check the event settings with `info` before treating a quiet span as an absence of activity.

## 3. Options

| Option | What it does |
|---|---|
| `--bucket D\|auto` | Group the window into intervals of D, for example 10s. The default auto divides the window length by 24 and rounds up to a standard width: 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, capped at 1h. The intervals start at the window's start, and the report marks a shorter final interval. If the width makes more than 1,000 intervals, the report uses its smallest multiple that fits and shows the width used. A duration contributes its overlap to each interval. Show one row per interval. |
| `--thread GLOB` | Keep the CPU samples, allocation and lock waits of threads matching GLOB. A GC pause stops every thread, so the GC column stays JVM-wide and says so. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | End the window just before TIME. Use the same time formats as --from. |
| `--html FILE` | Also save a self-contained HTML report to FILE. Choose an output file separate from the input recordings. |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | Print reading and analysis times to standard error. |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

| Column | Evidence |
|---|---|
| Java samples | Count of `jdk.ExecutionSample` observations. The sampler sees Java code at intervals. |
| GC pause | JVM-wide pause time from GC events, using the same evidence as [health](health.md). |
| Allocation | Estimated bytes from [alloc](alloc.md), split into buckets after estimating once over the whole selected window. The buckets add up to that window's estimate. Running `alloc` separately on one bucket can drop a different first sample. |
| Lock wait | Time spent in contended monitor enters and qualifying parks, as in [locks](locks.md). Several threads can wait at once, so their total can exceed the bucket width. |

A point event goes in the bucket containing its timestamp. A point on a bucket edge goes in the later bucket. Durations split across overlapping buckets, clipped to the window. A bucket with an enabled event and no matching evidence has a zero. A bucket with no available source for a column has no value, which is `null` in JSON. A tilde marks a figure with incomplete evidence or estimated GC pause placement. The report explains the mark. Partial event coverage is marked separately from a short final bucket.

## 5. Limits

A longer bucket can hide a short spike. A shorter one can leave many empty cells when the sampler visits infrequently. Good candidate windows still need their own evidence check. The allocation column estimates bytes allocated during the window. Use the post-GC readings in `health` to see how much heap remained after a collection.

## Where next

- [Inspect Java execution samples](hot.md)
- [Find allocation sites](alloc.md)
- [Inspect GC and post-GC heap](health.md)
- [Trace a long lock wait](locks.md)
- [Timeline JSON fields](../JSON.md#timeline)
