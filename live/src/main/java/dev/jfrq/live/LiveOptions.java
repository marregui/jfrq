// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import dev.jfrq.cli.Options;
import dev.jfrq.cli.Options.Option;
import dev.jfrq.cli.Options.Use;

import static dev.jfrq.cli.Options.use;

/**
 * {@code jfrq-live}'s commands and their options, each option declared once, in the types and
 * layout {@code jfrq}'s registry uses. The parser takes each command's accepted names from here
 * and both help screens are written from it, so help and parser cannot disagree. An option
 * shared with {@code jfrq} ({@code --top}, {@code --help}, {@code --version}) is jfrq's own.
 */
final class LiveOptions {

    static final Option RECORDING = new Option("recording", "ID|NAME", "which recording, when the JVM runs more "
            + "than one; a name two recordings share is an error: use the id");
    /** {@code --out} where it names a file: the snapshot (full, delta, again), the class histogram (histo). */
    static final Option OUT_FILE = new Option("out", "FILE", "the file the command writes: the snapshot, or the class "
            + "histogram");
    /** {@code --out} where it names a directory: the watch's. */
    static final Option OUT_DIR = new Option("out", "DIR", "the watch's directory");
    static final Option STATE = new Option("state", "DIR", "where cursors are kept (default ~/.jfrq/live)");
    static final Option MAX_AGE = new Option("max-age", "D", "keep this much recent data: 10m, 1h, in whole seconds "
            + "(a fraction is rounded up); 0 or infinity removes the bound");
    static final Option MAX_SIZE = new Option("max-size", "SIZE", "keep this much data: 200MB, 1GB; 0 removes the "
            + "bound");
    static final Option SETTINGS = new Option("settings", "NAME|FILE", "a JDK profile name (default, profile) or a "
            + ".jfc file (default: profile)");
    static final Option SET = new Option("set", "EVENT#SETTING=VALUE[,...]", "settings on top of those, as stalls "
            + "advises them: --set jdk.ExecutionSample#period=1ms");
    static final Option NAME = new Option("name", "NAME", "the recording's name, not one the JVM has (default "
            + "jfrq-live)");
    static final Option EVERY = new Option("every", "D", "a window this often");
    static final Option FOR = new Option("for", "D", "how long to watch; it ends by itself");
    static final Option SAMPLE = new Option("sample", "D", "a sample of the JVM's MBeans this often (default 60s)");
    static final Option ASK = new Option("ask", "'QUESTION'", "a jfrq question run on each window, its answer in "
            + "wNN-HHmm.<command>.txt (.json when the question asks --json); repeatable");
    static final Option HISTO = new Option("histo", null, "a class histogram at the start and after each window; "
            + "each one is a full GC in the JVM");

    /** Every command takes these, after its own. */
    static final List<Use> COMMON = List.of(use(Options.HELP), use(Options.VERSION));

    /** Why a command that keeps no cursor refuses {@code --state}. */
    private static final String NO_CURSOR = "it keeps no cursor";

    /** What {@code --state} holds for a snapshot that moves the cursor, and for {@code again}, which only reads it. */
    private static final String MOVES = "; the cursor the snapshot reads and moves";
    private static final String STAYS = "; the cursor whose last window the snapshot repeats, left where it is";

    private static final String QUESTION_AFTER = """
            after --: a jfrq command and its options, run on the snapshot; the file is inserted
            for you, and the question is checked for valid options before the
            snapshot. jfrq's own options apply there (--from, --to, --json, --html):
              jfrq-live 4242 delta -- stalls --thread 'event-loop-*'
              jfrq-live 4242 full --out t1.jfr
              jfrq-live 4242 delta --out t2.jfr -- alloc --baseline t1.jfr

            every snapshot prints its actual span next to the window asked for: snapshots are
            whole chunks, and a window the JVM has already discarded (max-age, max-size)
            comes back shorter than asked.
            """;

    private static final String REPEATED_QUESTIONS = "Repeat --ask to run more than one question per window.\n";

    static final Command STATUS = new Command("status", "<pid> status [options]",
            "List the JVM's recordings with their state and bounds, and show the snapshot cursor. "
            + "Use --recording to list one.", List.of(
            use(RECORDING, "List only this recording by id or name. If two recordings share a name, use the id. "
                    + "An unknown recording exits 1."),
            use(STATE, STATE.meaning() + "; the cursor shown is the one kept there")), Map.of(), "");

