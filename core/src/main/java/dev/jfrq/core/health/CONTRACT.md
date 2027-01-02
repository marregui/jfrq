# Contract: `dev.jfrq.core.health`

**Given the events of one recording, the package says what the JVM reported about itself as trouble, how long the
collector paused it, how memory, threads and CPU moved, and where throwables and humongous objects were made.**

This file is the product; the Java beside it is one implementation. Rules have permanent ids: `R9` in a code comment is
R9 below. Each rule links to the line that implements it and to a test of it.

![HealthCollector reads 24 event types into flat lists, per run of the file. When the read ends it places the pauses, weighs the CPU readings with ThreadCpu, ranks the rows and builds one HealthReport.](../../../../../../../../docs/images/contract-health-map.svg)

| To learn | Read |
|---|---|
| what goes in and what comes out | [1](#1-inputs), [2](#2-outputs) |
| what is counted, and per run or per file | [3](#3-rules-reading) |
| how long the JVM was paused | [4](#4-rules-pause-time) |
| what is a finding | [5](#5-rules-findings) |
| how a trend and a running total are read | [6](#6-rules-trends-and-totals) |
| which CPU the Java threads used | [7](#7-rules-the-cpu-of-the-java-threads) |
| where throwables and humongous objects were made | [8](#8-rules-throwables), [9](#9-rules-allocations-operations-and-the-heap-after-each-collection) |
| what the report says about what is missing | [10](#10-rules-the-words-of-the-report) |
| how to rebuild the package | [11](#11-interface) to [16](#16-rebuilding-the-package) |
| what is wrong or unproven today | [17](#17-known-defects-and-gaps) |

## 1. Inputs

Times are epoch nanoseconds in a `long`. Every interval is half-open. "Unknown" is `Nulls.LONG_NULL`, or
`Nulls.INT_NULL` for an `int`. A field that is missing has the fallback given here.

**The read.** `JfrReader` ([contract](../jfr/CONTRACT.md)) calls `begin`, then for each run of the file `run(n)` and its
events in file order, which is not time order, and at the end `finish(info)`. A run is one JVM's part of a joined file,
numbered from 0. One collector serves one read. Inside a window the reader announces only the runs that overlap it, and delivers only the events that do, and those that describe the recording (a flag, a configuration, a version) wherever they lie. `info` carries the span, whether
it is a window, and every setting with the time it was in force.

**The events.** All names are `jdk.` events; `start` and `end` are the event's.

| Event | Read | If missing |
|---|---|---|
| `GarbageCollection` | `name`, `cause`, `sumOfPauses`, `longestPause`, `gcId`, start, end | `?`, `?`, 0, 0, unknown |
| `OldGarbageCollection` | that it happened | |
| `GCPhasePause` | `gcId`, start, end | unknown |
| `GCHeapSummary` | `when`, `heapUsed`, `gcId`, start; only those whose `when` is `After GC` | none, 0, unknown |
| `GCConfiguration` | `gcTimeRatio`; `pauseTarget`, in ms | unknown |
| `GCHeapConfiguration` | `maxSize` | unknown |
| `EvacuationFailed` | `gcId`, start | unknown |
| `CPULoad` | `jvmUser` + `jvmSystem`; `machineTotal`; start | 0 each |
| `JavaThreadStatistics` | `activeCount`, `accumulatedCount`, `peakCount`, start | 0, 0, unknown |
| `ResidentSetSize`, `NativeMemoryUsageTotal` | `size`; `committed`; start | 0 |
| `NativeMemoryUsage` | `type`, `committed`, start | `?`, 0 |
| `ExceptionStatistics` | `throwables`, start | 0 |
| `JavaExceptionThrow` | `thrownClass`, `message`, stack, start | `?`, none, empty |
| `JavaErrorThrow` | `thrownClass`, start | `?` |
| `ThreadCPULoad` | `eventThread`, `user` + `system`, start | dropped without a thread; 0 each |
| `ThreadStart` | `thread`, start, `Events.isAttach` with its `parentThread` and stack | dropped without a thread |
| `ThreadSleep` | `time`, a duration in the file's own unit; thread, start, end | not timed |
| `ThreadPark` | `timeout`, nanoseconds in every JDK; thread, start, end | not timed |
| `ObjectAllocationOutsideTLAB` | `allocationSize`, stack | 0, empty |
| `ExecuteVMOperation` | `operation`, `safepoint`, start, end | `?`, false |
| `UnsignedLongFlag` | `name`, `value`; only `G1HeapRegionSize` | dropped |
| `OSInformation`, `JVMInformation` | `osVersion`; `jvmVersion` | none |

**The site key.** A `SiteKey` says which frame of a stack is its site, and how a frame is named. The default is
`SiteKey.culpritMethod()`. `--throwable` gives a `Glob` of classes, or `null`.

Packages used: `core.coll`, `core.jfr`, `core.model`, `core.util`.

## 2. Outputs

One `HealthReport`, an immutable record that holds the figures and the sentences both renderers print. Before a read
has finished, `report()` throws `IllegalStateException` with `no recording has been read`.

| Figure | Is | Unknown or empty when |
|---|---|---|
| `findings` | the conditions of section 5, in the order of their kinds | nothing happened |
| `gc` | collections, causes, old cycles, pause time, goals | each on its own |
| `trends` | `Heap after GC`, `Resident set`, `Live threads`, `JVM CPU`, `Machine CPU`, in this order | a series without a reading is left out |
| `threads` | threads started, peak alive | R23 |
| `throwables` | created per JVM's count, events by class and by site, errors, throttle | |
| `threadCpu` | the Java threads' share of the JVM's CPUs | `Result.UNKNOWN` |
| `nativeMemory` | `Total`, then each category | the JVM ran without NMT |
| `warnings` | at most one: R30 or R31 | |
| `humongous`, `vmOperations` | rows by site, by operation | |
| `throwablePaths` | rows by class and path | `null` without `--throwable` |
| `heapAfterGc` | one row per collection | `null` under R49 |

## 3. Rules: reading

| Rule | | Code | Test |
|---|---|---|---|
| **R1** | A collection counts under its `name`; its cause counts under its `cause`. A `G1Old` counts as a collection and for its pauses, never for its cause: it repeats the cause of the young pause that started it | [`collection:363`](HealthCollector.java#L363) | [`theGcAccountAddsUpAndKeepsItsOrder:198`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L198) |
| **R2** | The maps of collections, causes and errors are ordered by count, largest first, then by name | [`sorted:1329`](HealthCollector.java#L1329) | [`theGcAccountAddsUpAndKeepsItsOrder:198`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L198) |
| **R3** | `oldCycles` is the number of `OldGarbageCollection` events | [`accept:219`](HealthCollector.java#L219) | [`theGcAccountAddsUpAndKeepsItsOrder:198`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L198) |
| **R4** | The last `GCConfiguration` and `GCHeapConfiguration` read hold, with what they miss unknown. A pause target of 0 ms or less is unknown; one too long for nanoseconds is `Long.MAX_VALUE` | [`accept:219`](HealthCollector.java#L219) | [`aPauseTargetTooLongForNanosecondsIsNeverPassed:224`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L224) |
| **R5** | The first region size above 0 holds, and the first operating system and JVM version that are not missing | [`flag:351`](HealthCollector.java#L351) | [`anObjectOfExactlyHalfARegionIsNotHumongousAndAWindowKnowsTheRegion:458`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L458) |
| **R6** | GC ids, running totals, shared CPU instants and the one-core cap belong to a run. Nothing is matched, subtracted or weighed across two runs | [`run:208`](HealthCollector.java#L208) | [`twoRunsWithOneGcIdAreTwoFailedCollections:170`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L170) |

## 4. Rules: pause time

A collection states its pauses as one figure, not when each was. `GCPhasePause` says when. A window inside a collection
needs the second, or an estimate.

![Three collections on a time line. One has phase pauses, which are placed where they were. The second has none and takes its figure from the earliest free time of its span. The third finds its span paused and adds nothing.](../../../../../../../../docs/images/contract-health-pauses.svg)

Three flat lists carry the data, and `core.timeline` fills the same ones: `pauses` has five slots per collection (start,
end, sum of pauses, longest pause, GC id), `phases` three per phase pause (start, end, GC id), and `runs` two per run:
the size of `pauses` and of `phases` when the run began. `runs` with two slots or fewer is one run.

| Rule | | Code | Test |
|---|---|---|---|
| **R7** | A phase pause counts when a part of it, longer than 0, is inside the window. It belongs to the first collection, in file order, of its run that has its GC id and holds its start: from the collection's start to its end, both included. An unknown GC id matches nothing. A phase pause that belongs to none is ignored | [`phaseShares:943`](HealthCollector.java#L943) | [`aWindowCountsOnlyThePausesInsideIt:1092`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1092) |
| **R8** | A collection is *phased* when a counted phase pause belongs to it. Otherwise it is *silent* when it has a GC id and its phases were recorded at its start: `GCPhasePause` enabled there with a threshold of 0. Otherwise it is *estimated* | [`isPhaseTimed:937`](HealthCollector.java#L937), [`phaseTimed:877`](HealthCollector.java#L877) | [`phasesCountOnlyWhenEnabledThenWithNoThreshold:1173`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1173) |
| **R9** | A phased collection has, in the window, the parts of its phase pauses inside. They are placed at their own times, each whole, even where two overlap | [`place:1030`](HealthCollector.java#L1030) | [`twoJvmsPhasePausesAtTheSameTimeAreSummed:1288`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1288) |
| **R10** | A silent collection has no pause in the window | [`place:1030`](HealthCollector.java#L1030) | [`aWindowCountsOnlyThePausesInsideIt:1092`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1092) |
| **R11** | An estimated collection has a figure: its sum of pauses, at most its overlap with the window. After every phase pause is placed, the estimated ones, in file order, take their figure from the instants of that overlap which no pause holds yet, earliest first. What finds no free instant is not counted | [`place:1030`](HealthCollector.java#L1030) | [`anEstimateCountsOnlyTheTimeOtherPausesLeaveFree:1383`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1383), [`pausesAgreeWithAModelThatPlacesEveryNanosecond:466`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L466) |
| **R12** | The pause time is the length of all that was placed. Each run is placed alone, and the runs add up | [`pausedIn:884`](HealthCollector.java#L884) | [`overlappingRunsEstimateEachAgainstItsOwnPauses:1309`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1309) |
| **R13** | In buckets, each gets the placed time inside it, so the buckets of a window add up to R12 however it is cut. A bucket is marked as estimated when it overlaps the span, cut to the window, of an estimated collection whose figure is above 0. The first bucket starts at the window's start; each ends where `bucketEnds` says, ascending, the last at the window's end | [`pausedPerBucket:1010`](HealthCollector.java#L1010) | [`pausesAgreeWithAModelThatPlacesEveryNanosecond:466`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L466) |
| **R14** | The longest pause without a window is the largest `longestPause`. In a window it is the largest of: the parts inside of the phased ones' pauses; and, of the estimated ones, `longestPause`, at most the overlap. Over runs it is the largest. Without any it is 0 | [`pausedIn:884`](HealthCollector.java#L884) | [`aWindowCountsOnlyThePausesInsideIt:1092`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1092) |
| **R15** | `gc.pauseNanos` is R12 over the span, also of a whole file; `gc.longestPauseNanos` is R14, with a window only when `info` is windowed | [`paused:871`](HealthCollector.java#L871) | [`theGcAccountAddsUpAndKeepsItsOrder:198`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L198) |

## 5. Rules: findings

A finding is a condition the JVM reports about itself. A trend is never one. The order of the kinds is the rank.

| Rule | Kind | Happens | Count | Code | Test |
|---|---|---|---|---|---|
| **R16** | `OUT_OF_MEMORY` | a throwable of R38 has the class `java.lang.OutOfMemoryError` | the throwables | [`findings:1188`](HealthCollector.java#L1188) | [`theFindingsAreTheOnesTheJvmReportedInTheirRankOrder:155`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L155) |
| **R17** | `EVACUATION_FAILED` | `EvacuationFailed` | different GC ids in each run, added up; the unknown id is one of them | [`countFailedCollections:1290`](HealthCollector.java#L1290) | [`twoRunsWithOneGcIdAreTwoFailedCollections:170`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L170) |
| **R18** | `FULL_GC` | a collection named `G1Full`, `SerialOld` or `ParallelOld` | the collections | [`findings:1188`](HealthCollector.java#L1188) | [`aHeapWithNoRoomLeftIsAFailedEvacuationBeforeAFullCollection:646`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L646) |
| **R19** | `GC_TIME_OVER_GOAL` | the ratio is known, the span is longer than 0, and `pauseNanos / span` is more than `1 / (1 + gcTimeRatio)`. Equal is within the goal | all collections | [`findings:1188`](HealthCollector.java#L1188) | [`aShareOfExactlyTheGoalIsWithinIt:238`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L238) |
| **R20** | `PAUSE_OVER_TARGET` | the target is known, and a collection paused longer. Equal is within it. Without a window the pause is `longestPause`, at the collection's start. In a window: a phased collection's longest counted phase pause, whole, at its own start, the first read of equals; none for a silent one; `longestPause` for an estimated one | the collections | [`overTarget:1167`](HealthCollector.java#L1167) | [`aPauseOverTheTargetCountsInAWindowOnlyWhenItReachesIntoIt:1149`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1149) |
| **R21** | `LATE_WAKEUP` | a sleep or park with a timeout above 0 lasted its timeout and 1 s or more. The worst is the latest past its timeout, the first read of equals | the events; those on virtual threads apart, a missing thread not being one | [`wakeup:409`](HealthCollector.java#L409) | [`aWakeUpOneSecondLateIsAFindingAndOneALittleLessIsNot:260`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L260) |
| **R22** | `HUMONGOUS_ALLOCATION`, `METASPACE_GC`, `SYSTEM_GC` | a cause of R1 is `G1 Humongous Allocation`, `Metadata GC Threshold`, `System.gc()` | that cause's count | [`cause:1269`](HealthCollector.java#L1269) | [`theFindingsAreTheOnesTheJvmReportedInTheirRankOrder:155`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L155) |

A finding carries when it first and last happened: the earliest and latest start of its events, whatever the file order.
`GC_TIME_OVER_GOAL` is about the whole span and has neither.

## 6. Rules: trends and totals

| Rule | | Code | Test |
|---|---|---|---|
| **R23** | Threads started and throwables created come from running totals that restart with each JVM. A run gives its last reading minus its first, in time order, when it has two or more; the runs add up. Unknown when no run has two. The peak is the largest `peakCount` | [`Points.span:1394`](HealthCollector.java#L1394) | [`aJoinedFileAddsTheRunningTotalOfEachRun:1346`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1346) |
| **R24** | The time such a total covers is the time from each run's first reading to its last, added up; 0 with fewer than two | [`Points.duration:1423`](HealthCollector.java#L1423) | [`aJoinedFileAddsTheRunningTotalOfEachRun:1346`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1346) |
| **R25** | The JVM counts an `Error` twice and writes `JavaErrorThrow` at the second. An `OutOfMemoryError` it counts once, and writes none. So `created` is R23 minus one for each `JavaErrorThrow` of a run that lies after that run's first reading and at or before its last | [`created:846`](HealthCollector.java#L846) | [`anErrorAtTheFirstReadingIsNotInTheStretchAndOneAtTheLastIs:368`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L368) |
| **R26** | A series holds its readings in time order, those of one instant in file order: how many, the first, the last, the lowest, the highest and the mean | [`Points.series:1464`](HealthCollector.java#L1464) | [`everyTrendTheSettingsAskedForIsThere:218`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L218) |
| **R27** | Its floors are the lowest of the first `n / 3` readings and of the last `n / 3`, rounded down; `NaN` under three readings | [`Points.series:1464`](HealthCollector.java#L1464) | [`floorsAreOfTheFirstAndLastThirdOfTheReadings:380`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L380) |
| **R28** | Native memory is the total, then one series per category, by its last value, largest first, then by name | [`nativeMemory:763`](HealthCollector.java#L763) | [`nativeMemoryAndThreadCpuAreReadFromAJvmThatRecordsThem:728`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L728) |
| **R29** | The throttle is the last value in force in the span that samples (`RecordingInfo.isThrottle`); none is `null` | [`finish:582`](HealthCollector.java#L582) | [`aThrottleInForceInPartOfTheRecordingIsReportedWithWhereItApplied:1417`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1417) |

**The JVM's own CPU figure can be wrong.** One warning says so, the first of R30 and R31 that holds. Both need a `JVM CPU`
series.

| Rule | | Code | Test |
|---|---|---|---|
| **R30** | The JVM reads its CPU time in 24 MHz ticks as nanoseconds ([JDK-8326446](https://bugs.openjdk.org/browse/JDK-8326446)). It is one when its version holds `for bsd-aarch64 JRE (` followed by a version before 17.0.13, 21.0.4, 22.0.2 or 23, or of any other release before 23. The version is the digits and dots that follow: the first number is the release, the third the update, 0 when there is none; dots at the end do not count. A text without such numbers is not such a JVM | [`cpuInTicks:810`](HealthCollector.java#L810) | [`aVersionWithoutNumbersIsNotAJvmThatCountsTicks:400`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L400) |
| **R31** | The threads' share is known, the operating system's text holds `Darwin`, and the share is more than 1.5 times the mean of `JVM CPU` plus 0.01. Only there do both figures divide by the same number of CPUs | [`jvmCpuWarning:781`](HealthCollector.java#L781) | [`aJvmTotalBelowItsOwnThreadsIsWarnedAboutAndAConsistentOneIsNot:182`](../../../../../../test/java/dev/jfrq/core/health/HealthReportTest.java#L182) |
| **R32** | The figure is labelled, never corrected | [`jvmCpuWarning:781`](HealthCollector.java#L781) | [`aJvmTotalBelowItsOwnThreadsIsWarnedAboutAndAConsistentOneIsNot:182`](../../../../../../test/java/dev/jfrq/core/health/HealthReportTest.java#L182) |

## 7. Rules: the CPU of the Java threads

Once a period the JVM evaluates all Java threads at one instant, and writes a reading for each that used 1 ms of CPU or
more: its CPU since it was last evaluated, as a share of the JVM's CPUs over that time. A thread that ends writes one
more. The event does not say how long that time was.

![A time line with two threads. Where both have a reading, the instant is an evaluation. A reading at the end of a thread covers only the time since that instant.](../../../../../../../../docs/images/contract-health-cpu.svg)

| Rule | | Code | Test |
|---|---|---|---|
| **R33** | The evaluations of a run are the instants that two or more of its readings share, whoever's they are. One `ThreadCpu` takes the readings of every run; `ThreadRef.run` tells them apart. A reading covers the time from the latest of: the latest start of its thread at or before it, the thread's latest reading before it, the latest evaluation of its run before it | [`result:58`](ThreadCpu.java#L58) | [`aReadingAtAThreadsEndCoversOnlyTheStretchSinceTheLastPeriodicInstant:65`](../../../../../../test/java/dev/jfrq/core/health/ThreadCpuTest.java#L65), [`threadCpuAgreesWithAModelThatFollowsTheRules:622`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L622) |
| **R34** | A reading is left out and counted when none of the three exists. Although there is an evaluation, it is also left out when its thread has no start at or before it, no earlier reading, and `ThreadStart` was not enabled throughout the span: the thread may have started after the evaluation | [`result:58`](ThreadCpu.java#L58) | [`aFirstReadingAfterASharedInstantCountsOnlyWhenTheStartsWereRecorded:124`](../../../../../../test/java/dev/jfrq/core/health/ThreadCpuTest.java#L124) |
| **R35** | Native code can attach a thread that already used CPU, which then comes out in its readings at one core each until it is spent. When the thread's latest start at or before a reading is an attach, also when another start has the same instant, the reading is left out if no reading of that thread from the start to just before this one is below the cap. So all are left out up to and including the first below it. A thread named `main` is never taken as attached: it created the JVM | [`result:58`](ThreadCpu.java#L58) | [`anAttachedThreadsReadingsAreLeftOutUntilTheCPUFromBeforeTheAttachIsSpent:188`](../../../../../../test/java/dev/jfrq/core/health/ThreadCpuTest.java#L188) |
| **R36** | The cap of a run is the largest of all its readings when that is above 0 and one core of N: with N = 1 / reading, rounded, reading times N differs from 1 by less than 0.000001. A reading is below the cap when it is less than the cap times 0.999999. Otherwise every reading is below | [`belowCap:105`](ThreadCpu.java#L105) | [`withNoReadingAtOneCoreOnlyAnAttachedThreadsFirstReadingIsLeftOut:214`](../../../../../../test/java/dev/jfrq/core/health/ThreadCpuTest.java#L214), [`eachRunHasItsOwnEvaluationsAndItsOwnCap:415`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L415) |
| **R37** | A counted reading adds `reading × time covered / span` to its thread and to the total, in the order the readings were added. The time is not cut to the span. A thread whose readings were all left out has 0, and so has the total when all were: it is known; one without a reading has `NaN`. Without readings, or with an empty span, all is `UNKNOWN` | [`result:58`](ThreadCpu.java#L58) | [`withoutReadingsOrAWindowTheShareIsUnknownNotZero:266`](../../../../../../test/java/dev/jfrq/core/health/ThreadCpuTest.java#L266) |

A thread of another run is another `ThreadRef`: it carries its run.

## 8. Rules: throwables

| Rule | | Code | Test |
|---|---|---|---|
| **R38** | Each `JavaExceptionThrow` is one throwable, but for one whose top frame is `java.lang.Error.<init>`: that is an `Error`'s second event, and it is skipped. `samples` counts the throwables | [`throwable:438`](HealthCollector.java#L438) | [`everyThrowableMadeIsCountedAndTheSiteIsTheCodeThatMadeIt:240`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L240) |
| **R39** | A class row has its count, its share of `samples`, the times of the first, the median (index `count / 2` in time order) and the last, and the message of the first event read, none when that had none. A message over 120 `char`s is cut to 120 and `…`; an empty one is a message | [`classRows:1298`](HealthCollector.java#L1298) | [`aMessageIsCutAfterOneHundredAndTwentyCharacters:349`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L349) |
| **R40** | The *construction* at the top of a stack is every frame down to and including the first `<init>` of the throwable's class, if there is one, and then every frame of that class which follows at once. The rest is *below*. Classes are compared by `Frame.stableClass`: a frame of a hidden class carries the JVM's address, the event's class does not | [`belowConstruction:508`](HealthCollector.java#L508), [`isOfClass:525`](HealthCollector.java#L525) | [`theConstructorOfAHiddenThrowableIsNotItsSite:318`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L318) |
| **R41** | The site is the frame the key picks below. A row is one pair of site name and class. It keeps the first stack read, all that is below, with any frames above the site. When the key picks none, the name is `(no stack)` and the whole stack is kept. Two classes never share a row, also when neither has a stack | [`site:489`](HealthCollector.java#L489) | [`withoutStacksEachClassKeepsItsOwnRow:288`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L288) |
| **R42** | With `--throwable`, a class is listed when the glob matches its JVM name or its printed name (`ClassNames.pretty`). A path is its stack below, from the site down; all of it when the key picks the first frame or none. Two paths of a class whose frames all have the same names are one, and keep the first stack | [`path:530`](HealthCollector.java#L530) | [`theCreatingPathsOfTheNamedThrowablesAreListedBelowTheirConstruction:316`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L316) |
| **R43** | A path's name is its first frame, ` <- `, and its second; its only frame alone; `(no stack)` when empty. When other paths of the class have that name, let `d` be the largest depth, from 0, at which it first differs from one of them. If `d` is 2 or more and the path has a frame there, ` … <- ` and that frame are added | [`distinctName:691`](HealthCollector.java#L691) | [`pathsThatShareTheirFirstFramesAreNamedWhereTheyPart:343`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L343) |
| **R44** | Classes are ordered by count, largest first, then by name; sites by count, name, then class; path classes by count, then name; paths by count, then name, and in no set order when both are equal | [`siteRows:1314`](HealthCollector.java#L1314) | [`everyThrowableMadeIsCountedAndTheSiteIsTheCodeThatMadeIt:240`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L240) |
| **R45** | `errors` counts `JavaErrorThrow` per class. The rate is `created` per second of R24, and `NaN` when either is unknown or 0 s | [`Throwables.rate:430`](HealthReport.java#L430) | [`theCountCreatedIsExactOnceErrorsAreCountedOnce:616`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L616) |

## 9. Rules: allocations, operations and the heap after each collection

| Rule | | Code | Test |
|---|---|---|---|
| **R46** | `humongous.events` counts every allocation outside a TLAB. Those of more than half a region, `regionBytes / 2`, are listed by the site of their whole stack, or `(no stack)`; exactly half is not. Each row keeps the first stack read. Order: bytes, then count, both largest first, then site. With an unknown region size nothing is listed. The size can be read after the allocations | [`humongous:614`](HealthCollector.java#L614) | [`anObjectOfExactlyHalfARegionIsNotHumongousAndAWindowKnowsTheRegion:458`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L458) |
| **R47** | A VM operation counts whole, and its time is the part inside the span; the longest is the longest part. Order: total time, largest first, then name | [`vmOperationRows:644`](HealthCollector.java#L644) | [`aVmOperationCountsOnlyItsPartInsideTheWindow:506`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L506) |
| **R48** | The heap after a collection is the `After GC` summary of the same run with the same GC id, unknown being one, whose time is from the collection's start to its end, both included; the last read of several. The row has the summary's time and figure; without one, the collection's end and no figure. Rows are in the order the collections started, equals in file order | [`heapAfterEachGc:708`](HealthCollector.java#L708) | [`aJoinedFileMatchesEachCollectionToItsOwnRunsSummary:578`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L578), [`aSummaryOfAnotherRunIsNotACollectionsHeap:189`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L189) |
| **R49** | The list is `null` when there is no collection and `GarbageCollection` was not enabled throughout the span, or no `After GC` summary was read and `GCHeapSummary` was enabled nowhere in it | [`heapAfterEachGc:708`](HealthCollector.java#L708) | [`theHeapAfterEachCollectionIsNullWhenTheCollectionsWereNotRecorded:542`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L542) |

## 10. Rules: the words of the report

| Rule | | Code | Test |
|---|---|---|---|
| **R50** | An event is *off* when its `enabled` is known and not true somewhere in the span; unknown is not off. `isThrowEventOff` is that for `JavaExceptionThrow`, without a throwable. `isOutsideTlabOff` is that for `ObjectAllocationOutsideTLAB`, without an event; it also holds when the recording has no such setting and it is not unknown | [`isOffAnywhere:108`](HealthReport.java#L108), [`isOutsideTlabOff:145`](HealthReport.java#L145) | [`anEventUnknownInPartAndOffInTheRestIsSaidOffInPart:137`](../../../../../../test/java/dev/jfrq/core/health/HealthReportTest.java#L137) |
| **R51** | `heapNote` speaks only when the last floor of `Heap after GC` is above the first and both print differently | [`heapNote:279`](HealthReport.java#L279) | [`aRisingHeapFloorSaysWhereTheAnswerIsAndAFlatOneSaysNothing:165`](../../../../../../test/java/dev/jfrq/core/health/HealthReportTest.java#L165) |
| **R52** | A figure the recording cannot give prints as `—`. Lists and maps of the report are unmodifiable copies that keep their order, but for `ThreadCpu.Result.byThread`, which has none; `heapAfterGc` and `throwablePaths` stay `null` when they are | [`comparedCells:231`](HealthReport.java#L231) | [`aComparedRowHasEveryColumnAndADashForWhatTheRecordingLacks:259`](../../../../../../test/java/dev/jfrq/core/health/HealthReportTest.java#L259) |

## 11. Interface

Names, types and order are fixed: the renderers, `core.timeline`, `core.threads` and the tests compile against them.

<details>
<summary><b>HealthCollector</b></summary>

```java
public final class HealthCollector implements JfrReader.Sink {
    static final long LATE_WAKEUP_NANOS = 1_000_000_000L;        // R21
    static final Set<String> FULL_COLLECTORS;                    // R18
    static final int MESSAGE_CHARS = 120;                        // R39

    public HealthCollector();                                    // the default key
    public HealthCollector(SiteKey key);                         // no --throwable
    public HealthCollector(SiteKey key, Glob pathClasses);       // null: none
    // Sink: eventTypes, begin, run, accept(event), accept(event, kind), finish
    public HealthReport report();

    // Append to the lists of section 4. addRun is called as each run begins.
    public static void addCollection(LongList pauses, long startNanos, RecordedEvent e, Interner interner);
    public static void addPhasePause(LongList phases, RecordedEvent e, Interner interner);
    public static void addRun(LongList runs, LongList pauses, LongList phases);
    public static LongPredicate phaseTimed(RecordingInfo info);  // R8: were phases recorded at that time
    public static long[] pausedPerBucket(LongList pauses, LongList phases, LongList runs, Interval window,
            LongPredicate phaseTimedAt, long[] bucketEnds, boolean[] estimated);    // R13; sets, never clears

    // R12, or R14 when `longest`; a null window has no bound. The second is one run.
    static long pausedIn(LongList pauses, LongList phases, LongList runs, Interval windowOrNull,
            LongPredicate phaseTimedAt, boolean longest);
    static long pausedIn(LongList pauses, LongList phases, Interval windowOrNull,
            LongPredicate phaseTimedAt, boolean longest);
    // One run. Four slots per collection: its phase pauses' parts inside, summed; the longest part; the longest of
    // them whole, -1 when it has none; when that one started (0 when none).
    static long[] phaseShares(LongList pauses, LongList phases, Interval window);
    // R20: two slots per collection over the target: the pause, and when. Shares null: no window.
    static LongList overTarget(LongList pauses, long[] sharesOrNull, LongPredicate phaseTimedAt, long targetNanos);

    static String jvmCpuWarning(List<Series> trends, ThreadCpu.Result cpu, String osVersion, String jvmVersion);
    static boolean cpuInTicks(String jvmVersion);                // null: false
    // R25; errorRuns: the run of each error time. Unknown when counts.span() is.
    static long created(Points counts, LongList errorTimes, LongList errorRuns);

    static final class Points {                                  // timestamped readings, in any order
        void run(int run);                                       // of those added from here on; 0 at first
        void add(long time, long value);
        void add(long time, double value);
        long span();                                             // R23
        long duration();                                         // R24
        void series(String name, Series.Unit unit, List<Series> out);   // adds R26, or nothing without a reading
    }
}
```

</details>

<details>
<summary><b>ThreadCpu</b></summary>

```java
public final class ThreadCpu {
    static final String VM_CREATOR = "main";                     // R35
    public void add(ThreadRef thread, long time, double share);
    public void start(ThreadRef thread, long time, boolean attach);
    public Result result(RecordingInfo info);
    // The latest of the ascending instants strictly before, or at or before, the time; unknown when none or null.
    static long before(LongList instants, long time);
    static long atOrBefore(LongList instants, long time);

    public record Result(Map<ThreadRef, Double> byThread, double share, long readings, long leftOut) {
        public static final Result UNKNOWN;                      // no thread, NaN, 0, 0
        public boolean isKnown();                                // share is not NaN
        public double of(ThreadRef thread);                      // NaN without a reading
    }
}
```

`readings` are those counted, `leftOut` those left out.

</details>

<details>
<summary><b>HealthReport</b></summary>

```java
public record HealthReport(RecordingInfo info, List<Finding> findings, Gc gc, List<Series> trends, Threads threads,
        Throwables throwables, ThreadCpu.Result threadCpu, List<Series> nativeMemory, List<String> warnings,
        Humongous humongous, VmOperations vmOperations, ThrowablePaths throwablePaths, List<HeapAfterGc> heapAfterGc) {

    // And the constants of section 12.
    public static String siteRule(SiteKey key);
    public static String counts(Map<String, Long> counts);
    public static String when(ClassRow c, long startNanos);
    public static String leftOut(long readings);
    public String noThrows();
    public boolean isThrowEventOff();
    public String throttleInWords();
    public boolean isOutsideTlabOff();
    public String humongousNote();
    public String vmOperationThreshold();
    public String heapAfterGcLine();
    public Object[] comparedCells(String label);
    public Series series(String name);                           // of trends, or null
    public String heapNote();
    public String threadCpuLine();

    public record Finding(Kind kind, long count, long firstNanos, long lastNanos, String text) {
        public enum Kind { OUT_OF_MEMORY, EVACUATION_FAILED, FULL_GC, GC_TIME_OVER_GOAL, PAUSE_OVER_TARGET,
                LATE_WAKEUP, HUMONGOUS_ALLOCATION, METASPACE_GC, SYSTEM_GC }
    }
    public record Gc(Map<String, Long> collections, Map<String, Long> causes, long oldCycles, long pauseNanos,
            long longestPauseNanos, int gcTimeRatio, long pauseTargetNanos, long maxHeapBytes) {
        public String causesNote();
        public long count();                                     // all collections
    }
    public record Series(String name, Unit unit, int points, double start, double end, double min, double max,
            double mean, double floorFirst, double floorLast) {
        public enum Unit { BYTES, COUNT, FRACTION }
        public String format(double value);
    }
    public record Threads(long started, long peak) { public String sentence(); }
    public record Throwables(long created, long createdNanos, long samples, String throttle, List<ClassRow> byClass,
            List<SiteRow> bySite, Map<String, Long> errors, String siteRule) { public double rate(); }
    public record ClassRow(String className, long samples, double share, String message, long firstNanos,
            long medianNanos, long lastNanos) { }
    public record SiteRow(String site, String className, long samples, double share, Stack stack) { }
    public record Humongous(long regionBytes, long events, List<AllocationSite> sites) {
        public long thresholdBytes();                            // half a region, or unknown
        public String basis();
    }
    public record AllocationSite(String site, long bytes, long count, Stack stack) { }
    public record VmOperations(long events, List<VmOperation> byOperation) { }
    public record VmOperation(String operation, long count, long totalNanos, long longestNanos, long atSafepoint) {
        public String safepoint();
    }
    public record ThrowablePaths(String glob, List<ClassPaths> classes) { }      // glob: as given
    public record ClassPaths(String className, long count, List<PathRow> paths) { }
    public record PathRow(String site, long count, Stack stack) { }
    public record HeapAfterGc(long gcId, long atNanos, long usedBytes) { }
}
```

</details>

## 12. Exact texts

`{…}` is filled in. Times are printed by `Durations.format`, instants by `Durations.offset` from `info.originNanos()`,
bytes by `Bytes.format`, decimals with the root locale; counts have no separators. `(s)` stands for an `s` when the
count is not 1, and for nothing when it is.

<details>
<summary><b>The constants of HealthReport</b></summary>

```java
public static final String CONCURRENT_CYCLE = "G1Old";
public static final String NO_TRENDS = "no jdk.GCHeapSummary, jdk.ResidentSetSize, jdk.JavaThreadStatistics or "
        + "jdk.CPULoad events";
public static final String NO_FINDINGS = "no OutOfMemoryError Java code created, no failed evacuation or full "
        + "collection, GC time and pauses within the JVM's goals, no timed sleep or park a second late, and no "
        + "collection forced by a humongous allocation, metaspace or System.gc()";
public static final String SITE_RULE = "the first frame outside the JDK below the throwable's own construction";
public static final String WHEN = "First, median, last";
public static final String NO_THROWS = "no jdk.JavaExceptionThrow events: none was created, or the event was off "
        + "(both JDK 25 settings files enable it)";
public static final String ENABLE_THROWS = "jdk.JavaExceptionThrow#enabled=true";
public static final String OUTSIDE_TLAB_EVENT = EventKinds.nameOf(EventKinds.OBJECT_ALLOCATION_OUTSIDE_TLAB);
public static final String ENABLE_HUMONGOUS = OUTSIDE_TLAB_EVENT + "#enabled=true,#stackTrace=true";
public static final String NO_HANDSHAKE = "JDK 25 records no handshake event: work the JVM runs on one thread at "
        + "a time through a handshake, instead of stopping them all, is not in this table";
public static final String VM_OPERATION_EVENT = EventKinds.nameOf(EventKinds.EXECUTE_VM_OPERATION);
public static final String NO_VM_OPERATIONS = "no " + VM_OPERATION_EVENT + " events";
public static final String COMPARED_RULE = "one row each, in the order given; a range is the first value to "
        + "the last, heap after GC the floor of the first third to the floor of the last; run health on one "
        + "for its trends and throwables; under --from/--to, Start and Span are the window's";
public static final List<String> COMPARED = List.of("Recording", "Start", "Span", "Findings", "GC paused",
        "Longest pause", "Heap after GC, floors", "Resident set", "Live threads", "Threads started", "JVM CPU",
        "Java threads CPU", "Throwables/s");
public static final String NATIVE_MEMORY_RULE = "committed, by NMT category, from jdk.NativeMemoryUsage; the total "
        + "first. Resident set minus committed heap is not native growth: the heap becomes resident as it is "
        + "touched";
public static final String HEAP_AFTER_GC = "Heap after GC";
public static final String JVM_CPU = "JVM CPU";
public static final String RESIDENT_SET = "Resident set";
public static final String LIVE_THREADS = "Live threads";
```

</details>

<details>
<summary><b>The findings</b></summary>

But for `GC_TIME_OVER_GOAL`, a text is `{what}{when}: {why}`. `{when}` is `, at {offset}` when first and last are the
same instant, else `, from {offset} to {offset}`.

| Kind | What | Why |
|---|---|---|
| `OUT_OF_MEMORY` | `{n} OutOfMemoryError created` | `"{message}" (JFR records one only when Java code constructs it, as for direct buffer memory; the JVM's own, for the heap or metaspace, never)`. Without a message it starts at the bracket |
| `EVACUATION_FAILED` | `{n} collection(s) failed to evacuate` | `live objects had nowhere to be copied to, so the collector left them in place: a heap this close to full is the step before a full collection and an OutOfMemoryError` |
| `FULL_GC` | `{n} full collection(s) ({name} {n}, {name} {n})`, in the order of R2 | `the whole heap collected in one pause, usually because the old generation filled faster than the collector could reclaim it` |
| `GC_TIME_OVER_GOAL` | the whole text: `{pause} paused in {span} is {x.x}% of the time, over the JVM's own goal of {x.x}% (GCTimeRatio {ratio})` | |
| `PAUSE_OVER_TARGET` | `{n} collection(s) paused longer than the target of {target} (MaxGCPauseMillis)` | `the longest {pause}` |
| `LATE_WAKEUP` | `{n} timed sleep or park woke {limit} or more after the timeout ({n} on virtual threads)`; for more than one `{n} timed sleeps or parks woke …`. `{limit}` is R21's 1 s | `the worst asked for {timeout} and woke {late} late, on {thread}. A thread that was due ran that much later: the JVM did not schedule it (JDK 25 before 25.0.3 strands virtual threads in timed parks, JDK-8369227), the process was stopped, or the machine had no CPU to give it`. `{thread}` is `'{name}'`, `'{name}' (virtual)` or `an unknown thread` |
| `HUMONGOUS_ALLOCATION` | `{n} collection(s) caused by G1 Humongous Allocation` | `an object of more than half a G1 region, allocated straight into the old generation, forced a collection` |
| `METASPACE_GC` | `{n} collection(s) caused by Metadata GC Threshold` | `class metadata reached the size at which the JVM collects to unload classes, a size it raises after each such collection: a few while the application starts are routine, ones that keep coming are classes loaded (or generated) faster than they are unloaded` |
| `SYSTEM_GC` | `{n} collection(s) caused by System.gc()` | `something called System.gc()` |

</details>

<details>
<summary><b>The warning</b></summary>

`{x}` is printed by the series' `format`.

| Rule | Text |
|---|---|
| R30 | `JVM CPU (jdk.CPULoad) averages {mean} of the JVM's CPUs, 3/125 of what it used: this JVM, a JDK before 17.0.13, 21.0.4, 22.0.2 and 23 on Apple silicon, reads its CPU time in 24 MHz ticks as nanoseconds (JDK-8326446); times 125/3 the average is {mean × 125 / 3}` |
| R31 | `JVM CPU (jdk.CPULoad) averages {mean} of the JVM's CPUs, below the {share} its own Java threads used (jdk.ThreadCPULoad): the JVM's figure is wrong in this recording; the threads' figure is a floor, as it leaves out the threads that are not Java threads (the collector's)` |

</details>

<details>
<summary><b>The sentences of HealthReport</b></summary>

`{E}` is the event's full name, `{settings}` is `info.inWords` of its `enabled` over the span, each value as written, and `{span}` is
`info.spanName()`. "Empty" is the empty text.

| Method | Text |
|---|---|
| `siteRule` | `SITE_RULE` when the key's description is that of `SiteKey.culpritMethod()`; else `below the throwable's own construction, {description}` |
| `counts` | `{name} {n}, {name} {n}`, in the map's order |
| `when` | `{first}, {median}, {last}` as offsets from the instant given; `{first}` alone when first and last are equal |
| `noThrows`, not off (R50) | `NO_THROWS` |
| `noThrows`, off in a part: enabled somewhere, or unknown somewhere | `no {E} events: the event was off in part of {span} (enabled {settings}), and none was created while it was on. To record the throwables created, add {ENABLE_THROWS} to -XX:StartFlightRecording, or to jcmd <pid> JFR.start` |
| `noThrows`, off | the same with `the event was off in this recording` between `events: ` and `. To record` |
| `throttleInWords` | `null` without a throttle; the throttle when the setting has one value over the span; else `info.inWords` of its values |
| `humongousNote`, with a site | `null` |
| … no event, not off, unknown somewhere | `no {E} events: the setting is unknown in part of {span} (enabled {settings}), and none was made where the event was on`; `{settings}` is `unknown` when there is none |
| … no event, not off | `no {E} events: the event was on and none was made` |
| … no event, no setting | `no {E} events: the recording has no setting for it (both JDK 25 settings files leave it off). To list where humongous objects are allocated, add {ENABLE_HUMONGOUS} to -XX:StartFlightRecording, or to jcmd <pid> JFR.start` |
| … no event, off in a part (as above) | the same with `the event was off in part of {span} (enabled {settings})` |
| … no event, off | the same with `the event was off in this recording` |
| … events, region unknown | `the threshold, half a G1 region, could not be applied: the recording has no G1HeapRegionSize (jdk.UnsignedLongFlag) in {span}, so the collector is not G1 or the flag lies outside it; {n} {E} events not listed` |
| … events, none large enough | `no allocation of more than {half} (half a G1 region) among the {n} {E} events` |
| `vmOperationThreshold` | `operations of {inWords of the event's threshold, as written} or more`; empty without the setting |
| `heapAfterGcLine` | `{n} collection(s), {m} matched by gcId to jdk.GCHeapSummary after GC`, and `; last {used}` of the last row with a figure when there is one; empty for no list or an empty one |
| `heapNote` | `The floor of heap after GC rose by {difference}. What holds it is not in a JFR recording (jdk.OldObjectSample names where objects were allocated, not what keeps them): jcmd <pid> GC.class_histogram, or a heap dump, says that.`; otherwise empty |
| `threadCpuLine` | `Java threads used {x.x}% of the JVM's CPUs (jdk.ThreadCPULoad, {n} reading(s){leftOut})`; empty when unknown |
| `leftOut` | `; {n} reading(s) left out: of threads whose start is not in the file, read before any evaluation the file shows (alive before the recording) or in a recording without jdk.ThreadStart, which cover a stretch not in the file; and of threads native code attached, up to the first below one core, which hold CPU the native thread used before the attach`; empty for 0 |
| `Gc.causesNote` | ` (a G1 concurrent cycle carries the cause of the pause that started it and is not counted again)` when there is a `G1Old`; else empty. It starts with a space |
| `Series.format` | bytes: `Bytes.format` of the value cut to a `long`; a count: no decimals; a fraction: `{x.x}%` of 100 times it; `NaN`: `—` |
| `Threads.sentence` | `{n} thread(s) started in the window`, and `; at most {peak} alive at once since the JVM started` when known; empty when the starts are unknown |
| `Humongous.basis` | `{E}, more than {half}, half a {region} G1 region, of {n} events read`; with an unknown region `{E}, more than half a G1 region, of {n} events read` |
| `VmOperation.safepoint` | `yes` when all ran at one, `no` when none, else `{n} of {count}` |

`comparedCells` has one cell for each column of `COMPARED`. Ranges are `{first} → {last}`, and `—` alone without the series; a floor that is `NaN` prints as `—` inside one. What is not said to be an object is text:

| Column | Cell |
|---|---|
| Recording | the label |
| Start | an `Instant`: the span's start, cut to the second |
| Span | the span's length |
| Findings | how many, an `Integer` |
| GC paused | `{x.xx}%` of the span; `—` without a collection or with an empty span |
| Longest pause | `gc.longestPauseNanos`; `—` without a collection |
| Heap after GC, floors | the range of its floors |
| Resident set, Live threads | the range of start and end |
| Threads started | a `Long` |
| JVM CPU | the mean |
| Java threads CPU | `{x.x}%` |
| Throwables/s | the rate, `{x.x}` |

</details>

## 13. Worked cases

Times in a case are in one unit. A collection is written `id [start to end] sum`.

| Case | Rules | In | Out |
|---|---|---|---|
| [`aWindowCountsOnlyThePausesInsideIt:1092`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1092) | R7 R9 R10 | 1 [1 to 10] 8.78, its phase 1.1 to 9.88; window 4 to 5 | 1 |
| the same | R10 | 3 [30 to 60] 2, phases 31 to 32 and 50 to 51, recorded; window 40 to 41 | 0 |
| the same | R8 R11 | the same, phases not recorded | 1, the overlap |
| [`aFullCollectionInsideAnEnclosingCycleAddsToTheCyclesWindow:1263`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1263) | R11 | no phases; file order 10 [29 to 30.467375] 1.467375, 11 [20 to 32] 10.135042 | 11.602417 |
| the same | R11 | the cycle first in the file | 10.467375: it leaves 0.332333 of the other's span |
| [`anEstimateCountsOnlyTheTimeOtherPausesLeaveFree:1383`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1383) | R9 R11 | 1 [2 to 6] with phase 3 to 5; no id [0 to 10] 9 | 10 |
| [`overlappingRunsEstimateEachAgainstItsOwnPauses:1309`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1309) | R12 R13 | run a pauses 7, run b 9, at the same time; buckets of 10 | 16; 11, 0, 5, 0 |
| [`aPauseOverTheTargetCountsInAWindowOnlyWhenItReachesIntoIt:1149`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1149) | R20 | 3 [30 to 60], phases 31 to 33 and 50 to 53; target 1; window 51 to 51.1 | 3 at 50 |
| [`aReadingAtAThreadsEndCoversOnlyTheStretchSinceTheLastPeriodicInstant:65`](../../../../../../test/java/dev/jfrq/core/health/ThreadCpuTest.java#L65) | R33 R37 | span 10; a and b read at 1 and 2; b ends at 2.25 with 0.4 | b: (0.2 + 0.4 × 0.25) / 10, its reading at 1 left out |
| [`eachRunHasItsOwnEvaluationsAndItsOwnCap:415`](../../../../../../test/java/dev/jfrq/core/health/HealthContractTest.java#L415) | R6 R33 R36 | run 0 evaluates at 1; run 1 first evaluates at 3 | the readings of run 1 at 3 are left out |
| [`aJoinedFileAddsTheRunningTotalOfEachRun:1346`](../../../../../../test/java/dev/jfrq/core/health/HealthCollectorTest.java#L1346) | R23 R24 R25 | totals 4, 14, 24 at 100, 300, 500; then 4, 34 at 150, 400; an error of run 1 at 450 | 50 over 650 |

## 14. Performance

Most sources write once a second or once a collection. Throwables and allocations outside a TLAB can be many.

| Rule | | Code |
|---|---|---|
| **P1** | Reading an event is an append to a flat list or a table probe. Sorting and placing wait for `finish` | [`accept:219`](HealthCollector.java#L219) |
| **P2** | A throwable costs one probe for its class and one for its stack; its site and its path are worked out once per stack. Where classes share a stack, as they do without stack traces, a change of class looks the row up again | [`site:489`](HealthCollector.java#L489) |
| **P3** | Of an allocation outside a TLAB only the size is read, unless it can be humongous: at least half of the smallest region, 512 KB, or of the region once that is known | [`outsideTlab:324`](HealthCollector.java#L324) |
| **P4** | `finish` sorts, `n log n` in the events kept, and placing pauses does not look at a full stretch twice. Three things cost more, each on few rows: naming the paths of one class is quadratic in them, a running total takes a pass per run, and collections without a GC id are each held against every summary without one | [`notFull:1149`](HealthCollector.java#L1149) |
| **P5** | No thread is started and nothing is shared between two collectors | |

The best implementation is, in this order: correct by every test; within P1 to P5; the cheapest, where 10 % counts as
equal; the one with the fewest lines.

## 15. Code standard

The code follows the [Java Coding Standard v2.0.1](https://github.com/marregui/java-standard/blob/v2.0.1/STANDARD.md) as
the [coding guidelines](../../../../../../../../CODING-GUIDELINES.md) apply it. These rules decide the shape of this package.

| Rule | | Standard |
|---|---|---|
| **S1** | The per-event path uses the lists and maps of `coll`: no stream, no capturing lambda, no box | G-1.1, G-1.3, G-1.10, G-10.7 |
| **S2** | File content is checked by conditions, never by `assert` | G-5.5 |
| **S3** | Every limit that makes a finding says where it comes from | G-10.12 |
| **S4** | A time carries its unit in its name; one that can be missing says `OrNull` or is `Nulls.LONG_NULL` | G-14.13, G-1.2 |
| **S5** | Comments are `///`, say why, and cite the rule | G-10.4 |

## 16. Rebuilding the package

| | |
|---|---|
| **Given** | This file, and the packages of section 1 |
| **Produce** | The types of section 11 |
| **Free** | Everything private |
| **Fixed** | Sections 3 to 12, and the [coding guidelines](../../../../../../../../CODING-GUIDELINES.md) |
| **Accepted when** | The tests pass, the pauses and the CPU shares agree with the models in `HealthContractTest`, and every `--json` answer is the same as before for the same recordings |

**State.** `HealthCollector`, `HealthReport` and `ThreadCpu` were rebuilt on 2027-01-02 from this file alone, by two
writers who could not see those classes or any test. Each was given the existing code of the classes the other rebuilt,
without its comments.

| | |
|---|---|
| Result | 167 of 168 tests of this package, `core.report` and `core.timeline` passed, the model of the pauses among them |
| The one failure | Two starts of one thread at one instant, one of them an attach: no rule said which counts. R35 now does |
| On real recordings | The `info`, `health` and `timeline` answers for six recordings, whole and in a window, were the same to 12 digits, after one format was corrected (the threshold of section 12, which no rule gave). The last digits of a CPU share differed, as the order of its sum was not stated; R37 now states it |
| Guesses | 42. The rules now state those that change a result: R33 to R37 on the edges of a reading, R40 on hidden classes, R48 and R49 on what a missing summary is, and the formats of section 12 |
| Chosen | The code beside this file. The rebuild is as correct but for the above, and has more lines (1,818 against 1,751, comments left out). Its cost was not compared. From it came the rule on hidden classes |

## 17. Known defects and gaps

No rule is known to be wrong. Defects that writing this contract found, now corrected. Each has a test in
`HealthContractTest` that failed on the code before:

| Was | Rule |
|---|---|
| In a joined file, collections of two runs that failed to evacuate under one GC id counted as one | R6, R17 |
| Two JVMs that collected at the same time under one GC id were both given the heap of the summary read last | R6, R48 |
| In a joined file the first CPU readings of a run were weighed from another run's evaluation, and the one-core cap was that of the run with the largest reading | R6, R33, R36 |
| Without stack traces, every class after the first lost its site, and its path, to the first one read | R41, R42 |
| A JVM version of dots alone ended the read with an `ArrayIndexOutOfBoundsException` | R30 |
| A pause target too long for nanoseconds became a negative one, which every pause was over | R4 |
| The constructor of a throwable whose class is hidden was taken for the code that made it. The blind rebuild did not have this defect, and its report led to the test | R40 |

| Gap | |
|---|---|
| In a joined file the GC goals and the maximum heap are the last run's (R4), the region size, operating system and JVM version the first's (R5). [Issue 87](https://github.com/marregui/jfrq/issues/87) | known |
| In a joined file a trend mixes the runs' readings by time (R26) | as specified |
| A missing numeric field reads as 0 (section 1): it is not told from a real 0 | not seen |
| An `Error` whose events carry no stack counts as two throwables (R38) | follows from R38 |
| Without `JavaErrorThrow` in the recording, `created` counts each `Error` twice (R25) | cannot be seen |
| An evaluation at which a single thread had a reading is not seen (R33): the next reading of another thread is weighed from the instant before, and is too large | cannot be seen |
| A running total that falls inside a run gives a negative count (R23) | not seen |
| Settings are looked up by time, not by run (R8). Where two runs overlap in time and only one recorded `GCPhasePause`, a collection of the other can count as silent | known, needs a change in `core.jfr` |
| A path that ends where a longer one of its class goes on can share its name with another (R43) | as specified |
| R20 in a window over joined runs is tested only for one run | not tested |
| In a whole file the pause sum and the VM operations are cut to the span, the longest pause is not (R14, R47) | as specified |
