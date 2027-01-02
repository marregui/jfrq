# Contract: `dev.jfrq.core.alloc`

**Given the allocation events of one JFR recording, the package answers how many bytes each thread, class and site
allocated, how far that answer can be trusted, and how it changed against another recording.**

This file is the product; the Java beside it is one implementation. An implementation is correct when it obeys every
rule here, returns the results of section 7, stays within section 8 and is written as section 9 says. Rules have permanent ids: `R9` in a code comment
is R9 below. Each rule links to the line that implements it and to a test of it; section 11 lists
what no test holds yet, and the known defects.

![Five JFR event types and three options enter AllocationCollector. It filters, adds up, corrects and publishes. AllocationReport, a Series and AllocationDiff come out.](../../../../../../../../docs/images/contract-alloc-map.svg)

| To learn | Read |
|---|---|
| the model, in two minutes | the four pictures |
| what goes in and what comes out | [1](#1-inputs), [2](#2-outputs) |
| why a number is what it is | [3](#3-rules-from-events-to-estimate), [4](#4-rules-from-estimate-to-answer) |
| how to rebuild the package | [5](#5-interface) to [10](#10-rebuilding-the-package) |
| what is wrong or unproven today | [11](#11-known-defects-and-gaps) |

## 1. Inputs

**Events.** Times are epoch nanoseconds, sizes are bytes. Events arrive in file order, which is not time order.
The JVM guarantees two things the rules build on: a thread's counter never falls, and only platform threads have one. What
happens to input that breaks them is not defined, except that nothing throws.

| Event (`jdk.`) | Read | Role |
|---|---|---|
| `ObjectAllocationSample` | event thread, start, `weight`, `objectClass`, stack | Estimate. `weight` is what was allocated since the previous sample, not the size of the object |
| `ObjectAllocationInNewTLAB` | the same, with `tlabSize` | Estimate, when the recording has no samples |
| `ObjectAllocationOutsideTLAB` | the same, with `allocationSize` | Estimate, when the recording has no samples |
| `ThreadAllocationStatistics` | `thread`, start, `allocated` | Exact counter of one platform thread, written at chunk edges |
| `ThreadStart` | event thread, start | Dates the birth of a platform thread |

**Options.**

| Constructor argument | Option | Meaning |
|---|---|---|
| `threads` | `--thread` | Keeps the threads whose name matches. A `Glob` that matches anything costs nothing per event |
| `classes` | `--class` | Keeps the allocated classes that match by JVM name (`[B`) or printed name (`byte[]`). Empty keeps all |
| `timelineBucketNanos` | `--bucket` | Also builds the timeline, in buckets of this width; `Series.AUTO` (0) picks one. The constructor without it, or −1, builds none; any other negative width makes `finish` throw `IllegalArgumentException`, as `Series.over` does |

**Used from other packages.**

| Type | Relied on for |
|---|---|
| [`JfrReader.Sink`](../jfr/JfrReader.java) | The life cycle: `begin`, `accept` per event, `finish` |
| [`Events`](../jfr/Events.java), [`EventKinds`](../jfr/EventKinds.java), [`Fields`](../jfr/Fields.java) | Reading a field, with a stated result when it is absent |
| [`Interner`](../model/Interner.java), [`ThreadRef`](../model/ThreadRef.java), [`Stack`](../model/Stack.java) | One instance per thread and per stack |
| [`ThreadFilter`](../jfr/ThreadFilter.java), [`Glob`](../util/Glob.java) | The filters |
| [`SiteKey`](../model/SiteKey.java) | The name a stack is ranked under |
| [`RecordingInfo`](../jfr/RecordingInfo.java) | The span, the window and the settings of the recording |
| [`Series`](../report/Series.java) | The timeline |
| [`coll`](../coll) | Maps with primitive values, flat lists, and `Nulls` for an absent `long` |
| [`Absent`](../jfr/Absent.java), [`ClassNames`](../util/ClassNames.java), [`Bytes`](../util/Bytes.java), [`Frame`](../model/Frame.java) | The name `(no thread)`; printed class names; byte counts as text; whether a frame is JDK code |
| [`Transient`](../jfr/Transient.java), [`TestOnly`](../util/TestOnly.java) | Marks: a parameter that is not kept, a member for tests |

## 2. Outputs

[`AllocationReport:21`](AllocationReport.java#L21) holds these values:

| Component | Holds |
|---|---|
| `info` | The recording |
| `source` | The event type that answered (R1) |
| `totalBytes`, `samples` | The estimate, and the events in it |
| `events` | The events of the answering family that the filters kept, before history was taken out (R5, R8, R9) |
| `byThread`, `byClass`, `bySite` | Bytes per thread name, per JVM class name, per stack |
| `classByThread`, `siteByThread` | The same bytes, within each thread name |
| `support` | Samples, and bytes marked virtual, per key (R11, R19) |
| `virtualFirsts`, `carrierHistory` | What R8 and R9 took out: samples and bytes |
| `countedByThread` | Growth of the JVM's counter per thread name (R12) |
| `estimatedWhileCounted` | The estimate over that same stretch (R13). `null` in the constructor stands for the whole-file estimate of the counted names |
| `classFiltered`, `filteredOut` | Whether `--class` was given; whether a filter left out any event of the answering family (R16, R17) |
| `counterRead` | Whether the recording or window holds a counter reading of 0 or more, of any thread, whatever the filters (R26) |

The maps are handed over, not copied. No caller may change them.

[`AllocationDiff:19`](AllocationDiff.java#L19) holds two reports, `baseline` and `current`, and compares them when asked. The
timeline is a `Series` ([`timeline:470`](AllocationCollector.java#L470)).

Read by: the text, HTML and JSON writers, and `TimelineCollector` for its allocation column.

## 3. Rules: from events to estimate

![Eight questions in order. The first that applies decides whether the event counts in the estimate. What passes them all counts.](../../../../../../../../docs/images/contract-alloc-fate.svg)

Terms used below:

| Term | Meaning |
|---|---|
| **history** | bytes a weight holds from before the recording |
| **born** | a platform thread that started inside the recording (R6) |
| **stretch**, **growth** | the time between a thread's first and last counter reading, and how much the counter rose in it (R12) |
| **bound**, **counted time** | the growth of all threads together, and the time in which it was counted (R9) |

### Adding up

| Rule | | Code | Test |
|---|---|---|---|
| **R1** | One family answers. Samples do whenever the recording holds one of weight above 0, even if the filters leave none. Otherwise the two TLAB types do. `source` is `jdk.ObjectAllocationSample`, or the two TLAB names joined by ` + ` | [`startSamples:195`](AllocationCollector.java#L195) | [`allocationCollectorFallsBackToTlabEvents:446`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L446) |
| **R2** | The estimate is the sum of the weights, never a count of samples. An event of weight 0 or less has no effect at all: it does not count, does not date its thread, and does not choose the family (R1) | [`allocation:133`](AllocationCollector.java#L133) | [`aWeightlessEventLeftOutDoesNotDateItsThread:619`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L619), [`aWeightlessSampleLeavesTheTlabEventsTheirTimes:56`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L56), [`aWeightlessSampleLeftOutDoesNotChooseTheFamily:70`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L70) |
| **R3** | An event without a thread counts under `(no thread)` and is never a first sample. One without a class counts under `?`, one without a stack under the empty stack | [`arrive:171`](AllocationCollector.java#L171) | [`anEventWithoutThreadOrClassIsCountedUnderItsOwnName:81`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L81) |
| **R4** | The order of arrival does not change the result. Two exceptions: of two samples of one thread with the same time, the first to arrive is its first sample; of two `ThreadStart` of one thread, the last to arrive counts | [`arrive:171`](AllocationCollector.java#L171) | [`ofTwoSamplesOfOneTimeTheFirstToArriveIsLeftOut:93`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L93) |

### Taking out history

A weight reaches back to the previous sample. If that one is not in the recording, the weight holds bytes allocated
before the recording began.

| Rule | | Code | Test |
|---|---|---|---|
| **R5** | The earliest sample of each thread is left out. A TLAB event carries no history, so the first one stays. A thread, class or stack left with no bytes has no row | [`dropFirsts:331`](AllocationCollector.java#L331) | [`aThreadStartAfterTheThreadWasSeenIsNotItsBirth:239`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L239) |
| **R6** | Exception to R5: a platform thread born in the file keeps it. Born means that its `ThreadStart` is no later than its first counter reading and no later than its first sample, both by time, the sample being of the family that answers (R1); a missing reading or sample does not contradict it. The event alone is no proof: the JVM that starts a recording writes one for `main` seconds after `main` was sampled | [`Counter.close:613`](AllocationCollector.java#L613) | [`theCounterIsSetAgainstTheSamplesOfItsOwnStretch:191`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L191) |
| **R7** | A thread is a `ThreadRef`: id, name, virtual or not, JVM run. R5 to R13 apply per thread; the report adds up threads that share a name | [`ThreadEntries:526`](AllocationCollector.java#L526) | [`threadsThatShareANameAreCorrectedOneByOne:103`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L103) |
| **R8** | The first sample of a virtual thread is always left out, and is counted in `virtualFirsts`, also when it exceeds the bound of R9 | [`dropFirsts:331`](AllocationCollector.java#L331) | [`aVirtualThreadLosesItsFirstSampleAndTheReportSaysHowMuch:103`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L103) |
| **R9** | A later sample of a virtual thread is **carrier history** when it is covered and weighs more than the **bound**. It is then left out and counted in `carrierHistory`. The bound is the growth of all counters together (R12), filtered threads included. To it a thread first read more than 100 ms after the earliest reading of any thread adds its largest value, also when it was read once: the JVM reads every live thread at once, so this one did not exist yet and its counter was 0. Growth 0 is a bound of 0, and a sample equal to the bound stays. **Covered** means that its time is in the **counted time**: from the earliest counter reading of any thread to the latest, both included; a birth is not a reading. When the earliest is at most 100 ms after the start of the report's span (`info.span()`), the counted time has no lower limit. When no thread adds to the bound, nothing is covered | [`CountedTime.isHistory:481`](AllocationCollector.java#L481) | [`aLaterVirtualSampleHeavierThanEverythingCountedIsCarrierHistory:138`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L138), [`withoutCountersEveryLaterVirtualSampleIsKept:179`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L179), [`theBoundItselfStays:117`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L117), [`countersThatDidNotGrowBoundEverythingTheyCover:130`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L130), [`aSampleOutsideTheCountedTimeIsNotHeldAgainstTheBound:141`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L141), [`aFirstReadingWithin100MillisecondsCoversTheStart:184`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L184) |
| **R10** | Every covered later sample is tested, however many there are. The first sample is one sample, the one R4 names; another one of the same time and weight is a later one | [`replay:350`](AllocationCollector.java#L350) | [`aLateCarrierWeightIsFoundAmongOrdinarySamples:21`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationHistoryTest.java#L21), [`everySampleOverTheBoundIsTested:196`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L196), [`aTwinOfTheFirstSampleIsTestedToo:211`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L211) |
| **R11** | The bytes of every virtual sample that stays are marked virtual, per thread, class and site. TLAB events are never marked | [`Totals.add:646`](AllocationCollector.java#L646) | [`tlabEventsOnAVirtualThreadAreNotMarkedVirtual:280`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L280) |

Why virtual threads differ: the JVM counts allocation per carrier. A sample on a virtual thread weighs what its carrier
allocated since the carrier was last sampled, whichever threads ran on it. The event does not name the carrier.

![A carrier allocated one gigabyte before the recording and ten megabytes in it. Of four samples of one virtual thread, the first is left out, and so is the 900 MB one, which reaches back before the recording.](../../../../../../../../docs/images/contract-alloc-carrier.svg)

Why the counted time matters: the JVM reads the counters when a chunk closes and again when the next one opens. A time
window that holds one such edge has a stretch of milliseconds. Its growth says nothing about a sample seconds away. A
thread born earlier does not change that: its stretch is longer, but the carriers were not counted in it. And carriers that started during
the recording, without a `ThreadStart` in the file, hold in their first reading what they allocated since. The
100 ms are for the first reading of a whole recording, which comes a few milliseconds after the first samples.

The result is neither a floor nor a ceiling for virtual threads. Most of their allocation is missing, and carrier
history below the bound stays in.

### Counters

![Three threads on a ten second axis. Only the samples inside a counter's stretch are compared with it, and a row shows its counter only when the stretch holds 95 % of the row.](../../../../../../../../docs/images/contract-alloc-stretch.svg)

| Rule | | Code | Test |
|---|---|---|---|
| **R12** | A counter's **stretch** runs from the earliest reading of its smallest value to the latest reading of its largest. For a thread born in the file (R6) it runs from the birth, where the counter was 0. Growth is the largest value less the smallest, or less 0 for a thread born in the file. A thread needs two readings, or a birth and one. Growth 0 is an entry of 0 in `countedByThread`, not a missing one. Negative readings are ignored everywhere, R26 included | [`Counter.close:613`](AllocationCollector.java#L613) | [`theCounterIsSetAgainstTheSamplesOfItsOwnStretch:191`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L191), [`equalReadingsKeepTheEarliestAndLatestCounterTimes:46`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationHistoryTest.java#L46), [`readingsTheJvmDoesNotWriteAreIgnored:224`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L224) |
| **R13** | Growth is compared only with the samples of its own stretch, both ends included, without the first sample that R5 takes out. `estimatedWhileCounted` has the same names as `countedByThread`, with 0 where nothing was sampled; both are empty under `--class` | [`Counter.addIfInside:628`](AllocationCollector.java#L628) | [`theCounterIsSetAgainstTheSamplesOfItsOwnStretch:191`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L191) |
| **R14** | Samples keep their own time. TLAB events are kept per thread and 100 ms, in buckets aligned to the epoch; a bucket is inside a stretch when its middle is | [`TLAB_BUCKET_NANOS:50`](AllocationCollector.java#L50) | [`theTlabEventsAreSetAgainstTheirCounterOverItsOwnStretchToo:259`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L259), [`aTlabBucketCountsWhereItsMiddleIs:241`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L241) |

### Filters

| Rule | | Code | Test |
|---|---|---|---|
| **R15** | `--thread` keeps the events and counters of matching threads; an event without a thread is tested as `(no thread)`. An event it leaves out still dates its thread (R6), and every counter still feeds the bound (R9), so the filter never changes what is left out as history | [`arrive:171`](AllocationCollector.java#L171) | [`aThreadFilterKeepsOnlyTheMatchingThreadsEstimateAndCounters:323`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L323), [`aThreadLeftOutStillDatesItsFirstSampleForTheCarrierBound:594`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L594) |
| **R16** | `--class` keeps the events of matching classes; an event without a class is tested as `?`. A sample it leaves out can still be its thread's first; the next one is then not taken out in its place, and neither `virtualFirsts` nor `carrierHistory` counts it. The bound of R9 still applies. The report has no counters, because a counter covers every class | [`keeps:231`](AllocationCollector.java#L231) | [`aClassFilterKeepsOnlyThoseClassesAndShowsNoCounter:346`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L346) |
| **R17** | An empty answer says whether the filters selected nothing or the recording holds nothing | [`noEvents:87`](AllocationReport.java#L87) | [`allocThreadKeepsThoseThreadsAlone:341`](../../../../../../../../cli/src/test/java/dev/jfrq/cli/FiltersTest.java#L341) |

## 4. Rules: from estimate to answer

### One recording

| Rule | | Code | Test |
|---|---|---|---|
| **R18** | A **site** is every stack to which the `SiteKey` gives one name. The row prints its heaviest stack, and says how many it holds. Of equal stacks it prints the one whose text (`toString()`) comes first | [`fold:225`](AllocationReport.java#L225) | [`everyPathThroughOneMethodIsOneRow:419`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L419), [`appPrefixesAttributeToTheCallerThatOwnsThePath:445`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L445) †, [`equalRowsAreInTheOrderOfTheirText:255`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L255) |
| **R19** | The samples of a site are those of all its stacks. Its virtual share is a share of bytes, not of samples | [`fold:225`](AllocationReport.java#L225) | [`everyPathThroughOneMethodIsOneRow:419`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L419) |
| **R20** | Rows are ranked by bytes, largest first, cut to `top`, in an immutable list. Equal rows are in the order of their key's text (`toString()`; a site's label), so an answer never depends on the order of a map. Two stacks of equal bytes and equal text have no defined order. `top` 0 gives no rows; a negative one throws `IllegalArgumentException`. A share is bytes over `max(totalBytes, 1)`, also in a per-thread table | [`rank:244`](AllocationReport.java#L244), [`sites:174`](AllocationReport.java#L174) | [`ranksAndShares:491`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L491), [`equalRowsAreInTheOrderOfTheirText:255`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L255) |
| **R21** | A thread's row shows its counter only when the stretch holds at least 95 % of the row's estimate. A counted name without a row shows its counter | [`AllocationReport.counted:154`](AllocationReport.java#L154) | [`theCounterIsSetAgainstTheSamplesOfItsOwnStretch:191`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L191), [`aRowShowsItsCounterFrom95Percent:271`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L271) |
| **R22** | Error = (estimate in the stretches − growth) / growth, and 0 without growth. It is worth showing when there is growth and the estimate in the stretches is at least `totalBytes / 100`, in integer division. It speaks only for the counted threads; coverage is the estimate in the stretches over `totalBytes` | [`estimateError:144`](AllocationReport.java#L144), [`isEstimateErrorMaterial:149`](AllocationReport.java#L149) | [`estimateIsMeasuredAgainstTheJvmCounters:67`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L67) †, [`theErrorIsMaterialFromOnePercent:284`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L284) |
| **R23** | Rate = bytes over the span in seconds; an empty span counts as 1 ns | [`seconds:111`](AllocationReport.java#L111) | [`zeroLengthRecordingDoesNotDivideByZero:513`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L513) |
| **R24** | There is one warning when R8 or R9 took something out, and none otherwise. The platform samples R5 took out are told by `droppedNote` | [`warnings:94`](AllocationReport.java#L94), [`droppedNote:102`](AllocationReport.java#L102) | [`withoutVirtualThreadsThereIsNoWarning:294`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L294) |
| **R25** | Package roots are the first two segments of the package of each culprit class outside the JDK, or its only one, ranked by bytes: what `--app` accepts. The culprit is the innermost frame outside the JDK. A class without a package is `(default package)` | [`packageRoots:181`](AllocationReport.java#L181) | [`packageRootsNameWhatAppCanBePointedAt:470`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L470) † |
| **R26** | A report without counters is explained when the read was a time window, `ThreadAllocationStatistics` was enabled at the window's end (`info.isEnabledAt(type, info.endNanos())`: a setting can change between chunks), no `--class` was given and the window holds no reading of any thread, filtered threads included (`counterRead` is false) | [`isCounterOutsideWindow:127`](AllocationReport.java#L127) | [`aReadingOfAThreadLeftOutIsStillAReading:295`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L295), [`theCounterSettingIsReadAtTheWindowsEnd:313`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L313) |
| **R27** | The timeline puts each event that counts, TLAB events too, at its own time. Its buckets add up to `totalBytes` | [`replay:350`](AllocationCollector.java#L350) | [`theTimelineAddsUpToTheEstimate:329`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L329) |

### Two recordings

| Rule | | Code | Test |
|---|---|---|---|
| **R28** | Rates are compared, never totals. A key missing on one side counts as 0 there | [`compare:56`](AllocationDiff.java#L56) | [`diffComparesRatesNotTotals:522`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L522) † |
| **R29** | Threads and classes match by name, sites by the name of R18. The stack shown is the current side's, or the baseline's when the site is gone. Both sides' samples are given | [`AllocationDiff.sites:47`](AllocationDiff.java#L47) | [`aSiteThatMovedIsOneRowOfTheDiff:557`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L557) † |
| **R30** | Rows are ordered by absolute change, largest first, and cut to `top`, in an immutable list. Equal rows are in the order of their key's text (`toString()`; a site's label) | [`compare:56`](AllocationDiff.java#L56) | [`diffComparesRatesNotTotals:522`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L522), [`equalChangesAreInTheOrderOfTheirText:352`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L352) |
| **R31** | Ratio = change over the baseline rate. From 0 it is `+Infinity`, and 0 when both are 0 | [`ratio:87`](AllocationDiff.java#L87) | [`diffComparesRatesNotTotals:522`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L522) |
| **R32** | The warning of R24 is given once, with the counts of both sides | [`AllocationDiff.warnings:21`](AllocationDiff.java#L21) | [`theWarningOfTwoRecordingsIsGivenOnce:363`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationContractTest.java#L363) |

### Life cycle

| Rule | | Code | Test |
|---|---|---|---|
| **R33** | One collector reads one recording, on one thread. `report()` before `finish`, and `timeline()` without a bucket, throw `IllegalStateException`; so does `timeline()` before `finish` | [`report:463`](AllocationCollector.java#L463), [`timeline:470`](AllocationCollector.java#L470) | [`allocationCollectorAttributesBytesToTheAllocatingThread:389`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L389) |
| **R34** | No rule changes what another one sees. Births (R6), stretches, the bound (R12, R9) and the estimate in a stretch (R13) are determined from the events as recorded, before R8 and R9 take anything out; R13 alone leaves out the samples of R5 | [`countedTime:290`](AllocationCollector.java#L290) | the cases of section 7 |

## 5. Interface

Names, types and order are fixed: the callers and the tests compile against them.

<details>
<summary><b>AllocationCollector</b></summary>

```java
public final class AllocationCollector implements JfrReader.Sink {
    public static final String SAMPLE;             // jdk.ObjectAllocationSample
    public static final String IN_TLAB;            // jdk.ObjectAllocationInNewTLAB
    public static final String OUTSIDE_TLAB;       // jdk.ObjectAllocationOutsideTLAB
    public static final String THREAD_STATISTICS;  // jdk.ThreadAllocationStatistics
    public static final String THREAD_START;       // jdk.ThreadStart
    static final long TLAB_BUCKET_NANOS = 100_000_000L;

    public AllocationCollector(Predicate<String> threads, Optional<Glob> classes);
    public AllocationCollector(Predicate<String> threads, Optional<Glob> classes, long timelineBucketNanos);

    public void begin(Interner interner);
    public Set<String> eventTypes();               // the five above
    public void accept(RecordedEvent e);
    public void accept(RecordedEvent e, int kind); // kind: an EventKinds tag; any other kind is ignored
    public void finish(RecordingInfo info);
    public AllocationReport report();
    public Series timeline();

    // One event whose fields are already read: how the tests feed the collector. Same rules as accept:
    // a weight of 0 or less, a negative reading and the start of a virtual thread have no effect.
    @TestOnly void sample(ThreadRef thread, long timeNanos, long weight, String cls, Stack site);
    @TestOnly void tlab(ThreadRef thread, long timeNanos, long size, String cls, Stack site);
    void counter(ThreadRef thread, long timeNanos, long allocated);
    void started(ThreadRef thread, long timeNanos);
}
```

</details>

<details>
<summary><b>AllocationReport</b></summary>

```java
public record AllocationReport(
        RecordingInfo info, String source, long totalBytes, long samples, long events,
        Map<String, Long> countedByThread,
        Map<String, Long> byThread, Map<String, Long> byClass, Map<Stack, Long> bySite,
        Map<String, Map<String, Long>> classByThread, Map<String, Map<Stack, Long>> siteByThread,
        Support support, Dropped virtualFirsts, Dropped carrierHistory,
        Map<String, Long> estimatedWhileCounted, boolean classFiltered, boolean filteredOut,
        boolean counterRead) {

    static final double ROW_COVERED = 0.95;
    public static final String NO_COUNTER_IN_WINDOW;  // section 6
    public static final String NOT_BY_CLASS;          // section 6

    // Shorter constructors, for reports built by hand. Each takes the components in order, up to:
    //   classFiltered  (filteredOut = false)
    //   virtualFirsts  (carrierHistory = NONE, estimatedWhileCounted = null, both flags false)
    //   support        (also virtualFirsts = NONE)
    // All three: counterRead = countedByThread is not empty; @TestOnly.

    public record Dropped(long samples, long bytes) { public static final Dropped NONE; }   // 0, 0
    public record Row<K>(K key, long bytes, double share) { }
    public record SiteRow(String label, Stack stack, long bytes, double share, long samples, int stacks,
            long virtualBytes) { }

    public record Support(Map<String, Long> byThread, Map<String, Long> byClass, Map<Stack, Long> bySite,
            Map<String, Long> virtualBytesByThread, Map<String, Long> virtualBytesByClass,
            Map<Stack, Long> virtualBytesBySite) {
        public static final Support NONE;             // six empty maps
        public Support(Map<String, Long> byThread, Map<String, Long> byClass, Map<Stack, Long> bySite);
        public static String withVirtual(long samples, long bytes, long virtualBytes);
        public static String virtualNote(long bytes, long virtualBytes);
        // 0 for a key that is absent:
        public long samplesOfThread(String name);
        public long samplesOfClass(String name);
        public long samplesOfSite(Stack stack);
        public long virtualBytesOfThread(String name);
        public long virtualBytesOfClass(String name);
        public long virtualBytesOfSite(Stack stack);
    }

    public String noEvents();
    public List<String> warnings();
    public String droppedNote();
    String virtualCounts();
    static String virtualWarning(String counts);
    public double seconds();
    public double rate();                             // of totalBytes
    public double rate(long bytes);
    public boolean hasCounters();                     // countedByThread is not empty
    public boolean isCounterOutsideWindow();
    public long countedBytes();                       // sum of countedByThread
    public long estimatedOnCountedThreads();          // sum of estimatedWhileCounted
    public double countedCoverage();                  // 0 when totalBytes is 0
    public double estimateError();
    public boolean isEstimateErrorMaterial();
    public Optional<Long> counted(String thread);
    public List<Row<String>> threads(int top);
    public List<Row<String>> classes(int top);
    public List<Row<Stack>> sitesByStack(int top);    // one row per stack; @TestOnly
    public List<SiteRow> sites(SiteKey key, int top);
    Map<String, SiteRow> fold(SiteKey key);           // the same rows by label, unranked
    public List<Row<String>> packageRoots(int top);
    public List<Row<String>> classesOf(String thread, int top);
    public List<Row<Stack>> sitesOf(String thread, int top);
    <K> List<Row<K>> rank(Map<K, Long> map, int top);
}
```

</details>

<details>
<summary><b>AllocationDiff</b></summary>

```java
public record AllocationDiff(AllocationReport baseline, AllocationReport current) {
    public record Delta<K>(K key, double beforeRate, double afterRate) {
        public double delta();                        // afterRate - beforeRate
        public double ratio();
    }
    public record Site(String label, Stack stack, long beforeSamples, long afterSamples) { }

    public List<String> warnings();
    public Delta<String> total();                     // key "total"
    public List<Delta<String>> threads(int top);
    public List<Delta<String>> classes(int top);
    public List<Delta<Stack>> sitesByStack(int top);  // @TestOnly
    public List<Delta<Site>> sites(SiteKey key, int top);
    <K> List<Delta<K>> compare(Map<K, Long> before, Map<K, Long> after, int top);
}
```

</details>

## 6. Exact texts

The writers print these unchanged. `{…}` is filled in; bytes are formatted by `Bytes.format`, counts have no separators.

<details>
<summary><b>Every text</b></summary>

| From | Text |
|---|---|
| `Support.withVirtual` | `{samples}` followed by `virtualNote`: `84`, `482 (93% virtual)` |
| `virtualNote`, no virtual bytes | empty |
| `virtualNote`, all bytes virtual | ` (all virtual)` |
| `virtualNote`, rounds to less than 1 % | ` (<1% virtual)` |
| `virtualNote`, otherwise | ` ({n}% virtual)`, rounded half up, at most 99 |
| `virtualCounts` | `{n} first samples of virtual threads, {bytes}`, then, if R9 took any out, `, and {n} later ones heavier than the recording's counted allocation, {bytes}`. For 1: `first sample`, `later one`. `none` when both are 0. Under `--class` the first number can be 0 and the second not: `0 first samples of virtual threads, 0 B, and …` |
| `droppedNote`, if R5 took out any platform sample | `; the first sample of each of {n} threads not seen starting in the recording is left out, as its weight can reach back before it`. For 1: `; the first sample of 1 thread not seen starting in the recording is left out, as its weight can reach back before it`. `n` is `events − samples − virtualFirsts.samples − carrierHistory.samples`; empty at 0 |
| `noEvents`, filtered | `No allocation events of the threads and classes selected: --thread and --class match the names 'jfrq alloc' prints without them.` |
| `noEvents`, otherwise | `No allocation events. Record with the 'profile' settings, or enable jdk.ObjectAllocationSample.` |
| `NO_COUNTER_IN_WINDOW` | `none in the window: the JVM writes its allocation counters at chunk edges, and a window inside one chunk holds no reading` |
| `NOT_BY_CLASS` | `not shown under --class: the JVM's allocation counters are per thread and cover every class` |

`virtualWarning(counts)`:

```text
allocation on virtual threads is under-counted, and can still be over-counted: {counts}, not counted, because a sample is weighed by its carrier's allocation since the carrier was last sampled, which can reach back before the recording; a virtual thread that moved to a carrier not yet sampled carries that history on a later sample, kept when it weighs less than the recording's counted allocation (docs/design/alloc.md)
```

`AllocationReport.warnings` passes `virtualCounts()` and appends:

```text
; a row's samples marked 'virtual' give the share of its bytes from samples taken on virtual threads, which are its carriers' bytes
```

`AllocationDiff.warnings` passes `baseline {virtualCounts}; current {virtualCounts}` and appends nothing.

`IllegalStateException`: `no recording has been read` from `report()`; `no timeline: no bucket was asked for, or no recording has been read` from `timeline()`.

</details>

## 7. Worked cases

These are the test specification. `400@2` is a sample of 400 bytes taken at 2 s; `1000→4000 @1,10` is a counter read as
1000 at 1 s and 4000 at 10 s. `vt` threads are virtual, the others platform. The recording lasts 10 s unless the case says otherwise. Cases marked † build
the report by hand, so R5 takes nothing out of them.

| Case | Rules | In | Out |
|---|---|---|---|
| [`aVirtualThreadLosesItsFirstSampleAndTheReportSaysHowMuch:103`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L103) | R4 R5 R8 | `worker` 400@2, 100000@1<br>`vt-1` 700@4, 5000000@3<br>`vt-2` 900@3 | total 1100, 2 samples of 5 events<br>`virtualFirsts` 2, 5 000 900 B |
| [`aLaterVirtualSampleHeavierThanEverythingCountedIsCarrierHistory:138`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L138) | R8 R9 R11 | carrier counter 1000 MB→1010 MB @1,9<br>`vt-1` 300@2, 4 MB@3, 900 MB@4, 9 MB@5 | total 13 MB, all marked virtual<br>`virtualFirsts` 1, 300 B<br>`carrierHistory` 1, 900 MB |
| [`withoutCountersEveryLaterVirtualSampleIsKept:179`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L179) | R9 | `vt-1` 300@2, 900 MB@4, no counter | total 900 MB |
| [`aLateCarrierWeightIsFoundAmongOrdinarySamples:21`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationHistoryTest.java#L21) | R10 | carrier counter grows 512<br>one `vt`: 1@2, weights 1 to 256 just after 3 s, 900 MB@4, 1@5 | total 32 897, 257 samples<br>`carrierHistory` 1, 900 MB |
| [`theCounterIsSetAgainstTheSamplesOfItsOwnStretch:191`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L191) | R5 R6 R12 R13 R21 | the third picture, with readings<br>`steady` 1000→4000 @1,10<br>`late` starts at 1 s, 300→300 @5,10<br>`gone` 0→100 @0,4 | growth 3000, 300, 100<br>rows 3070, 300, 1000<br>error 0; `gone` shows no counter |
| [`aThreadStartAfterTheThreadWasSeenIsNotItsBirth:239`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L239) | R5 R6 | `main` counter 20000000→20000400 @0,10<br>20000000@0, 400@2, `ThreadStart` at 5 s | row 400, growth 400 |
| [`equalReadingsKeepTheEarliestAndLatestCounterTimes:46`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationHistoryTest.java#L46) | R12 R13 | counter 1000@3, 1500@7, 1000@1, 1500@9<br>1000@0, 80@1, 120@5, 300@9, 200@9 s + 1 ns | total 700<br>growth 500, estimate in the stretch 500 |
| [`theTlabEventsAreSetAgainstTheirCounterOverItsOwnStretchToo:259`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L259) | R1 R14 R21 | `worker` starts at 1 s, counter 500@5<br>TLAB 500@2, 900@8 | row 1400, growth 500, no counter on the row |
| [`tlabEventsOnAVirtualThreadAreNotMarkedVirtual:280`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L280) | R2 R11 | `vt-1` TLAB 500@2, 700@3 | total 1200, 0 B virtual |
| [`aThreadFilterKeepsOnlyTheMatchingThreadsEstimateAndCounters:323`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L323) | R1 R15 | `keep-1` 50@0, 3000@2, counter 1000→4000 @1,10<br>`other` 60@0, 7000@2, counter 0→7000 @1,10 | no filter: 10000<br>`keep-*`: 3000, growth 3000<br>`nope-*`: 0, and the source is still the samples |
| [`aThreadLeftOutStillDatesItsFirstSampleForTheCarrierBound:594`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L594) | R6 R9 R15 | `main` 100@0, starts at 1 s, counter 1000 MB→1010 MB @2,9<br>`vt-1` 300@3, 4 MB@4, 900 MB@5, 9 MB@6 | `vt-1` 13 MB, `carrierHistory` 1<br>the same with `--thread vt-*` |
| [`aWeightlessEventLeftOutDoesNotDateItsThread:619`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L619) | R2 R6 R15 | `main` 0@0, starts at 1 s, 100@2, the same counter<br>`vt-1` 300@3, 900 MB@5, 9 MB@6 | `main` is born, so the bound is 1010 MB<br>`vt-1` 909 MB, `carrierHistory` 0 |
| [`aClassFilterKeepsOnlyThoseClassesAndShowsNoCounter:346`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L346) | R16 R26 | `--class byte[]`<br>`worker` `[B` 50@0, `String` 60@1, `[B` 3000@2, counter 1000→4100 @1,10<br>`late` `String` 999@0, `[B` 500@1 | `worker` 3000, `late` 500<br>no counters |
| [`everyPathThroughOneMethodIsOneRow:419`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L419) | R18 R19 | three stacks through `NodeId.parse`: 300, 200, 100 | one row: 600, 3 stacks, 3 samples, the stack of 300 |
| [`appPrefixesAttributeToTheCallerThatOwnsThePath:445`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L445) † | R18 | two library methods, 200 and 100, under one `com.app` caller | two rows; with `--app com.app`, one of 300 |
| [`packageRootsNameWhatAppCanBePointedAt:470`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L470) | R25 | `com.app.Node` 300, `org.lib.NodeId` 200, a JDK-only stack 100 | `com.app`, `org.lib` |
| [`estimateIsMeasuredAgainstTheJvmCounters:67`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L67) | R22 | growth 1000 on `worker`, estimated 1070; 500 on a thread without a counter | error +7 %, coverage 68 % |
| [`diffComparesRatesNotTotals:522`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L522) | R28 R30 R31 | 1500 in 10 s against 1400 in 20 s | 150 → 70 B/s, ratio −80/150 |
| [`aSiteThatMovedIsOneRowOfTheDiff:557`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L557) | R28 R29 R31 | one method by two paths, 600 and 300 in 1 s, then nothing | one row: 900 → 0 B/s, samples 2 → 0, ratio −1 |
| [`ranksAndShares:491`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L491) † | R20 R23 | `worker` 800, `loop` 200 | `worker` first with share 0.8; 100 B/s; `top` 1 gives one row; an unknown thread gives empty tables |
| [`zeroLengthRecordingDoesNotDivideByZero:513`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L513) † | R23 | 10 bytes in a recording of 0 s | a rate above 0 |
| [`withoutVirtualThreadsThereIsNoWarning:294`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L294) | R24 | `worker` 400@1, 400@2 | no warning |

Two cases run on real recordings: [`virtualThreadsDoNotReportTheirCarriersHistory:370`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationTest.java#L370)
(carriers allocate 1 GB before the recording, virtual threads 64 MB in it; their estimate is at most twice what the JVM
counted) and [`allocationCollectorAttributesBytesToTheAllocatingThread:389`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L389)
(the error stays below 25 %).

## 8. Performance

`accept` runs once per event and is the hot path. `finish` runs once.

| Rule | | Code |
|---|---|---|
| **P1** | An event costs a fixed number of table probes, whatever the recording's length; only a TLAB event that arrives late may search its thread's buckets. `--thread` is tested before the class and the stack are read | [`arrive:171`](AllocationCollector.java#L171) |
| **P2** | An event whose thread, class and stack were seen before creates no object in this package. A sample may add at most 32 bytes to flat lists of primitives, which grow by blocks: a list that doubles copies what it holds | [`addTo:241`](AllocationCollector.java#L241) |
| **P3** | TLAB events come by the million. They add nothing per event, and about 16 bytes per thread and 100 ms in which it allocated (R14), the free room of a growing list or table not counted. Once a sample of weight above 0 has been seen, they keep no time at all. A timeline (R27) may add 16 bytes per event that counts, of either family | [`addToBucket:551`](AllocationCollector.java#L551) |
| **P4** | Everything else grows with the number of distinct threads, classes and stacks, and with the pairs of thread and class and of thread and stack that occur | [`ThreadEntries:526`](AllocationCollector.java#L526) |
| **P5** | `java.util` collections, streams and boxed numbers appear only from `finish` on | [`publish:397`](AllocationCollector.java#L397) |
| **P6** | No threads, no locks, no mutable static state: two recordings can be read at once by two collectors | |

[`AllocationBench:25`](../../../../../../test/java/dev/jfrq/core/alloc/AllocationBench.java#L25) measures it: 250 000 events of 1500 threads,
5000 stacks and about 50 000 pairs of both, as in real recordings of a server. Each event comes twice, so the second pass
finds every key known. **Cost** is the mean over both passes with `finish` included: work moved there is not free.

| On an Apple M2 Max with JDK 25.0.5 | Samples | TLAB events |
|---|---|---|
| Limit, second pass: time per event | 110 ns | 110 ns |
| Limit, second pass: allocated per event | 48 B | 48 B |
| This implementation, second pass | 81 ns, 24 B | 103 ns, 39 B |
| This implementation, cost | 136 ns, 127 B | 153 ns, 140 B |

### The best implementation

Several implementations can be correct. The best one is found in this order:

1. **Correct.** It passes every test, and agrees with the other implementations on random input. A failure excludes it.
2. **Within the limits** above and the rules P1 to P6 and S1 to S10. A failure excludes it.
3. **Cheapest.** The lowest mean cost of the two families. Within 10 % of the lowest counts as equal: parsing an event
   costs more than all of this package, so nobody can notice it. A synthetic load alone decides nothing; the order must
   hold when real recordings are replayed.
4. **Simplest.** Of the equal ones, the one with the fewest lines of code, comments and blank lines left out.

## 9. Code standard

The code follows the [Java Coding Standard v2.0.1](https://github.com/marregui/java-standard/blob/v2.0.1/STANDARD.md)
as the repository's [coding guidelines](../../../../../../../../CODING-GUIDELINES.md) apply it. Every rule there binds.
These decide the shape of this package.

| Rule | | Standard |
|---|---|---|
| **S1** | The hot path is `accept` and all it calls: primitives, the maps of `coll`, no stream, no capturing lambda, no box, no `Optional`. `finish`, the report and the diff are final reporting, where `java.util` is allowed | G-1.1, G-1.3, G-10.7 |
| **S2** | What is known about one key is kept together and found with one probe; the result of a probe is used, not repeated | G-1.5, G-1.8 |
| **S3** | An event's field is read once, and nothing is computed that no rule uses | G-3.1, G-13.5 |
| **S4** | The methods that tests feed take the same path as `accept`. A member that only tests use is marked `@TestOnly` | G-13.5 |
| **S5** | A time carries its unit in its name: `timeNanos`, `startNanos` | G-14.13 |
| **S6** | Constants, fields, constructors, public methods, private methods, nested types, in this order. The collector's methods follow the `Sink` protocol instead | G-10.1 |
| **S7** | A number that changes the result says where it comes from | G-10.12 |
| **S8** | "No entry" and "no value" are different constants, each named | G-1.2 |
| **S9** | A comment says why, in `///`, and cites the rule it serves. It does not repeat the code or this file | G-10.4 |
| **S10** | `final` on all that is not reassigned; lines of at most 120 characters | G-10.2, G-10.8 |

## 10. Rebuilding the package

| | |
|---|---|
| **Given** | This file, and the packages of section 1 |
| **Produce** | The three classes of section 5, and one test per case of section 7 |
| **Free** | Everything private: names, helpers, nested types, data structures, algorithms, initial capacities. The column *Code* above names private members of today's implementation; they bind nobody |
| **Fixed** | Sections 3 to 6, section 9, and the repository's [coding guidelines](../../../../../../../../CODING-GUIDELINES.md) |
| **Accepted when** | The existing tests pass against the new classes, `jfrq alloc --json` prints the same as before for the same recordings, and `AllocationBench` stays within section 8 |

**State.** Rebuilt on 2027-01-02 from this file alone, seven times, by writers who could not see the earlier code. Each
followed another design. The one beside this file was chosen as section 8 says. Afterwards R9 was corrected twice and the R26
setting once, in this file first; all seven had followed the earlier text to the letter.

| Design | Random input against the rules | Samples, second pass | TLAB, second pass | Mean cost | Real recordings | Lines |
|---|---|---|---|---|---|---|
| **One entry per pair of thread and key (chosen)** | agrees | 81 ns, 24 B | 103 ns, 39 B | 145 ns | 71 ns | 908 |
| Log of columns, all rules in `finish` | differs in R6 | 72 ns, 28 B | 146 ns, 67 B: over | 183 ns | | 969 |
| Cube of (thread, class, stack) | agrees | 73 ns, 24 B | 139 ns, 78 B: over | 142 ns | | 1010 |
| Linked entry objects | agrees | 64 ns, 23 B | 115 ns, 154 B: over | 146 ns | 71 ns | 928 |
| Entries behind last-seen caches | agrees | 94 ns, 25 B | 94 ns, 39 B | 153 ns | 75 ns | 991 |
| Fewest lines | agrees | 76 ns, 24 B | 141 ns, 154 B: over | 225 ns | 100 ns | 740 |
| One type per family | agrees | 69 ns, 24 B | 113 ns, 39 B: over | 165 ns | 70 ns | 1065 |
| The code before | older rules | 199 ns, 39 B | 190 ns, 39 B: over | 222 ns | 119 ns | 956 |

*Real recordings* is the mean time per event over six of them, 51 000 to 282 000 events each, replayed without the parser.

## 11. Known defects and gaps

None of the rules is known to be wrong. Defects that the first version of this contract had written down as rules, and
which are now corrected: a window over one chunk edge lost most virtual-thread allocation (R9,
[#99](https://github.com/marregui/jfrq/issues/99)); a sample of weight 0 emptied the timeline and the counters of a
recording with TLAB events (R2); a window was said to hold no reading when `--thread` had left the readings out (R26); a
twin of a first sample escaped the bound, and so did all but the 256 heaviest samples (R10).

The measurements that led to these rules are in the [design page](../../../../../../../../docs/design/alloc.md).
