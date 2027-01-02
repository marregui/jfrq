# Asking a running JVM: `jfrq-live`

![The JVM keeps recording while jfrq-live copies sealed chunks into a file that jfrq can read.](images/jfrq-live.svg)

## In one paragraph

`jfrq` reads a finished file. A JVM that is recording has no finished file: the recording
ends in a chunk that is still open, the JDK parser blocks on that chunk indefinitely, and
`jfrq` refuses it ([design, section 3](design/README.md#3-damaged-and-unusual-files)). To follow an application while it
runs, each question is asked of a snapshot. `jfrq-live` takes the snapshots: it attaches to the
JVM, asks its flight recorder for a window of data, writes the window to a file, checks
what the file holds against what was asked, and runs the `jfrq` question on it.

```
jfrq-live 4242 start --max-age 10m                            # a recording in the JVM, bounded
jfrq-live 4242 full  -- stalls --thread 'event-loop-*'         # everything so far
jfrq-live 4242 delta --out t1.jfr -- stalls --thread 'event-loop-*'  # what happened since
jfrq-live 4242 delta --out t2.jfr -- alloc --baseline t1.jfr   # the rate change between two windows
jfrq-live 4242 again -- locks                                  # the previous window, another question
jfrq-live 4242 stop
```

The module is `live/`; `./gradlew installDist` puts the launcher at
`live/build/install/jfrq/bin/jfrq-live`, next to `jfrq`. It needs nothing beyond the JDK:
`jdk.attach` to reach the process and `jdk.management.jfr` to drive its recorder.

1. [The loop](#1-the-loop)
2. [How a snapshot is taken](#2-how-a-snapshot-is-taken)
3. [Bounds: `--max-age` and `--max-size`](#3-bounds---max-age-and---max-size)
4. [The span check](#4-the-span-check)
5. [The cursor file](#5-the-cursor-file)
6. [Requirements and what can go wrong](#6-requirements-and-what-can-go-wrong)
7. [Watching a JVM for a while: `watch`, `histo`, `growth`](#7-watching-a-jvm-for-a-while-watch-histo-growth)
8. [On the demo](#8-on-the-demo)

## 1. The loop

Every command takes the JVM's pid first, except `growth`, which reads histograms already
saved (section 7). A `jfrq` command after `--` is run on the snapshot
with the snapshot's path inserted, so `-- stalls --thread 'x'` becomes
`jfrq stalls <snapshot> --thread 'x'`.

| Command | What it does | Cursor |
|---|---|---|
| [`status`](live/status.md) | The JVM's recordings (id, name, state, since when, bounds) and the cursor kept for it. | reads |
| [`start`](live/start.md) | Starts a recording: the JDK `profile` settings with the thresholds [RECORDING.md](RECORDING.md) recommends, or `--settings NAME` for another JDK profile treated the same way, or `--settings FILE.jfc` taken as it is; then `--set EVENT#SETTING=VALUE[,...]` on top. `--max-age`, `--max-size`, `--name`. | |
| [`bound`](live/bound.md) | Sets `--max-age` and/or `--max-size` on the running recording; `0` removes a bound. | |
| [`full`](live/full.md) | Saves everything the recording holds. | set to the snapshot's end |
| [`delta`](live/delta.md) | Saves what happened since the cursor. | moved to the snapshot's end |
| [`again`](live/again.md) | Saves the previous window once more. | unchanged |
| [`stop`](live/stop.md) | Stops and closes the recording; the JVM discards its data, unless the recording has a destination (`-XX:StartFlightRecording=filename=...`), where the JVM writes it before closing it. | |
| [`watch`](live/watch.md) | Follows the JVM for `--for`: a window every `--every`, each `--ask` question on it, samples, `--histo`, a summary (section 7). | moved with each window |
| [`histo`](live/histo.md) | The JVM's class histogram, after a full GC (section 7). | |
| [`growth`](live/growth.md) | `jfrq-live growth A.txt B.txt ...`, no pid: the classes that grew from each saved histogram to the next (section 7). | |

Use `--recording ID|NAME` on `status`, `bound`, `full`, `delta`, `again`,
`watch` and `stop`. Use the ID when a name is shared. `start` instead names a
new recording with `--name`.

`full`, `delta`, `again` and `histo` take `--out FILE`. `watch` takes
`--out DIR`. Without an explicit name, a snapshot uses
`<pid>-<command>-<HHmmss.SSS>Z.jfr` in the current directory, with a UTC
timestamp and no replacement of an existing file. Snapshot files are owner-only
on file systems that support POSIX permissions. Recordings can include
command lines, environment variables and system properties.

The commands that read or move the cursor take `--state DIR`: `status`,
`full`, `delta`, `again` and `watch`. The default is `~/.jfrq/live`, based
on the live launcher's Java `user.home`. Use `jfrq-live help COMMAND` or
`jfrq-live COMMAND --help` for the options accepted by a particular command.

Everything that can be checked without the JVM is checked before attaching: the options,
and the `jfrq` question after `--` with the snapshot standing in as its recording. A typo
there costs no snapshot and does not move the cursor.

Before the question's answer, the launcher describes the file it wrote,
the requested window and the cursor used for the next delta.

With `--json` in the question after `--`, these lines go to standard error instead, so
that standard output is the JSON document alone.

`Saved` is what the file holds, read from its chunk headers (the ones `jfrq info`
starts from; the events are not parsed): size, chunks, span. `Window` is what was asked. When they differ by more than a second a line
says why (section 4). `Cursor` is where the next `delta` starts.

`start` prints what it configured: the profile it started from and every threshold,
throttle and sample period it overlaid. Without it, the settings could be checked only
with `jfrq info` on the first snapshot. A `--settings FILE.jfc` is taken as it is, and the
line says so instead of listing an overlay.

`--set` changes single settings without a `.jfc`, in the form `stalls` advises them:
`jfrq-live 4242 start --set jdk.ExecutionSample#period=1ms`. Several are one
comma-separated list, as in `-XX:StartFlightRecording`. The recorder takes a setting it
does not have, or a value it cannot read, without a word (on JDK 25 a period of `1 msec`
became `everyChunk`), so `start` refuses both as usage errors: a `period`, `threshold`,
`throttle`, `enabled` or `stackTrace` value it cannot read before attaching, and an
`EVENT#SETTING` the configured recording does not have once it is configured, closing the
recording again. The `Settings` line ends with what `--set` changed.

## 2. How a snapshot is taken

This is what `jcmd <pid> JFR.dump` does, driven over JMX instead of a diagnostic command:

1. **Clone the recording and stop the clone.** Stopping seals the chunk the JVM is
   writing at that instant `T` and starts a fresh chunk at the same `T`; the sealed chunk
   goes to the clone. The newest events are therefore in a finished chunk, and the
   recording itself keeps running untouched.
2. **Stream the clone's chunks that overlap the window** into the file, in 128 KiB blocks
   over the local JMX connector. A snapshot contains whole chunks. A chunk that
   starts at the end of the requested window is excluded. To restrict events
   within those chunks, use `--from` and `--to` on the offline question.
3. **Close the clone.** Nothing is left behind in the JVM. A snapshot interrupted by Ctrl-C
   or `SIGTERM` leaves nothing either:
   - A shutdown hook, in place from before the clone exists until it is closed, removes
     the partial `.part` file and closes the clone.
   - The hook waits for the JVM at most five seconds, so a target that does not answer
     (stopped with `SIGSTOP`, hung) cannot keep `jfrq-live` from exiting. The clone it
     still holds is then named on standard error with the command that closes it.
   - An interrupt while the JVM is still making the clone waits for its answer the same
     way, then closes the clone; if no answer comes, the line names the recording being
     cloned instead.
   - Only `SIGKILL`, or a JVM that does not answer, can leave a stopped clone, which pins
     its chunks until the JVM exits. `status` lists it and `stop --recording <id>` closes
     it (a recording that is not running is closed, not stopped).

A successful `full` or `delta` saves both the previous window and the point where
the next delta should request data. The JVM reports the clone's stop time at
millisecond resolution. The saved start for the next delta is one millisecond
after that stop time. The span printed on `Saved` comes from the chunk headers.

`again` requests the last saved window again and leaves the cursor in place.
The request excludes a chunk that begins at the saved stop instant. Retention may
have since removed some of that window (section 3).

If a snapshot has no complete chunk before its first damaged part, it is refused.
When it has a readable prefix, only the end of that prefix is used to set
up the next delta. If
the cursor cannot be saved, the previous output file is restored, or the new
one is removed if there was no previous file. Use a separate path for each
snapshot and any `--html` report. The cursor and its lock are reserved.

## 3. Bounds: `--max-age` and `--max-size`

Without a bound a recording keeps every chunk since it started. Each `full` snapshot is then
bigger than the last, and a JVM left recording overnight has hours of chunks on disk.
`jfrq-live` prints a `WARNING` on `start` and on every `full` snapshot while the recording
is unbounded, judged by the bounds the JVM reports, so `start --max-age 0` warns as a
`start` without bounds does. `bound` sets a bound without restarting the recording:

```
jfrq-live 4242 bound --max-age 10m
jfrq-live 4242 bound --max-age 10m --max-size 500MB
```

The JVM applies a bound at chunk rotation: when a chunk is sealed, the oldest chunks
whose end is older than `max-age`, or that push the total past `max-size`, are dropped.
Whole chunks, so the recording keeps a little more than the bound says. A `delta` is
unaffected as long as the previous snapshot is younger than `max-age` and what was recorded
since fits in `max-size`: the chunks it needs were sealed after the previous snapshot. A
`full` snapshot gives the bounded window rather than the recording's whole life, and an
`again` for a window older than the bound comes back shorter, which the span check
reports.

Sizes are decimal (`200MB` is 200 000 000 bytes), as every size `jfrq` prints;
`--max-age` takes a unit (`10m`, `1h`). `0`, or `--max-age infinity`, removes a bound;
`bound --max-age 0` on a recording that has no `max-size` makes it unbounded again. The
JVM keeps the age bound in whole seconds: an age under a second is a usage error (the JVM
would take it as zero, which means no bound), and a fraction is rounded up to the next
second with a note saying so. An age past 9223372036s (the largest number of seconds
whose nanoseconds fit in a `long`) is a usage error too. With deltas a minute apart, `--max-age 10m` leaves nine
minutes of margin for each delta and limits a `full` snapshot to the last ten minutes.

## 4. The span check

After every snapshot the file is read back and its span compared with the window:

| Line | Meaning |
|---|---|
| `Note  the file starts D before the window` | The first chunk that overlaps the window started earlier than the window did. Expected for a window that did not begin at a snapshot boundary; a snapshot boundary is where every `delta` begins, so a delta never says this. |
| `WARNING  the file starts D after the window: the JVM had already discarded that data (max-age ..., max-size ...)` | The window's beginning is gone from the JVM. A `delta` older than the bound, or an `again` for a window that has aged out. The answer covers what is left. |
| `WARNING  the file starts D after the window: the recording started at ..., after the window began` | The recording never held the window's beginning: it was stopped and started again (or another one picked) since the cursor was set. |
| `Note  the file ends D after the window` | `again` only, and only when a chunk boundary fell inside the last millisecond of the window: the chunk after it was taken too. |
| `WARNING  the recording has no bound` | `full` on an unbounded recording (section 3). |
| `WARNING  the file is truncated` / `its last chunk is not finished` | A damaged snapshot, as the chunk headers show it; `jfrq` reports the same. |

Differences under a second are chunk granularity and are not reported.

## 5. The cursor file

One properties file per pid under the state directory:

```
jvm=1789993351707                    # the JVM's start time: a reused pid after a restart is a new JVM, no cursor
cursor=2026-09-21T12:23:49.945Z      # where the next delta begins (T + 1 ms)
begin=2026-09-21T12:23:31.078Z       # the last window, for `again`; after a full snapshot, where its file began
end=2026-09-21T12:23:49.944Z
```

Times are UTC instants, as everything the tool prints. Deleting the file resets the
loop; so does restarting the JVM. A file that cannot be parsed is reported as damaged,
with the advice to delete it.

A save writes a temporary file beside the cursor and renames it over the old one, so a
reader sees one cursor or the other, never half of one. Two `jfrq-live` processes saving
the same JVM take turns: a snapshot holds a lock on `<pid>.lock` in the same directory from
reading the cursor to advancing it, and the second one says it is waiting. A `watch`
window chooses between `delta` and `full` inside that lock, so one that waited for another
process's first snapshot continues from the cursor that snapshot saved. A window waits for
the lock for one `--every` at most, and never past 20 seconds after `--for`; it is then a
failed window that says so, and the next one covers its time. The wait counts against the
time the window's snapshot has; a snapshot that runs out of time after waiting a second or more is
a failed window that says how long it waited and does not blame the JVM. A one-shot
command waits until it has the lock or is stopped.

## 6. Requirements and what can go wrong

- **Same user, attach allowed.** Attaching needs the same OS user as the target and a
  target not started with `-XX:+DisableAttachMechanism`. The target's runtime must carry
  `jdk.management.agent` (every full JDK; a jlinked image may leave it out).
- **The first attach starts the JVM's local management agent**, which can take a few
  seconds; later attaches reuse it. A macOS host whose name does not resolve makes the
  JDK's own hostname lookup time out inside that start; `jfrq-live` avoids the same
  lookup on its side by naming its RMI endpoint `127.0.0.1`, but cannot do so for the
  target. The local connector talks over loopback whatever the name says.
- **The target's agent names an address the machine may lose.** The agent exports its
  connector with the host the target resolved when it started (the LAN address), for the
  rest of its life. After a network change (Wi-Fi to a hotspot, a VPN, a link-local
  interface gone) that address is gone; `jfrq-live` dials every connection on loopback,
  where the agent also listens, so the target stays reachable.
- **No running recording**: `full` and `delta` need one. `start` one, or run the JVM
  with `-XX:StartFlightRecording` (with the settings in [RECORDING.md](RECORDING.md),
  plus `maxage=10m`).
- **Several running recordings**: name one with `--recording`. A JVM often has a
  continuous recording next to an on-demand one; `status` lists them.
- **In-memory recordings** (`disk=false`) have no chunks for a clone to hand over, so a
  snapshot of one fails with "holds no data in the window" and leaves no file. Recordings
  `start` makes are to disk, as are `-XX:StartFlightRecording` ones by default.

Exit status: 0 on success; 1 when the JVM cannot be attached, refuses the operation, the
connection fails, or the snapshot cannot be written or read back; 2 on a usage error,
including an ambiguous `--recording NAME`, a duplicate `start --name` and an invalid
question after `--`. A `jfrq` command after `--` sets the status once the snapshot succeeded.
A connection that does not close cleanly after a successful command is a warning on
stderr, not a failure.

## 7. Watching a JVM for a while: `watch`, `histo`, `growth`

```
jfrq-live 4242 watch --every 30m --for 2h --histo --ask health --ask "stalls --thread 'AWT-EventQueue-*'"
jfrq-live 4242 histo --out before.txt
# Let the service run between captures.
jfrq-live 4242 histo --out after.txt
jfrq-live 4242 histo --out later.txt
jfrq-live growth before.txt after.txt later.txt
```

`watch` is the loop of section 1 run by one process for a set time. It attaches once and
keeps that JMX connection for every window, sample and histogram. It ends by itself.

![A watch's time line: a window at every --every with its snapshot, questions and histogram, samples between windows, and the summary at the end](images/watch.svg)

**Windows.** Every `--every` it takes a snapshot the way `delta` does (the same code: cursor,
lock, clone, span check) into `wNN-HHmm.jfr` in the output directory: `NN` is the
window's number, `HHmm` the UTC minute it ended. The first window is a `delta` from the
cursor when the JVM has one; without one it is a `full` snapshot, everything the recording
holds, so it can cover more than `--every`. The choice is made when the window holds the
cursor's lock ([section 5](#5-the-cursor-file)). The last window ends at `--for` and is shorter
when `--for` is not a multiple of `--every`. No window starts less than half of `--every`
after the previous one ended: a slot that close is passed over, and a last stretch that
short gets no window and is left to the next `delta`, while the samples go on until
`--for` ends. The cursor moves with every window, so a
`delta` after the watch continues where it stopped. The span check's lines are printed
for each window as `full` and `delta` print them.

**Questions.** Each `--ask` is a `jfrq` question, quoted as one argument and split as the
shell would split it; it runs on every window, and its answer, with any complaint, goes
to `wNN-HHmm.<command>.txt` (`.json` with `--json`). A second question with the same
command writes `<command>-2`. Every question is checked before attaching, as after `--`.

**Samples.** Every `--sample` (default `60s`) a row goes to `samples.tsv`, read from the
JVM's own MBeans over the same connection; no `ps` or `lsof` runs:

| Column | What it is |
|---|---|
| `time_utc` | when the row was taken |
| `process_cpu_pct` | the JVM's CPU time over the wall time since the previous row; 100 is one core busy, as `top` counts |
| `system_cpu_pct` | the whole machine's CPU use, 0 to 100 |
| `heap_used_bytes`, `heap_committed_bytes` | the heap, as `MemoryMXBean` reports it |
| `threads` | live threads |
| `open_fds` | open file descriptors (empty where the platform has no count, Windows) |
| `committed_virtual_bytes` | the process's committed virtual memory (on macOS mostly reservations: 508 GB measured for a 149 MB heap) |

The first row has no CPU values: both are rates since the previous reading. No MBean
reports the resident set size; `jfrq health` on a window reports it from the recording's
`jdk.ResidentSetSize` events, and `ps -o rss= -p <pid>` reads it beside the watch.

**Histograms.** With `--histo` the watch takes a class histogram at the start
(`w00-HHmm.histo.txt`) and after each window's snapshot (`wNN-HHmm.histo.txt`), through the
`DiagnosticCommand` MBean's `gcClassHistogram`, which is `jcmd <pid> GC.class_histogram`.
Each one is a full GC in the JVM first: that is what makes a histogram count reachable
objects only, and it is a pause the application sees. Measured on a Swing application with
57 to 126 MB of heap in use: a `G1Full` pause of 14.9 to 26.2 ms per histogram, seven measured. The next window records
it as a full collection with the cause `Heap Inspection Initiated GC`, and `jfrq health`
lists it as a finding; with `--histo`, a full collection of that cause is the watch's own.
Each histogram is announced with the line `histo --out` prints: the file, its classes,
instances and bytes. One that fails is a note in the summary and one histogram fewer in
the growth table, not a failed window.

**The end.** The watch ends after `--for`, at once when the JVM exits, with the time it
went, or on Ctrl-C (or `SIGTERM`), which abandons a snapshot in progress the way section 2
describes, waits at most ten seconds for the window in progress, and writes the summary.
Ended by itself, its exit status is 0 when no window failed, and 1 when one did, or when
`summary.txt` or `samples.tsv` could not be written. Ended by Ctrl-C or `SIGTERM`, it
exits with the signal's status once the summary is written: 130 for Ctrl-C (`SIGINT`) and
143 for `SIGTERM`, measured. The `--ask` answers never change the status: the status is
about the watch, and the summary lists every question that did not exit with 0, with its
own status. The connection's close gets two seconds, and a JVM that has exited is not
asked. Every call over the connection has a
deadline: ten seconds for a sample, two minutes for a histogram, and none reaches past
`--for` plus 30 seconds, so a JVM that stops answering (frozen, swapping, held in a
debugger) ends the watch about 32 seconds after `--for` at the latest, with status 1
(measured: 52 s for `--for 20s`; a snapshot abandoned in flight can add the five seconds its
cleanup is given). A JVM that does not answer is connected to again once; a second time,
or a first one after `--for`, ends the watch with status 1. A window that fails on a good
connection is a line in the summary, and the next window's delta covers its time. A
window whose snapshot was written keeps its row when a step after the snapshot fails (the span
check, an answer's file) or the watch is stopped during one: the cursor is already past
the snapshot, so the summary lists the window with its snapshot. A failed step is a failed
window: the watch goes on and exits 1. When the recording itself was stopped or closed,
no later window can succeed, and the watch ends there with status 1 and says so. Window
slots missed while the watch was held up (a laptop asleep, a slow call) are passed over,
not taken back to back: each would cost a snapshot and, with `--histo`, a full GC, and
histograms taken milliseconds apart hide a class that grows. The late window and the next
one cover their time.

**The summary**, on standard output and in `summary.txt`: a row per window with its
span, file, snapshot size, wall time for the whole window (snapshot, histogram, questions), wall
time of the snapshot alone, and the range of the samples taken in it (process CPU, heap used,
threads, file descriptors); then failed windows, with the window whose delta covers their
time, windows that failed after their snapshot, questions that did not exit with 0,
reconnects (with the gap they leave in `samples.tsv`), skipped window slots and
histograms that failed; with `--histo`, the
growth table of all the histograms.

**Its own cost**, measured with `/usr/bin/time -l` on a watch of 6 minutes, a window
every 2 minutes, a sample every 20 s, `--histo`, `--ask 'hot --app ...'` and
`--ask health`, against a Swing application, windows of 1.95 to 8.67 MB: 2.28 s of CPU
in 360.7 s (2.02 s user, 0.26 s system, 0.63 % of one core), 209 MB maximum resident set.
Each window took 100 to 363 ms of wall time, of which the snapshot was 41 to 74 ms; the first
window, a `full` snapshot of 15m07s, was the longest.

### `histo` and `growth`

`jfrq-live <pid> histo` prints the class histogram, or writes it to `--out FILE` with a
line that counts it. `jfrq-live growth H1 H2 [H3 ...]` needs no JVM: it reads histograms
in the format `jcmd` and `histo` print, oldest first, and answers with two tables, each
ranked by byte growth from the first histogram to the last, with each class's instances
and bytes in every file (`--top N` rows each, default 15):

1. The classes whose instances and bytes both grew, strictly, from each histogram to the
   next: more objects, taking more room.
2. `BYTES GREW AT EVERY STEP (instances did not)`: the classes whose bytes grew at every
   step while their instances did not, which is larger arrays or buffers rather than more
   objects. Between two histograms of the same application an hour apart, `[I` grew by
   781 KiB while its instances fell from 5,639 to 5,180; it is in this table, not the
   first.

A class absent from a histogram counts as 0 there; rows of one class name are added
together. The GC's heap filler (`[Ljdk.internal.vm.FillerElement;`,
`jdk.internal.vm.FillerObject`) is left out of both tables, with a line that says so: its
bytes follow the GC's work, not the program's, and a quiet watch saw it as the top grower. With two histograms, a step is the pair. Growth at every step, not first to
last, keeps out a class whose count or size went up and down and ended higher. The
histograms `watch --histo` takes are each after a full GC, so a class that grows at every
step grows in what is reachable.

### What each snapshot leaves in the JVM

A snapshot reads the clone through the recorder MBean's stream API (`openStream`,
`readStream`, `closeStream`), and `jfrq-live` closes every stream it opens, on success and
on every failure (`LiveTest.everyStreamASnapshotOpensIsClosed`). Closing releases the chunks.
The JDK keeps the closed stream object for a fixed time anyway; read in the JDK 25 source,
`jdk.jfr.internal.management.StreamManager`:

- `closeStream` closes the stream but neither removes it from the manager's map nor
  cancels its `StreamCleanupTask`.
- The task is scheduled when the stream opens, for 2 × `TIME_OUT` later (`TIME_OUT` is 200
  minutes), and removes the stream when it fires: **400 minutes after each snapshot**.
- The stream keeps its read buffer, one block, so each snapshot holds one block of the target's
  heap for 400 minutes. I set the block to 128 KiB, which holds an eighth of 1 MiB. One snapshot
  per size of a 20–27 MB recording of a live JVM, on an Apple M2 Max laptop with JDK 25
  (Temurin 25+36): 1 MiB blocks took 0.24 s, 128 KiB 0.26 s and 64 KiB 0.31 s. The spread
  between runs is unmeasured, so whether 128 KiB costs 20 ms more per snapshot or nothing is
  open; the median and spread of repeated snapshots per size would settle it.

Measured on a JVM with nothing else allocating, with 1 MiB blocks: three snapshots, and
`byte[]` grew by 1.05 MB from each histogram to the next, with one more
`StreamCleanupTask` each time. The cost is bounded by the snapshot rate: with 128 KiB blocks a
watch with `--every 30m` holds about 1.8 MiB at its peak (the snapshots of the last 400 minutes),
one with `--every 1m` up to 50 MiB. In `growth`, a watch's own snapshots show as `byte[]`
growing by about 128 KiB per window, plus one
`StreamCleanupTask`, `FinishedStream` and `RepositoryChunk` per window.

## 8. On the demo

```
netty-demo --scenario lock --duration 5m --no-jfr &      # the service, recording nothing itself
jfrq-live $! start --max-age 2m
jfrq-live $! full  --out t0.jfr -- stalls --thread 'event-loop-*'
sleep 30
jfrq-live $! delta --out t1.jfr -- locks
jfrq-live $! delta --out t2.jfr -- alloc --baseline t1.jfr
jfrq-live $! status
jfrq-live $! stop
```

The first `full` shows the `SessionRegistry` convoy that [TUTORIAL.md](TUTORIAL.md)
walks through; each `delta` shows whether it is still there, in the window since the
last look, without ever stopping the service or its recording.

## Where next

- [Start with an offline recording](USAGE.md#3-synopsis)
- [Choose JVM recording settings](RECORDING.md#2-the-recommended-settings)
- [Read the JSON answer](JSON.md)
