# jfrq-live histo

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Save the first class histogram for a later growth comparison. Asks the JVM for a class histogram, which first runs a full GC. With `--out`, writes a file instead of the table to stdout.

## 1. When to use it

Set `pid` to the process ID of a running JVM. The [live guide](../LIVE.md#1-the-loop) shows the recording sequence.

## 2. Run it and read the answer

```sh
jfrq-live "$pid" histo --out before.txt
```

<!-- Final-build capture: live-histo. -->

Read the count of classes, instances and bytes. Take another histogram later with `--out after.txt`.

## 3. Options

| Option | What it does |
|---|---|
| `--out FILE` | the histogram file, replacing it (default: standard output) |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The counts and bytes come from the JVM’s class histogram after a full GC.

## 5. Limits

A histogram gives live instances and bytes by class. It cannot show the object references keeping them alive.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
