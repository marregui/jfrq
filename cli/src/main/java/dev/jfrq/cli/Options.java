// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import dev.jfrq.core.stalls.StallCollector;

/**
 * jfrq's commands and their options, each option declared once. The parser takes each
 * command's accepted names from here and both help screens are written from it, so help and
 * parser cannot disagree; {@code OptionsTest} holds {@code docs/commands/} to it. One name
 * means one thing, with one value syntax and one default, on every command that takes it.
 * Public, with the option types, the shared options, the layout and the helpers that build and
 * read a command's options, because {@code jfrq-live} builds its own registry and help from them.
 */
public final class Options {

    public static final Option TOP = new Option("top", "N", "rows per table (default 15)");
    static final Option FROM = new Option("from", "TIME", "answer for the recording from TIME on: +D after its start, "
            + "-D before its end, HH:MM[:SS] (UTC) or an instant such as 2026-09-22T15:15:00Z; an event that crosses "
            + "the edge counts for its part inside");
    static final Option TO = new Option("to", "TIME", "answer for the recording up to TIME, not included; the same "
            + "forms as --from");
    static final Option HTML = new Option("html", "FILE",
            "also write a self-contained HTML report (never over a recording read)");
    static final Option JSON = new Option("json", null, "print the answer as one JSON document instead of text: stable "
            + "field names, units in the names, UTC instants (docs/JSON.md)");
    static final Option TIMING = new Option("timing", null, "print how long reading and analysing took, to stderr");
    public static final Option HELP = new Option("help", null, "print this help and exit");
    public static final Option VERSION = new Option("version", null, "print the version and exit");
    static final Option THREAD = new Option("thread", "GLOB", "only threads whose names match GLOB");
    static final Option CLASS = new Option("class", "GLOB", "only events on objects of these classes");
    static final Option APP = new Option("app", "PREFIX", "name each site by the innermost frame under one of these "
            + "comma-separated class or package prefixes, e.g. 'com.example,org.example', instead of the innermost "
            + "frame outside the JDK; a prefix ends at a '.' or '$', so 'io.nett' is not 'io.netty' and "
            + "'com.x.Handler' covers 'com.x.Handler$Inner'");
    static final Option LINES = new Option("lines", null, "name each frame a site is named by with its line number, "
            + "e.g. 'com.example.Handler.run:123'; a frame with no line number (native, hidden) keeps its plain name");
    static final Option SITES = new Option("sites", "N", "sites listed per row (default 4); the rest are summed on one "
            + "line");
    static final Option BUCKET = new Option("bucket", "D|auto", "the timeline's resolution (default auto: the "
            + "window over 24, rounded up to the next of 1s 2s 5s 10s 30s 1m 2m 5m 10m 30m 1h, at most 1h). Buckets "
            + "start at the window's start (--from, else the recording's), the last one cut short by its end and "
            + "marked so; a width that would make more than 1,000 buckets is widened to the smallest multiple of it "
            + "that does not, and the report says the width it used. An event that spans buckets counts in each for "
            + "its part");
    static final Option MIN = new Option("min", "D", "ignore waits shorter than D (default 0; e.g. 10ms); a wait that "
            + "crosses an end of the recording counts only the part inside it");
    static final Option GAP = new Option("gap", "D", "a stall is at least D without returning to idle (default 50ms); "
            + "a block that crosses an end of the recording counts only the part inside it");
    static final Option IDLE = new Option("idle", "REGEX", "comma-separated regexes for what is idle; 'none' for no "
            + "idle rule");
    static final Option BY_SITE = new Option("by-site", null, "rank one row per stack rather than per lock instance: "
            + "fifteen queues of the same kind are one site with fifteen instances");
    static final Option THROWABLE = new Option("throwable", "GLOB", "list the code paths that created throwables of "
            + "these classes, by JVM name or as printed (e.g. 'java.io.*', '*TimeoutException')");
    static final Option BASELINE = new Option("baseline", "F", "compare against recording F (rates, so lengths may "
            + "differ)");
    static final Option NATIVE = new Option("native", null, "count native samples instead of Java samples: where "
            + "threads were in native code, from jdk.NativeMethodSample; not CPU use");