    static final Command START = new Command("start", "<pid> start [options]", "start a recording in the JVM: the "
            + "JDK 'profile' settings with the thresholds docs/RECORDING.md recommends, or --settings NAME for "
            + "another JDK profile as recommended, or --settings FILE.jfc taken as it is; then --set on top", List.of(
            use(MAX_AGE),
            use(MAX_SIZE),
            use(SETTINGS),
            use(SET),
            use(NAME)), Map.of(
            RECORDING, "it makes a new recording, named by --name",
            STATE, NO_CURSOR),
            "Use --name to name the new recording. start refuses --recording and --state.\n");

    static final Command BOUND = new Command("bound", "<pid> bound --max-age D and/or --max-size SIZE [options]",
            "set --max-age and/or --max-size on the running recording", List.of(
            use(MAX_AGE),
            use(MAX_SIZE),
            use(RECORDING)), Map.of(STATE, NO_CURSOR), "This command keeps no cursor and refuses --state.\n");

    static final Command FULL = new Command("full", "<pid> full [options] [-- <jfrq command> [jfrq options]]",
            "save everything the recording holds; the cursor moves to the snapshot's end", dumpOptions(MOVES), Map.of(),
            QUESTION_AFTER);

    static final Command DELTA = new Command("delta", "<pid> delta [options] [-- <jfrq command> [jfrq options]]",
            "save what happened since the cursor; the cursor moves to the snapshot's end", dumpOptions(MOVES), Map.of(),
            QUESTION_AFTER);

    static final Command AGAIN = new Command("again", "<pid> again [options] [-- <jfrq command> [jfrq options]]",
            "save the previous window once more; the cursor stays", dumpOptions(STAYS), Map.of(), QUESTION_AFTER);

    static final Command STOP = new Command("stop", "<pid> stop [options]", "stop and close the recording", List.of(
            use(RECORDING)), Map.of(STATE, NO_CURSOR), "This command keeps no cursor and refuses --state.\n");

    static final Command WATCH = new Command("watch", "<pid> watch --every D --for D [options]", "follow the JVM "
            + "for --for: a delta window every --every with each --ask question run on it, a sample of its MBeans "
            + "every --sample into samples.tsv, a class histogram per window with --histo, and a summary table at "
            + "the end", List.of(
            use(EVERY, EVERY.meaning() + " (required)"),
            use(FOR, FOR.meaning() + " (required)"),
            use(SAMPLE),
            use(ASK),
            use(HISTO),
            use(OUT_DIR, "the watch's directory, new or empty, where every window, answer, sample and histogram "
                    + "goes (default watch-<pid>-<yyyyMMdd-HHmm> here, UTC)"),
            use(RECORDING),
            use(STATE, STATE.meaning() + "; each window moves the cursor kept there")), Map.of(), REPEATED_QUESTIONS);

    static final Command HISTO_COMMAND = new Command("histo", "<pid> histo [options]", "the JVM's class histogram, "
            + "as jcmd GC.class_histogram prints it (a full GC first)", List.of(
            use(OUT_FILE, "the histogram file, replacing it (default: standard output)")), Map.of(), "");

    static final Command GROWTH = new Command("growth", "growth H1 H2 [H3 ...] [options]", "no pid, only saved "
            + "histograms, oldest first: the classes whose instances and bytes grew from each histogram to the "
            + "next, then those whose bytes grew at every step while their instances did not", List.of(
            use(Options.TOP, "Limit each of the two tables to N classes (default 15). A shortened table shows how "
                    + "many rows it had before the limit.")), Map.of(),
            "");

    /** In the order {@code --help} lists them. */
    static final List<Command> COMMANDS = List.of(STATUS, START, BOUND, FULL, DELTA, AGAIN, STOP, WATCH,
            HISTO_COMMAND, GROWTH);

    private static final String FOOTER = """
            D is a duration such as 30s, 10m or 1h.
            Use only the options listed for your command. Give each option once.
            Exit status: 0 success. 1 JVM, snapshot or histogram failure. 2 usage error.
            """;

    private LiveOptions() {
    }

    static Optional<Command> command(final String name) {
        return Options.named(COMMANDS, Command::name, name);
    }

    static List<String> names() {
        return Options.namesOf(COMMANDS, Command::name);
    }

