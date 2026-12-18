# hot

![An execution sample stack yields an application site, the call below it and the sampled leaf, which answer different questions about the same sample.](../images/jfrq-hot-evidence.svg)

## In one paragraph

Find the Java code most often observed running. Each JFR sample captures a thread's call stack at one instant. `hot` groups these observations by thread family and code location. Use `--native` to see where JFR observed threads in native code.

## 1. When to use it

Use this when JVM CPU is high and you want to decide which family and call path to investigate first.

## 2. Run it and read the answer

Use the thread selector from `info` to narrow Java samples. The second command reads native samples instead.

```sh
jfrq hot my.jfr --thread 'event-loop-*-*' --lines --top 4
jfrq hot my.jfr --native --top 4
```

<!-- Final-build capture: hot and hot-native. -->

Start with the family with the most samples. A site is the method chosen to name a group of stacks. By default it is the innermost method outside the JDK. The code below that method can show which component a framework called. The leaf is the innermost observed method. The timeline counts observations in equal-width time intervals called buckets.

## 3. Options

| Option | What it does |
|---|---|
| `--app PREFIX` | Choose the innermost method in one of these comma-separated packages or classes, for example 'com.example,org.example'. A prefix matches a whole package or class name and its subpackages or nested classes. By default, use the innermost method outside the JDK. Below each chosen site, show the outermost non-JDK method beneath it on the sampled path. |
| `--bucket D\|auto` | Group the window into intervals of D, for example 10s. The default auto divides the window length by 24 and rounds up to a standard width: 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, capped at 1h. The intervals start at the window's start, and the report marks a shorter final interval. If the width makes more than 1,000 intervals, the report uses its smallest multiple that fits and shows the width used. A duration contributes its overlap to each interval. |
| `--sites N` | Show N sites per family in text and HTML (default 4). Combine remaining sites in one row. JSON limits sites with --top, which also ranks the families. |
| `--thread GLOB` | Keep samples from threads matching GLOB. Copy a printed family pattern to select its threads. The report lists any other families the pattern also matches. |
| `--lines` | Show source line numbers where JFR recorded them, for example 'com.example.Handler.run:123'. Frames without a recorded line keep their plain names. This includes calls below the chosen site and the innermost sampled method. |
| `--native` | Count native-code stack samples instead of Java samples, from jdk.NativeMethodSample. A sample can show a thread blocked in a native call. The innermost method is the native method JFR observed. |
| `--top N` | Limit ranked tables to N rows (default 15). A shortened table shows how many rows it had before the limit. |
| `--from TIME` | Start the window at TIME. Use +30s after the recording starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as 2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the recording: a duration event contributes only its time inside it. |
| `--to TIME` | End the window just before TIME. Use the same time formats as --from. |
| `--html FILE` | Also save a self-contained HTML report to FILE. Choose an output file separate from the input recordings. |
| `--json` | Print JSON instead of text. The schema field is 2. Field names carry units and timestamps use UTC (docs/JSON.md). |
| `--timing` | Print reading and analysis times to standard error. |
| `--help` | Show help and exit. Short form: -h. |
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
