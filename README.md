# jfrq

[![build](https://github.com/marregui/jfrq/actions/workflows/build.yml/badge.svg)](https://github.com/marregui/jfrq/actions/workflows/build.yml)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-25-orange)](docs/USAGE.md#1-requirements)

Your Java service is slow, and you have a Java Flight Recorder (JFR) file that knows why. `jfrq` answers one question about it at a time, in the terminal: who held the lock, which line allocates, what kept that thread busy. Each answer names the thread, the code and the time.

```sh
jfrq stalls my.jfr --thread 'event-loop-*-*'
```
```text
event-loop-3-1  +0.494s 13:36:25.395Z  177 ms  BLOCKED_MONITOR blocked on monitor dev.jfrq.demo.SessionRegistry@74ce3178e0 held by housekeeper
```

It reads recordings made on JDK 17 or later and needs JDK 25 or later to run, with no other dependency. `jfrq-live` asks the same questions of a running JVM.

[Start from the symptom](#start-from-the-symptom) · [Quick start](#quick-start) · [Questions and answers](#questions-and-answers) · [Running JVM](#ask-a-running-jvm) · [Documentation](#documentation)

## Start from the symptom

| What you see | Ask |
|---|---|
| Someone sent you a recording | `jfrq info my.jfr` |
| The service is slow and you don't know where to look | `jfrq health my.jfr` |
| Some requests take far longer than the rest | `jfrq stalls my.jfr --thread 'event-loop-*-*'` |
| More threads, same throughput | `jfrq locks my.jfr` |
| CPU is high | `jfrq hot my.jfr` |
| The garbage collector runs all the time | `jfrq alloc my.jfr --app com.example` |
| It got worse after a change | `jfrq alloc after.jfr --baseline before.jfr` |
| A database, a remote service or a disk may be slow | `jfrq io my.jfr` |
| Threads sit waiting for work or for a signal | `jfrq waits my.jfr` |
| Exceptions are created in bulk | `jfrq health my.jfr --throwable java.io.IOException` |
| Something keeps starting processes | `jfrq procs my.jfr` |
| It was fine, and then it wasn't | `jfrq timeline my.jfr`, then any question with `--from` and `--to` |

Not sure? Run `info`, then `health`. They need no options, and they usually tell you which question comes next.

## Quick start

On macOS or Linux, download the zip from the [latest release](https://github.com/marregui/jfrq/releases/latest) and add its launchers to your path. For Windows, or to build from source, see [Build and install](docs/USAGE.md#2-build-and-install).

```sh
curl -fLO https://github.com/marregui/jfrq/releases/download/v0.3.0/jfrq-0.3.0.zip
unzip jfrq-0.3.0.zip
export PATH="$PWD/jfrq-0.3.0/bin:$PATH"
```

Record your service for a minute. Set `pid` to its process ID:

```sh
jcmd "$pid" JFR.start name=jfrq settings=profile duration=60s "filename=$PWD/my.jfr"
```

When the minute is over, ask:

```sh
jfrq info my.jfr
jfrq health my.jfr
```

No service at hand? The [tutorial](docs/TUTORIAL.md) has a small Netty service with four bugs to find. The answers below come from it.

## Questions and answers

The answers are real and shortened; `...` marks what was left out.

### What is in this recording?

```sh
jfrq info my.jfr
```
```text
Recording  demo-lock.jfr  15.2 s  starting 2026-10-03T13:36:24.901119Z
Threads    31 seen in events; platform threads: 17 alive at start, 12 started, 12 ended, 17 alive at end
...
THREADS (the names --thread matches)
  Family                    Threads  Seen  At start  Started  Ended  At end   CPU  Example
  load-client-*                   8     8         0        8      8       0  0.8%  load-client-1
  event-loop-*-*                  2     2         0        2      0       2  0.4%  event-loop-3-1
```

Look at the time span, to be sure the problem is inside it, and at the thread families. Copy a family name into `--thread`, in quotes. A family whose `At end` keeps growing from one recording to the next is a thread leak.

### Is the JVM itself in trouble?

```sh
jfrq health my.jfr
```
```text
GC
  Collections  234 (G1New 233, G1Old 1); 1 old-generation cycle
  Paused       647 ms in 15.1 s, 4.29% of the time (the JVM's goal: at most 7.7%, GCTimeRatio 12)
  Longest      19.0 ms (no pause target set)
...
TRENDS
  Series           Start      End      Min      Max     Mean  Floor, first third  Floor, last third
  Heap after GC   263 MB   731 MB   263 MB   740 MB   721 MB              263 MB             727 MB
  Live threads        21       21       21       21       21                  21                 21
```

Problems the JVM reported come first, under `FINDINGS`. Then look at the trends. The floor is the lowest value in that part of the recording. If the floor of `Heap after GC` rises in a long recording, something is being kept.

### Why did this thread stop responding?

```sh
jfrq stalls my.jfr --thread 'event-loop-*-*'
```

Every stall gets a verdict. Here are three different bugs, found with the same command:

```text
177 ms  BLOCKED_MONITOR blocked on monitor dev.jfrq.demo.SessionRegistry@74ce3178e0 held by housekeeper
224 ms  BLOCKING_IO     blocking socket read from localhost:62796 (26 B)
166 ms  BUSY            busy in dev.jfrq.demo.CpuWork.burn (83% of 12 samples) [samples]
```

The stack under each stall leads to the line in your code. This works best for threads that should never stop for long: event loops, schedulers, a UI thread.

### Who is holding the lock?

```sh
jfrq locks my.jfr
```
```text
LOCKS BY TOTAL WAIT
  Lock                                      Kind       Total  Waits      Max  Waiters                         Held by
  dev.jfrq.demo.SessionRegistry@74ce3178e0  monitor   7.14 s     46   177 ms  event-loop-3-1, event-loop-3-2  housekeeper
...
CONVOYS (the holder was itself blocked)
  +0.494s 13:36:25.395Z  event-loop-3-2 waited 177 ms for dev.jfrq.demo.SessionRegistry@74ce3178e0 held by housekeeper
              -> housekeeper waited 24.5 ms for dev.jfrq.demo.Persistence@74ce3a88c0 held by persistence-flusher
```

`Held by` is the thread to look at. `CONVOYS` tells you when that thread was stuck behind another one.

### Where does the CPU go?

```sh
jfrq hot my.jfr
```
```text
BY THREAD FAMILY
     239  94.8%  event-loop-*-* (2 threads)
              214  dev.jfrq.demo.CpuWork.burn
```

Rows count samples, grouped by thread family and then by the code that was running. Add `--native` for threads inside native code.

### Who allocates all this memory?

```sh
jfrq alloc my.jfr --app dev.jfrq.demo
```
```text
BY THREAD
  Thread              Bytes  Counted       Rate  Share  Samples  Top classes
  bulk-allocator-2   261 GB   260 GB  17.3 GB/s  50.0%     7108  byte[] 100%, Long 0%, Object[] 0%
...
BY SITE
   1      521 GB   34.6 GB/s  100.0%  14112 samples  dev.jfrq.demo.Background.lambda$allocators$0  (3 stacks, the biggest below)
        at dev.jfrq.demo.Background.lambda$allocators$0(Background.java:64)
```

Give `--app` your own package, so the sites are lines you can change and not the inside of a library.

### What changed since the last version?

```sh
jfrq alloc after.jfr --baseline before.jfr
```
```text
Baseline   demo-clean.jfr  15.0 s  1.39 MB/s
Current    demo-alloc.jfr  15.1 s  34.6 GB/s
...
BY THREAD
  Thread                Before      After      Change         Samples
  bulk-allocator-2       0 B/s  17.3 GB/s  +17.3 GB/s  new    0 -> 7108
```

It compares rates, so the two recordings can have different lengths. Ignore large percentages that rest on a handful of samples.

### When did it happen?

```sh
jfrq timeline my.jfr
jfrq health my.jfr --from +7s --to +8s
```
```text
  From                              CPU samples  GC pause  Allocation  Lock wait
  +6.000s 13:37:20.313Z                      72   37.8 ms     33.8 GB     309 ms
  +7.000s 13:37:21.313Z                      91   40.0 ms     31.9 GB     864 ms
  +8.000s 13:37:22.313Z                      45   39.5 ms     42.1 GB     291 ms
```

Find the bad moment, then ask about that stretch alone. Times are UTC, so they line up with your logs.

## Options you will use most

| To | Add |
|---|---|
| Look at some threads only | `--thread 'worker-*'` |
| Point at your own code | `--app com.example` |
| Look at one stretch of time | `--from 15:15 --to 15:20`, `--from +30s`, or `--from -2m` for the last two minutes |
| See more rows | `--top 50` |
| Share the answer | `--html report.html` |
| Use the answer in a script | `--json` |

Not every question takes every option: `jfrq stalls --help` lists what `stalls` accepts, and the [usage reference](docs/USAGE.md#5-arguments) explains the values.

## Ask a running JVM

`jfrq-live` saves what the JVM has recorded to a file and puts your question to that file. The service keeps running.

```sh
jfrq-live "$pid" start --max-age 10m
jfrq-live "$pid" full -- health
jfrq-live "$pid" delta -- stalls --thread 'event-loop-*-*'
jfrq-live "$pid" stop
```

`start` begins a recording that keeps the last ten minutes or so. `full` asks about everything it holds. Each `delta` asks only about what happened since the last time you asked, so you can repeat it while you reproduce the problem.

To watch a service for an hour, with an answer every ten minutes:

```sh
jfrq-live "$pid" watch --every 10m --for 60m --out windows --ask health
```

To see which classes keep growing, compare two heap histograms. Each one runs a full garbage collection, which pauses the service:

```sh
jfrq-live "$pid" histo --out before.txt
jfrq-live "$pid" histo --out after.txt
jfrq-live growth before.txt after.txt
```

The [live guide](docs/LIVE.md) covers the rest.

## Every number states its basis

A recording holds only what JFR was told to record, and part of it is sampled. jfrq says which figures are measured and which are estimates:

- **Counts come with estimates.** Rows built from samples show how many samples they rest on.
- **Allocation is checked.** `alloc` prints its estimate beside the JVM's own counters when the recording has them.
- **Blind spots are stated.** `stalls` prints an `Unseen` line: how long a stall with no recorded event can be and still go unnoticed.
- **Thresholds are shown.** With a 20 ms threshold on locks, a 15 ms wait is not in the file. The [recording guide](docs/RECORDING.md) has settings that catch more.
- **Damaged files are reported.** jfrq reads the complete parts of a cut file and warns about the rest.

## When to use something else

| You want to | Use |
|---|---|
| Browse single events and their fields | [JDK Mission Control](https://docs.oracle.com/en/java/java-components/jdk-mission-control/9/user-guide/using-jdk-flight-recorder.html) |
| Print a ready-made table of one event type | [`jfr view`](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jfr.html) |
| Chart a fleet over weeks | A metrics system |

## Documentation

![Ten recording questions with the jfrq command and JFR evidence that answer each one.](docs/images/questions.svg)

| I want to | Start here |
|---|---|
| Learn by finding four bugs | [Tutorial](docs/TUTORIAL.md) |
| Choose a question for a recording | [Command index](docs/README.md#1-choose-a-question) |
| Look up a flag, time value or exit status | [Usage reference](docs/USAGE.md) |
| Capture better evidence | [Recording guide](docs/RECORDING.md) |
| Ask a running JVM | [Live guide](docs/LIVE.md) |
| Read an answer from a program | [JSON reference](docs/JSON.md) |
| Understand how the detectors work | [Design notes](docs/design/README.md) |

## License

Apache License 2.0 ([LICENSE](LICENSE)). Copyright 2026 Miguel Arregui.
