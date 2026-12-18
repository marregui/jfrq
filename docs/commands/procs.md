# procs

![A successful launch event feeds a program grouping and a thread and site grouping, with the selected span supplying the rate denominator.](../images/jfrq-procs-evidence.svg)

## In one paragraph

Find the child processes this JVM started and the Java threads and call sites that launched them. `jdk.ProcessStart` records each successful launch. Use the command rates and stacks to locate a frequent launcher or a burst of subprocess creation.

## 1. When to use it

Use this when subprocess launches recur and you need to find the Java code responsible for them.

## 2. Run it and read the answer

Use a recording of a JVM that launched a child process. The report shows its command and where it started.

```sh
jfrq procs my.jfr --lines --sites 2 --top 4
```

<!-- Final-build capture: procs. -->

Start with the command counts and rate, then look for the thread family and site that launched the process. Text and HTML list three families per command and three commands per family. Text shortens the earliest example command line when it exceeds 100 characters. HTML and JSON retain the full example.

## 3. Options

| Option | What it does |
|---|---|
| `--app PREFIX` | Choose the innermost method in one of these comma-separated packages or classes, for example 'com.example,org.example'. A prefix matches a whole package or class name and its subpackages or nested classes. By default, use the innermost method outside the JDK. |
| `--thread GLOB` | Keep launches by threads matching GLOB. Copy a printed family pattern to select its threads. The report lists any other families the pattern also matches. |
| `--sites N` | Show N sites per command in text and HTML (default 4). Combine remaining sites in one row. JSON limits sites with --top, which also ranks commands and families. |
| `--lines` | Show source line numbers where JFR recorded them, for example 'com.example.Handler.run:123'. Frames without a recorded line keep their plain names. |
| `--top N` | Limit ranked tables to N rows (default 15). A shortened table shows how many rows it had before the limit. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | End the window just before TIME. Use the same time formats as --from. |
| `--html FILE` | Also save a self-contained HTML report to FILE. Choose an output file separate from the input recordings. |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | Print reading and analysis times to standard error. |
| `--help` | Show help and exit. Short form: -h. |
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
