# jfrq-live again

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Revisit the last saved window after a successful `full` or `delta`. Writes a fresh snapshot of the last requested window. The cursor stays where it is.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" again --recording docs --out again.jfr -- locks
```

<!-- Final-build capture: live-again. -->

Read the requested window and the span of the new snapshot before using the question answer.

## 3. Options

| Option | What it does |
|---|---|
| `--out FILE` | the snapshot file, replacing it (default <pid>-<command>-<HHmmss.SSS>Z.jfr here, UTC, never replaced) |
| `--recording ID\|NAME` | which recording, when the JVM runs more than one; a name two recordings share is an error: use the id |
| `--state DIR` | where cursors are kept (default ~/.jfrq/live); the cursor whose last window the snapshot repeats, left where it is |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The JVM supplies the recording state. A snapshot’s span comes from the finished chunk headers.

## 5. Limits

The recording may have discarded old chunks since the original snapshot. Keep the original file if you need to repeat an exact analysis.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
