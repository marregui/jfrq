// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.jfrq.cli.Args;
import dev.jfrq.cli.Main;
import dev.jfrq.cli.Options;
import dev.jfrq.cli.Options.Option;
import dev.jfrq.cli.Options.Use;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The registry is what `jfrq-live` accepts and what its help says: every command takes exactly the options its
/// registry entry lists, refuses every other with exit 2 naming the option (and, where the entry gives one, the
/// reason and the commands that take it), and both of its help screens list exactly
/// those options. Nothing here attaches to a JVM: a refused option is refused before the pid is used.
class LiveOptionsTest {

    private static final String PID = Long.toString(ProcessHandle.current().pid());

    /// Every option of every command, and the common ones, each once.
    private static Set<Option> everyOption() {
        final Set<Option> all = new LinkedHashSet<>(LiveOptions.options());
        for (final Use u : LiveOptions.COMMON) {
            all.add(u.option());
        }
        return all;
    }

    private static String[] given(final Option o) {
        if (o.isFlag()) {
            return new String[] {"--" + o.name()};
        }
        return new String[] {"--" + o.name(), o.equals(LiveOptions.ASK) ? "health" : "1"};
    }

    private static LiveTest.Run refused(final LiveOptions.Command c, final Option o) {
        final List<String> argv = new ArrayList<>();
        if (c != LiveOptions.GROWTH) {
            argv.add(PID);
        }
        argv.add(c.name());
        argv.addAll(List.of(given(o)));
        return LiveTest.run(argv.toArray(String[]::new));
    }

    /// Each cell of the table, command by option name: the parser takes the option where the registry lists it,
    /// refuses it with exit 2 and the command's own reason where the registry gives one, and refuses it with exit 2,
    /// naming it, everywhere else.
    @Test
    void everyCommandTakesExactlyItsRegistryOptions() {
        final Map<String, Option> all = new LinkedHashMap<>();
        for (final Option o : everyOption()) {
            all.putIfAbsent(o.name(), o);
        }
        for (final LiveOptions.Command c : LiveOptions.COMMANDS) {
            final Map<String, Option> takes = new LinkedHashMap<>();
            for (final Use u : c.all()) {
                takes.put(u.option().name(), u.option());
            }
            final Map<String, Option> refuses = new LinkedHashMap<>();
            for (final Option o : c.refused().keySet()) {
                refuses.put(o.name(), o);
            }
            for (final Option any : all.values()) {
                final String cell = c.name() + " --" + any.name();
                final Option o = takes.get(any.name());
                if (o != null) {
                    final List<String[]> asks = new ArrayList<>();
                    final Args args = Live.parse(c, given(o), asks);
                    if (o.equals(LiveOptions.ASK)) {
                        assertEquals(1, asks.size(), cell);
                    } else if (o.isFlag()) {
                        assertTrue(args.flag(o.name()), cell);
                    } else {
                        assertEquals("1", args.option(o.name()).orElseThrow(), cell);
                    }
                    continue;
                }
                final LiveTest.Run run = refused(c, any);
                final Option reasoned = refuses.get(any.name());
                final String expected = reasoned != null ? LiveOptions.refusal(c, reasoned)
                        : "unknown option --" + any.name();
                assertEquals(2, run.status(), cell + ": " + run.err());
                assertTrue(run.err().startsWith("jfrq-live: " + expected + "\n"), cell + ": " + run.err());
                assertEquals("", run.out(), cell);
            }
        }
    }

    /// An option a command refuses with a reason says what the command does instead and which commands take the
    /// option, the list read from the registry; the form `--state=DIR` is refused the same way, and the refusal
    /// comes before anything else on the line is parsed.
    @Test
    void aRefusedOptionSaysWhereItBelongs() {
        final String state = "--state is taken by status, full, delta, again and watch";
        assertRefused("start takes no --state: it keeps no cursor; " + state, PID, "start", "--state", "d");
        assertRefused("bound takes no --state: it keeps no cursor; " + state, PID, "bound", "--state=d");
        assertRefused("stop takes no --state: it keeps no cursor; " + state, PID, "stop", "--recording", "r",
                "--state", "d");
        assertRefused("start takes no --recording: it makes a new recording, named by --name; --recording is taken "
                + "by status, bound, full, delta, again, stop and watch", PID, "start", "--recording", "r",
                "--bogus");
        assertEquals(4, LiveOptions.START.refused().size() + LiveOptions.BOUND.refused().size()
                + LiveOptions.STOP.refused().size());
    }

