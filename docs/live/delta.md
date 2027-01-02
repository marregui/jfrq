# jfrq-live delta

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Take a successive snapshot after a successful `full` or `delta`. Writes a snapshot from the saved cursor and advances the cursor after validation.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" delta --recording docs --out delta.jfr -- locks
```

<!-- Final-build capture: live-delta. -->

Compare the requested window with the span of the finished chunks. Read the lock answer for those chunks.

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

If the recorder discarded the start of the window, the file can be shorter than requested.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
