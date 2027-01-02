// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import jdk.management.jfr.FlightRecorderMXBean;
import jdk.management.jfr.RecordingInfo;

/// A second `jfrq-live` process taking the first snapshot of a JVM: a `full` by the same code, `Snapshots.take`,
/// held inside the snapshot, its cursor lock taken and its cursor not moved, until standard input brings a line or
/// ends.
///
/// Standard output is the protocol: `saving` once the snapshot is held, then `stop <instant>` when it counted, or
/// `failed` when it did not.
final class CompetingSnapshot {

    private CompetingSnapshot() {
    }

    /// `argv`: the JVM's pid, the recording's id, the state directory, the snapshot's file.
    static void main(final String[] argv) throws Exception {
        try (final Jvm attached = Jvm.attach(argv[0]); final Jvm jvm = held(attached)) {
            final long id = Long.parseLong(argv[1]);
            final RecordingInfo recording = attached.flightRecorder().getRecordings().stream()
                    .filter(r -> r.getId() == id).findFirst().orElseThrow();
            final Instant stop;
            try {
                stop = Snapshots.take(jvm, "full", recording, Path.of(argv[2]), Path.of(argv[3]), true, System.err)
                        .snapshot().stop();
            } catch (final IOException e) {
                e.printStackTrace();
                say("failed");
                return;
            }
            say("stop " + stop);
        }
    }

    /// `attached`, whose first `readStream` says `saving` and waits for a line.
    private static Jvm held(final Jvm attached) throws ReflectiveOperationException {
        final FlightRecorderMXBean recorder = attached.flightRecorder();
        final boolean[] released = new boolean[1];
        final FlightRecorderMXBean held = (FlightRecorderMXBean) Proxy.newProxyInstance(
                FlightRecorderMXBean.class.getClassLoader(), new Class<?>[] {FlightRecorderMXBean.class},
                (_, method, args) -> {
                    if (method.getName().equals("readStream") && !released[0]) {
                        say("saving");
                        int c = System.in.read();
                        while (c >= 0 && c != '\n') {
                            c = System.in.read();
                        }
                        released[0] = true;
                    }
                    try {
                        return method.invoke(recorder, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        final RuntimeMXBean runtime = (RuntimeMXBean) Proxy.newProxyInstance(RuntimeMXBean.class.getClassLoader(),
                new Class<?>[] {RuntimeMXBean.class}, (_, _, _) -> attached.startTime());
        final JMXConnector connector = (JMXConnector) Proxy.newProxyInstance(JMXConnector.class.getClassLoader(),
                new Class<?>[] {JMXConnector.class}, (_, _, _) -> null);
        final Constructor<Jvm> constructor = Jvm.class.getDeclaredConstructor(String.class, JMXConnector.class,
                MBeanServerConnection.class, FlightRecorderMXBean.class, RuntimeMXBean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(attached.pid(), connector, ManagementFactory.getPlatformMBeanServer(), held,
                runtime);
    }

    private static void say(final String line) {
        System.out.print(line + "\n");
        System.out.flush();
    }
}