    private static void assertRefused(final String expected, final String... argv) {
        final LiveTest.Run run = LiveTest.run(argv);
        assertEquals(2, run.status(), run.err());
        assertEquals("jfrq-live: " + expected + "\nRun 'jfrq-live --help' for usage.\n", run.err());
        assertEquals("", run.out());
    }

    /// The table has every shape: an option one command takes, one several take, one all but one take.
    @Test
    void theTableIsNotUniform() {
        assertEquals(List.of("watch"), LiveOptions.takers(LiveOptions.ASK));
        assertEquals(List.of("growth"), LiveOptions.takers(Options.TOP));
        assertEquals(List.of("full", "delta", "again", "histo"), LiveOptions.takers(LiveOptions.OUT_FILE));
        assertEquals(List.of("watch"), LiveOptions.takers(LiveOptions.OUT_DIR));
        assertEquals(List.of("status", "bound", "full", "delta", "again", "stop", "watch"),
                LiveOptions.takers(LiveOptions.RECORDING));
    }

    /// `jfrq-live <command> --help`, `jfrq-live help <command>` and, for a command that takes a pid,
    /// `jfrq-live <pid> <command> --help` print the same screen, which lists exactly the command's options, in
    /// registry order.
    @Test
    void bothHelpFormsListExactlyTheRegistry() {
        for (final LiveOptions.Command c : LiveOptions.COMMANDS) {
            final String expected = LiveOptions.usage(c, Main.VERSION);
            final List<LiveTest.Run> runs = new ArrayList<>(List.of(LiveTest.run(c.name(), "--help"),
                    LiveTest.run("help", c.name()), LiveTest.run(c.name(), "-h")));
            if (c != LiveOptions.GROWTH) {
                runs.add(LiveTest.run(PID, c.name(), "--help"));
            }
            for (final LiveTest.Run run : runs) {
                assertEquals(0, run.status(), c.name() + ": " + run.err());
                assertEquals(expected, run.out(), c.name());
            }
            final List<String> listed = optionLines(expected);
            final List<String> registry = new ArrayList<>();
            for (final Use u : c.all()) {
                registry.add(u.option().name());
            }
            assertEquals(registry, listed, c.name());
            assertTrue(expected.contains("usage: jfrq-live " + c.synopsis() + "\n"), expected);
        }
    }

    /// The overview lists every option once, with the commands that take it, then the common ones; `--out` is
    /// two options, a file and a directory, so it has two lines.
    @Test
    void theOverviewListsEveryOptionOnce() {
        final String overview = LiveTest.run("--help").out();
        assertEquals(LiveOptions.usage(Main.VERSION), overview);
        final List<String> registry = new ArrayList<>();
        for (final Option o : everyOption()) {
            registry.add(o.name());
        }
        assertEquals(registry, optionLines(overview));
        for (final LiveOptions.Command c : LiveOptions.COMMANDS) {
            assertTrue(overview.contains("\n  " + c.name() + " "), c.name());
        }
        assertTrue(overview.contains("jfrq-live <command> --help, jfrq-live help <command>"), overview);
    }

    /// Every help screen fits 80 columns.
    @Test
    void everyHelpScreenFitsEightyColumns() {
        final List<String> screens = new ArrayList<>(List.of(LiveOptions.usage(Main.VERSION)));
        for (final LiveOptions.Command c : LiveOptions.COMMANDS) {
            screens.add(LiveOptions.usage(c, Main.VERSION));
        }
        for (final String screen : screens) {
            for (final String line : screen.split("\n", -1)) {
                assertTrue(line.length() <= 80, line);
            }
        }
    }

    /// `--out` means one thing per command, and each command's help says which: the snapshot file, the watch's
    /// directory, the histogram file.
    @Test
    void outSaysWhatItIsOnEachCommand() {
        for (final LiveOptions.Command c : List.of(LiveOptions.FULL, LiveOptions.DELTA, LiveOptions.AGAIN)) {
            assertTrue(outText(c).startsWith("the snapshot file, replacing it"), c.name());
        }
        assertTrue(outText(LiveOptions.WATCH).startsWith("the watch's directory, new or empty"));
        assertTrue(outText(LiveOptions.HISTO_COMMAND).startsWith("the histogram file, replacing it"));
        assertTrue(LiveTest.run("help", "histo").out().matches("(?s).*\n  --out FILE +the histogram file.*"));
        assertTrue(LiveTest.run("watch", "--help").out().matches("(?s).*\n  --out DIR +the watch's directory.*"));
        assertTrue(LiveTest.run("delta", "--help").out().matches("(?s).*\n  --out FILE +the snapshot file.*"));
    }

