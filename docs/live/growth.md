# jfrq-live growth

![The running JVM seals a chunk, jfrq-live takes a finished snapshot, and jfrq reads the file.](../images/jfrq-live.svg)

## In one paragraph

Find classes whose counts and bytes increase across saved histograms. Reads histogram files from oldest to newest without attaching to a JVM.

## 1. When to use it

Use the files from the [histogram example](histo.md), in the order you captured them.

## 2. Run it and read the answer

```sh
jfrq-live growth --top 3 before.txt after.txt
```

<!-- Final-build capture: live-growth. -->

Read the classes that grew in instances and bytes, then the classes with byte growth only. The report names rows it omitted when a table reaches its limit.

## 3. Options

| Option | What it does |
|---|---|
| `--top N` | Limit each of the two tables to N classes (default 15). A shortened table shows how many rows it had before the limit. |
| `--help` | Show help and exit. Short form: -h. |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The counts and bytes come from the JVM’s class histogram after a full GC.

## 5. Limits

Use comparable histograms from the same workload. A malformed numbered row or overflow while summing duplicate class rows exits 1 with the input location.

## Where next

- [Live recording and cursor model](../LIVE.md)
- [Choose a question for a JFR file](../README.md#1-choose-a-question)