    /** {@code jfrq-live --help}: every command, then every option once with the commands that take it. */
    static String usage(final String version) {
        final StringBuilder sb = new StringBuilder();
        sb.append("jfrq-live ").append(version)
                .append(" - ask a running JVM's flight recording one question at a time\n\n");
        sb.append("usage: jfrq-live <pid> <command> [options] [-- <jfrq command> [jfrq options]]\n");
        sb.append("       jfrq-live growth H1 H2 [H3 ...] [options]\n");
        sb.append("       jfrq-live <command> --help, jfrq-live help <command>: one command and its\n");
        sb.append("       options\n\n");
        sb.append("commands:\n");
        for (final Command c : COMMANDS) {
            Options.wrap(sb, "  " + Options.pad(c.name(), Options.COMMAND_COLUMN - 3), c.summary(),
                    Options.COMMAND_COLUMN);
        }
        sb.append("\noptions, each with the commands that take it:\n");
        for (final Option o : options()) {
            Options.option(sb, new Use(o, o.meaning() + " (" + String.join(", ", takers(o)) + ")"));
        }
        sb.append("\ncommon options:\n");
        for (final Use u : COMMON) {
            Options.option(sb, u);
        }
        sb.append("\n--state is for status, full, delta, again and watch.\n");
        sb.append("Use --name on start to name a new recording.\n");
        sb.append('\n').append(REPEATED_QUESTIONS);
        sb.append('\n').append(QUESTION_AFTER).append('\n').append(FOOTER);
        return sb.toString();
    }

    /** {@code jfrq-live <command> --help}: what the command does, its options, then the common ones. */
    static String usage(final Command c, final String version) {
        final StringBuilder sb = new StringBuilder();
        Options.wrap(sb, "jfrq-live " + version + " " + c.name() + " -", c.summary(), 2);
        sb.append("\nusage: jfrq-live ").append(c.synopsis()).append('\n');
        sb.append("\noptions:\n");
        for (final Use u : c.options()) {
            Options.option(sb, u);
        }
        sb.append("\ncommon options:\n");
        for (final Use u : COMMON) {
            Options.option(sb, u);
        }
        if (!c.more().isEmpty()) {
            sb.append('\n').append(c.more());
        }
        sb.append('\n').append(FOOTER);
        return sb.toString();
    }

    /** Every command's own options, each once, in the order the commands first list them. */
    static Set<Option> options() {
        final Set<Option> all = new LinkedHashSet<>();
        for (final Command c : COMMANDS) {
            for (final Use u : c.options()) {
                all.add(u.option());
            }
        }
        return all;
    }

    /** The commands that take {@code o}, in help order. */
    static List<String> takers(final Option o) {
        final List<String> names = new ArrayList<>();
        for (final Command c : COMMANDS) {
            if (c.takes(o)) {
                names.add(c.name());
            }
        }
        return names;
    }

    /**
     * The usage error for an option {@code c} refuses with a reason: what the command does instead, and the commands
     * that take the option, so a command line written for another command says where the option belongs.
     */
    static String refusal(final Command c, final Option o) {
        final List<String> takers = takers(o);
        final String list = takers.size() == 1 ? takers.getFirst()
                : String.join(", ", takers.subList(0, takers.size() - 1)) + " and " + takers.getLast();
        return c.name() + " takes no --" + o.name() + ": " + c.refused().get(o) + "; --" + o.name()
                + " is taken by " + list;
    }

    /** The options {@code full}, {@code delta} and {@code again} take, with {@code --out} as the snapshot's file. */
    private static List<Use> dumpOptions(final String cursor) {
        return List.of(
                use(OUT_FILE,
                        "the snapshot file, replacing it (default <pid>-<command>-<HHmmss.SSS>Z.jfr here, UTC, never "
                        + "replaced)"),
                use(RECORDING),
                use(STATE, STATE.meaning() + cursor));
    }

    /**
     * A command, the line {@code --help} lists it with, and its own options in help order; the
     * common ones follow.
     *
     * @param synopsis what follows {@code jfrq-live} on the usage line
     * @param refused  options other commands take that this one refuses with a reason of its own, by option:
     *                 the reason, said as what the command does instead
     * @param more     a paragraph its help ends with, or empty
     */
    record Command(String name, String synopsis, String summary, List<Use> options, Map<Option, String> refused,
            String more) {

        boolean takes(final Option o) {
            for (final Use u : options) {
                if (u.option().equals(o)) {
                    return true;
                }
            }
            return false;
        }

        List<Use> all() {
            final List<Use> all = new ArrayList<>(options);
            all.addAll(COMMON);
            return all;
        }

        Set<String> valued() {
            return Options.valued(all());
        }

        /** The options that take no value. */
        Set<String> flags() {
            return Options.flags(all());
        }
    }
}
