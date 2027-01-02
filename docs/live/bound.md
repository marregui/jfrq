# jfrq-live bound

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Change the retention of a running recording. Updates the JVM recording bounds without altering its settings or moving a local cursor.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" bound --recording docs --max-age 10m
```

<!-- Final-build capture: live-bound. -->

Read the recording line to confirm the new maximum age. A value of zero removes that bound.

## 3. Options

| Option | What it does |
|---|---|
| `--max-age D` | keep this much recent data: 10m, 1h, in whole seconds (a fraction is rounded up); 0 or infinity removes the bound |
| `--max-size SIZE` | keep this much data: 200MB, 1GB; 0 removes the bound |
| `--recording ID\|NAME` | which recording, when the JVM runs more than one; a name two recordings share is an error: use the id |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The JVM supplies the recording state. A snapshot’s span comes from the finished chunk headers.

## 5. Limits

Increasing a bound cannot restore data already discarded.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