    /** Every command takes these, after its own. */
    static final List<Use> COMMON = List.of(
            use(TOP, "rows per table (default 15); a table cut short says how many rows it has"),
            use(FROM), use(TO), use(HTML), use(JSON), use(TIMING), use(HELP), use(VERSION));

    /** 0.2.1 spellings that 0.3 renamed: the usage error names the new one rather than "unknown option". */
    static final Map<String, String> MOVED = Map.of(
            "monitor", "--class GLOB: jfrq 0.3 names the object filter --class on waits, locks and alloc",
            "lock", "--class GLOB: jfrq 0.3 names the object filter --class on waits, locks and alloc");

    static final Command INFO = new Command("info", "what is in the recording: span, threads (with their CPU, and "
            + "which native code attached), event counts, active thresholds; --top bounds the event types, the "
            + "thread families and the creators listed", List.of(
            use(THREAD, "also say how the matching threads were started: how many, the most in 100 ms and in 1 s, "
                    + "and the code that started them")));

    static final Command HOT = new Command("hot", "where the CPU went: Java samples by thread family, site and the "
            + "code below it, leaf methods, and a timeline", List.of(
            use(APP, APP.meaning() + "; under each site, the outermost frame outside the JDK below it says what a "
                    + "container dispatched to"),
            use(BUCKET),
            use(SITES, "sites listed per family (default 4); the rest are summed on one line. --top ranks the "
                    + "families; --json lists --top sites"),
            use(THREAD, "only samples of threads matching GLOB (e.g. 'event-loop-*'); a family's name as printed "
                    + "selects that family"),
            use(LINES, LINES.meaning() + "; the code below a site and the leaf methods too"),
            use(NATIVE, NATIVE.meaning() + ". The rows are the same; a native sample's leaf is its native "
                    + "method")));

    static final Command PROCS = new Command("procs", "which processes the JVM started: by command, thread family "
            + "and site, per minute", List.of(
            use(APP),
            use(THREAD, "only processes started by threads matching GLOB; a family's name as printed selects that "
                    + "family"),
            use(SITES, "sites listed per command (default 4); the rest are summed on one line. --top ranks the "
                    + "commands and families; --json lists --top sites"),
            use(LINES)));

    static final Command WAITS = new Command("waits", "what threads waited on in Object.wait and LockSupport.park: "
            + "by class waited on, site and the code below it, from the waiting thread's side", List.of(
            use(THREAD, "only waits by threads matching GLOB (e.g. 'AWT-EventQueue-*')"),
            use(CLASS, "only waits on these classes: the monitor's class for a wait, the blocker's for a park (e.g. "
                    + "'*QueueFlusher,*ReentrantLock*'); a park with no blocker is '(no blocker object)'"),
            use(APP, APP.meaning() + "; under each site, the code below it as hot splits it. A wait that crosses an "
                    + "end of the recording counts only the part inside it"),
            use(SITES, "sites listed per class (default 4); the rest are summed on one line. --top ranks the "
                    + "classes; --json lists --top sites"),
            use(MIN),
            use(BUCKET, BUCKET.meaning() + "; each class's wait time per bucket"),
            use(LINES, LINES.meaning() + "; the code below a site too")));

    static final Command IO = new Command("io", "which files and sockets threads read and wrote: time, operations "
            + "and bytes by target, thread family and site, of the operations the events' thresholds and throttles "
            + "let through",
            List.of(
                    use(THREAD, "only operations of threads matching GLOB; a family's name as printed selects that "
                            + "family"),
                    use(APP, APP.meaning() + ". An operation that crosses an end of the recording counts only the "
                            + "part of its time inside it, and its bytes whole"),
                    use(SITES, "sites listed per target (default 4); the rest are summed on one line. --top ranks "
                            + "the targets of each kind, the families and the sites; --json lists --top sites"),
                    use(MIN, "ignore operations shorter than D inside the recording (default 0; e.g. 10ms)"),
                    use(BUCKET, BUCKET.meaning() + "; each target's I/O time per bucket"),
                    use(LINES)));

