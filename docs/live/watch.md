# jfrq-live watch

![Each watch window produces a snapshot and its answers, with JVM samples between windows.](../images/watch.svg)

## In one paragraph

Take a series of snapshots and run the same question on each. Creates window files and advances the cursor with each successful snapshot. The source recording keeps running.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" watch --recording docs --every 2s --for 5s --out windows --ask 'health --json'
```

<!-- Final-build capture: live-watch. -->

Find each health answer in `windows/wNN-HHmm.health.json`. Read `summary.txt` for windows, errors and question statuses.

## 3. Options

| Option | What it does |
|---|---|
| `--every D` | a window this often (required) |
| `--for D` | how long to watch; it ends by itself (required) |
| `--sample D` | a sample of the JVM's MBeans this often (default 60s) |
| `--ask 'QUESTION'` | a jfrq question run on each window, its answer in wNN-HHmm.<command>.txt (.json when the question asks --json); repeatable |
| `--histo` | a class histogram at the start and after each window; each one is a full GC in the JVM |
| `--out DIR` | the watch's directory, new or empty, where every window, answer, sample and histogram goes (default watch-<pid>-<yyyyMMdd-HHmm> here, UTC) |
| `--recording ID\|NAME` | which recording, when the JVM runs more than one; a name two recordings share is an error: use the id |
| `--state DIR` | where cursors are kept (default ~/.jfrq/live); each window moves the cursor kept there |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The JVM supplies the recording state. A snapshot’s span comes from the finished chunk headers.

## 5. Limits

A short stretch at the end can be left to the next delta. A failed question is recorded with its status.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
