# jfrq

**Ask a Java Flight Recorder recording one question. Get a verdict, with its evidence.**

[![build](https://github.com/marregui/jfrq/actions/workflows/build.yml/badge.svg)](https://github.com/marregui/jfrq/actions/workflows/build.yml)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-25-orange)](docs/USAGE.md#1-requirements)

```
$ jfrq locks demo-lock.jfr --top 3
Recording  demo-lock.jfr  15.3 s  starting 2026-12-18T02:26:26.652586Z
Thresholds JavaMonitorEnter 1.00 ms, ThreadPark 1.00 ms
Blocked    7.63 s across 75 waits

LOCKS BY TOTAL WAIT
  Lock                                      Kind       Total  Waits      Max  Waiters                         Held by
  dev.jfrq.demo.SessionRegistry@767ed51b20  monitor   7.38 s     47   191 ms  event-loop-3-2, event-loop-3-1  housekeeper, event-loop-3-1
  dev.jfrq.demo.Persistence@767ed52a00      monitor   122 ms      6  33.1 ms  housekeeper                     persistence-flusher
  java.lang.Object@767ecff8e0               monitor  87.8 ms      7  12.7 ms  load-client-* (7 threads)       load-client-2

WHERE THEY WAITED (the longest wait for each lock above)
  dev.jfrq.demo.SessionRegistry@767ed51b20  191 ms
    sites: dev.jfrq.demo.SessionRegistry.touch 7.38 s (47 waits)
        at dev.jfrq.demo.SessionRegistry.touch(SessionRegistry.java:29)
        at dev.jfrq.demo.RequestHandler.channelRead0(RequestHandler.java:49)
        at dev.jfrq.demo.RequestHandler.channelRead0(RequestHandler.java:25)
... [output elided]
```

The two event loops spent most of their blocked time waiting for the registry monitor.
The report names `housekeeper` among its holders. The convoy section follows that thread
into a wait on `persistence-flusher`. `--html` writes a self-contained report. This image
shows `stalls` on a lock scenario:

![The stalls HTML report: per-thread sampling cadence, stalls by verdict, and a timeline of 46 monitor stalls on two event loops](docs/images/stalls-report.png)

## Why

JDK Mission Control shows the data; `jfr view` prints aggregate tables. Neither answers:

| Question | Command |
|---|---|
| Why did the event loop stop at 14:03:07: a lock, a blocking socket or file call, a sleep, a GC pause, or CPU-bound code? | `jfrq stalls` |
| Which locks did threads wait for, who held them, and which holders were themselves blocked (convoys)? | `jfrq locks` |
| Where did the CPU go: which thread families, which of my methods, what below them, and when? | `jfrq hot` |
| Which processes did the JVM start, how many a minute, from which threads and which of my methods? | `jfrq procs` |
| What did a thread wait on in `Object.wait` or `park`, for how long, and from which code? | `jfrq waits` |
| Which threads, classes and sites allocate, in bytes per second, and what changed since the recording before the fix? | `jfrq alloc` |
| What did the JVM report about itself that points at trouble: failed evacuations, full GCs, heap floors that climb, throwables by site? | `jfrq health` |
| What is in the file: span, threads and their CPU, event counts, and the thresholds that limit what it can show? | `jfrq info` |

![Each command, the question it answers and the JFR events it reads; jfrq-live asks the same questions of a running JVM, once or for hours with watch](docs/images/questions.svg)

- **One pass over the file.** A 40 MB recording is answered in about 0.25 s.
- **No dependencies** beyond the JDK.
- **Text, HTML or JSON.** Text for a terminal or a ticket, `--html` for a self-contained
  report, `--json` for a program or an agent ([schema](docs/JSON.md)).

## Every number states its basis

- A number that rests on sampling says so, and says how far the sampling can be trusted.
  `stalls` opens by stating how long a stall no event explains can be and still go unseen.
- The allocation estimate is printed next to the JVM's own counters.
- Every stall names its evidence: a blocking event (exact), a run of samples, or a
  silence explained by what covered it.
- A truncated file is read as far as it goes, and the report says where it stops. A file
  still being written is refused, with the command that makes it readable.

## Quick start

Install (JDK 25 to run): download `jfrq-<version>.zip` from the
[latest release](https://github.com/marregui/jfrq/releases/latest), unzip it, and put its
`bin/` on the `PATH`. It holds both commands, `jfrq` and `jfrq-live`:

```
unzip jfrq-0.2.1.zip
export PATH="$PWD/jfrq-0.2.1/bin:$PATH"
```

The release's `SHA256SUMS` lists each zip's checksum, and
`gh attestation verify jfrq-0.2.1.zip --repo marregui/jfrq` checks that the zip was built
by this repository's release workflow.

Or build it (JDK 25):

```
git clone https://github.com/marregui/jfrq.git && cd jfrq
./gradlew installDist
export PATH="$PWD/live/build/install/jfrq/bin:$PWD/netty-demo/build/install/netty-demo/bin:$PATH"
```

Try it on the bundled Netty demo (`netty-demo-<version>.zip` in the release, or built
above), which injects a lock convoy into its event loops:

```
netty-demo --scenario lock --duration 15s --out demo-lock.jfr
jfrq stalls demo-lock.jfr --thread 'event-loop-*'
jfrq locks  demo-lock.jfr --html locks.html
```

Then on your own service. jfrq reads recordings made on JDK 17 or later. The
[recommended settings](docs/RECORDING.md#2-the-recommended-settings) lower the
thresholds for monitor enters, parks and sleeps to 1 ms. The JDK profiles use
10 ms (`profile`) or 20 ms (`default`) for those events. Both already record file
and socket I/O from 1 ms, subject to a throttle that the recommended settings disable.

```
java -XX:StartFlightRecording=filename=app.jfr,settings=profile -jar app.jar
jfrq info   app.jfr                          # thread names, and what the recording can show
jfrq stalls app.jfr --thread 'my-loop-*'
```

A JVM that is still running has no finished file. `jfrq-live` dumps a window from it and
asks the question of that. The first `full` saves a cursor. Each `delta` asks what happened since the last dump. Replace `4242` with the JVM’s PID.

```
jfrq-live 4242 start --max-age 10m
jfrq-live 4242 full  -- stalls --thread 'event-loop-*'
jfrq-live 4242 delta -- stalls --thread 'event-loop-*'
jfrq-live 4242 watch --every 30m --for 2h --histo --ask health   # a window every 30 minutes, then a summary
```

## Documentation

The index is [docs/README.md](docs/README.md).

| Document | Contents |
|---|---|
| [TUTORIAL.md](docs/TUTORIAL.md) | Four injected event-loop pathologies, recorded and diagnosed step by step (about fifteen minutes) |
| [USAGE.md](docs/USAGE.md) | Every command and option, output rules, exit status |
| [RECORDING.md](docs/RECORDING.md) | What JFR records, and the settings that give `jfrq` a complete answer |
| [LIVE.md](docs/LIVE.md) | `jfrq-live`: dumps, the cursor, deltas, bounds; `watch`, `histo` and `growth` |
| [JSON.md](docs/JSON.md) | The `--json` schema |
| [design/](docs/design/README.md) | The overall design, with one document per command: how each detector works, the JFR events it reads, and what it cannot see |

## Status

The latest release is 0.2.1. The command-line interface and the report layouts may change. The verdicts and
the numbers behind them are tested against synthetic timelines and against real
recordings made in the test suite.

## License

Apache License 2.0 ([LICENSE](LICENSE)). Copyright 2026 Miguel Arregui.
