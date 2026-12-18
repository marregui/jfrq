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

    public static final Option TOP = new Option("top", "N", "Limit ranked tables to N rows (default 15). A shortened "
            + "table shows how many rows it had before the limit.");
    static final Option FROM = new Option("from", "TIME", "Start the window at TIME. Use +30s after the recording "
            + "starts, -2m before it ends, a UTC time such as 15:15:30.250, or a full UTC timestamp such as "
            + "2026-09-22T15:15:00Z. Either --from or --to makes the read a window, even one as long as the "
            + "recording: a duration event contributes only its time inside it.");
    static final Option TO = new Option("to", "TIME", "answer for the recording up to TIME, not included; the same "
            + "forms as --from, and a window as it says");
    static final Option HTML = new Option("html", "FILE",
            "also write a self-contained HTML report (never over a recording read)");
    static final Option JSON = new Option("json", null, "Print JSON instead of text. The schema field is 2. "
            + "Field names carry units and timestamps use UTC (docs/JSON.md).");
    static final Option TIMING = new Option("timing", null, "print how long reading and analysing took, to stderr");
    public static final Option HELP = new Option("help", null, "Show help and exit. Short form: -h.");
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
    static final Option MIN = new Option("min", "D", "Keep waits of at least D (default 0, e.g. 10ms). With a window, "
            + "compare only the time inside it. A duration crossing the recording's start counts from the start. "
            + "Time past the recording's end still counts.");
    static final Option GAP = new Option("gap", "D", "Report a delay of at least D between waits for work (default "
            + "50ms). With a window, a block crossing its edge contributes only its time inside the window. A "
            + "duration crossing the recording's start counts from the start. Time past the recording's end still "
            + "counts.");
    static final Option IDLE = new Option("idle", "REGEX", "comma-separated regexes for what is idle; 'none' for no "
            + "idle rule");
    static final Option BY_SITE = new Option("by-site", null, "Group lock instances by the recorded waiter "
            + "stack. --app and --lines leave this grouping unchanged.");
    static final Option THROWABLE = new Option("throwable", "GLOB", "list the code paths that created throwables of "
            + "these classes, by JVM name or as printed (e.g. 'java.io.*', '*TimeoutException')");
    static final Option BASELINE = new Option("baseline", "F", "compare against recording F (rates, so lengths may "
            + "differ)");
    static final Option NATIVE = new Option("native", null, "Count native-code stack samples instead of Java samples, "
            + "from jdk.NativeMethodSample. A sample can show a thread blocked in a native call. The innermost "
            + "method is the native method JFR observed.");

    /** What a thread filter says about the family names the reports print. */
    private static final String FAMILY_PATTERN = "Copy a printed family pattern to select its threads. The report "
            + "lists any other families the pattern also matches.";

    /** Every command takes these, after its own. */
    static final List<Use> COMMON = List.of(
            use(TOP), use(FROM), use(TO), use(HTML), use(JSON), use(TIMING), use(HELP), use(VERSION));

    /** 0.2.1 spellings that 0.3 renamed: the usage error names the new one rather than "unknown option". */
    static final Map<String, String> MOVED = Map.of(
            "monitor", "--class GLOB: jfrq 0.3 names the object filter --class on waits, locks and alloc",
            "lock", "--class GLOB: jfrq 0.3 names the object filter --class on waits, locks and alloc");

    static final Command INFO = new Command("info", "Show recording times, thread families, measured CPU use, event "
            + "counts and recording settings. A setting missing from its run is unknown. JSON uses null. --top "
            + "limits event types, thread families and the code that started threads.", List.of(
            use(THREAD, "also say how the matching threads were started: how many, the most in 100 ms and in 1 s, "
                    + "and the code that started them")));

    static final Command HOT = new Command("hot", "Count Java stack samples by thread family and method. Show the "
            + "most sampled call sites, innermost methods and when the samples occurred.", List.of(
            use(APP, APP.meaning() + "; under each site, the outermost frame outside the JDK below it says what a "
                    + "container dispatched to"),
            use(BUCKET),
            use(SITES, "Show N sites per family in text and HTML (default 4). Combine remaining sites in one row. "
                    + "JSON limits sites with --top, which also ranks the families."),
            use(THREAD, "Keep samples from threads matching GLOB. " + FAMILY_PATTERN),
            use(LINES, LINES.meaning() + "; the code below a site and the leaf methods too"),
            use(NATIVE)));

    static final Command PROCS = new Command("procs", "which processes the JVM started: by command, thread family "
            + "and site, per minute", List.of(
            use(APP),
            use(THREAD, "Keep launches by threads matching GLOB. " + FAMILY_PATTERN),
            use(SITES, "Show N sites per command in text and HTML (default 4). Combine remaining sites in one row. "
                    + "JSON limits sites with --top, which also ranks commands and families."),
            use(LINES)));

    static final Command WAITS = new Command("waits", "what threads waited on in Object.wait and LockSupport.park: "
            + "by class waited on, site and the code below it, from the waiting thread's side", List.of(
            use(THREAD, "only waits by threads matching GLOB (e.g. 'AWT-EventQueue-*')"),
            use(CLASS, "Filter by the class of the object on which the thread called Object.wait or by the recorded "
                    + "blocker class for a park, for example '*ReentrantLock*'. Parks with no recorded object appear "
                    + "as '(no blocker object)'."),
            use(APP, APP.meaning() + ". Below-site rows come from the recorded wait stacks."),
            use(SITES, "Show N sites per class in text and HTML (default 4). Combine remaining sites in one row. "
                    + "JSON limits sites with --top, which also ranks the classes."),
            use(MIN),
            use(BUCKET, BUCKET.meaning() + "; each class's wait time per bucket"),
            use(LINES, LINES.meaning() + "; the code below a site too")));

    static final Command IO = new Command("io", "which files and sockets threads read and wrote: time, operations "
            + "and bytes by target, thread family and site, of the operations the events' thresholds and throttles "
            + "let through. An operation that crosses a window edge contributes only its time inside the window. "
            + "Its recorded byte count is kept whole.",
            List.of(
                    use(THREAD, "Keep operations by threads matching GLOB. " + FAMILY_PATTERN),
                    use(APP),
                    use(SITES, "Show N sites per target in text and HTML (default 4). Combine remaining sites in one "
                            + "row. --top limits targets per operation kind, families and JSON sites."),
                    use(MIN, "Keep operations of at least D (default 0, e.g. 10ms). With a window, compare only the "
                            + "time inside it."),
                    use(BUCKET, BUCKET.meaning() + "; each target's I/O time per bucket"),
                    use(LINES)));

    static final Command ALLOC = new Command("alloc", "Estimate Java object allocation by thread, class and allocating "
            + "method. Compare allocation rates with --baseline.", List.of(
            use(BASELINE),
            use(SITES, "Show N allocating methods with their stacks in text and HTML (default 4). Sum all paths "
                    + "through each method. JSON limits sites with --top."),
            use(APP, APP.meaning() + "; the report names the packages it saw"),
            use(THREAD, "only allocation by threads matching GLOB, in the estimate and in the JVM's counters"),
            use(CLASS, "only objects of these classes, by JVM name or as printed (e.g. 'byte[]', "
                    + "'java.lang.String'); the JVM's counters are per thread and cover every class, so they are "
                    + "not shown"),
            use(LINES)));

    static final Command LOCKS = new Command("locks", "Find which locks threads waited to acquire, who held them and "
            + "whether waiters formed a chain.", List.of(
            use(MIN),
            use(THREAD, "only waits by threads matching GLOB (e.g. 'event-loop-*,worker-?')"),
            use(IDLE, "comma-separated regexes naming the frame of a pool waiting for work; those parks are reported "
                    + "apart from contention, as is any lock one thread sits on for most of the recording with "
                    + "nobody holding it. 'none' reports every park as contention (default: the JDK pools, Netty, "
                    + "logback)"),
            use(CLASS, "Filter by class, for example '*Registry', or copy a lock's printed CLASS@ADDRESS to select "
                    + "that instance."),
            use(BY_SITE),
            use(BUCKET, BUCKET.meaning() + "; each lock's contended wait per bucket, after --min, --class and the "
                    + "--idle split"),
            use(APP, APP.meaning() + ", in the sites each lock was waited for from. Where the holder held it "
                    + "from is not listed: JFR records no holder stack"),
            use(SITES, "Show N waiter sites per lock in text and HTML (default 4). Combine remaining sites in one "
                    + "row. JSON limits sites with --top, which also ranks the locks."),
            use(LINES, LINES.meaning() + ", in the sites each lock was waited for from")));

    static final Command STALLS = new Command("stalls", "Show delays in a selected thread before it waited for more "
            + "work, with the recorded evidence for each delay.",
            List.of(
                    use(THREAD, "Watch threads whose names match GLOB (required). Run 'jfrq info FILE' to find a "
                            + "thread or family pattern."),
                    use(GAP),
                    use(BUCKET, BUCKET.meaning() + "; each stalled thread's stalled time per bucket"),
                    use(IDLE, "comma-separated regexes that mean \"idle\", each matching a whole 'pkg.Class.method' "
                            + "(so no commas inside one); replaces the defaults (JDK selectors, Netty transports, "
                            + "park, Object.wait). A sleep, wait or park under a frame you name is idle too. Workers "
                            + "waiting for their own queue (thread pools, the AWT event thread) and timer loops "
                            + "waiting out their own timeout stay apart whatever you name; 'none' turns that off too"),
                    use(APP, "Choose the innermost method under one of these comma-separated package or class "
                            + "prefixes to name busy work. The default uses the innermost method outside the JDK."),
                    use(LINES, "name a busy thread's culprit frame with its line number, e.g. "
                            + "'com.example.Handler.run:123'; a frame with no line number keeps its plain name")));

    static final Command HEALTH = new Command("health", "Show garbage collection, heap, memory, CPU and thread trends, "
            + "JVM operations, and where exceptions and errors were created. Pass several recordings for a "
            + "comparison table.", List.of(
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
            A GLOB matches names: '*' matches any number of characters and '?' matches
            one. Separate patterns with commas and quote the list, for example
            'worker-*,io-?'.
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

    /** The names of the options other commands take and {@code c} does not. */
    static Set<String> elsewhere(final Command c) {
        final Set<String> own = new LinkedHashSet<>(c.valued());
        own.addAll(c.flags());
        final Set<String> others = new LinkedHashSet<>();
        for (final Command other : COMMANDS) {
            others.addAll(other.valued());
            others.addAll(other.flags());
        }
        others.removeAll(own);
        return others;
    }

    static List<String> names() {
        return namesOf(COMMANDS, Command::name);
    }

    /** {@code jfrq --help}: every command and every option. */
    static String usage(final String version) {
        final StringBuilder sb = new StringBuilder();
        wrap(sb, "jfrq " + version + " -", "Inspect Java Flight Recorder (JFR) files for thread activity, locks, "
                + "allocation and JVM health.", 2);
        sb.append('\n');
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
                .append(c == HEALTH ? " <recording.jfr> [more.jfr ...]" : " <recording.jfr>")
                .append(c == STALLS ? " --thread GLOB" : "").append(" [options]\n");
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

        /** Whether its value names a file the command writes: the registry spells that value {@code FILE}. */
        public boolean writes() {
            return "FILE".equals(valueOrNull);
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
