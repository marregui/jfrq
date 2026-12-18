# info

![Event counts describe the file, the chunk-boundary census includes quiet platform workers, and active settings show what the recorder could omit.](../images/jfrq-info-evidence.svg)

## In one paragraph

The recording span and event counts show what JFR captured. Settings show which events were enabled, and thread events show which families were active or alive. Use these together to choose a thread selector and check whether the file has evidence for your next question.

## 1. When to use it

Use the event counts to check whether the evidence required by another command is present. To investigate a growing thread pool, compare the number of threads alive at the end of comparable windows.

## 2. Run it and read the answer

Open your recording as `my.jfr`, then use the selector printed for the threads you want to inspect.

```sh
jfrq info my.jfr
jfrq info my.jfr --thread 'event-loop-*-*'
```

<!-- Final-build capture: info and info-thread. -->

Read the recording span before comparing counts. In the thread table, `Seen` counts threads named by events. The census gives the number of platform threads alive at each edge, as well as starts and ends between them. Copy the printed family selector for `--thread` and check for a note naming other families it also matches. With that option, the starts section gives the busiest 100 ms and 1 s stretches and the code that started the matching threads.

## 3. Options

| Option | What it does |
|---|---|
| `--thread GLOB` | For matching threads, show how many started, the busiest 100 ms and 1 s stretches, and the code that started them. Show recorded native attaches separately. |
| `--top N` | Limit ranked tables to N rows (default 15). A shortened table shows how many rows it had before the limit. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | End the window just before TIME. Use the same time formats as --from. |
| `--html FILE` | Also save a self-contained HTML report to FILE. Choose an output file separate from the input recordings. |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | Print reading and analysis times to standard error. |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

Event counts are exact for the events in the selected span. `jdk.ActiveSetting` supplies thresholds, which can hide short events, and throttles, which limit the rate of recorded events. The census uses `jdk.ThreadAllocationStatistics` batches, `jdk.ThreadStart` and `jdk.ThreadEnd`. A start with no parent thread or stack is evidence of a thread attached from native code. CPU shares use periodic `jdk.ThreadCPULoad` readings weighted by the intervals they cover. See [CPU readings and their limits](../design/info.md).

## 5. Limits

When a joined run did not record a setting, info leaves it unknown for that run. It does not borrow a value from a neighbouring run. Counts still show the events present. Where a setting changes to an unknown value, text marks it as unknown and [JSON schema 2](../JSON.md#setting-changes) uses `null`.

A worker parked throughout the window can appear in the census even if no activity event names it. Dashes in the census columns mean the evidence is missing. This includes virtual threads, which the platform-thread census cannot count.

## Where next

- [Java CPU samples](hot.md)
- [Thread stalls](stalls.md)
- [Shared options and recording windows](../USAGE.md#5-arguments)
- [How info reaches its answer](../design/info.md)
