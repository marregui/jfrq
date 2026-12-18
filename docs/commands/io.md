# io

![File and socket events carry a target, elapsed time, bytes and a thread stack. The report ranks targets and shows the threads and sites behind them.](../images/jfrq-io-evidence.svg)

## In one paragraph

Find where threads spent time reading or writing files and sockets. JFR records the target, elapsed time and bytes of each captured operation, along with the thread and its stack when available. Start with the target that accounts for the most time, then inspect the threads and call sites to decide where to look in the application.

## 1. When to use it

Use `io` when you suspect a slow file, a peer that took a long time to reply, or repeated short operations on the same target. Use [stalls](stalls.md) if you want to account for a watched thread's other delays too.

## 2. Run it and read the answer

<!-- Final-build capture: io (loopback socket read), io-files (file target) and io-buckets (elapsed time by bucket). -->

Check the recording thresholds before reading the totals. Within each kind of I/O, targets are ranked by summed elapsed time. The longest operation exposes a single slow call. The operation count and total time expose repeated calls to the same target. Use the thread and site tables to find the code behind that load. A socket target uses the recorded host and port, or the address and port when the host is missing.

Use the timeline to see when the busiest targets took time. Each bucket shows the elapsed time of the retained operations overlapping it. The bucket values add up to the target's total time.

## 3. Options

| Option | What it does |
|---|---|
| `--thread GLOB` | only operations of threads matching GLOB; a family's name as printed selects that family |
| `--app PREFIX` | name each site by the innermost frame under one of these comma-separated class or package prefixes, e.g. 'com.example,org.example', instead of the innermost frame outside the JDK; a prefix ends at a '.' or '$', so 'io.nett' is not 'io.netty' and 'com.x.Handler' covers 'com.x.Handler$Inner'. An operation that crosses an end of the recording counts only the part of its time inside it, and its bytes whole |
| `--sites N` | sites listed per target (default 4); the rest are summed on one line. --top ranks the targets of each kind, the families and the sites; --json lists --top sites |
| `--min D` | ignore operations shorter than D inside the recording (default 0; e.g. 10ms) |
| `--bucket D\|auto` | the timeline's resolution (default auto: the window over 24, rounded up to the next of 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, at most 1h). Buckets start at the window's start (--from, else the recording's), the last one cut short by its end and marked so; a width that would make more than 1,000 buckets is widened to the smallest multiple of it that does not, and the report says the width it used. An event that spans buckets counts in each for its part; each target's I/O time per bucket |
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
