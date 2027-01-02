# jfrq-live full

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Take the first snapshot or reset the start for later deltas. Writes the finished chunks kept by the recording and saves a cursor for the next delta.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" full --recording docs --out full.jfr -- info
```

<!-- Final-build capture: live-full. -->

Compare `Saved` with `Window`, then read the cursor line and the `info` answer.

## 3. Options

| Option | What it does |
|---|---|
| `--out FILE` | the snapshot file, replacing it (default <pid>-<command>-<HHmmss.SSS>Z.jfr here, UTC, never replaced) |
| `--recording ID\|NAME` | which recording, when the JVM runs more than one; a name two recordings share is an error: use the id |
| `--state DIR` | where cursors are kept (default ~/.jfrq/live); the cursor the snapshot reads and moves |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The JVM supplies the recording state. A snapshot’s span comes from the finished chunk headers.

## 5. Limits

Retention limits how far back the recording goes. If the snapshot fails validation or the cursor cannot be saved, an earlier output file is preserved.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