    static final Command ALLOC = new Command("alloc", "allocation pressure by thread, class and site; --baseline "
            + "diffs two recordings", List.of(
            use(BASELINE),
            use(SITES, "allocation sites listed with their stacks (default 4), one row per allocating method with "
                    + "every path through it summed; --json lists --top sites"),
            use(APP, APP.meaning() + "; the report names the packages it saw"),
            use(THREAD, "only allocation by threads matching GLOB, in the estimate and in the JVM's counters"),
            use(CLASS, "only objects of these classes, by JVM name or as printed (e.g. 'byte[]', "
                    + "'java.lang.String'); the JVM's counters are per thread and cover every class, so they are "
                    + "not shown"),
            use(LINES)));

    static final Command LOCKS = new Command("locks", "lock contention: which locks, who waited, who held them, "
            + "convoys", List.of(
            use(MIN),
            use(THREAD, "only waits by threads matching GLOB (e.g. 'event-loop-*,worker-?')"),
            use(IDLE, "comma-separated regexes naming the frame of a pool waiting for work; those parks are reported "
                    + "apart from contention, as is any lock one thread sits on for most of the recording with "
                    + "nobody holding it. 'none' reports every park as contention (default: the JDK pools, Netty, "
                    + "logback)"),
            use(CLASS, "only these locks, by class or by one instance as 'CLASS@ADDRESS' (e.g. "
                    + "'java.lang.Object@714697020', '*Registry')"),
            use(BY_SITE, BY_SITE.meaning() + "; --app and --lines do not change that grouping"),
            use(BUCKET, BUCKET.meaning() + "; each lock's contended wait per bucket, after --min, --class and the "
                    + "--idle split"),
            use(APP, APP.meaning() + ", in the sites each lock was waited for from. Where the holder held it "
                    + "from is not listed: JFR records no holder stack"),
            use(SITES, "sites each lock was waited for from, listed under it (default 4); the rest are summed on "
                    + "one line. --top ranks the locks; --json lists --top sites"),
            use(LINES, LINES.meaning() + ", in the sites each lock was waited for from")));

    static final Command STALLS = new Command("stalls", "when a thread did not return to its idle point, and why",
            List.of(
                    use(THREAD, "threads to watch (required; e.g. 'event-loop-*')"),
                    use(GAP),
                    use(BUCKET, BUCKET.meaning() + "; each stalled thread's stalled time per bucket"),
                    use(IDLE, "comma-separated regexes that mean \"idle\", each matching a whole 'pkg.Class.method' "
                            + "(so no commas inside one); replaces the defaults (JDK selectors, Netty transports, "
                            + "park, Object.wait). A sleep, wait or park under a frame you name is idle too. Workers "
                            + "waiting for their own queue (thread pools, the AWT event thread) and timer loops "
                            + "waiting out their own timeout stay apart whatever you name; 'none' turns that off too"),
                    use(APP, "name a busy thread's culprit by the innermost frame under one of these "
                            + "comma-separated prefixes, as alloc's --app does, instead of the innermost frame "
                            + "outside the JDK, which on a framework-heavy program is always the framework's"),
                    use(LINES, "name a busy thread's culprit frame with its line number, e.g. "
                            + "'com.example.Handler.run:123'; a frame with no line number keeps its plain name")));

    static final Command HEALTH = new Command("health", "what the JVM reported about itself (failed evacuations, "
            + "full GCs, GC over its own goals), how heap, memory, threads and CPU moved, which throwables were "
            + "created where; given several recordings, one table comparing them", List.of(
            use(APP, "name a throwable's site by the innermost frame under one of these comma-separated class or "
                    + "package prefixes below the throwable's own construction, instead of the first frame there "
                    + "outside the JDK; a constructor of the application's own exception class is construction, "
                    + "never the site; a humongous allocation's site and a creating path's first frame too"),
            use(THROWABLE, THROWABLE.meaning() + ", below their construction as by site, the most frequent first, "
                    + "each as a short stack; one recording only"),
            use(SITES, "humongous allocation sites, and creating paths per --throwable class, listed (default 4); "
                    + "the rest are summed on one line. --top still cuts every table, the classes with creating paths "
                    + "included; one recording only"),
            use(LINES, "name a throwable's site with its line number, e.g. 'com.example.Handler.run:123'; a frame "
                    + "with no line number keeps its plain name; in humongous sites and creating paths too")));

