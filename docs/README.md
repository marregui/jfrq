# Documentation

![Questions, commands and the JFR events or readings that support each answer.](images/questions.svg)

## In one paragraph

Choose the command that answers your question, then check what its numbers rest on. Each command page explains the evidence, options and limits. The guides cover making a recording, asking a running JVM and using an answer in a program.

## 1. Choose a question

| Question | Command |
|---|---|
| What did JFR capture, and which threads and settings matter? | [`info`](commands/info.md) |
| Which threads and code locations show up most in Java or native stack samples? | [`hot`](commands/hot.md) |
| Which threads and sites launched child processes? | [`procs`](commands/procs.md) |
| Where did threads wait or park, and for how long? | [`waits`](commands/waits.md) |
| Which threads, classes and sites allocated, and how did rates change? | [`alloc`](commands/alloc.md) |
| Who waited for a lock, who held it and did that thread wait on someone else? | [`locks`](commands/locks.md) |
| What kept a thread from getting back to its idle point? | [`stalls`](commands/stalls.md) |
| What did the JVM report about garbage collection, memory, CPU, exceptions and errors? | [`health`](commands/health.md) |
| Which files and socket peers accounted for the most I/O time? | [`io`](commands/io.md) |
| When did the recorded activity occur? | [`timeline`](commands/timeline.md) |

## 2. Follow a task

| Task | Where to go |
|---|---|
| Open a recording for the first time | [Quick start](../README.md#quick-start), then [`info`](commands/info.md). |
| Diagnose an event loop on a known fixture | [Netty tutorial](TUTORIAL.md) for four reproducible conditions and the evidence each leaves. |
| Capture a missing event or lower a threshold | [Recording guide](RECORDING.md) for JFR settings and recommended thresholds. |
| Inspect a JVM that is still running | [Live guide](LIVE.md) for attaching, taking a snapshot or following successive windows. |
| Set a time window or choose an output format | [Usage reference](USAGE.md) for shared flags, argument forms and exit status. |
| Automate a report | [JSON reference](JSON.md) for the schema, field units and compatibility. |
| Work on the detectors | [Design notes](design/README.md) for the read pass and the evidence model of each command. |

## Where next

- [Build and install jfrq](USAGE.md#2-build-and-install)
- [Choose a recording window](USAGE.md#recording-windows)
