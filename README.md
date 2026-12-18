# jfrq

[![build](https://github.com/marregui/jfrq/actions/workflows/build.yml/badge.svg)](https://github.com/marregui/jfrq/actions/workflows/build.yml)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-25-orange)](docs/USAGE.md#1-requirements)

Ask one question of a Java Flight Recorder (JFR) file. When a Java service slows down, `jfrq` can show who held a lock, which code allocated memory, or what delayed a thread. `jfrq-live` takes a dump from a running Java virtual machine (JVM) and asks the same question of that file.

To run jfrq, install the Java Development Kit (JDK) version 25 or later. It supplies all of jfrq's runtime dependencies. jfrq reads recordings made on JDK 17 or later.

[Quick start](#quick-start) · [Choose a command](docs/README.md#1-choose-a-question)

![Nine recording questions with the jfrq command and JFR evidence that answer each one.](docs/images/questions.svg)

## When it fits

| jfrq fits when | Use something else when |
|---|---|
| You want to know why a particular thread stalled or who held a monitor it was waiting for. | You want to browse individual events and their fields in [JDK Mission Control](https://docs.oracle.com/en/java/java-components/jdk-mission-control/9/user-guide/using-jdk-flight-recorder.html). |
| You want an answer for one recording or one [time window](docs/USAGE.md#recording-windows), with the events or samples behind it. | You want a predefined aggregate table from [`jfr view`](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jfr.html). |
| You want a terminal answer, an HTML report you can share, or JSON your script can read. | You want to collect and chart fleet-wide metrics over weeks. |

jfrq makes one event pass per input recording to build its answer.
<!-- Final build: add the measured recording size, command and read-plus-analysis timing from a generated fixture. -->

## Every number states its basis

- Sampling-based figures count the observations JFR captured. The counts give the basis for comparing rows.
- `alloc` shows the estimated bytes and, when there are suitable counter readings, the counted bytes for the same interval. A short window can have no counter readings.
- Each stall identifies its evidence. Recorded blocking events give measured durations. Stack samples show observed activity. The `Unseen` line says how short a delay without a recorded event could escape detection.
- On a truncated file, jfrq reads complete chunks and warns about the missing data. If a chunk is still being written, jfrq refuses the file and explains how to obtain a readable copy.

## Quick start

On macOS or Linux, download the jfrq zip from the [release](https://github.com/marregui/jfrq/releases/latest), unpack it and add both launchers to your path. On Windows, see [Build and install](docs/USAGE.md#2-build-and-install).

```sh
curl -fLO https://github.com/marregui/jfrq/releases/download/v0.2.1/jfrq-0.2.1.zip
unzip jfrq-0.2.1.zip
export PATH="$PWD/jfrq-0.2.1/bin:$PATH"
```

<!-- At publication, update all three zip references together. -->

Put a recording named `my.jfr` in the current directory, or use its path in each command.

```sh
jfrq info my.jfr
```

Check the time span and event settings. The thread table groups names such as `event-loop-1-2` and `event-loop-2-3` into a family and prints a selector such as `event-loop-*-*`. Each `*` matches any number of characters. Replace the selector below with the one printed for your threads and keep the quotes.

```sh
jfrq stalls my.jfr --thread 'event-loop-*-*'
```

If the stall names a contended monitor, a lock used by Java's `synchronized` code, follow up with `locks`. It shows the holder when JFR names one, where the waiter tried to acquire it, and any chain of threads waiting on one another.

```sh
jfrq locks my.jfr --thread 'event-loop-*-*'
```

<!-- Final build: add short verbatim excerpts for info, stalls and locks from the same generated recording. Read their evidence in printed order. -->

If you need to make a recording of a running service, set `pid` to its JVM process ID and run `jcmd "$pid" JFR.start name=jfrq settings=profile duration=30s "filename=$PWD/my.jfr"`. The file is ready in your current directory when the recording finishes. See the [recording guide](docs/RECORDING.md) for settings, or the [live guide](docs/LIVE.md) to ask questions while the service runs.

For a reproducible walkthrough, the [Netty demo](docs/TUTORIAL.md) lets you follow a known problem from its first symptom to the events behind it. To build jfrq from source, see [Build and install](docs/USAGE.md#2-build-and-install).

## Documentation

| I want to | Start here |
|---|---|
| Choose a question for a recording | [Command index](docs/README.md#1-choose-a-question) |
| Look up a flag, time value or exit status | [Usage reference](docs/USAGE.md) |
| Capture better evidence | [Recording guide](docs/RECORDING.md) |
| Ask a running JVM | [Live guide](docs/LIVE.md) |
| Read an answer from a program | [JSON reference](docs/JSON.md) |
| Understand how the detectors work | [Design notes](docs/design/README.md) |

## License

Apache License 2.0 ([LICENSE](LICENSE)). Copyright 2026 Miguel Arregui.
