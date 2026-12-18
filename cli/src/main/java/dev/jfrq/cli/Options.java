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
    static final Option TO = new Option("to", "TIME", "End the window just before TIME. "
            + "Use the same time formats as --from.");
    static final Option HTML = new Option("html", "FILE",
            "Also save a self-contained HTML report to FILE. "
            + "Choose an output file separate from the input recordings.");
    static final Option JSON = new Option("json", null, "Print JSON instead of text. The schema field is 2. "
            + "Field names carry units and timestamps use UTC (docs/JSON.md).");
    static final Option TIMING = new Option("timing", null, "Print reading and analysis times to standard error.");
    public static final Option HELP = new Option("help", null, "Show help and exit. Short form: -h.");
    public static final Option VERSION = new Option("version", null, "print the version and exit");
    static final Option THREAD = new Option("thread", "GLOB", "only threads whose names match GLOB");
    static final Option CLASS = new Option("class", "GLOB", "only events on objects of these classes");
    static final Option APP = new Option("app", "PREFIX", "Choose the innermost method in one of these comma-separated "
            + "packages or classes, for example 'com.example,org.example'. A prefix matches a whole package or class "
            + "name and its subpackages or nested classes. By default, use the innermost method outside the JDK.");
    static final Option LINES = new Option("lines", null, "Show source line numbers where JFR recorded them, for "
            + "example 'com.example.Handler.run:123'. Frames without a recorded line keep their plain names.");
    static final Option SITES = new Option("sites", "N", "sites listed per row (default 4); the rest are summed on one "
            + "line");
    static final Option BUCKET = new Option("bucket", "D|auto", "Group the window into intervals of D, for example "
            + "10s. The default auto divides the window length by 24 and rounds up to a standard width: 1s 2s 5s 10s "
            + "30s 1m 2m 5m 10m 30m 1h, capped at 1h. The intervals start at the window's start, and the report marks "
            + "a shorter final interval. If the width makes more than 1,000 intervals, the report uses its smallest "
            + "multiple that fits and shows the width used. A duration contributes its overlap to each interval.");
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
    static final Option THROWABLE = new Option("throwable", "GLOB", "Show the most frequent call paths that created "
            + "exceptions or errors of matching classes, for example '*TimeoutException'. Match JVM names or the names "
            + "in the report.");
    static final Option BASELINE = new Option("baseline", "RECORDING", "Compare allocation rates with that recording. "
            + "The recordings can have different lengths.");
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
            "monitor", "--class GLOB",
            "lock", "--class GLOB");

    static final Command INFO = new Command("info", "Show recording times, thread families, measured CPU use, event "
            + "counts and recording settings. A setting missing from its run is unknown. JSON uses null. --top "
            + "limits event types, thread families and the code that started threads.", List.of(
            use(THREAD, "For matching threads, show how many started, the busiest 100 ms and 1 s stretches, and "
                    + "the code that started them. Show recorded native attaches separately.")));

    static final Command HOT = new Command("hot", "Count Java stack samples by thread family and method. Show the "
            + "most sampled call sites, innermost methods and when the samples occurred.", List.of(
            use(APP, APP.meaning() + " Below each chosen site, show the outermost non-JDK method beneath it on "
                    + "the sampled path."),
            use(BUCKET),
            use(SITES, "Show N sites per family in text and HTML (default 4). Combine remaining sites in one row. "
                    + "JSON limits sites with --top, which also ranks the families."),
            use(THREAD, "Keep samples from threads matching GLOB. " + FAMILY_PATTERN),
            use(LINES, LINES.meaning() + " This includes calls below the chosen site and the innermost sampled "
                    + "method."),
            use(NATIVE)));

    static final Command PROCS = new Command("procs", "Count child processes started by the JVM. Group launches by "
            + "command, thread family and the code that started them. Show rates per minute.", List.of(
            use(APP),
            use(THREAD, "Keep launches by threads matching GLOB. " + FAMILY_PATTERN),
            use(SITES, "Show N sites per command in text and HTML (default 4). Combine remaining sites in one row. "
                    + "JSON limits sites with --top, which also ranks commands and families."),
            use(LINES)));

    static final Command WAITS = new Command("waits", "Find where threads called Object.wait or LockSupport.park. "
            + "Group the waiting time by object class and the recorded calls on the waiting thread.", List.of(
            use(THREAD, "only waits by threads matching GLOB (e.g. 'AWT-EventQueue-*')"),
            use(CLASS, "Filter by the class of the object on which the thread called Object.wait or by the recorded "
                    + "blocker class for a park, for example '*ReentrantLock*'. Parks with no recorded object appear "
                    + "as '(no blocker object)'."),
            use(APP, APP.meaning() + " Below-site rows come from the recorded wait stacks."),
            use(SITES, "Show N sites per class in text and HTML (default 4). Combine remaining sites in one row. "
                    + "JSON limits sites with --top, which also ranks the classes."),
            use(MIN),
            use(BUCKET, BUCKET.meaning() + " Show each class's wait time per interval."),
            use(LINES, LINES.meaning() + " This includes calls below the chosen site.")));

    static final Command IO = new Command("io", "Find which recorded file and socket reads and writes took the most "
            + "time. Show elapsed time, operations and bytes by target, thread family and call site. The recording's "
            + "thresholds and throttles limit which operations appear. An operation that crosses a window edge "
            + "contributes only its time inside the window. Its recorded byte count is kept whole.",
            List.of(
                    use(THREAD, "Keep operations by threads matching GLOB. " + FAMILY_PATTERN),
                    use(APP),
                    use(SITES, "Show N sites per target in text and HTML (default 4). Combine remaining sites in one "
                            + "row. --top limits targets per operation kind, families and JSON sites."),
                    use(MIN, "Keep operations of at least D (default 0, e.g. 10ms). With a window, compare only the "
                            + "time inside it."),
                    use(BUCKET, BUCKET.meaning() + " Show each target's I/O time per interval."),
                    use(LINES)));

    static final Command ALLOC = new Command("alloc", "Estimate Java object allocation by thread, class and allocating "
            + "method. Compare allocation rates with --baseline.", List.of(
            use(BASELINE),
            use(SITES, "Show N allocating methods with their stacks in text and HTML (default 4). Sum all paths "
                    + "through each method. JSON limits sites with --top."),
            use(APP, APP.meaning() + " The report lists the main packages seen in the selected allocation stacks."),
            use(THREAD, "Restrict the allocation estimate and recorded byte totals to matching threads."),
            use(CLASS, "Keep matching classes by JVM name or as printed, for example 'java.lang.String' or "
                    + "'byte[]'. The estimate is filtered. Per-thread byte totals include every class and are "
                    + "omitted."),
            use(LINES)));

    static final Command LOCKS = new Command("locks", "Find which locks threads waited to acquire, who held them and "
            + "whether waiters formed a chain.", List.of(
            use(MIN),
            use(THREAD, "only waits by threads matching GLOB (e.g. 'event-loop-*,worker-?')"),
            use(IDLE, "Name methods that wait for work with comma-separated regular expressions. The report "
                    + "separates parks under those methods and repeated parks on an unheld lock where one thread "
                    + "spends most of the window. By default the patterns cover JDK pools, Netty and logback. "
                    + "Use 'none' to include both groups with contention."),
            use(CLASS, "Filter by class, for example '*Registry', or copy a lock's printed CLASS@ADDRESS to select "
                    + "that instance."),
            use(BY_SITE),
            use(BUCKET, BUCKET.meaning() + " Show each lock's contended wait time after --min, --class and "
                    + "the --idle split."),
            use(APP, APP.meaning() + " JFR supplies the waiter's stack for each site."),
            use(SITES, "Show N waiter sites per lock in text and HTML (default 4). Combine remaining sites in one "
                    + "row. JSON limits sites with --top, which also ranks the locks."),
            use(LINES, LINES.meaning() + " This applies to waiter sites.")));

    static final Command STALLS = new Command("stalls", "Show delays in a selected thread before it waited for more "
            + "work, with the recorded evidence for each delay.",
            List.of(
                    use(THREAD, "Watch threads whose names match GLOB (required). Run 'jfrq info FILE' to find a "
                            + "thread or family pattern."),
                    use(GAP),
                    use(BUCKET, BUCKET.meaning() + " Show each stalled thread's stalled time per interval."),
                    use(IDLE, "Set the methods that count as waiting for work. Give comma-separated regular "
                            + "expressions matching whole class and method names. Each expression must be free "
                            + "of commas. These replace the defaults for JDK selectors, Netty transports, park "
                            + "and Object.wait. A sleep, wait or park beneath a match counts as idle. Worker "
                            + "queue waits, AWT event waits and completed timer waits stay separate with any "
                            + "patterns. Use 'none' to turn off all these rules."),
                    use(APP, "Choose the innermost method under one of these comma-separated package or class "
                            + "prefixes to name busy work. The default uses the innermost method outside the JDK."),
                    use(LINES, "name a busy thread's culprit frame with its line number, e.g. "
                            + "'com.example.Handler.run:123'; a frame with no line number keeps its plain name")));

    static final Command HEALTH = new Command("health", "Show garbage collection, heap, memory, CPU and thread trends, "
            + "JVM operations, and where exceptions and errors were created. Pass several recordings for a "
            + "comparison table.", List.of(
            use(APP, "Choose the innermost method under one of these comma-separated package or class prefixes "
                    + "outside the exception or error's construction, including its own constructors. The default "
                    + "uses the first non-JDK frame there. The same prefixes name humongous allocation sites "
                    + "and the first frame of each creation path."),
            use(THROWABLE, THROWABLE.meaning() + " Each short stack begins outside the throwable's construction, as "
                    + "for sites. Use with one recording."),
            use(SITES, "Show N humongous allocation sites and N creation paths per --throwable class (default 4). "
                    + "Combine remaining rows in one line. --top still limits every table, including the classes "
                    + "with creation paths. Use with one recording."),
            use(LINES, LINES.meaning() + " This applies to throwable sites, humongous allocation sites and creation "
                    + "paths.")));

    static final Command TIMELINE = new Command("timeline", "Show when activity occurred: CPU samples, GC pause, "
            + "allocation and lock wait per interval, one row each, with their totals. A row's offset can be pasted "
            + "into --from. Allocation is the window's alloc estimate split by time, so its column adds up to alloc "
            + "on the window, not each row to alloc on that interval alone. Every interval is listed, so --top does "
            + "not apply.", List.of(
            use(BUCKET, BUCKET.meaning() + " Show one row per interval."),
            use(THREAD, "Keep the CPU samples, allocation and lock waits of threads matching GLOB. A GC pause stops "
                    + "every thread, so the GC column stays JVM-wide and says so.")));

    /** In the order {@code --help} lists them. */
    static final List<Command> COMMANDS = List.of(INFO, HOT, PROCS, WAITS, IO, ALLOC, LOCKS, STALLS, HEALTH, TIMELINE);

    /** The help's line length, indent included: an 80-column terminal shows each line whole. */
    private static final int WIDTH = 80;
    private static final int NAME_COLUMN = 17;
    public static final int COMMAND_COLUMN = 10;

    private static final String FOOTER = """
            A GLOB matches names: '*' matches any number of characters and '?' matches
            one. Separate patterns with commas and quote the list, for example
            'worker-*,io-?'.
            D is a duration such as 50ms, 1.5s or 2m.
            Use only the options listed for your command. Give each option once.
            Exit status: 0 success. 1 recording read or output failure.
            2 invalid command, option or argument, including an invalid input or output
            path.
            """;
    /** The margin {@code stalls} holds a timed wait to, stated once, in its own help. */
    private static final String TIMER_MARGIN = "For a sleep or park with a relative timeout, a recorded duration up to "
            + 100 / StallCollector.TIMER_MARGIN_PARTS + "% short counts as reaching the timeout. "
            + "The JSON field timerMargin gives this fraction.";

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
        notes.put("sites", "Give a site limit, for example --sites 4. Omit --sites for the default limit. "
                + "The site table is shown either way.");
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
        sb.append("       jfrq <command> --help\n");
        sb.append("       jfrq help <command>\n\n");
        sb.append("For a first recording, run 'jfrq info my.jfr'.\n\n");
        sb.append("commands:\n");
        for (final Command c : COMMANDS) {
            wrap(sb, "  " + pad(c.name(), COMMAND_COLUMN - 3), c.summary(), COMMAND_COLUMN);
        }
        sb.append("\ncommon options:\n");
        for (final Use u : COMMON) {
            option(sb, u);
        }
        sb.append("\nRun 'jfrq help <command>' for its options.\n");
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
        for (final Use u : c.common()) {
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
            all.addAll(common());
            return all;
        }

        /** The common options it takes: every one, but {@code --top} on {@code timeline}, which lists every bucket. */
        List<Use> common() {
            if (this != TIMELINE) {
                return COMMON;
            }
            final List<Use> common = new ArrayList<>(COMMON);
            common.removeIf(u -> u.option() == TOP);
            return common;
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