    /** In the order {@code --help} lists them. */
    static final List<Command> COMMANDS = List.of(INFO, HOT, PROCS, WAITS, IO, ALLOC, LOCKS, STALLS, HEALTH);

    /** The help's line length, indent included: an 80-column terminal shows each line whole. */
    private static final int WIDTH = 80;
    private static final int NAME_COLUMN = 17;
    public static final int COMMAND_COLUMN = 10;

    private static final String FOOTER = """
            durations take a unit: 50ms, 1.5s, 2m. Options belong to their command; a
            stalls option on locks is an error, as is an option given twice, so a typo
            never passes silently.
            exit status: 0 ok, 1 could not read the recording, write the HTML report or
            write to standard output, 2 usage error (a directory for the recording, an
            --html target that cannot be written or is a recording being read)
            """;
    /** The margin {@code stalls} holds a timed wait to, stated once, in its own help. */
    private static final String TIMER_MARGIN = "A sleep or timed park counts as a timer waiting out its own "
            + "timeout unless JFR's clock read it more than " + 100 / StallCollector.TIMER_MARGIN_PARTS
            + " % short of that timeout (the --json field timerMargin).";

    private Options() {
    }

    static Optional<Command> command(final String name) {
        return named(COMMANDS, Command::name, name);
    }

    /** The command in {@code commands} called {@code wanted}: jfrq's registry and jfrq-live's look up alike. */
    public static <C> Optional<C> named(final List<C> commands, final Function<C, String> name, final String wanted) {
        for (final C c : commands) {
            if (name.apply(c).equals(wanted)) {
                return Optional.of(c);
            }
        }
        return Optional.empty();
    }

    /** The names of {@code commands}, in their order. */
    public static <C> List<String> namesOf(final List<C> commands, final Function<C, String> name) {
        final List<String> names = new ArrayList<>();
        for (final C c : commands) {
            names.add(name.apply(c));
        }
        return names;
    }

    /**
     * {@link Args}' notes for {@code c}: the renamed spellings where {@code c} takes the new one
     * (elsewhere the old name is an unknown option, as the new one is), and what changed about an
     * option it takes.
     */
    static Map<String, String> notes(final Command c) {
        if (c == WAITS || c == LOCKS) {
            return MOVED;
        }
        if (c != ALLOC) {
            return Map.of();
        }
        final Map<String, String> notes = new HashMap<>(MOVED);
        notes.put("sites", "since jfrq 0.3 --sites takes the number of sites to list (default 4), and the site "
                + "table is always shown");
        return notes;
    }

    static List<String> names() {
        return namesOf(COMMANDS, Command::name);
    }

    /** {@code jfrq --help}: every command and every option. */
    static String usage(final String version) {
        final StringBuilder sb = new StringBuilder();
        sb.append("jfrq ").append(version).append(" - ask a JFR recording one question\n\n");
        sb.append("usage: jfrq <command> <recording.jfr> [options]\n");
        sb.append("       jfrq <command> --help, jfrq help <command>: one command and its options\n\n");
        sb.append("commands:\n");
        for (final Command c : COMMANDS) {
            wrap(sb, "  " + pad(c.name(), COMMAND_COLUMN - 3), c.summary(), COMMAND_COLUMN);
        }
        sb.append("\ncommon options:\n");
        for (final Use u : COMMON) {
            option(sb, u);
        }
        for (final Command c : COMMANDS) {
            if (!c.options().isEmpty()) {
                sb.append('\n').append(c.name()).append(":\n");
                for (final Use u : c.options()) {
                    option(sb, u);
                }
            }
        }
        sb.append('\n').append(FOOTER);
        return sb.toString();
    }

