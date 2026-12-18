# hot

![An execution sample stack yields an application site, the call below it and the sampled leaf, which answer different questions about the same sample.](../images/jfrq-hot-evidence.svg)

## In one paragraph

Find the Java code most often observed running. Each JFR sample captures a thread's call stack at one instant. `hot` groups these observations by thread family and code location. Use `--native` to see where JFR observed threads in native code.

## 1. When to use it

Use this when JVM CPU is high and you want to decide which family and call path to investigate first.

## 2. Run it and read the answer

<!-- Final-build capture: hot and hot-native. -->

Start with the family with the most samples. A site is the method chosen to name a group of stacks. By default it is the innermost method outside the JDK. The code below that method can show which component a framework called. The leaf is the innermost observed method. The timeline counts observations in equal-width time intervals called buckets.

## 3. Options

| Option | What it does |
|---|---|
| `--app PREFIX` | name each site by the innermost frame under one of these comma-separated class or package prefixes, e.g. 'com.example,org.example', instead of the innermost frame outside the JDK; a prefix ends at a '.' or '$', so 'io.nett' is not 'io.netty' and 'com.x.Handler' covers 'com.x.Handler$Inner'; under each site, the outermost frame outside the JDK below it says what a container dispatched to |
| `--bucket D\|auto` | the timeline's resolution (default auto: the window over 24, rounded up to the next of 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, at most 1h). Buckets start at the window's start (--from, else the recording's), the last one cut short by its end and marked so; a width that would make more than 1,000 buckets is widened to the smallest multiple of it that does not, and the report says the width it used. An event that spans buckets counts in each for its part |
| `--sites N` | sites listed per family (default 4); the rest are summed on one line. --top ranks the families; --json lists --top sites |
| `--thread GLOB` | only samples of threads matching GLOB (e.g. 'event-loop-*'); a family's name as printed selects that family |
| `--lines` | name each frame a site is named by with its line number, e.g. 'com.example.Handler.run:123'; a frame with no line number (native, hidden) keeps its plain name; the code below a site and the leaf methods too |
| `--native` | count native samples instead of Java samples: where threads were in native code, from jdk.NativeMethodSample; not CPU use. The rows are the same; a native sample's leaf is its native method |
| `--top N` | rows per table (default 15); a table cut short says how many rows it has |
| `--from TIME` | answer for the recording from TIME on: +D after its start, -D before its end, HH:MM[:SS] (UTC) or an instant such as 2026-09-22T15:15:00Z; an event that crosses the edge counts for its part inside. Either --from or --to makes the read a window cut at both edges, even one as long as the recording |
| `--to TIME` | answer for the recording up to TIME, not included; the same forms as --from, and a window as it says |
| `--html FILE` | also write a self-contained HTML report (never over a recording read) |
| `--json` | print the answer as one JSON document instead of text: stable field names, units in the names, UTC instants (docs/JSON.md) |
| `--timing` | print how long reading and analysing took, to stderr |
| `--help` | print this help and exit |
| `--version` | print the version and exit |

## 4. What the numbers rest on

The default query counts `jdk.ExecutionSample` events. Temurin JDK 25's `default` template sets the Java period to 20 ms and `profile` sets it to 10 ms. With `--native`, the same tables count `jdk.NativeMethodSample`. Both templates set the native period to 20 ms. A native leaf is the observed native method, which can be a blocking socket read or operating-system wait.

## 5. Limits

Several runnable threads share the sampler. A brief burst can go unseen, and a bucket with zero samples can still contain work. Compare the sample counts before comparing shares. Native observations measure where threads were, including time spent waiting. Check for an overlap note when copying a family selector.

## Where next

- [How time buckets are chosen](../USAGE.md#time-buckets)
- [Where threads waited](waits.md)
- [JVM health](health.md)
- [Shared options and recording windows](../USAGE.md#5-arguments)
- [How hot reaches its answer](../design/hot.md)
