# procs

![A successful launch event feeds a program grouping and a thread and site grouping, with the selected span supplying the rate denominator.](../images/jfrq-procs-evidence.svg)

## In one paragraph

Find the child processes this JVM started and the Java threads and call sites that launched them. `jdk.ProcessStart` records each successful launch. Use the command rates and stacks to locate a frequent launcher or a burst of subprocess creation.

## 1. When to use it

Use this when subprocess launches recur and you need to find the Java code responsible for them.

## 2. Run it and read the answer

<!-- Final-build capture: procs. -->

Start with the command counts and rate, then look for the thread family and site that launched the process. Text and HTML list three families per command and three commands per family. Text shortens the earliest example command line when it exceeds 100 characters. HTML and JSON retain the full example.

## 3. Options

| Option | What it does |
|---|---|
| `--app PREFIX` | name each site by the innermost frame under one of these comma-separated class or package prefixes, e.g. 'com.example,org.example', instead of the innermost frame outside the JDK; a prefix ends at a '.' or '$', so 'io.nett' is not 'io.netty' and 'com.x.Handler' covers 'com.x.Handler$Inner' |
| `--thread GLOB` | only processes started by threads matching GLOB; a family's name as printed selects that family |
| `--sites N` | sites listed per command (default 4); the rest are summed on one line. --top ranks the commands and families; --json lists --top sites |
| `--lines` | name each frame a site is named by with its line number, e.g. 'com.example.Handler.run:123'; a frame with no line number (native, hidden) keeps its plain name |
| `--top N` | rows per table (default 15); a table cut short says how many rows it has |
| `--from TIME` | answer for the recording from TIME on: +D after its start, -D before its end, HH:MM[:SS] (UTC) or an instant such as 2026-09-22T15:15:00Z; an event that crosses the edge counts for its part inside. Either --from or --to makes the read a window cut at both edges, even one as long as the recording |
| `--to TIME` | answer for the recording up to TIME, not included; the same forms as --from, and a window as it says |
| `--html FILE` | also write a self-contained HTML report (never over a recording read) |
| `--json` | print the answer as one JSON document instead of text: stable field names, units in the names, UTC instants (docs/JSON.md) |
| `--timing` | print how long reading and analysing took, to stderr |
| `--help` | print this help and exit |
| `--version` | print the version and exit |

## 4. What the numbers rest on

Each retained `jdk.ProcessStart` event counts once. The JDK 25 `default` and `profile` settings enable it with a stack, with no minimum duration or throttle. Rates divide starts by the selected span in minutes. Commands are grouped by the basename of the first word. The initiating thread and its stack identify the family and site. Use the printed family selector with `--thread`, and check the note for any other families it also matches.

## 5. Limits

A failed launch contributes no row. A program path containing a space can give a shortened or misleading command label because the event stores the command line as one string. Read the HTML or JSON example for the full recorded command line.

## Where next

- [Inspect the available events](info.md)
- [Java CPU samples](hot.md)
- [Shared options and recording windows](../USAGE.md#5-arguments)
- [How procs reaches its answer](../design/procs.md)
