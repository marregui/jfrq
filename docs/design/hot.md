# Design: `hot`

![Java or native stack samples are grouped by thread and attributed to methods, with counts over time.](../images/jfrq-design-hot.svg)

## In one paragraph

`hot` groups Java or native stack samples by thread family and attributes them to methods. Sample counts show where the sampler found threads running and when it found them there.

Part of the [design](README.md). How `hot` turns execution samples into where the CPU went:
families, sites, the frame below a site, leaf methods and a timeline.

**Events.** By default, `jdk.ExecutionSample`. At each period (`10 ms` in `profile`, `20 ms` in
`default`; the `Sampling` line prints it) the JVM walks a few threads, not all of them, and
writes one event for each it finds running Java code; with more runnable threads than that,
each is sampled less often (measured on JDK 25: 12 spinning threads got about 26 samples a
second each, 3 got about 87). The choice rotates, so a family's share of the samples is its
share of the Java threads' CPU as the sampler saw it (a lone spinning thread among 12 read
7.4 % against 7.7 % expected). With `--native`, the collector instead reads
`jdk.NativeMethodSample` and groups those observations the same way. These include threads
blocked in `kevent` or a socket read. Multiplying a Java sample count by the period
assumes a regular sampler, which a loaded JVM can disrupt.
[Sampling cadence](stalls.md#3-sampling-cadence-is-measured-not-assumed) explains the measured gaps.

**Families.** A thread's family is the fold `info` uses: every run of digits becomes `N`, so
`pool-3-thread-7` and `pool-4-thread-1` share one internal key. The row prints the selector
`pool-*-thread-*`. A one-thread family prints its escaped thread name. The fold is resolved
once per thread.

**Sites.** A site is the frame a `SiteKey` names, the same naming rule as `alloc`. It selects the
innermost frame outside the JDK, or with `--app` the innermost frame under one of the given
prefixes, falling back to the innermost frame outside the JDK for a stack that never enters
them. A recording names no application package (`sun.java.command` is a jar or a main
class), so `--app` is asked for, not guessed. Hidden-class frames are named without their
per-JVM address (`Watchdog$$Lambda.run`), so a lambda is its own row; a script that drops
frames it cannot parse (`jfr print` shows the address) attributes those samples to the next
frame out instead.

**Below a site.** The site says whose code was running; it does not say what that code was
doing when it is a container. In a Swing desktop recording, 776 event-dispatch-thread samples have
the tab strip's painting method as their innermost application frame, and the frame right below it is
`JComponent.paint` in all 776: the immediate callee splits nothing. The frame `hot` reports
below a site is the outermost one under it that is outside the JDK, which is the first code
the container dispatched to that is not the JDK's own plumbing: `FlatTabbedPaneUI.update`
358, `FlatTabbedPaneUI.paintTabArea` 323, `FlatButtonUI.update` 47 on that file. Where every
frame below the site is JDK code, the frame the site called says what it asked the JDK for:
a watchdog method calls `SwingUtilities.invokeLater` in 67 of its 69 samples, which the leaf
(`HashMap.putVal`, `getNode`) would scatter; the leaf table has the leaves. Where the site is the leaf, the row says `(the site itself)`. The component being painted is
not in the stack (a frame carries a method, not its receiver), so a class name is the
closest the recording can come.

**How many sites.** Text and HTML list four sites per family by default and sum the rest
on one line that names `--sites N`; in the same recording with the application's package prefix, 764 of the
EDT's 1,808 samples were on that line, in 257 more sites, and 601 in 253 with `--sites 8`.
JSON lists `--top` of them, as it does every list. `waits` splits its sites by the same frame-below rule (`SiteKey.below`).

**Cost.** The read keeps, per family, a count per distinct stack (stacks are interned, so
the key is compared by identity first) and each sample's time; the site, the frame below it
and the leaf are resolved once per distinct stack in `finish()`. In that 2,059 s recording (2,168 samples, 15 MB) the analysis takes 14 ms of a 200 ms read.

**Timeline.** Each execution sample adds one to the bucket containing its timestamp.
The total sums samples across families, including families outside the ranked list.
Empty buckets keep a zero value. See [time buckets](../USAGE.md#time-buckets) for
alignment, width and the last bucket.

**Checked against.** A separate count of `jdk.ExecutionSample` events from `jfr print`
matched the 2,168 total samples and the event-dispatch thread's 1,808 samples (83.4%).
The script's per-site counts moved samples only where it skipped lambda frames.

## Where next

- [Run `hot`](../commands/hot.md)
- [See how blocking and samples explain stalls](stalls.md)
- [Design index](README.md)
