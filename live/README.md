# jfrq-live

Take a finished JFR snapshot from a running JVM and ask a `jfrq` question of it.
The [live guide](../docs/LIVE.md) covers the target JVM requirements, the
recording sequence, the cursor and the commands.

## Build and run

With JDK 25, run these commands from the repository root:

```sh
./gradlew installDist
live/build/install/jfrq/bin/jfrq-live --help
```

The distribution has both launchers in the same `bin` directory. Add that
directory to your path to use the live guide's commands from another directory.

## Layout

```
Live.java      the command line: parsing, the commands, the span check
Jvm.java       attach to the process, connect to its FlightRecorderMXBean
Snapshot.java  one snapshot: clone, stop, stream the window, close
Cursor.java    the per-JVM state file: next delta start, last window
Window.java    optional start and exclusive end for chunk selection
```

Tests attach to the JVM they run in (`-Djdk.attach.allowAttachSelf=true` is set by the
build) and run the whole loop against a recording started there.
