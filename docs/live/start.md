# jfrq-live start

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Start a bounded recording when there is no suitable recording already running. Starts a disk recording named `docs`. The JVM applies the chosen JFR settings and retention bounds.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" start --name docs --max-age 2m
```

<!-- Final-build capture: live-start. -->

Read the recording ID, then the settings line. The settings line lists the template and any changes the launcher applied.

## 3. Options

| Option | What it does |
|---|---|
| `--max-age D` | keep this much recent data: 10m, 1h, in whole seconds (a fraction is rounded up); 0 or infinity removes the bound |
| `--max-size SIZE` | keep this much data: 200MB, 1GB; 0 removes the bound |
| `--settings NAME\|FILE` | a JDK profile name (default, profile) or a .jfc file (default: profile) |
| `--set EVENT#SETTING=VALUE[,...]` | settings on top of those, as stalls advises them: --set jdk.ExecutionSample#period=1ms |
| `--name NAME` | the recording's name, not one the JVM has (default jfrq-live) |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The JVM supplies the recording state. A snapshot’s span comes from the finished chunk headers.

## 5. Limits

A short retention bound can remove older data before you take a snapshot.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
