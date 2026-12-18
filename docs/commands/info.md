# info

![Event counts describe the file, the chunk-boundary census includes quiet platform workers, and active settings show what the recorder could omit.](../images/jfrq-info-evidence.svg)

## In one paragraph

The recording span and event counts show what JFR captured. Settings show which events were enabled, and thread events show which families were active or alive. Use these together to choose a thread selector and check whether the file has evidence for your next question.

## 1. When to use it

Use the event counts to check whether the evidence required by another command is present. To investigate a growing thread pool, compare the number of threads alive at the end of comparable windows.

## 2. Run it and read the answer

<!-- Final-build capture: info and info-thread. -->

Read the recording span before comparing counts. In the thread table, `Seen` counts threads named by events. The census gives the number of platform threads alive at each edge, as well as starts and ends between them. Copy the printed family selector for `--thread` and check for a note naming other families it also matches. With that option, the starts section gives the busiest 100 ms and 1 s stretches and the code that started the matching threads.

## 3. Options

| Option | What it does |
|---|---|
| `--thread GLOB` | also say how the matching threads were started: how many, the most in 100 ms and in 1 s, and the code that started them |
| `--top N` | rows per table (default 15); a table cut short says how many rows it has |
| `--from TIME` | answer for the recording from TIME on: +D after its start, -D before its end, HH:MM[:SS] (UTC) or an instant such as 2026-09-22T15:15:00Z; an event that crosses the edge counts for its part inside. Either --from or --to makes the read a window cut at both edges, even one as long as the recording |
| `--to TIME` | answer for the recording up to TIME, not included; the same forms as --from, and a window as it says |
| `--html FILE` | also write a self-contained HTML report (never over a recording read) |
| `--json` | print the answer as one JSON document instead of text: stable field names, units in the names, UTC instants (docs/JSON.md) |
| `--timing` | print how long reading and analysing took, to stderr |
| `--help` | print this help and exit |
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