    private static String outText(final LiveOptions.Command c) {
        for (final Use u : c.options()) {
            if (u.option().name().equals("out")) {
                return u.text();
            }
        }
        throw new AssertionError(c.name() + " takes no --out");
    }

    /// A command that needs a pid, given without one and without `--help`, is a usage error that says so; `growth`,
    /// which takes no pid, given one is a usage error too.
    @Test
    void aPidIsNeededExactlyWhereTheCommandTakesOne() {
        final LiveTest.Run watch = LiveTest.run("watch", "--every", "1s", "--for", "1s");
        assertEquals(2, watch.status());
        assertTrue(watch.err().startsWith("jfrq-live: watch needs the JVM's pid first"), watch.err());
        final LiveTest.Run growth = LiveTest.run(PID, "growth", "a.txt", "b.txt");
        assertEquals(2, growth.status());
        assertTrue(growth.err().startsWith("jfrq-live: growth reads saved histograms and takes no pid"), growth.err());
        final LiveTest.Run unknown = LiveTest.run("help", "frobnicate");
        assertEquals(2, unknown.status());
        assertTrue(unknown.err().startsWith("jfrq-live: unknown command 'frobnicate'"), unknown.err());
    }

    /// `--state` says what the snapshot does to the cursor kept there: `full` and `delta` move it, `again` only reads
    /// it and leaves it where it is. `--ask` says where a `--json` question's answer goes.
    @Test
    void stateSaysWhetherTheSnapshotMovesTheCursor() {
        for (final LiveOptions.Command c : List.of(LiveOptions.FULL, LiveOptions.DELTA)) {
            final String help = LiveOptions.usage(c, Main.VERSION).replaceAll("\\s+", " ");
            assertTrue(help.contains("the cursor the snapshot reads and moves"), help);
            assertFalse(help.contains("left where it is"), help);
        }
        final String again = LiveOptions.usage(LiveOptions.AGAIN, Main.VERSION).replaceAll("\\s+", " ");
        assertTrue(again.contains("the cursor whose last window the snapshot repeats, left where it is"), again);
        assertFalse(again.contains("reads and moves"), again);
        final String watch = LiveOptions.usage(LiveOptions.WATCH, Main.VERSION).replaceAll("\\s+", " ");
        assertTrue(watch.contains("its answer in wNN-HHmm.<command>.txt (.json when the question asks --json)"),
                watch);
    }

    /// An option given twice is a usage error, except `--ask`, which the overview
    /// and watch help say can repeat.
    @Test
    void onlyAskIsTakenTwice() {
        final List<String[]> asks = new ArrayList<>();
        Live.parse(LiveOptions.WATCH, new String[] {"--every", "1s", "--for", "1s", "--ask", "health", "--ask",
                "locks"}, asks);
        assertEquals(List.of("health", "locks"), asks.stream().map(q -> String.join(" ", q)).toList());
        final LiveTest.Run twice = LiveTest.run(PID, "watch", "--every", "1s", "--every", "2s", "--for", "1s");
        assertEquals(2, twice.status(), twice.err());
        assertTrue(twice.err().startsWith("jfrq-live: --every given twice\n"), twice.err());
        assertEquals("", twice.out());
        final String once = "Give each option once.";
        final String repeats = "Repeat --ask to run more than one question per window.";
        final String overview = LiveOptions.usage(Main.VERSION);
        assertTrue(overview.contains(once) && overview.contains(repeats));
        for (final LiveOptions.Command c : LiveOptions.COMMANDS) {
            final String help = LiveOptions.usage(c, Main.VERSION);
            assertTrue(help.contains(once), c.name());
            assertEquals(c == LiveOptions.WATCH, help.contains(repeats), c.name());
        }
    }

    /// The option names of a help screen, in order: the lines that start with an option.
    private static List<String> optionLines(final String screen) {
        final List<String> names = new ArrayList<>();
        for (final String line : screen.split("\n")) {
            if (line.startsWith("  --")) {
                final int end = line.indexOf(' ', 4);
                names.add(line.substring(4, end < 0 ? line.length() : end));
            }
        }
        return names;
    }
}
