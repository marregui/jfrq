# JSON output

![A command prints one JSON document with its schema version, recording bounds, window bounds and fields.](images/jfrq-json.svg)

## In one paragraph

`--json` makes any `jfrq` command print one JSON document on standard output instead of
the text report.

- JSON, text and HTML use the same report data. JSON normally uses `--top N` for ranked
  lists, including sites where the text and HTML use `--sites N`. The health fields below
  identify lists that use `--sites N` in JSON too.
- Ranked lists limited by `--top` normally have a count beside them (`…Found`).
  For `convoys`, the search stops at `--top`. The full count behind `longest` is `waits`.
- `--html` still writes its file.
- Under `jfrq-live`, a question with `--json` after `--` has standard output to itself:
  the snapshot's own lines (`Saved`, `Window`, `Cursor`) go to standard error.
- Both tools write UTF-8 on every platform, text reports included. On Windows the default
  would otherwise be a code page such as cp1252.

## Conventions

- **Schema.** Every document starts with `tool` (`"jfrq"`), `version` (the tool's),
  `schema` (an integer, `1` in 0.2.1 and `2` in 0.3) and `command`. A field may be added without changing
  `schema`; renaming or removing one, or changing what it means, changes `schema`. A fix
  that makes a field measure what this document already says it measures does not change
  `schema`.
- **Units are in the names.** `…Nanos` is a duration or offset in nanoseconds, `bytes` and
  `…Bytes` are bytes, `bytesPerSecond…` is a rate, `share` is a fraction of 1, `ratio` is a
  relative change (`0.5` is +50 %).
- **Instants** are ISO-8601 strings in UTC (`2026-09-25T07:15:34.363375Z`). An event also
  has `offsetNanos`, its distance from the recording's start, which is what the text prints
  as `+13.682s`.
- **Absent is `null`, never 0.** A value the recording cannot give (a threshold that was
  not set, a cadence with no pair of samples, a life count for a virtual thread, a count of
  events of a type the recording did not enable) is `null`.
- **Enumerations** are upper-case names: `verdict` (`BLOCKED_MONITOR`, `PARKED`,
  `OBJECT_WAIT`, `SLEEP`, `BLOCKING_IO`, `BUSY`, `SATURATED`, `GC_PAUSE`, `SAFEPOINT`,
  `UNEXPLAINED`), `evidence` (`EVENT`, `SAMPLES`, `SILENCE`), `sight` (`CLEAR`,
  `NATIVE_SAMPLER`, `JAVA_SAMPLER`, `OWN_ABSENCE`), lock `kind` (`MONITOR_ENTER`, `PARK`),
  waits `kind` (`WAIT`, `PARK`), finding `kind` (`OUT_OF_MEMORY`, `EVACUATION_FAILED`, `FULL_GC`, `GC_TIME_OVER_GOAL`,
  `PAUSE_OVER_TARGET`, `LATE_WAKEUP`, `HUMONGOUS_ALLOCATION`, `METASPACE_GC`, `SYSTEM_GC`), trend `unit`
  (`BYTES`, `COUNT`, `FRACTION`).
- **A stack** is `{"frames": [...], "culprit": ..., "truncated": ...}`: the innermost
  frames as a stack trace prints them (twelve at most; six for a lock site, the depth sites
  are grouped at), the innermost frame outside the JDK as `package.Class.method` (named even
  when it lies below the frames kept; `null` when every frame is the JDK's), and whether
  frames were left out. A lambda is named without the address the JVM gave its class
  (`Handler$$Lambda.run`), so the same code has the same name in every run; so is a hidden
  class wherever a class is named (`Pattern$$Lambda`, `LambdaForm$MH`). A stall with no stack (a pause, an unexplained gap) has
  `"stack": null`.

## Setting changes

A report includes change fields when a setting takes more than one applicable value in the window. An entry has a raw JFR `value` string or `null` and an `atOffsetNanos` measured from the start of the file. A `null` value marks the setting as unknown from that point. On joined recordings, one JVM run’s setting does not stand in for another run that did not record it. The starting entry is placed at the start of the window or where the event was first enabled, whichever is later. Period, threshold and throttle histories only include values in force while the event was enabled. A change at the exclusive end is outside the window. The grouped change fields are JSON objects keyed by event type, each holding an array of entries. Info groups its entries by event row and adds the `setting` name to each entry.

## Outside the header span

Waits, locks, I/O and stalls include an `outsideSpan` object.

| Field | Meaning |
|---|---|
| `beforeStart` | Number of counted intervals with time before the header start. |
| `beforeStartNanos` | Counted time before the header start, in nanoseconds. |
| `pastEnd` | Number of counted intervals with time past the header end. |
| `pastEndNanos` | Counted time past the header end, in nanoseconds. |

All four fields are zero for an explicit window or a whole read without counted
time outside the header span. See [Recording windows](USAGE.md#recording-windows)
for which durations are counted. The `recording` and `window` objects keep their original bounds.

## Bucketed series

A ranked row can include a `series` object for its [time buckets](USAGE.md#time-buckets).

| Field | Meaning |
|---|---|
| `bucketNanos` | Width used for each uncut bucket. |
| `startOffsetNanos` | Start of the first bucket, measured from the recording's start. |
| `values[]` | One value per bucket, in order. Units depend on the command. |
| `lastPartial` | Whether the window ends before the last bucket's full width. |

## Every document

| Field | |
|---|---|
| `recording.file`, `recording.path` | the file name, and the path as given, which tells a baseline and a current recording of one name apart |
| `recording.start`, `recording.end` | the data span, from the chunk headers |
| `recording.durationNanos` | its length |
| `recording.chunks` | how many chunks |
| `recording.warnings` | problems with the file itself (truncated, joined), and events that could not be read or that the command failed on, whose figures may then miss all or part of them |
| `window.start`, `window.end` | the analysed span, with its end excluded. With no window options this has the same bounds as `recording`. |
| `window.startOffsetNanos`, `window.endOffsetNanos` | the two window bounds measured from `recording.start` |
| `window.durationNanos` | the analysed span's length |

## `info`

| Field | |
|---|---|
| `threadsSeen` | threads that are the thread of some event |
| `threadsAlive.atStart`, `.started`, `.ended`, `.atEnd` | the census of platform threads; alive at start plus started minus ended is alive at end |
| `settingsKnown` | whether the file carries its settings (`jdk.ActiveSetting`) |
| `thresholded`, `throttled` | the event types whose threshold suppresses something, and the throttled ones |
| `eventTypesFound`, `threadFamiliesFound` | Event types and thread families before the `--top` limit. |
| `eventTypes[]` | `type`, `count`, `enabled`, `thresholdNanos`, `period` (as recorded, e.g. `"10 ms"`, `"everyChunk"`), `periodNanos`, `throttle` |
| `eventTypes[].changes[]` | For settings that changed in the window, each distinct value as `setting`, `atOffsetNanos`, `value`. The scalar fields describe the last applicable values, with `null` when the setting is unknown there. |
| `threadFamilies[]` | `family` (`pool-N-thread-N`), `glob` (a `--thread` value that matches every thread of the family; a family of one gets its name escaped, which matches only it, while a wildcard can also reach another family's thread: `Netty-worker-*` matches `Netty-worker-main`), `threads`, `seen`, `virtual` (how many are virtual threads: no census covers them, so their life counts are `null`), `aliveAtStart`, `started`, `ended`, `aliveAtEnd`, `attached` (how many native code attached to the JVM, whose starts carry no stack and no parent thread; `null` when the starts do not say), `cpuShare` (the family's share of the JVM's CPUs across the window, from `jdk.ThreadCPULoad`, without the readings `threadCpu.readingsLeftOut` counts; `null` when the recording has no readings or the family is outside them. The JVM's CPUs are its active processor count: the machine's, unless `-XX:ActiveProcessorCount`, a container limit or a CPU affinity mask sets fewer), `example`, `alsoMatches` (other family selectors this row’s glob also matches) |
| `threadCpu` | `share` (every Java thread's, the same rule), `readings` (the readings counted), `readingsLeftOut` (two kinds, the VM's own `main` excepted. First, a reading whose stretch is not in the file: its thread has no start and no earlier reading in the file, and either the reading is at the first evaluation of a thread alive before the recording, or the recording has no `jdk.ThreadStart`. Second, the readings of a thread native code attached, up to and including its first below one core: they hold CPU the native thread used before the attach); `null` values without readings |
| `starts` | `null` without `--thread`; with it: `glob`, `threads`, `starts`, `attached`, `first`, `firstOffsetNanos`, `last`, `lastOffsetNanos`, `peaks[]` (`windowNanos` of 100 ms and of 1 s, the most starts `count` in one window of that width, and when the first such window began: `start`, `offsetNanos`), `creatorsFound`, `creators[]` (`site`: the innermost frame outside the JDK in the starting thread's stack, or `<attached from native code>`, or `(no stack)`; `starts`, `share`, `parents`: the threads that started them; `stack`, from the site down) |

## `stalls`

| Field | |
|---|---|
| `gapNanos` | the stall threshold applied |
| `samplingPeriodNanos.java`, `.native` | the sampler periods |
| `samplingPeriodChanges` | Changed sampler periods by event type. |
| `thresholdNanos` | per blocking event type |
| `thresholdChanges` | Changed thresholds by event type. |
| `threadsMatched` | threads the filter matched that had something to judge |
| `unseenHeadline` | the `Unseen` line: how short an unexplained stall these threads cannot show, and on how many; `null` when every thread's view is clear |
| `unseen[]` | the sentences the text report closes with, under `UNSEEN`: what the recording cannot show on these threads, why, and the setting that would help |
| `warnings[]` | the `WARNING` lines |
| `byVerdict[]` | `verdict`, `stalls`, `stalledNanos`, `worstNanos`, largest total first |
| `threadsWithStalls`, `threadsWithoutStalls` | the counts behind `threads` |
| `threads[].series` | stalled time per bucket in nanoseconds |
| `threads[]` | the threads that stalled, most stalled first: `thread`, `threadId`, `virtual`, `samples`, `javaCadenceNanos`, `nativeCadenceNanos`, `sight`, `unseenBelowNanos` (the shortest unexplained stall the samples can show; one longer than the recording means none, which the text prints as a dash), `stalls`, `stalledNanos`, `worstNanos` |
| `stallsFound`, `stalls[]` | the explained stalls, longest first: `thread`, `start`, `offsetNanos`, `durationNanos`, `verdict`, `evidence`, `detail`, `samples`, `holder`, `stack`, `meanwhile` |
| `stalls[].holder` | whether the stall waited on a lock and whether the recording names who held it: `NOT_A_LOCK` (a sleep, an `Object.wait`, blocking I/O, a park on no object, a run of samples, a pause), `UNRECORDED` (a park on an object, or a monitor enter with no recorded owner; only these carry `meanwhile`), `KNOWN` (a monitor enter whose holder the recording names) |
| `stalls[].meanwhile[]` | for a park on a lock, or a monitor enter whose holder is unknown, up to three other threads the sampler saw running during it, a correlation and not a holder; empty otherwise: `thread`, `javaSamples`, `nativeSamples` (samples inside the stall that are not idle), `frame` (the innermost frame most of them had), `frameSamples` (how many had it), `site` (the site under `--app`, `null` without it) |
| `unexplainedFound`, `unexplained[]` | the unexplained gaps, the same shape |
| `pausesFound`, `pauses[]` | JVM-wide pauses at least the gap long: `start`, `offsetNanos`, `durationNanos`, `kind` (`GC`, `SAFEPOINT`), `detail` |

## `locks`

| Field | |
|---|---|
| `thresholdNanos` | for `jdk.JavaMonitorEnter` and `jdk.ThreadPark` |
| `thresholdChanges` | Changed thresholds by event type. |
| `noContention` | the sentence the text prints when every wait was a worker waiting for work, else `null` |
| `siteKey` | The rule that names per-lock waiting sites, including line numbers when selected. |
| `blockedNanos`, `waits`, `clippedWaits` | the totals, and the waits cut to the recording's span |
| `movedNanos` | the part of `blockedNanos` on `movedByCollector` |
| `movedByCollector[]` | one thread's waits from one place over addresses that changed only at GC pauses, probably one object the collector moved (counted in the totals, not set aside): `thread`, `threadId`, `class`, `locks` (the addresses), `waits`, `totalNanos`, `chanceLog10` (the odds, as a power of ten, that chance put a pause in every change), `stack` (the longest wait's) |
| `locksFound`, `sitesFound`, `threadsFound` | how many rows `locks`/`sites` and `threads` had before `--top` |
| `locks[]` | without `--by-site`: `lock`, `class`, `kind`, `totalNanos`, `waits`, `maxNanos`, `waiters`, `heldBy`, `stack` (the longest wait's), and `sitesFound` and `sites[]` for this lock's waiting sites. Each site has `site`, `totalNanos` and `waits`. Sites are ranked by wait time in the window and capped at `--top`. |
| `sites[]` | with `--by-site`, instead of `locks`: `kind`, `totalNanos`, `waits`, `maxNanos`, `locks` (the instances), `waiters`, `heldBy`, `stack` |
| `locks[].series`, `sites[].series` | contended wait time per bucket in nanoseconds, after the filters and idle split. A `--by-site` row sums the locks whose longest waits share its printed stack. |
| `threads[]` | `thread`, `threadId`, `virtual`, `totalNanos`, `waits`, `maxNanos`, `share` |
| `convoys[]` | each an array of waits, outermost first: `waiter`, `start`, `offsetNanos`, `durationNanos`, `lock`, `heldBy`, `handedOnThrough` |
| `waitingForWork` | `threads`, `parks`, `totalNanos`, `byShape` (locks recognised by shape rather than name), `queuesFound`, `queues[]` shaped like `locks[]` |
| `longest[]` | the longest waits, shaped like a convoy link with a `stack` |

## `health`

| Field | |
|---|---|
| `warnings[]` | what makes a figure in the document wrong: a JVM CPU total (`jdk.CPULoad`) from a JVM with JDK-8326446 (Apple silicon, before 17.0.13, 21.0.4, 22.0.2 and 23), which writes it at 3/125 of the truth; otherwise one below what its own Java threads used, on a recording made on macOS, where the two divide by the same count |
| `findings[]` | most serious first: `kind`, `count`, `first`, `firstOffsetNanos`, `last`, `lastOffsetNanos` (all `null` for `GC_TIME_OVER_GOAL`, which is about the whole window), `text` |
| `gc` | `null` counts when `jdk.GarbageCollection` (or, for `oldCycles`, `jdk.OldGarbageCollection`) was not recorded; `collections`, `byCollector` and `byCause` (objects, most first; a G1 concurrent cycle, `G1Old`, is in `byCollector` but not in `byCause`), `oldCycles`, `pauseNanos`, `pauseShare`, `longestPauseNanos`, `gcTimeRatio`, `pauseTargetNanos`, `maxHeapBytes` |
| `trends[]` | `series` (`Heap after GC`, `Resident set`, `Live threads`, `JVM CPU`, `Machine CPU`; one the recording has no events for is left out), `unit`, `points`, `start`, `end`, `min`, `max`, `mean`, `floorFirstThird`, `floorLastThird` (the lowest value in each; `null` under three points) |
| `threadsStarted`, `threadsPeak` | threads started in the window, and the most alive at once since the JVM started |
| `threadCpu` | as in `info`: the Java threads' share of the JVM's CPUs from their own readings |
| `nativeMemory[]`, `nativeMemoryCategories` | NMT's committed memory (`jdk.NativeMemoryUsage`, only with `-XX:NativeMemoryTracking`), shaped like `trends[]`: `Total` first, then the categories, largest at the end of the window first, `--top` of them; and how many categories there were. Empty without NMT |
| `throwables` | `created` (exact, between the first and last `jdk.ExceptionStatistics`), `createdNanos` (that stretch), `perSecond`, `events` (`jdk.JavaExceptionThrow`; `null`, as are `classesFound` and `sitesFound`, when it was off), `throttle`, `enableWith` (when the settings show `jdk.JavaExceptionThrow` was off, the setting that turns it on: `jdk.JavaExceptionThrow#enabled=true`; otherwise `null`), `errors` (`jdk.JavaErrorThrow` per class), `classesFound`, `byClass[]` (`class`, `events`, `share`, `perSecond` (over the whole window), `first`, `firstOffsetNanos`, `medianOffsetNanos`, `last`, `lastOffsetNanos` (when the class's first, median and last were created: a start-up burst has its median near its first, a steady rate near the middle of the window), `message`: one example), `sitesFound`, `bySite[]` (`site`, `class`, `events`, `share`, `stack`: from below the throwable's own construction) |
| `throwables.throttleChanges` | Changed throttle values for `jdk.JavaExceptionThrow`. `throwables.throttle` is the last throttle that sampled events while enabled, or `null` when none applied. |
| `humongous` | `regionBytes`, `thresholdBytes` (half a G1 region, both fields `null` when the region size is unknown), `events` (all recorded outside-TLAB events in the window, including objects below the threshold), `enableWith`, `note`, `sitesFound`, `sites[]` (`site`, `bytes`, `count`, `stack`), ranked by bytes and limited by `--sites`. |
| `vmOperations` | `events`, `operationsFound`, `threshold`, `note`, `byOperation[]` (`operation`, `count`, `totalNanos`, `longestNanos`, `atSafepoint`: number that ran at a safepoint), ranked by total time and limited by `--top`. |
| `throwablePaths` | `null` without `--throwable`. Otherwise `glob`, `classesFound` and `classes[]` (`class`, `events`, `pathsFound`, `paths[]` with `site`, `events` and `stack`). Paths are ranked by event count and limited per class by `--sites`. |
| `heapAfterGc` | `null` when collection or heap-summary coverage is unknown. A collection event or `jdk.GarbageCollection` enabled throughout the window establishes collection coverage. An After GC summary or `jdk.GCHeapSummary` enabled anywhere in the window establishes heap-summary coverage. With both sources available, the array holds one row per collection (`gcId`, `atOffsetNanos`, `usedBytes`). A collection whose summary is outside the window still has a row with `usedBytes: null`. Its offset is the end of the collection. |

Given several recordings, the document has no `recording`; it has `reports[]` instead, one
per recording in the order given, each with its `recording` and `window` objects and the health fields above.

## `hot`

| Field | |
|---|---|
| `event` | The sampled event type, `jdk.ExecutionSample` by default or `jdk.NativeMethodSample` with `--native`. |
| `samples` | Recorded events of that type in the window from matching threads. |
| `siteKey` | how a site is chosen, in words |
| `bucketNanos`, `buckets[]`, `bucketTotals[]` | the width used, the start of each bucket in UTC, and the samples across all families per bucket. The first bucket begins at the window start. |
| `familiesFound`, `leavesFound` | how many rows each list had before `--top` |
| `families[]` | `family` (a `--thread` selector), `alsoMatches` (other family selectors it also matches), `threads`, `samples`, `share`, `sitesFound`, `sites[]` (`frame`, `samples`, `belowFound`, `below[]` (`frame`, `samples`)), `timeline[]` (samples per bucket, aligned with `buckets[]`) |
| `families[].series` | sample count per bucket, the same values as the row's `timeline[]` |
| `leaves[]` | `frame`, `samples`: the innermost frame of every sample |

The grid also covers time before the first sample. Two recordings with different window
starts can have different bucket boundaries even when they use the same width.

`below[]` names the outermost frame outside the JDK under the site, else the frame the site called, else
`(the site itself)`. Every list is cut to `--top`. As in `procs`, a one-thread family uses its escaped thread name. A family with several threads uses a glob.

## `procs`

| Field | |
|---|---|
| `processStarts`, `perMinute` | recorded `jdk.ProcessStart` events in the window from matching threads, and that count per minute of the selected span |
| `siteKey` | how a site is chosen, in words |
| `commandsFound`, `familiesFound` | how many rows each list had before `--top` |
| `commands[]` | `command` (the basename of the command line's first word, `(empty)` when it has none), `starts`, `perMinute`, `example` (the earliest command line under that name, whole), `familiesFound`, `families[]` (`family`: a `--thread` selector, `starts`), `sitesFound`, `sites[]` (`frame`, `starts`) |
| `families[]` | `family` (a `--thread` selector), `alsoMatches` (other family selectors it also matches), `threads` (how many of its threads started a process), `starts`, `perMinute`, `commandsFound`, `commands[]` (`command`, `starts`) |

Every list is cut to `--top`.

## `waits`

| Field | |
|---|---|
| `thresholdNanos` | `jdk.JavaMonitorWait` and `jdk.ThreadPark`: waits shorter than these are not in the file; `null` when the recording has no settings for one |
| `thresholdChanges` | Changed thresholds by event type. |
| `siteKey` | how a site is chosen, in words |
| `minNanos` | the `--min` threshold applied after clipping a wait to the window. Defaults to 0. |
| `totalNanos`, `waits` | the time and count of the retained waits, each counted for the part inside the window |
| `clippedWaits` | how many retained waits crossed a window boundary |
| `classesFound` | how many classes there were before `--top` |
| `classes[].series` | wait time per bucket in nanoseconds |
| `classes[]` | `kind` (`WAIT` for `jdk.JavaMonitorWait`, `PARK` for `jdk.ThreadPark`), `class` (the monitor's or the blocker's JVM class name, `(no blocker object)` for a park without one), `totalNanos`, `waits`, `maxNanos`, `sitesFound`, `sites[]` (`frame`, `totalNanos`, `waits`, `maxNanos`, `belowFound`, `below[]` (`frame`, `totalNanos`, `waits`)) |

`below[]` is chosen as in `hot`. Every list is cut to `--top`.

## `alloc`

| Field | |
|---|---|
| `warnings[]` | what to know before trusting the estimate |
| `source`, `samples`, `events` | the event the estimate rests on, and how much of it: `samples` are the events kept, without the first sample of each thread not seen starting in the recording |
| `estimatedBytes`, `bytesPerSecond` | the estimate |
| `counted` | whether the JVM's own per-thread counters were in the file; when they were: `countedBytes`, `countedThreads`, `estimatedOnCountedThreads`, `estimateError`, over the threads with a counter; `estimatedOnCountedThreads` is their estimate over the stretch each counter covers, from its first reading (or the thread's start) to its last, so the two compare like for like. A `threads[]` row's `countedBytes` is `null` unless that stretch holds 95 % of the row's `bytes` |
| `countedNote` | present with `--class` when `counted` is false. Per-thread counters include every class, so there is no count for a class-filtered estimate. |
| `threadsFound`, `classesFound`, `packagesFound`, `sitesFound` | how many rows each list had before `--top` |
| `threads[]` | `thread`, `bytes`, `countedBytes`, `bytesPerSecond`, `share`, `samples`, `virtualBytes` (of `bytes`, those from samples taken on virtual threads, each weighed by its carrier's allocation, so that part of the row can be far from its own code's; 0 for TLAB events, which carry no carrier history), `topClasses[]` (`class`, `bytes`) |
| `classes[]` | `class` (the JVM name, `[B` for `byte[]`), `bytes`, `bytesPerSecond`, `share`, `samples`, `virtualBytes` |
| `siteKey`, `packages[]`, `sites[]` | how sites are keyed, the package roots seen (`package`, `share`), and `site`, `bytes`, `bytesPerSecond`, `share`, `samples`, `virtualBytes`, `stacks`, `stack` |

With `--baseline`, `recording` is the current file and the document instead has
`baseline` (its own `recording` and `window` objects and the estimate fields above), `current` (the
estimate fields), and `change`, `threads[]`, `classes[]` and `sites[]`
(each with its `…Found` count), each row with `bytesPerSecondBefore`, `bytesPerSecondAfter`, `bytesPerSecondChange` and
`ratio` (`null` when the baseline had nothing), plus `samplesBefore` and `samplesAfter`
where they apply: a change of several hundred percent resting on a handful of samples is
within sampling error.

## `io`

| Field | Meaning |
|---|---|
| `thresholdNanos`, `throttles` | The recording's threshold in nanoseconds and throttle setting for each I/O event type. |
| `thresholdChanges`, `throttleChanges` | Changes in the [event settings](#setting-changes) inside the window. |
| `siteKey`, `minNanos` | The site naming rule and the minimum duration applied after clipping. |
| `eventsRead`, `operations`, `clippedOperations` | Events read in the window, operations retained after filters, and how many of those crossed a window edge. |
| `kinds[]` | `kind` (`FILE_READ`, `FILE_WRITE`, `SOCKET_READ` or `SOCKET_WRITE`), `eventType`, `sampled` (whether a throttle applied in the window), `totalNanos`, `operations`, `bytes`, `targetsFound` and `targets[]`. |
| `kinds[].targets[]` | `target`, `totalNanos`, `operations`, `bytes`, `maxNanos`, `familiesFound`, `families[]` (`family`, `operations`), `sitesFound` and `sites[]`. |
| `kinds[].targets[].series` | Elapsed time in nanoseconds in each [bucket](#bucketed-series), summed from the part of each retained operation inside that bucket. |
| `familiesFound`, `families[]` | Thread families across all kinds. Each row has `family` (a thread selector), `threads`, `totalNanos`, `operations`, `bytes` and `alsoMatches`. |
| `sitesFound`, `sites[]` | Sites across all kinds, or under a particular target. Each row has `frame`, `totalNanos`, `operations` and `bytes`. |

`--top` limits the ranked lists. A clipped operation contributes its recorded bytes in full.

## `timeline`

| Field | Meaning |
|---|---|
| `bucketNanos`, `lastPartial` | Width used and whether the final bucket is shorter. |
| `buckets[]` | Each row has `start` (a UTC instant), `offsetNanos` (from the recording start), `durationNanos` and `lastPartial`. |
| `cpuSamples`, `gcPauseNanos`, `allocationBytes`, `lockWaitNanos` | The four series. Each has a `values` array of numbers or `null` and a parallel `partial` array of booleans. Both arrays follow `buckets[]`. `total` is the sum of available values, or `null` when none are available. `totalPartial` says whether the series has partial evidence or estimated GC placement. |
| `gcPauseJvmWide` | Whether the GC column covers the whole JVM while `--thread` filters the other columns. |
| `notes[]` | Explanations of partial event coverage or estimated GC pause placement. |

Allocation apportions the estimate from the whole selected window across the buckets. See [the timeline command](commands/timeline.md) for each column's evidence.


## Where next

- [Choose the output format](USAGE.md#4-output)
- [Resolve time windows](USAGE.md#recording-windows)
- [Run a JSON question on a live snapshot](LIVE.md#1-the-loop)
