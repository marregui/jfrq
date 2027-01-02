# jfrq-live stop

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Close the recording when you are finished with it. Stops and closes the selected recording. A configured destination receives the recording when it stops.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" stop --recording docs
```

<!-- Final-build capture: live-stop. -->

Confirm that the completion line names the intended recording.

## 3. Options

| Option | What it does |
|---|---|
| `--recording ID\|NAME` | which recording, when the JVM runs more than one; a name two recordings share is an error: use the id |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The JVM supplies the recording state. A snapshot’s span comes from the finished chunk headers.

## 5. Limits

Take the snapshot you need before stopping. Without a configured destination, the JVM discards the recording data.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