    /** {@code jfrq <command> --help}: what the command answers, its options, then the common ones. */
    static String usage(final Command c, final String version) {
        final StringBuilder sb = new StringBuilder();
        wrap(sb, "jfrq " + version + " " + c.name() + " -", c.summary(), 2);
        sb.append("\nusage: jfrq ").append(c.name())
                .append(c == HEALTH ? " <recording.jfr> [more.jfr ...]" : " <recording.jfr>").append(" [options]\n");
        if (!c.options().isEmpty()) {
            sb.append("\noptions:\n");
            for (final Use u : c.options()) {
                option(sb, u);
            }
        }
        if (c == STALLS) {
            sb.append('\n');
            wrap(sb, "  ", TIMER_MARGIN, 3);
        }
        sb.append("\ncommon options:\n");
        for (final Use u : COMMON) {
            option(sb, u);
        }
        sb.append('\n').append(FOOTER);
        return sb.toString();
    }

    public static Use use(final Option option) {
        return new Use(option, option.meaning());
    }

    public static Use use(final Option option, final String text) {
        return new Use(option, text);
    }

    /** The names of the options in {@code uses} that take a value, each once, in order. */
    public static Set<String> valued(final List<Use> uses) {
        final Set<String> names = new LinkedHashSet<>();
        for (final Use u : uses) {
            if (!u.option().isFlag()) {
                names.add(u.option().name());
            }
        }
        return names;
    }

    /** The names of the options in {@code uses} that take no value, each once, in order. */
    public static Set<String> flags(final List<Use> uses) {
        final Set<String> names = new LinkedHashSet<>();
        for (final Use u : uses) {
            if (u.option().isFlag()) {
                names.add(u.option().name());
            }
        }
        return names;
    }

    /** One option: its name in a column, its text beside it; a name too long for the column gets a line of its own. */
    public static void option(final StringBuilder sb, final Use u) {
        final String name = u.option().spelled();
        if (name.length() > NAME_COLUMN - 3) {
            sb.append("  ").append(name).append('\n');
            wrap(sb, " ".repeat(NAME_COLUMN - 1), u.text(), NAME_COLUMN);
        } else {
            wrap(sb, "  " + pad(name, NAME_COLUMN - 3), u.text(), NAME_COLUMN);
        }
    }

    public static String pad(final String s, final int width) {
        return String.format(Locale.ROOT, "%-" + width + "s", s);
    }

    /** {@code head}, then {@code text} from column {@code indent} on, wrapped at {@link #WIDTH}. */
    public static void wrap(final StringBuilder sb, final String head, final String text, final int indent) {
        final StringBuilder line = new StringBuilder(head);
        for (final String word : text.split(" ")) {
            if (line.length() + 1 + word.length() > WIDTH && !line.toString().isBlank()) {
                sb.append(line.toString().stripTrailing()).append('\n');
                line.setLength(0);
                line.append(" ".repeat(indent - 1));
            }
            line.append(' ').append(word);
        }
        sb.append(line.toString().stripTrailing()).append('\n');
    }

    /**
     * One option as every command that takes it reads it.
     *
     * @param name    without the dashes
     * @param valueOrNull what follows it, such as {@code N} or {@code GLOB}; {@code null} for a flag
     * @param meaning the shared meaning, printed where a command adds nothing of its own
     */
    public record Option(String name, String valueOrNull, String meaning) {

        public boolean isFlag() {
            return valueOrNull == null;
        }

        /** {@code --top N}, {@code --json}. */
        public String spelled() {
            return "--" + name + (valueOrNull == null ? "" : " " + valueOrNull);
        }
    }

    /** An option on one command, with its text there: the shared meaning made specific, or the meaning itself. */
    public record Use(Option option, String text) {
    }

    /** A command, the line {@code --help} lists it with, and its own options in help order; the common ones follow. */
    record Command(String name, String summary, List<Use> options) {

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
