# Contract: `dev.jfrq.core.jfr`

**Given a JFR file and, optionally, a window of time, the package hands every event of it to the analyses that want it,
once, and states the facts that bound their answers: the span, the settings in force at each instant, and what is
missing.**

This file is the product; the Java beside it is one implementation. Rules have permanent ids: `R9` in a code comment is
R9 below. Each rule links to the line that implements it and to a test of it.

![A file is scanned for its chunks. Its complete chunks form runs. One pass reads the runs inside the window and feeds the sinks. RecordingInfo carries the span, the settings, the counts and the warnings.](../../../../../../../../docs/images/contract-jfr-map.svg)

| To learn | Read |
|---|---|
| what goes in and what comes out | [1](#1-inputs), [2](#2-outputs) |
| which bytes of a file are read | [3](#3-rules-chunks) |
| which time is read, and which events | [4](#4-rules-the-window), [5](#5-rules-the-read) |
| what a setting was at an instant | [6](#6-rules-settings) |
| how an event is cut, how a field is read | [7](#7-rules-time-outside-the-span), [8](#8-rules-fields-types-and-names) |
| how to rebuild the package | [9](#9-interface) to [14](#14-rebuilding-the-package) |
| what is wrong or unproven today | [15](#15-known-defects-and-gaps) |

## 1. Inputs

Times are epoch nanoseconds in a `long`. Every interval is half-open: `[start, end)`. "Absent" is `Nulls.LONG_NULL`.

**The file.** A recording is a sequence of chunks. Files can be joined end to end, cut, damaged, or copied while the JVM
still writes them. Each chunk starts with a header of 68 bytes. Its numbers
are big-endian and, but for the state, signed:

| Byte | Size | Holds |
|---|---|---|
| 0 | 4 | the magic: `F` `L` `R` and a zero byte |
| 4 | 2 + 2 | major and minor version. JDK 9 and later write major 2 |
| 8 | 8 | size of the chunk in bytes, header included |
| 16 | 8 | position of the last constant pool event, from the chunk's start |
| 24 | 8 | position of the metadata event, from the chunk's start |
| 32 | 8 | start, epoch nanoseconds |
| 40 | 8 | duration, nanoseconds |
| 64 | 1 | state, unsigned: 0 when the JVM has closed the chunk, else the number of flushes so far |
| 67 | 1 | flags: bit 0 set means that the numbers in events are compressed |

| Event in a chunk | Starts with | Compressed | Not compressed |
|---|---|---|---|
| metadata, type 0 | size, type | LEB128 each | 4 bytes, 8 bytes |
| constant pool, type 1 | size, type, start, duration, delta | LEB128 each | 8 bytes each |

LEB128 here: seven bits per byte, lowest first, the high bit set when another byte follows; a ninth byte holds eight
bits and is the last. Every number is a signed `long`. `delta`
leads from this pool event to the one before it, and is 0 in the first.

**What the JVM guarantees.** The chunks of one recording abut. Each chunk writes every setting again shortly after it
starts, all settings of one type with one time. Events arrive in file order, which is not time order. The parser recycles
the event object after each call.

**Used from other packages.** `model.Interval` (throws when its end is before its start; `clampTo` cuts it to a window,
and puts an interval outside the window at the nearer edge with length 0), `model.Interner` and `model.ThreadRef`,
`util.Durations` (parsing and printing), `util.TestOnly`, and the collections of `coll`.

## 2. Outputs

| Output | Holds | Read by |
|---|---|---|
| events | each event, to each sink that wants it, with its `EventKinds` tag | every collector |
| `RecordingInfo` | see below | every report and writer |
| `Chunks` | headers and damaged stretches, without a parse | `JfrReader`, `jfrq-live` |
| `OutsideSpan` | counted events with time outside the span | the reports of waits, stalls and the like |
| `Window` | `--from` and `--to` before a file is known | the command line |

`RecordingInfo` holds:

| Component | Holds |
|---|---|
| `file` | the file that was read |
| `span` | the time the answer covers: `fileSpan`, or the window clipped to it |
| `chunks` | how many complete chunks the file holds, those outside a window included |
| `eventCounts` | events handed to the sinks, per type name; 0 for a type whose events all lie outside the window or could not be read. In name order |
| `settings` | per type, setting name to the value read last, as JFR wrote it. Both levels in name order |
| `threads` | every thread that is the event thread of a counted event, in `ThreadRef.ORDER` |
| `warnings` | what limits the answer (section 10), in the order damage, joins, unreadable events, failed sinks |
| `fileSpan` | the earliest chunk start to the latest chunk end |
| `settingHistory` | per type, its settings in time order, only where a value changed (R33) |
| `windowed` | whether `--from` or `--to` was given |

All collections are unmodifiable copies, and keep their order from run to run.

## 3. Rules: chunks

| Rule | | Code | Test |
|---|---|---|---|
| **R1** | A scan starts at byte 0 and moves from stretch to stretch. Each stretch is a chunk (`headers`) or damage (`damaged`). Together, in file order, they cover the file with no gap and no overlap, up to its end or through the first unfinished chunk (R4) | [`scan:78`](Chunks.java#L78) | [`scansAgreeWithTheLiteralModel:69`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L69) |
| **R2** | A file shorter than 68 bytes, or that does not start with the magic, is refused with an `IOException`, and so is one that cannot be opened | [`scan:78`](Chunks.java#L78) | [`junkAndEmptyFilesAreRefusedWithAPlainMessage:594`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L594) |
| **R3** | A magic with a major version other than 2, where a stretch of at least 68 bytes starts, refuses the whole file with an `IOException`, also behind complete chunks. The search of R8 passes over such a header | [`scan:78`](Chunks.java#L78) | [`anotherVersionRefusesTheFileUnlessItLiesInDamage:95`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L95) |
| **R4** | A chunk is **unfinished** when its state is not 0, its size is 0 or its duration is 0. This is tested after R3 and before R5. An unfinished chunk is the last of `headers` and ends the scan: nothing behind it is read or reported | [`Header.isInProgress:53`](Chunks.java#L53) | [`anUnfinishedChunkEndsTheScan:109`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L109), [`aCopyOfALiveChunkIsRefusedBeforeTheParserCanHangOnIt:142`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L142) |
| **R5** | A finished chunk is **intact** when all of this holds, and damage otherwise. Its size is at least 68 and at most the bytes left in the file. Its duration is above 0, and start plus duration fits a `long`. Its metadata position is at least 68 and inside the chunk; an event of type 0 is there, with a size above 0 that ends inside the chunk or at its end, and its two numbers end there too. Its constant pools chain (R6) | [`isIntact:184`](Chunks.java#L184) | [`theMetadataMustLieInsideItsChunk:123`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L123), [`aHeaderWithAnImpossibleSpanIsDamage:173`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L173) |
| **R6** | The pools **chain** when, from the last pool's position, each step finds an event of type 1 of at least 7 bytes, at 68 or later, that ends no later than the pool it was reached from begins (the last one: than the chunk ends), as do its five numbers, until a delta of 0. Position plus `delta` is the next step. The first pool may lie anywhere | [`isPoolChain:202`](Chunks.java#L202) | [`aBrokenPoolChainIsDamage:152`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L152), [`aChunkWhoseFirstPoolIsNotBehindItsHeaderIsIntact:510`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L510) |
| **R7** | An intact chunk is still damage when it was cut and another file joined: its end is neither the end of the file nor the place of a magic (four bytes, whatever follows), and the search of R8 finds a chunk that starts after its first byte and before its end. The damage ends where that one starts, wherever that one ends. When the search finds none, the chunk is whole | [`scan:78`](Chunks.java#L78) | [`aFirstChunkCutInsideItsLastPoolIsNeverIntact:447`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L447) |
| **R8** | Damage runs to the next chunk: the first later byte where a magic, major version 2 and a finished, intact chunk (R4, R5; not R7) start. Without one it runs to the end of the file. So an unfinished chunk behind damage is part of the damage, and so are the header copies that every flush leaves inside a chunk. A chunk found so is judged as any other (R7): two stretches of damage can follow one another, and stay two | [`nextChunk:276`](Chunks.java#L276) | [`anUnfinishedChunkBehindDamageIsPartOfIt:190`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L190), [`aCutChunkWithARecordingAppendedReadsTheRecordingAndNamesTheCut:298`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L298) |
| **R9** | Fewer than 68 bytes left are damage without a header, whatever they hold | [`scan:78`](Chunks.java#L78) | [`sixtySevenBytesAreNeverAHeader:202`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L202) |
| **R10** | Damage keeps the start and duration its header declares when it begins with a magic and they are a valid span (R5). Otherwise its start is absent, its duration 0, and `hasHeader()` is false. A start of the smallest `long` cannot be told from an absent one | [`Damage.hasHeader:68`](Chunks.java#L68) | [`aHeaderWithAnImpossibleSpanIsDamage:173`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L173) |
| **R11** | The scan covers the length the file has when the scan starts. Bytes added later are ignored. When the file becomes shorter and the scan needs a byte that is gone, it ends with an `IOException`. A read reads what was scanned: when the file has another length by the time of the pass, R31 applies | [`readFully:151`](Chunks.java#L151) | [`aFileThatShrinksUnderTheScanIsAnIoException:214`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L214) |
| **R12** | `complete()` counts the finished headers, `count()` all. `isTruncated()`: there is damage. `isInProgress()`: the last header is unfinished. `startNanos()` is the earliest start and `endNanos()` the latest end over all headers, an unfinished one included; 0 without headers | [`complete:366`](Chunks.java#L366) | [`theViewsOfAScan:232`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L232) |
| **R13** | `readableInPlace()`: the JDK parser, which stops at the first damage, reaches every header. True when there is no damage, no header, or the first damage lies behind the last header | [`readableInPlace:313`](Chunks.java#L313) | [`theViewsOfAScan:232`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L232) |
| **R14** | `copyComplete` writes the finished chunks in file order, byte for byte and nothing else, over whatever the target held; it creates a target that is missing. A chunk that can no longer be read whole is an `IOException` | [`copyComplete:318`](Chunks.java#L318) | [`aCopyHoldsTheFinishedChunksAlone:256`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L256) |

## 4. Rules: the window

| Rule | | Code | Test |
|---|---|---|---|
| **R15** | A bound is one of four forms, and keeps its text: `+D`, from the file's start; `-D`, back from its end; a UTC time of day as `LocalTime.parse` takes it (`15:15`, `15:15:30.5`); a timestamp as `Instant.parse` takes it, known by a `T` after the first character. The sign is looked at first. `D` is a duration of `Durations.parseNanos` whose last character is a letter, or exactly `0`; `infinity`, and a duration that a `long` of nanoseconds cannot hold, are refused. Anything else throws `IllegalArgumentException` | [`bound:28`](Window.java#L28) | [`theFormsOfABoundAtTheirEdges:273`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L273), [`signedZerosCanSelectBothFileEdges:25`](../../../../../../test/java/dev/jfrq/core/jfr/WindowBoundsTest.java#L25) |
| **R16** | A timestamp that does not fit a `long` of nanoseconds is held at the nearer limit, and so is one whose whole seconds alone do not fit. So is the instant that an offset gives when it is set against the file | [`saturatedNanos:158`](Window.java#L158) | [`aBoundPastTheNanosecondRangeClipsOrMissesAsItsInstantWould:218`](../../../../../../test/java/dev/jfrq/core/jfr/WindowTest.java#L218) |
| **R17** | A time of day is taken on the UTC day on which it falls inside the file, its start included and its end not. On more than one such day: `Outside`. On none: the day of the file's end when the time on that day is at or after the end, otherwise the day of the file's start. A file that ends at midnight ends on the new day | [`timeOfDay:128`](Window.java#L128) | [`aTimeOfDayFallsOnTheDayOfTheFileItIsInside:238`](../../../../../../test/java/dev/jfrq/core/jfr/WindowTest.java#L238) |
| **R18** | `resolve` gives the window clipped to the file: `from` is in it, `to` is not; a bound not given is the file's own. `from` is placed first, then `to` (R17), then they are compared. Two given bounds with `from` at or after `to` throw `Outside` with the text on order, before any clipping, unless `from` is placed at the largest `long` or `to` at the smallest (R16). A window with nothing of the file in it, one that only touches an edge included, throws `Outside` with the text on overlap | [`resolve:92`](Window.java#L92) | [`theTextsOfAWindowThatMisses:297`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L297), [`boundsParseInEveryFormAndBadOnesSayWhy:167`](../../../../../../test/java/dev/jfrq/core/jfr/WindowTest.java#L167) |
| **R19** | `emptyEdgeOrNull` is the one bound that alone leaves nothing of any file: `to` when it is an offset of 0 from the start or a timestamp held at the smallest `long`; otherwise `from` when it is an offset of 0 from the end or a timestamp held at the largest; otherwise `null` | [`emptyEdgeOrNull:76`](Window.java#L76) | [`aWindowThatMissesEveryFileIsKnownWithoutOne:193`](../../../../../../test/java/dev/jfrq/core/jfr/WindowTest.java#L193) |
| **R20** | `missesEveryFile` is true when R19 names a bound, and when both bounds have one form, not a time of day, and `from` is at or after `to` on every file. Otherwise false, which promises nothing | [`missesEveryFile:60`](Window.java#L60) | [`aWindowThatMissesEveryFileIsKnownWithoutOne:193`](../../../../../../test/java/dev/jfrq/core/jfr/WindowTest.java#L193), [`equalAbsoluteBoundsFailPreflight:47`](../../../../../../test/java/dev/jfrq/core/jfr/WindowBoundsTest.java#L47) |

## 5. Rules: the read

![Events against a window. One that starts before the window and ends in it is read, a point event at from is read, one at to is not. A whole read has no such test.](../../../../../../../../docs/images/contract-jfr-window.svg)

| Rule | | Code | Test |
|---|---|---|---|
| **R21** | Refused before any sink is called, in this order: an unfinished last chunk, with an `IOException`; no complete chunk, with an `IOException`; a window that misses the file, with `Window.Outside` | [`read:84`](JfrReader.java#L84) | [`aCopyOfALiveChunkIsRefusedBeforeTheParserCanHangOnIt:142`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L142), [`aFileCutInsideItsOnlyChunkIsRefusedInsteadOfReadAsEmpty:77`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L77) |
| **R22** | The span comes from the chunk headers alone, so it is the same whatever the sinks read | [`read:84`](JfrReader.java#L84) | [`theSpanIsTheSameWhateverTheEventTypesRead:236`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L236) |
| **R23** | The complete chunks form **runs**, numbered from 0 in file order. A run ends where the next chunk starts more than 1 ms before or after the end of the one before it. Each run is read with its own type ids, and a thread belongs to one run. A time between two chunks that a `long` cannot hold is the largest `long`, here and in R30 | [`runs:285`](JfrReader.java#L285) | [`aJoinedRunsSettingIsReadUnderItsOwnTypeIds:53`](../../../../../../test/java/dev/jfrq/core/jfr/JoinedRunsTest.java#L53), [`threadsOfDifferentRunsWithOneIdAndNameAreDifferentThreads:105`](../../../../../../test/java/dev/jfrq/core/jfr/JoinedRunsTest.java#L105) |
| **R24** | The life of a sink: `begin` once; then, for each run that overlaps the window, `run(n)` followed by that run's events; then `finish` once. A run that does not overlap the window is not read at all, its settings included. Sinks are called in the order given | [`Sink:48`](JfrReader.java#L48) | [`aSinkSeesItsLifeCycleInOrder:327`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L327) |
| **R25** | A sink that names no type gets every event; the others get the types they name. Of one event, the sinks that want everything are called first, then those that name its type, each group in the order given. With no sink at all every event is read and counted. `jdk.ActiveSetting` is always read and counted | [`Pass.resolve:659`](JfrReader.java#L659) | [`readerCollectsInfoAndDispatchesToSinks:63`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L63) |
| **R26** | With a window, an event is read when it starts before `to` and either starts at or after `from` or ends after `from`. An event that describes the recording (R45) is read wherever it lies. A window whose bounds resolve to the whole file still tests every event; a read without a window tests none | [`Pass.inWindow:560`](JfrReader.java#L560) | [`anEventThatStraddlesAnEdgeIsInAndNothingOutsideIs:113`](../../../../../../test/java/dev/jfrq/core/jfr/WindowTest.java#L113), [`aPointEventIsInAtFromAndOutAtTo:131`](../../../../../../test/java/dev/jfrq/core/jfr/WindowTest.java#L131) |
| **R27** | An exception from `accept` costs that sink that event, and nobody else anything: the other sinks get it, it is counted, the sink gets the later events and its `finish`. There is one warning per failing sink. An `Error`, or an exception from any other method of a sink, ends the read | [`Pass.accept:528`](JfrReader.java#L528) | [`aSinkThatFailsLeavesTheOtherSinksWhole:183`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L183), [`anErrorFromASinkEndsTheRead:229`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L229) |
| **R28** | An event the reader cannot read reaches no sink and no count, and its thread is not listed. One warning counts them all | [`Pass.unread:450`](JfrReader.java#L450) | [`anEventTheReaderCannotReadIsInNoCount:252`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L252) |
| **R29** | Each damaged stretch is a warning, in file order. It is called the end of a cut file only when it reaches the end of the file, and a cut chunk header only when it is also shorter than one | [`damage:186`](JfrReader.java#L186) | [`junkBehindTheLastChunkIsNotCalledACutHeader:366`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L366), [`damageBehindDamageIsNotCalledAChunk:376`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L376), [`aFileCutInsideTheNextChunksHeaderIsTruncated:198`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L198) |
| **R30** | Each pair of neighbouring complete chunks is judged, with a tolerance of 1 ms. Time from the first's end to the second's start, when damage with a header lies between them, is one warning. The second's start before or after the **previous end** is another. The previous end is the first's, or that of the last damage between them; when that damage has no header, this second check is left out | [`joins:242`](JfrReader.java#L242) | [`joinedRecordingsAreWarnedAbout:266`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L266), [`chunksCenturiesApartAreNotMisjudged:391`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L391), [`aCutChunkBetweenTwoRecordingsLeavesBothReadable:335`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L335), [`bytesThatAreNoChunkAreSkippedAndCounted:362`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L362) |
| **R31** | Complete chunks behind damage, the runs of a joined file, and the chunks of a file whose length changed since the scan, are read from a temporary copy (R14). It is gone when `read` returns or throws | [`read:84`](JfrReader.java#L84) | [`aCutChunkWithARecordingAppendedReadsTheRecordingAndNamesTheCut:298`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L298), [`aReadReadsWhatWasScanned:405`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L405) |

## 6. Rules: settings

A setting is a name and a value of one event type: `enabled`, `threshold`, `period`, `throttle`. A value of `null` in the
history says that it is **unknown** from there on. `enabled` is on when `Boolean.parseBoolean` says so.

| Rule | | Code | Test |
|---|---|---|---|
| **R32** | A chunk's settings describe it from its start. Of one type, those with the earliest time read from a chunk are dated to the chunk's start; a later one keeps its time. A setting is unknown from the file's start up to the first value, and from the start of each run that was read and whose first chunk wrote no setting of the type | [`stampedAtChunkStarts:337`](JfrReader.java#L337) | [`aRunsLateSettingsDescribeItsChunkFromItsStart:217`](../../../../../../test/java/dev/jfrq/core/jfr/JoinedRunsTest.java#L217), [`settingsFirstWrittenLaterAreUnknownBefore:235`](../../../../../../test/java/dev/jfrq/core/jfr/JoinedRunsTest.java#L235), [`aRunWithoutSettingsJoinedBehindHasThemUnknown:263`](../../../../../../test/java/dev/jfrq/core/jfr/JoinedRunsTest.java#L263) |
| **R33** | `RecordingInfo` puts each type's history in time order. Of several values of one setting at one instant only the last in the list given counts. A value equal to the one before it of the same name is dropped, as text, with `null` a value like any other | [`changesOnly:67`](RecordingInfo.java#L67) | [`ofTwoValuesAtOneInstantTheLastCounts:462`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L462) |
| **R34** | The value **at** an instant is the last written at or before it; before the first, it is the first. For a name the type's history does not hold, the value in `settings` holds at every instant, here and in R35 to R39. `isEnabledAt` and `thresholdNanosAt` read this value: unknown is not enabled, and a threshold that is unknown, missing or no duration is absent (`infinity` is one: the largest `long`). `thresholdNanosAt` does not ask whether the type was on | [`settingAt:392`](RecordingInfo.java#L392) | [`enabledIsAnsweredAtAnInstantFromTheSettingInForceThen:62`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingInfoTest.java#L62), [`aSettingAskedBeforeItsFirstStampIsTheFirstStamped:89`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingInfoTest.java#L89) |
| **R35** | `settingOver` lists the values over the span: the one at the span's start, dated to it, then each change before the span's end. For a name other than `enabled`, the parts where the type is known off are left out: a value then starts where the type comes on, and the same value again after such a part is not listed twice. Where `enabled` is unknown or missing, values apply. An unknown part is listed as `null`. The list is empty when it would hold no known value; R38 tells unknown from never set. An empty span has the value at its start | [`settingOver:309`](RecordingInfo.java#L309) | [`settingsAgreeWithTheLiteralModel:472`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L472), [`aSettingOverTheSpanHoldsOnlyWhereItsTypeIsEnabled:155`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingInfoTest.java#L155) |
| **R36** | `setting(type, "enabled")` is the value at the span's last nanosecond (at its start when it is empty). Any other name is the last value R35 lists. Empty when that is unknown or there is none. `isEnabled`, `threshold`, `period`, `throttle` and their `Nanos` forms answer from it: not known on is not enabled, and a value that is no duration (`endChunk`) is absent. So for a type that is off at the end, its threshold is the last one that applied | [`setting:185`](RecordingInfo.java#L185) | [`aSettingWrittenAtTheSpansEndIsNotInForceInIt:248`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingInfoTest.java#L248) |
| **R37** | Over the span, `isEnabledThroughout`: R35 lists `enabled`, always on and never unknown. `isEnabledAnywhere`: on in some part. `isThrottledAnywhere`: R35 lists a throttle that samples. A throttle samples when it is not blank and, trimmed, not `off` in any case | [`isEnabledThroughout:217`](RecordingInfo.java#L217) | [`overTheSpanASettingIsTheValueAtItsStartThenEachChangeInIt:105`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingInfoTest.java#L105) |
| **R38** | `isUnknownAt`: the file has an `enabled` setting of the type, and its value at the instant is unknown. `isUnknownAnywhere`: the file has the setting, and it is unknown in some part of the span, whether the type is on there or not. Both are false for a setting the file never holds | [`isUnknownAnywhere:238`](RecordingInfo.java#L238) | [`settingsAgreeWithTheLiteralModel:472`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L472) |
| **R39** | `largestPeriodNanos(type, n)` is the sampler spacing to allow for. Of the periods R35 lists that are durations, each has a time: from its date to the next listed one's (unknown ones and those that are no duration included) or the span's end, less the parts where the type is known off. A period listed twice has two times. A period **spaced** samples when its time is at least the period. The answer is the longest that spaced or, when there are any, the longest of those that did not and whose time is at least `n` (1 or more) times the longest that did, if it is longer. When none spaced, the longest of all; without any, absent | [`largestPeriodNanos:250`](RecordingInfo.java#L250) | [`aPeriodShorterLivedThanItselfDoesNotSetTheCadence:208`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingInfoTest.java#L208), [`settingsAgreeWithTheLiteralModel:472`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L472) |

## 7. Rules: time outside the span

An event's time runs on ticks from its chunk's start and the headers' on the wall clock, so a file holds events a few
milliseconds outside its own span.

| Rule | | Code | Test |
|---|---|---|---|
| **R40** | `clip` with a window cuts the event to the span at both edges, as `Interval.clampTo`. Without one it cuts only an event that starts before the span and ends after the span's start, and only at the start: that one may have begun before the recording. One that ends at or before the start, and one that starts in or behind the span, stay whole. An event that is not cut is returned itself | [`clip:121`](RecordingInfo.java#L121) | [`anEventIsClippedAtTheEdgesItsReadHas:549`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L549) |
| **R41** | `OutsideSpan.Counter` counts an event with time before the span's start and adds that time; likewise past the end. One event can do both. Touching an edge is not outside, and an event of length 0 never is. With nothing counted `done()` is `NONE` itself | [`Counter.add:62`](OutsideSpan.java#L62) | [`countsTheTimeAtEachEdge:31`](../../../../../../test/java/dev/jfrq/core/jfr/OutsideSpanTest.java#L31), [`nothingOutsideIsNone:43`](../../../../../../test/java/dev/jfrq/core/jfr/OutsideSpanTest.java#L43) |
| **R42** | Printed offsets count from the file's start, also in a window, so an offset can be given to `--from` | [`originNanos:151`](RecordingInfo.java#L151) | [`valuesInWords:523`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L523) |

## 8. Rules: fields, types and names

| Rule | | Code | Test |
|---|---|---|---|
| **R43** | A field the event's type does not have gives the fallback, `null`, or the empty stack. A timespan is in nanoseconds whatever unit the file keeps, as the JDK's `getDuration` converts it; one too long for a `long` is the largest `long`, or its negative when below zero; one written without a value, which JFR stores as the smallest `long`, gives the fallback. A `null` string gives the fallback | [`durationNanosOr:88`](Events.java#L88) | [`aTimespanWithoutAValueIsTheFallback:578`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L578), [`fieldMaskAgreesWithHasFieldOnEveryEvent:119`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L119) |
| **R44** | `interval` never ends before it starts. `isAttach`: the type has a `parentThread` field, the event names no parent and has no stack | [`interval:40`](Events.java#L40) | [`fieldMaskAgreesWithHasFieldOnEveryEvent:119`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingTest.java#L119) |
| **R45** | Tags are dense from 0, and `COUNT` is their number; at most 64 fields. `kindOf` a type nobody reads is `UNKNOWN`. Events that describe the recording: `jdk.ActiveSetting`, `jdk.GCConfiguration`, `jdk.GCHeapConfiguration`, `jdk.OSInformation`, `jdk.JVMInformation`, `jdk.UnsignedLongFlag` | [`isContext:116`](EventKinds.java#L116) | [`tagsAreDenseAndRoundTripThroughNames:18`](../../../../../../test/java/dev/jfrq/core/jfr/EventKindsTest.java#L18), [`fieldTagsAreDenseAndNamed:621`](../../../../../../test/java/dev/jfrq/core/jfr/JfrContractTest.java#L621) |
| **R46** | A `ThreadFilter` tests the name of each `ThreadRef` once and remembers the answer | [`passes:26`](ThreadFilter.java#L26) | [`decidesOncePerThread:21`](../../../../../../test/java/dev/jfrq/core/jfr/ThreadFilterTest.java#L21), [`twoLifetimesWithTheSameIdKeepTheirOwnVerdicts:21`](../../../../../../test/java/dev/jfrq/core/jfr/ThreadFilterIdentityTest.java#L21) |

## 9. Interface

Names, types and order are fixed: other packages and the tests compile against them.

<details>
<summary><b>Chunks</b></summary>

```java
public record Chunks(List<Header> headers, List<Damage> damaged) {   // both copied
    static final int HEADER_SIZE = 68;

    public record Header(long offset, long size, long startNanos, long durationNanos, int fileState) {
        public long endNanos();                      // start + duration
        public boolean isInProgress();               // R4
    }
    public record Damage(long offset, long length, long startNanos, long durationNanos) {
        public long end();                           // offset + length
        public boolean hasHeader();                  // R10
    }

    public static Chunks scan(Path file) throws IOException;
    // The same over an open file, as if it had `length` bytes: R11 is tested with it.
    static Chunks scan(Path file, FileChannel ch, long length) throws IOException;
    public boolean isTruncated();
    public boolean readableInPlace();
    public void copyComplete(Path file, Path target) throws IOException;
    public int count();
    public long startNanos();
    public long endNanos();
    public boolean isInProgress();
    public int complete();
}
```

</details>

<details>
<summary><b>Window</b></summary>

```java
public record Window(Bound fromOrNull, Bound toOrNull) {
    public static final Window WHOLE;                // no bound
    public static Bound bound(String text);
    public boolean isWhole();                        // neither bound given
    public boolean missesEveryFile();
    public Bound emptyEdgeOrNull();
    public Interval resolve(Interval file, String name);   // name: the file's, for the texts

    // offsetNanos: +D and -D, never negative; epochNanos: a timestamp; timeOfDayOrNull: a time of day.
    // What a form does not use is 0 or null.
    public record Bound(String text, Kind kind, long offsetNanos, long epochNanos, LocalTime timeOfDayOrNull) { }
    public enum Kind { FROM_START, FROM_END, TIME_OF_DAY, INSTANT }
    public static final class Outside extends RuntimeException { Outside(String message); }
}
```

</details>

<details>
<summary><b>JfrReader</b></summary>

```java
public final class JfrReader {
    public interface Sink {
        Set<String> eventTypes();                                // empty: every event
        void accept(RecordedEvent event);                        // not kept after the call
        default void accept(RecordedEvent event, int kind);      // what the reader calls; calls accept(event)
        default void begin(Interner interner);                   // does nothing, as do the next two
        default void run(int run);
        default void finish(RecordingInfo info);
    }
    public static RecordingInfo read(Path file, Sink... sinks) throws IOException;
    public static RecordingInfo read(Path file, Window window, Sink... sinks) throws IOException;
    public static long analyseNanos();                           // time the last read spent in finish()

    // R32 but for unwritten runs. Per run and chunk: its start, and the earliest time of a setting read from it,
    // Long.MAX_VALUE when none was.
    static List<RecordingInfo.Setting> stampedAtChunkStarts(List<RecordingInfo.Setting> history,
            long[][] runChunkStarts, long[][] chunkFirstSettingNanos, long fileStartNanos);
}
```

</details>

<details>
<summary><b>RecordingInfo</b></summary>

```java
public record RecordingInfo(
        Path file, Interval span, int chunks, Map<String, Long> eventCounts,
        Map<String, Map<String, String>> settings, Set<ThreadRef> threads, List<String> warnings,
        Interval fileSpan, Map<String, List<Setting>> settingHistory, boolean windowed) {

    // Shorter constructors, @TestOnly, each with the components in order:
    //   up to settingHistory (windowed = span does not equal fileSpan)
    //   up to warnings       (fileSpan = span, no history)

    public record Setting(long atNanos, String name, String value) { }

    static List<Setting> changesOnly(List<Setting> settings);    // R33
    public boolean isWindowed();                                 // windowed
    public Interval clip(Interval event);
    public String spanName();
    public String clippedWhat();
    public String clippedRule();
    public long originNanos();                                   // start of fileSpan
    public long startNanos();                                    // of span
    public long endNanos();
    public Duration duration();
    public Instant start();
    public long count(String eventType);                         // 0 when absent
    public boolean has(String eventType);                        // count > 0
    public boolean hasSettings();                                // settings is not empty
    public Optional<String> setting(String eventType, String name);
    public boolean isEnabled(String eventType);
    public boolean isEnabledAt(String eventType, long atNanos);
    public boolean isUnknownAt(String eventType, long atNanos);
    public long thresholdNanosAt(String eventType, long atNanos);
    public boolean isEnabledThroughout(String eventType);
    public boolean isEnabledAnywhere(String eventType);
    public boolean isUnknownAnywhere(String eventType, String name);
    public long largestPeriodNanos(String eventType, int runPeriods);
    public boolean isThrottledAnywhere(String eventType);
    public List<Setting> settingOver(String eventType, String name);
    public String inWords(List<Setting> values, UnaryOperator<String> format);
    public static String asDuration(String value);
    public Optional<Duration> threshold(String eventType);
    public long thresholdNanos(String eventType);
    public Optional<Duration> period(String eventType);
    public long periodNanos(String eventType);
    public Optional<String> throttle(String eventType);          // only one that samples (R37), as written
    public static boolean isThrottle(String value);              // false for null
}
```

</details>

<details>
<summary><b>OutsideSpan, ThreadFilter, Events, Absent, Transient</b></summary>

```java
public record OutsideSpan(long beforeStart, long beforeStartNanos, long pastEnd, long pastEndNanos) {
    public static final OutsideSpan NONE;            // four zeros
    public boolean isEmpty();                        // both counts are 0
    public String note(String noun);
    public static final class Counter {
        public Counter(RecordingInfo info);          // measures against info.span()
        public void add(Interval counted);           // what clip returned
        public OutsideSpan done();
    }
}

public final class ThreadFilter {
    public ThreadFilter(Predicate<String> names);
    public boolean passes(ThreadRef thread);
}

public final class Events {                          // field: a Fields tag
    public static long nanos(Instant instant);
    public static long startNanos(RecordedEvent e);
    public static long endNanos(RecordedEvent e);
    public static Interval interval(RecordedEvent e);
    public static ThreadRef thread(RecordedEvent e, int field, Interner interner);
    public static Stack stack(RecordedEvent e, Interner interner);
    public static boolean isAttach(RecordedEvent e, ThreadRef parent, Stack stack, Interner interner);
    public static String className(RecordedEvent e, int field, Interner interner);
    public static long longOr(RecordedEvent e, int field, long fallback, Interner interner);
    public static long durationNanosOr(RecordedEvent e, int field, long fallback, Interner interner);
    public static double doubleOr(RecordedEvent e, int field, double fallback, Interner interner);
    public static boolean booleanOr(RecordedEvent e, int field, boolean fallback, Interner interner);
    public static String stringOr(RecordedEvent e, int field, String fallback, Interner interner);
}

public final class Absent { public static final String NO_BLOCKER, NO_STACK, NO_THREAD; }   // section 10

@Retention(SOURCE) @Target({PARAMETER, METHOD})
public @interface Transient { }                      // marks an event that is not kept
```

</details>

<details>
<summary><b>EventKinds and Fields</b></summary>

```java
public final class EventKinds {
    public static final int UNKNOWN = -1;
    public static boolean isContext(int kind);       // R45
    public static int kindOf(String eventTypeName);
    public static String nameOf(int kind);
    public static Set<String> names(int... kinds);
}
public final class Fields {
    public static String nameOf(int field);
    public static long bit(int field);               // 1L << field
}
```

Each also has one `public static final int` per name below, numbered from 0 in this order, and `COUNT` last. A constant is
its name in capitals, with `_` between words (`jdk.GCPhasePause` is `GC_PHASE_PAUSE`, `gcId` is `GC_ID`).

`EventKinds`, after `jdk.`: `ActiveSetting`, `ExecutionSample`, `NativeMethodSample`, `JavaMonitorEnter`, `ThreadPark`, `JavaMonitorWait`,
`ThreadSleep`, `SocketRead`, `SocketWrite`, `FileRead`, `FileWrite`, `FileForce`, `GCPhasePause`, `SafepointBegin`,
`SafepointEnd`, `ExecuteVMOperation`, `ObjectAllocationSample`, `ObjectAllocationInNewTLAB`,
`ObjectAllocationOutsideTLAB`, `ThreadAllocationStatistics`, `ThreadStart`, `ThreadEnd`, `GarbageCollection`,
`OldGarbageCollection`, `GCHeapSummary`, `GCConfiguration`, `GCHeapConfiguration`, `CPULoad`, `JavaThreadStatistics`,
`ResidentSetSize`, `ExceptionStatistics`, `JavaExceptionThrow`, `JavaErrorThrow`, `EvacuationFailed`,
`ThreadCPULoad`, `NativeMemoryUsage`, `NativeMemoryUsageTotal`, `OSInformation`, `JVMInformation`, `ProcessStart`,
`UnsignedLongFlag`.

`Fields`: `eventThread`, `sampledThread`, `accumulatedCount`, `activeCount`, `address`, `allocated`, `allocationSize`,
`bytesRead`, `bytesWritten`, `cause`, `command`, `committed`, `gcId`, `gcTimeRatio`, `heapUsed`, `host`, `jvmSystem`,
`jvmUser`, `jvmVersion`, `longestPause`, `machineTotal`, `maxSize`, `message`, `monitorClass`, `name`, `objectClass`,
`operation`, `osVersion`, `parentThread`, `parkedClass`, `path`, `pauseTarget`, `peakCount`, `port`, `previousOwner`,
`safepoint`, `safepointId`, `size`, `stackTrace`, `sumOfPauses`, `system`, `thread`, `throwables`, `thrownClass`,
`time`, `timedOut`, `timeout`, `tlabSize`, `type`, `until`, `user`, `value`, `weight`, `when`.

</details>

## 10. Exact texts

`{…}` is filled in. Durations are printed by `Durations.format`, offsets by `Durations.offset`, instants as
`Instant.toString()`; counts have no separators.

<details>
<summary><b>Every text</b></summary>

`IOException` from `Chunks`:

| When | Text |
|---|---|
| R2, too short | `not a Flight Recorder file: {file} is only {n} bytes` |
| R2, no magic | `not a Flight Recorder file: {file}` |
| R3 | `unsupported Flight Recorder file version {major}.{minor} in {file} (JDK 9 or later writes version 2)` |
| R11 | `{file} became shorter while it was read` |
| R14 | `could not copy the chunk at byte {offset} of {file}` |

`IOException` from `JfrReader` (R21):

| When | Text |
|---|---|
| unfinished, and no complete chunk | `recording is still being written: its only chunk is not finished. Save the recording from the JVM (jcmd <pid> JFR.dump, or jfrq-live) and read the snapshot` |
| unfinished, behind `n` complete chunks | `recording is still being written: its last chunk (at byte {offset}) is not finished. Save the recording from the JVM (jcmd <pid> JFR.dump, or jfrq-live) or, to read the {n} complete chunk(s), truncate the file to {offset} bytes` |
| no complete chunk | `recording holds no complete chunk: {damage}`, of the first damage |

`{damage}` (R29); as a warning it is followed by `; {n} complete chunk(s) were read`:

| Damage | Text |
|---|---|
| no header, at the end, under 68 bytes | `the file is truncated: it ends {length} bytes into a chunk header at byte {offset}, after the last complete chunk` |
| no header, otherwise | `bytes {offset} to {end} are not a Flight Recorder chunk and were skipped` |
| a header, at the end | `the file is truncated: it ends inside the chunk at byte {offset}, recorded from {start} for {duration}, whose events are missing` |
| a header, otherwise | `the chunk at byte {offset}, recorded from {start} for {duration}, is cut off or damaged (bytes {offset} to {end}, then {next}): its events are missing`. `{next}` is `a complete chunk`, or `another damaged one` when more damage follows at once |

Other warnings; `i` counts complete chunks from 1:

| When | Text |
|---|---|
| R30, damage between | `chunk {i} of {n} follows {time} of damaged chunks whose events are missing, so rates over the span are diluted and a silence across the hole is not a stall` |
| R30, before | `chunk {i} of {n} starts {time} before the previous one ends: the file joins recordings from different runs, so rates over the span and silences across the join describe no single run` |
| R30, after | `chunk {i} of {n} starts {time} after the previous one ends: nothing was recorded in between (a restarted recording, or files from different runs joined), so rates over the span are diluted and a silence across the hole is not a stall` |
| R28 | `{n} event(s) could not be read and are missing from every count and figure; the first failure: {exception}` |
| R27 | `{class} failed on {n} event(s): its figures may miss all or part of each, and the event counts include them; the other collectors are not affected; the first failure: {exception}`. The class has no package. With one sink, `; the other collectors are not affected` is left out |

`Window`; `{text}` is the bound as given:

| When | Text |
|---|---|
| R15, after `+` or `-` | `needs a finite offset with a unit, for example +30s or -2m [value={text}].` |
| R15, otherwise | `needs an offset such as +30s or -2m, a UTC time such as 15:15, or a UTC timestamp such as 2026-09-22T15:15:00Z [value={text}].` |
| R17 | `This UTC time occurs on more than one day of the recording. Include the date, for example 2026-09-22T15:15:00Z [value={text}, file={name}].` |
| R18, order | `Set --from earlier than --to [from={text}, to={text}, file={name}, start={file start}, end={file end}].` |
| R18, overlap | `The selected times do not overlap this recording. Use a time within its start and end [from={text}, to={text}, file={name}, start={file start}, end={file end}].` A bound not given is `recording start` or `recording end` |

`RecordingInfo`:

| From | With a window | Without |
|---|---|---|
| `spanName` | `the window` | `the recording` |
| `clippedWhat` | `began before the window or outlived it` | `began before the recording` |
| `clippedRule` | `only the part inside the window is counted` | `the time before its start is not counted` |

`inWords`: one value is printed alone. Several are each `{value} from {offset}`, joined by `, `, the offset counted from
the file's start: `20 ms from +0.000s, 0 ns from +1.250s`. No value gives the empty text. `null` is `unknown`, and is not
given to `format`. `asDuration` prints a duration as `Durations.format` and anything else unchanged.

`OutsideSpan.note(noun)`: `{n} {noun}s lie {time} before the start`, `{n} {noun}s run {time} past the end`, or both joined
by ` and `, followed by ` the file states; that time is counted`. For 1: `1 {noun} lies`, `1 {noun} runs`. Empty when
there is nothing.

`Absent`: `(no blocker object)`, `(no stack)`, `(no thread)`.

</details>

## 11. Worked cases

A chunk `A[100 +50]` starts at 100 and lasts 50. Times in a case are in one unit.

| Case | Rules | In | Out |
|---|---|---|---|
| [`aCutChunkWithARecordingAppendedReadsTheRecordingAndNamesTheCut:298`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L298) | R5 R8 R10 R31 | a chunk without its last 100 bytes, then a whole file | damage from byte 0 with its header's time; one header; read from a copy |
| [`bytesThatAreNoChunkAreSkippedAndCounted:362`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L362) | R8 R10 R30 | a file, 1000 times `x`, a file | two chunks, one warning, no judgement of the join |
| [`aHugeChunkSizeIsATruncatedTailNotAnOverflow:213`](../../../../../../test/java/dev/jfrq/core/jfr/ChunksTest.java#L213) | R5 R29 | a whole chunk, then a header of size `Long.MAX_VALUE` | one header, one damage to the end |
| [`aTimeOfDayFallsOnTheDayOfTheFileItIsInside:238`](../../../../../../test/java/dev/jfrq/core/jfr/WindowTest.java#L238) | R17 R18 | 23:50 to 00:20, `--from 00:05` | from 00:05 of the second day |
| the same | R17 | 06:00 to 12:00 of the next day, `--from 08:00` | `Outside`: two days |
| the same | R17 R18 | 23:50 to 00:20, `00:30` | as `--to`, the whole file; as `--from`, `Outside` |
| [`aSettingOverTheSpanHoldsOnlyWhereItsTypeIsEnabled:155`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingInfoTest.java#L155) | R35 R36 R37 | span 0 to 600. `enabled` on@0, off@100, on@400. `threshold` 20 ms@0, 90 ms@200, 5 ms@300, 20 ms@500 | 20 ms@0, 5 ms@400, 20 ms@500 |
| the same | R36 | the same, span 0 to 350 | `isEnabled` false; `setting` of the threshold 20 ms |
| [`aPeriodShorterLivedThanItselfDoesNotSetTheCadence:208`](../../../../../../test/java/dev/jfrq/core/jfr/RecordingInfoTest.java#L208) | R39 | in ms: on from 381; period 200@381, 10@383; span 0 to 3000, `n` 3 | 10 |
| the same | R39 | span 0 to 390 | 200: neither spaced |
| the same | R39 | on; period 20@0, 200@450, 50@600 | 200: its 150 are 3 times 50 |
| the same | R39 | on; period 20@0, 200@450, 50@590 | 50: 140 is less than 3 times 50 |
| [`settingsFirstWrittenLaterAreUnknownBefore:235`](../../../../../../test/java/dev/jfrq/core/jfr/JoinedRunsTest.java#L235) | R32 R34 R38 | file from 0; `enabled` true first written in the chunk that starts at 1 s | before 1 s unknown, not enabled; from 1 s enabled |
| [`countsTheTimeAtEachEdge:31`](../../../../../../test/java/dev/jfrq/core/jfr/OutsideSpanTest.java#L31) | R41 | span 100 to 200; 90–97, 150–160, 190–300, 250–260, 99–201 | 2 before, 8; 3 past, 111 |

## 12. Performance

The reader's callback runs once per event and is the hot path. A scan, `RecordingInfo` and the window are not.

| Rule | | Code |
|---|---|---|
| **P1** | Only the event types of R25 are parsed: those the sinks name and `jdk.ActiveSetting`, unless a sink wants everything or there is none | [`stream:215`](JfrReader.java#L215) |
| **P2** | An event type's name is hashed once per `EventType` object; after that, its tag, count and sinks are one probe by identity. An event costs no allocation here beyond what the JDK's accessors make; a window adds two `Instant`s | [`Pass.accept:528`](JfrReader.java#L528) |
| **P3** | Whether a type has a field is one bit of a mask resolved once per type, and a present thread, stack, class or text is read with one scan by name | [`has:128`](Events.java#L128) |
| **P4** | A scan reads a header and the starts of a few events per intact chunk, whatever its size. It reads through a stretch only when that is damaged or may hide a joined file (R7) | [`scan:78`](Chunks.java#L78) |
| **P5** | The settings kept grow with their changes, not with the chunks, in a file whose chunks are in time order | [`Pass.compactBefore:636`](JfrReader.java#L636) |
| **P6** | No thread is started and no state is shared between two reads, but for `analyseNanos`, which two concurrent reads overwrite | [`analyseNanos:75`](JfrReader.java#L75) |

The best implementation is, in this order: correct by every test; within P1 to P6; the cheapest, where 10 % counts as
equal; the one with the fewest lines.

## 13. Code standard

The code follows the [Java Coding Standard v2.0.1](https://github.com/marregui/java-standard/blob/v2.0.1/STANDARD.md) as
the [coding guidelines](../../../../../../../../CODING-GUIDELINES.md) apply it. These rules decide the shape of this package.

| Rule | | Standard |
|---|---|---|
| **S1** | The per-event path uses the maps of `coll`, tags and primitives: no stream, no capturing lambda, no box | G-1.1, G-1.3, G-1.10, G-10.7 |
| **S2** | File content is checked by thrown exceptions, never by `assert` | G-5.5 |
| **S3** | A tag table is a static array indexed by the tag | G-1.9 |
| **S4** | A time carries its unit in its name; one that can be missing says `OrNull` or is `Nulls.LONG_NULL` | G-14.13, G-1.2 |
| **S5** | A limit that changes the result says where it comes from | G-10.12 |
| **S6** | Comments are `///`, say why, and cite the rule | G-10.4 |

## 14. Rebuilding the package

| | |
|---|---|
| **Given** | This file, and the packages of section 1 |
| **Produce** | The types of section 9 |
| **Free** | Everything private |
| **Fixed** | Sections 3 to 10, and the [coding guidelines](../../../../../../../../CODING-GUIDELINES.md) |
| **Accepted when** | The tests pass, the random scans and settings agree with the models in `JfrContractTest`, and every `--json` answer is the same as before for the same recordings |

**State.** `Chunks`, `Window`, `RecordingInfo` and `OutsideSpan` were rebuilt on 2027-01-02 from this file alone, by two
writers who could not see those classes or any test. The rest of the package was given to them without its comments;
`JfrReader`, `Events`, `EventKinds`, `Fields`, `ThreadFilter`, `Absent` and `Transient` were not rebuilt.

| | |
|---|---|
| Result | 89 of 90 tests of this package passed, both random models among them |
| The one failure | R16 said that an offset too long for a `long` is held at its limit. It is refused, and R15 now says so |
| Guesses | 44. None but that one differed from the code in a test. The rules now state those that change a result: the order of R3 and R4, which limit the numbers of an event have, whether stretches of damage merge, what `settings` means for R35 to R39, an empty span, a period listed twice |
| Chosen | The code beside this file. The rebuild is as correct and has fewer lines (776 against 850, comments left out, most of it in `RecordingInfo`); none of the four classes is on the per-event path, so cost was not compared, and the lines alone do not pay for replacing code that real recordings have proved |

## 15. Known defects and gaps

No rule is known to be wrong. Defects that writing this contract found, now corrected, each with a test that failed
before:

| Was | Rule |
|---|---|
| A file that became shorter during the scan ended it with an `IndexOutOfBoundsException` | R11 |
| A finished chunk with a negative duration, or an end past the largest `long`, counted as whole | R5, R10 |
| Any bytes behind the last chunk, however many, were called a cut chunk header | R29 |
| The text on a damaged chunk said that a complete chunk follows also when more damage did | R29 |
| Chunks more than 292 years apart, as a damaged start makes them, were judged by a wrapped difference | R23, R30 |
| Chunks added to the file between the scan and the pass were read and counted | R11, R31 |
| A timespan written without a value, or too far below zero, made the sink fail on its event | R43 |
| Of two values of one setting at one instant both were listed, so a type could count as off in a span it was on throughout | R33 |

| Gap | |
|---|---|
| Two JVM runs whose chunks abut within 1 ms are read as one run (R23) | not seen |
| A damaged chunk between two whole ones of one recording splits it in two runs (R23): a thread in both counts as two | follows from R23 |
| Another version behind complete chunks refuses the file (R3), although those chunks could be read | as specified |
| In a file that crosses midnight, a time of day before the file's start on its first day is also after its end on its last, and is taken as after (R17): `--from 23:00` misses a file from 23:50 to 00:20 | as specified |
| The JDK's parser, not this package, reads the events. A file that changes while the parser reads it is the parser's to report | not tested |
| `getDuration` itself wraps a span kept in microseconds and longer than 292 years (R43), so its sign can be wrong | the JDK's |
| A damaged start or duration that is still a valid span is believed | cannot be seen |
