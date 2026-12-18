# io

![File and socket events carry a target, elapsed time, bytes and a thread stack. The report ranks targets and shows the threads and sites behind them.](../images/jfrq-io-evidence.svg)

## In one paragraph

Find where threads spent time reading or writing files and sockets. JFR records the target, elapsed time and bytes of each captured operation, along with the thread and its stack when available. Start with the target that accounts for the most time, then inspect the threads and call sites to decide where to look in the application.

## 1. When to use it

Use `io` when you suspect a slow file, a peer that took a long time to reply, or repeated short operations on the same target. Use [stalls](stalls.md) if you want to account for a watched thread's other delays too.

## 2. Run it and read the answer

Use `info` to choose a thread. Here `request-reader` reads a socket and the event-loop family reads files.

```sh
jfrq io my.jfr --thread request-reader --min 10ms --top 4
jfrq io my.jfr --thread 'event-loop-*-*' --top 4
jfrq io my.jfr --thread request-reader --bucket 100ms --top 4
```

<!-- Final-build capture: io (loopback socket read), io-files (file target) and io-buckets (elapsed time by bucket). -->

Check the recording thresholds before reading the totals. Within each kind of I/O, targets are ranked by summed elapsed time. The longest operation exposes a single slow call. The operation count and total time expose repeated calls to the same target. Use the thread and site tables to find the code behind that load. A socket target uses the recorded host and port, or the address and port when the host is missing.

Use the timeline to see when the busiest targets took time. Each bucket shows the elapsed time of the retained operations overlapping it. The bucket values add up to the target's total time.

## 3. Options

| Option | What it does |
|---|---|
| `--thread GLOB` | Keep operations by threads matching GLOB. Copy a printed family pattern to select its threads. The report lists any other families the pattern also matches. |
| `--app PREFIX` | Choose the innermost method in one of these comma-separated packages or classes, for example 'com.example,org.example'. A prefix matches a whole package or class name and its subpackages or nested classes. By default, use the innermost method outside the JDK. |
| `--sites N` | Show N sites per target in text and HTML (default 4). Combine remaining sites in one row. --top limits targets per operation kind, families and JSON sites. |
| `--min D` | Keep operations of at least D (default 0, e.g. 10ms). With a window, compare only the time inside it. |
| `--bucket D\|auto` | Group the window into intervals of D, for example 10s. The default auto divides the window length by 24 and rounds up to a standard width: 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, capped at 1h. The intervals start at the window's start, and the report marks a shorter final interval. If the width makes more than 1,000 intervals, the report uses its smallest multiple that fits and shows the width used. A duration contributes its overlap to each interval. Show each target's I/O time per interval. |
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

The four event types are `jdk.FileRead`, `jdk.FileWrite`, `jdk.SocketRead` and `jdk.SocketWrite`. Counts and bytes come from the captured operations. A call crossing a window edge contributes only its elapsed time inside the window. Its byte count belongs to the whole call because JFR gives one byte total. `--min` compares the clipped time.

The Temurin JDK 25 templates use a 1 ms threshold on all four event types. The `default` template throttles each at 100 events per second and `profile` at 300. Check the settings in your recording because its JVM and configuration can differ.

## 5. Limits

A short read may be absent from the file because it fell below the recording threshold or the event was throttled. Lowering `--min` lets more recorded calls through, within the evidence already in the file. A recorded end-of-stream read can have zero bytes and still take time. If two threads wait on I/O together, both elapsed times count. A slow socket read identifies the peer and call path while the cause of the peer's delay needs evidence from elsewhere.

An empty answer can suggest recording settings. Paste its comma-separated list into the recording option string. It includes `throttle=off` where a throttle still limits the evidence or its setting is unknown.

## Where next

- [Explain a watched thread's stalls](stalls.md)
- [Inspect JFR recording settings](info.md)
- [Choose thresholds for your recording](../RECORDING.md#2-the-recommended-settings)
- [Choose a recording window and bucket width](../USAGE.md#recording-windows)
- [I/O JSON fields](../JSON.md#io)
