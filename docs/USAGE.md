# Usage

![Choose a command by the question and the recorded evidence it uses.](images/questions.svg)

## In one paragraph

Choose a command for your question, then give it a JFR recording and any options that
narrow the answer. [Recording](RECORDING.md) explains the available evidence.
[Live](LIVE.md) covers running JVMs, [JSON](JSON.md) covers machine-readable output, and
[Design](design/README.md) explains how the commands reach their answers.

1. [Requirements](#1-requirements)
2. [Build and install](#2-build-and-install)
3. [Synopsis](#3-synopsis)
4. [Output](#4-output)
5. [Arguments](#5-arguments)
6. [`info`](#6-info)
7. [`hot`](#7-hot)
8. [`procs`](#8-procs)
9. [`waits`](#9-waits)
10. [`alloc`](#10-alloc)
11. [`locks` and `stalls`](#11-locks-and-stalls)
12. [`health`](#12-health)
13. [jfrq-live watch, histo and growth](#13-jfrq-live-watch-histo-and-growth)
14. [A killed JVM](#14-a-killed-jvm)
15. [Exit status](#15-exit-status)

## 1. Requirements

- JDK 25 to build. JDK 25 or later to run. The tools use modules included in the JDK.
- A recording made on JDK 17 or later. See [allocation evidence](commands/alloc.md#4-what-the-numbers-rest-on)
  for the event sources available when a file has no allocation samples.

## 2. Build and install

```
./gradlew build          # compiles, runs tests, and checks coverage, Javadoc and imports
./gradlew installDist    # live/build/install/jfrq/bin/jfrq and jfrq-live,
                         # netty-demo/build/install/netty-demo/bin/netty-demo
```

Put `live/build/install/jfrq/bin` on your `PATH`, or call the scripts by path. A release
zip, `jfrq-<version>.zip` from the
[releases page](https://github.com/marregui/jfrq/releases), unzips to the same layout:
`bin/` with both launchers, `lib/` with the jars.

Both launchers need JDK 25 or later. `JFRQ_JAVA_HOME`, when set, names the JDK to run.
Otherwise they run the JVM in `JAVA_HOME`, unless its `release` file says an older Java: then
they take the JDK macOS's `/usr/libexec/java_home -v 25+` names when that is 25 or later, or
else the `java` on the `PATH`, saying so on standard error. With no `JAVA_HOME`, the `java` on the
`PATH` runs. The Windows launchers do not check: there `JAVA_HOME` must be a JDK 25.

When the installation is writable, the launcher can write a class-data archive at
`lib/jfrq.jsa` to speed up later starts.

JVM options go in `JFRQ_OPTS` (`jfrq`) or `JFRQ_LIVE_OPTS` (`jfrq-live`):
`JFRQ_OPTS=-Xmx4g` for a very large recording, or
`JFRQ_OPTS="-XX:StartFlightRecording=filename=self.jfr"` to record jfrq itself.

## 3. Synopsis

The general form is `jfrq COMMAND RECORDING [OPTIONS]`. The `health` command also takes
further recordings as positional arguments. Use `jfrq COMMAND --help` or
`jfrq help COMMAND` for the options belonging to a command.

The [command index](README.md#1-choose-a-question) maps questions to command pages.

Shared options are `--from TIME`, `--to TIME`, `--html FILE`, `--json`, `--timing`,
`--help` and `--version`. Commands that rank rows accept `--top N` and default to 15.
`--sites N` separately limits the site rows in text and HTML where the command offers it.

## 4. Output

Every command prints a text answer by default. Add `--html FILE` to also write a
self-contained report. With `--timing`, the read and analysis times go to standard error.
See the [design measurements](design/README.md#5-performance) for timed examples.

`--json` prints one JSON document on standard output. The [JSON reference](JSON.md)
defines its fields, units and schema compatibility rules.

Every time `jfrq` and `jfrq-live` print is UTC and says so: a wait, a convoy, a stall or a
pause is printed as its offset from the recording's start and its time of day,
`+13.682s 11:37:15.286Z`, so the line in a log written beside the recording can be found
without converting by hand.

See [what the figures mean](../README.md#every-number-states-its-basis) for how reports
show sampling, allocation counters and incomplete recordings.

## 5. Arguments

| Value | How to write it |
|---|---|
| `N` | A positive integer for a row count. |
| `D` | A duration with a unit, such as `50ms`, `1.5s`, `2m` or `1h`. `--min 0` is valid. |
| `GLOB` | A comma-separated list of patterns. `*` matches any number of characters, `?` one, and `[0-3]` or `[!0-9]` a set or its complement. Backslash quotes the next character. Quote shell arguments containing these characters, for example `'event-loop-*,worker-?'`. |
| `PREFIX` | A comma-separated list of class or package prefixes. A prefix ends at a `.` or `$` boundary. `com.example.Handler` covers the class and `com.example.Handler$Inner`. |
| `REGEX` | A comma-separated list of regular expressions for `--idle`. Each matches a whole `pkg.Class.method`. Use `none` to disable the idle rule. |
| `TIME` | A bound in one of the forms below. |

An unknown or repeated option is a usage error. The options table on each command page
lists what that command accepts. `--thread` matches thread names. `--class` matches
the object class that the command discusses. A frame is one method in a call stack.
A site is the frame chosen to group rows. `--app` selects an application frame and
`--lines` includes the source line where JFR supplies one.

### Recording windows

`--from TIME` includes the lower bound. `--to TIME` excludes the upper bound.
Omit a bound to use the corresponding edge of the recording.

| TIME form | Measured against |
|---|---|
| `+30s` | 30 seconds after the recording's start. |
| `-2m` | Two minutes before the recording's end. |
| `15:15` or `15:15:30.250` | A UTC time of day. Use an ISO instant when a time of day occurs on more than one day in the recording. |
| `2026-09-22T15:15:00Z` | An absolute instant. |

A point event at the lower bound counts. One at the upper bound is outside the window.
With either option, a duration event contributes only the part inside the selected
window. This also applies when you explicitly select both file edges with
`--from +0s --to -0s`.
Rates use the selected span, clipped to what the recording holds. A range that misses
a recording exits with status 2 and names the file. With several recordings, relative
bounds are resolved against each file and absolute bounds apply to every file.

Text and HTML identify the selected window. JSON keeps `recording` as the file span
and reports the selected span separately in `window`. Printed `+offsets` and JSON
offsets use the file's start. A printed positive offset can be pasted as a lower bound.
It is rounded down to millisecond precision. Use the JSON instant for exact edges.

Without either option, jfrq reads the whole file. Chunk headers and event timestamps
can disagree. A duration that crosses the header start contributes only its time from
that start onwards. Durations entirely before the header start and time past the
header end still count. Waits, locks, I/O and stalls identify the counted time outside
the header span in text, HTML and JSON.

For a live snapshot, the recording's boundaries come from the file written by `jfrq-live`.
Put `--from` and `--to` on the question after `--` to narrow the answer within that file.

```sh
jfrq info my.jfr --from +1s --to +3s --top 5
```

<!-- Final-build capture: usage-window. -->

### Time buckets

`--bucket D` sets the width of the time buckets in a timeline. The first bucket begins at
the selected window's start. The report marks the last bucket when the window cuts it
short. A point adds to the bucket containing its time. A duration is split across the
buckets it overlaps.

`--bucket auto`, the default, divides the window by 24 and rounds up to one of 1, 2, 5,
10 or 30 seconds, or 1, 2, 5, 10, 30 or 60 minutes. For windows over a day, it starts
at one hour. If the width would yield more than 1,000 buckets, jfrq widens it to the
smallest multiple that fits. The report gives the width it used.

Each command page defines what its buckets measure. See the [bucket fields](JSON.md#bucketed-series)
for the machine-readable form.

## 6. `info`

[Inspect the recording, thread census and settings](commands/info.md).

## 7. `hot`

[Rank Java or native stack samples by thread and method](commands/hot.md). Use `--native` to switch to native samples.

## 8. `procs`

[Find the code and threads that launched child processes](commands/procs.md).

## 9. `waits`

[Read notification waits and parks from the waiting thread's side](commands/waits.md).

```sh
jfrq waits my.jfr --thread 'event-loop-*-*' --app java.util.concurrent --top 3
```

<!-- Final-build capture: usage-waits. -->

## 10. `alloc`

[Read allocation estimates and compare rates against a baseline](commands/alloc.md).

## 11. `locks` and `stalls`

[Find lock holders and convoys](commands/locks.md) or [explain delays on one thread](commands/stalls.md). Each page describes how its `--idle` rule treats a worker waiting for work.

## 12. `health`

[Read JVM findings, heap trends and throwable creation paths](commands/health.md).

## 13. jfrq-live watch, histo and growth

See the [live guide](LIVE.md#7-watching-a-jvm-for-a-while-watch-histo-growth) for `watch`, `histo` and `growth`.

## 14. A killed JVM

A JVM that was killed leaves its repository directory of chunk files rather than a
recording, and `jfrq` given that directory (or the `repository=` one above it) says what
to do: `jfr assemble DIR out.jfr` joins the chunks, the last of which, the one the JVM was
writing, is unfinished and unreadable by any reader; `jfrq` then names the size to cut
`out.jfr` to so it holds only the finished ones. A repository of a single chunk holds
nothing readable.

## 15. Exit status

| Status | When |
|---|---|
| 0 | success |
| 1 | the recording cannot be read (missing, not a recording, truncated inside its first chunk, still being written), the HTML report cannot be written, or standard output cannot be written |
| 2 | a usage error |

Every option is checked before the recording is opened, so these are usage errors too: a
directory given as the recording, and an `--html` target that is a directory, sits in a
directory that is missing or not writable, or is one of the recordings being read.

## Where next

- [What a recording can capture](RECORDING.md)
- [Ask questions of a running JVM](LIVE.md)
- [Read answers as JSON](JSON.md)
