# Recording for jfrq

![JFR writes timestamped events in chunks. Thresholds, throttles and sample periods govern which observations reach the file.](images/jfrq-recording.svg)

## In one paragraph

Capture the events that can answer your question. A recording carries timing, thread and stack evidence as well as many of the settings that shaped it. Check those settings before interpreting a missing event or a zero in a report.

## 1. What JFR is

Java Flight Recorder is HotSpot's built-in event recorder, open-sourced in JDK 11 by JEP 328. The JVM writes timestamped events from per-thread buffers into chunks in a binary `.jfr` file. No bytecode instrumentation agent is needed. The cost depends on the events and settings enabled.

| Evidence | Examples |
|---|---|
| Periodic samples | `jdk.ExecutionSample` and `jdk.NativeMethodSample` show sampled thread stacks. |
| Operations with durations | Monitor contention, waits, parks and I/O record elapsed times. Events can also carry a thread, a stack and a target. |
| JVM activity and counters | Allocation samples, collections, heap statistics, thread lifetimes, compilation, CPU load and JVM or GC configuration. |
| Recording settings | `jdk.ActiveSetting` supplies evidence about thresholds, throttles and event coverage. |

Start a recording with the JVM's startup option, `jcmd` or the `jdk.jfr` API. Read it with `jfr print`, `jfr summary`, JDK Mission Control, or the `RecordingFile` and `EventStream` APIs. [Design](design/README.md#1-one-pass-several-sinks) explains how jfrq reads it.

## 2. The recommended settings

Start with the JDK's `profile` template. For short blocking operations, lower the duration thresholds, disable the file and socket throttles, and record allocation samples at a higher rate.

```sh
java -XX:StartFlightRecording=filename=app.jfr,settings=profile,\
jdk.JavaMonitorEnter#threshold=1ms,jdk.ThreadPark#threshold=1ms,jdk.ThreadSleep#threshold=1ms,\
jdk.SocketRead#threshold=1ms,jdk.SocketWrite#threshold=1ms,jdk.FileRead#threshold=1ms,jdk.FileWrite#threshold=1ms,\
jdk.SocketRead#throttle=off,jdk.SocketWrite#throttle=off,jdk.FileRead#throttle=off,jdk.FileWrite#throttle=off,\
jdk.ExecutionSample#period=10ms,jdk.NativeMethodSample#period=10ms,\
jdk.ObjectAllocationSample#throttle=1000/s \
-jar app.jar
```

A 20 ms monitor threshold leaves a 15 ms monitor wait outside the file. The four file and socket settings in Temurin JDK 25's `profile` template each throttle observations at 300 events per second across the JVM. Turning those throttles off still leaves the duration thresholds in force. Read the recording's own values with [info](commands/info.md). The blocking reports warn when settings limit their answers.

Temurin JDK 25's `profile` template leaves `jdk.JavaMonitorWait` at 10 ms. For short `Object.wait` calls, add `jdk.JavaMonitorWait#threshold=1ms`. The cost of lowering this particular threshold has not been measured here.

## 3. What `health` needs

The JDK 25 templates include GC, periodic JVM statistics, `jdk.ThreadCPULoad` and sampled throwable creation. `jdk.JavaExceptionThrow` is throttled at 100/s in `default` and 300/s in `profile`. Class and site rows describe those sampled events. The throwable counter provides an exact total over its reading span.

If the throwable event is disabled, use `jdk.JavaExceptionThrow#enabled=true`. The health report prints that setting when appropriate. JDK 21's `profile` can leave the event disabled. Both the startup option and `jcmd JFR.start` accept the setting.

With `-XX:NativeMemoryTracking=summary`, health can show committed memory by category. To investigate humongous allocation sites on G1, enable `jdk.ObjectAllocationOutsideTLAB` and its stack traces. The report needs the G1 region size to identify the relevant allocations.

## 4. A JVM that is still running

Ask a running JVM for a finished snapshot. Its active chunk is still being written. [The live guide](LIVE.md) covers starting a recording, choosing a bounded window and asking a question of the snapshot.

## Where next

- [Check the events and settings in a file](commands/info.md)
- [Ask about recorded file and socket calls](commands/io.md)
- [Take a live recording window](LIVE.md)
