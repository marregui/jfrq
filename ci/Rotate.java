// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

import java.nio.file.Paths;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;

/**
 * A recording of nine chunks, for CI to read with every JDK it installs: the profile settings,
 * and a second recording started and stopped four times while it runs, each time ending the chunk
 * being written. The events that copy the machine into the file (environment, system properties,
 * command line, processes, host) are off, so a file it makes can be checked in. Plain Java 11, run
 * as a source file: {@code java ci/Rotate.java FILE}.
 */
public final class Rotate {

    private static final String[] PRIVATE = {
        "jdk.InitialEnvironmentVariable", "jdk.InitialSystemProperty", "jdk.JVMInformation",
        "jdk.OSInformation", "jdk.CPUInformation", "jdk.SystemProcess", "jdk.ActiveRecording",
        "jdk.NativeLibrary", "jdk.VirtualizationInformation", "jdk.InitialSecurityProperty",
        "jdk.ContainerConfiguration", "jdk.NetworkUtilization"};

    public static void main(final String[] args) throws Exception {
        try (Recording recording = new Recording(Configuration.getConfiguration("profile"))) {
            for (final String name : PRIVATE) {
                recording.disable(name);
            }
            recording.start();
            for (int i = 0; i < 4; i++) {
                final byte[][] keep = new byte[2000][];
                for (int j = 0; j < keep.length; j++) {
                    keep[j] = new byte[1024];
                }
                Thread.sleep(200);
                try (Recording rotate = new Recording()) {
                    rotate.start();
                    rotate.stop();
                }
            }
            recording.stop();
            recording.dump(Paths.get(args[0]));
        }
    }

    private Rotate() {
    }
}
