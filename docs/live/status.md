# jfrq-live status

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Check that a recording is running before taking its first snapshot. Reads the JVM recordings and the local cursor. The recording and cursor stay in place.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" status --recording docs
```

<!-- Final-build capture: live-status. -->

Read the ID, state and retention bounds. The cursor line shows whether a full or delta snapshot has set the next start.

## 3. Options

| Option | What it does |
|---|---|
| `--recording ID\|NAME` | only this recording, by id or by a name one recording has; one the JVM does not have is an error |
| `--state DIR` | where cursors are kept (default ~/.jfrq/live); the cursor shown is the one kept there |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The JVM supplies the recording state. A snapshot’s span comes from the finished chunk headers.

## 5. Limits

If the name identifies several recordings, use its numeric ID. An unknown ID or name exits 1.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
