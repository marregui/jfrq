// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import dev.jfrq.core.alloc.AllocationCollector;
import dev.jfrq.core.alloc.AllocationDiff;
import dev.jfrq.core.alloc.AllocationReport;
import dev.jfrq.core.health.HealthCollector;
import dev.jfrq.core.health.HealthReport;
import dev.jfrq.core.hot.HotCollector;
import dev.jfrq.core.hot.HotReport;
import dev.jfrq.core.io.IoCollector;
import dev.jfrq.core.io.IoReport;
import dev.jfrq.core.jfr.EventKinds;
import dev.jfrq.core.jfr.JfrReader;
import dev.jfrq.core.jfr.RecordingInfo;
import dev.jfrq.core.jfr.Window;
import dev.jfrq.core.locks.ContentionCollector;
import dev.jfrq.core.model.SiteKey;
import dev.jfrq.core.procs.ProcessCollector;
import dev.jfrq.core.procs.ProcessReport;
import dev.jfrq.core.report.Html;
import dev.jfrq.core.report.Json;
import dev.jfrq.core.report.RecordingSummary;
import dev.jfrq.core.report.Series;
import dev.jfrq.core.report.ThreadCensus;
import dev.jfrq.core.stalls.IdleMatcher;
import dev.jfrq.core.stalls.StallCollector;
import dev.jfrq.core.timeline.TimelineCollector;
import dev.jfrq.core.timeline.TimelineReport;
import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.Glob;
import dev.jfrq.core.util.Listing;
import dev.jfrq.core.waits.WaitCollector;
import dev.jfrq.core.waits.WaitReport;

/**
 * {@code jfrq}: ask a JFR recording one question and get the answer.
 *
 * <pre>
 *   jfrq &lt;command&gt; recording.jfr [options]     (commands and options: {@link Options})
 *   jfrq help [command], jfrq &lt;command&gt; --help
 * </pre>
 */
public final class Main {

    public static final String VERSION = "0.3.0";

    /** Words people reach for that name no command, each with the command that answers it. */
    private static final Map<String, String> MEANT = Map.of(
            "gc", "collections and pauses are in 'health'",
            "exceptions", "'health' counts the throwables created and where",
            "cpu", "CPU samples are in 'hot'",
            "profile", "CPU samples are in 'hot'",
            "memory", "'alloc' for allocation, 'health' for the heap after each collection",
            "threads", "'info --thread GLOB' for threads by name, 'hot' for their CPU");

    /** The options {@code command} accepts ({@link Options}), so an option in the wrong place is a usage error. */
    private static Args parse(final String command, final String[] rest) {
        final Options.Command c = Options.command(command)
                .orElseThrow(() -> Args.unknownCommand(command, Options.names(), MEANT));
        return Args.parse(rest, c.valued(), c.flags(), Options.notes(c), command, Options.elsewhere(c));
    }

    private final PrintStream out;
    private final PrintStream err;
    private boolean timing;
    /** {@code --json}: the answer as one JSON document on standard output instead of text. */
    private boolean json;
    /** {@code --from} and {@code --to}; the whole recording without them. */
    private Window window = Window.WHOLE;
    private long phaseStart;

    Main(final PrintStream out, final PrintStream err) {
        this.out = out;
        this.err = err;
    }

    /**
     * Writes one line ending in {@code '\n'}, never the platform separator: a report is text
     * that gets diffed, pasted and compared across machines, so it reads the same on all of them.
     */
    private static void line(final PrintStream stream, final String text) {
        stream.print(text + '\n');
    }

    private void phase(final String name) {
        final long now = System.nanoTime();
        if (timing && name != null && phaseStart != 0) {
            if (name.equals("read")) {
                // The read includes the analysis, which runs in the sinks' finish(); report both.
                final long analyse = JfrReader.analyseNanos();
                err.printf("timing: %-10s %s\n", "parse", Durations.format(now - phaseStart - analyse));
                err.printf("timing: %-10s %s\n", "analyse", Durations.format(analyse));
            } else {
                err.printf("timing: %-10s %s\n", name, Durations.format(now - phaseStart));
            }
        }
        phaseStart = now;
    }

    static void main(final String[] argv) {
        final PrintStream out = utf8(FileDescriptor.out);
        final PrintStream err = utf8(FileDescriptor.err);
        final int status = new Main(out, err).run(argv);
        out.flush();
        err.flush();
        System.exit(status);
    }

    /**
     * Standard output or error, written as UTF-8 on every platform. {@code System.out} writes
     * the platform's encoding, which on Windows is a code page such as cp1252: {@code --json}
     * piped to a file was then not UTF-8, as JSON must be, and a {@code →} became {@code ?}. A
     * console set to another code page shows the non-ASCII characters ({@code —}, {@code →}) as
     * other glyphs; {@code chcp 65001} sets a Windows console to UTF-8.
     */
    public static PrintStream utf8(final FileDescriptor fd) {
        return new PrintStream(new FileOutputStream(fd), true, StandardCharsets.UTF_8);
    }

    /**
     * Runs a command from another program ({@code jfrq-live} runs one on each snapshot it
     * takes) and returns the exit status without calling {@link System#exit}.
     */
    public static int run(final String[] argv, final PrintStream out, final PrintStream err) {
        return new Main(out, err).run(argv);
    }

    /**
     * Checks a question before there is a recording to ask it of: the command, every option
     * and the files they name, exactly as {@link #run(String[], PrintStream, PrintStream)}
     * will, with {@code recording} standing in as the file. {@code jfrq-live} calls this
     * before it attaches, so a typo after {@code --} costs nothing: no snapshot, no cursor moved.
     * One check is added, since {@code recording} is a file about to be written: a
     * {@code --baseline} naming it, or another recording given to {@code health} that is it, is a
     * usage error.
     *
     * @param question the command and its options, without the recording
     * @throws Args.UsageException what {@code run} would report with exit status 2, or a
     *                             baseline or another recording that is {@code recording}
     * @throws IOException         a file an option names cannot be used ({@code run} exits with 1)
     */
    public static void check(final String[] question, final Path recording) throws IOException {
        final String[] argv = new String[question.length + 1];
        argv[0] = question[0];
        argv[1] = recording.toString();
        System.arraycopy(question, 1, argv, 2, question.length - 1);
        final Args args = parse(argv[0], Arrays.copyOfRange(argv, 1, argv.length));
        // Before the rest: a recording that is the snapshot target would otherwise read as given twice.
        for (int i = 1; i < args.positional().size(); i++) {
            if (sameFile(Path.of(args.positional().get(i)), recording)) {
                throw new Args.UsageException("Choose a different snapshot output file. "
                        + "This path is also an input to the "
                        + "question [file=" + args.positional().get(i) + "].");
            }
        }
        window(args, recording);
        resolve(argv[0], args, recordingPath(argv[0], args));
        // Unlike a recording given to run, this one is about to be written: over a baseline it
        // would replace the file it is compared with before either is read.
        final Optional<String> baseline = args.option("baseline");
        if (baseline.isPresent() && sameFile(Path.of(baseline.orElseThrow()), recording)) {
            throw new Args.UsageException("Choose a different snapshot output file. This path is also an input to the "
                    + "question [file=" + baseline.orElseThrow() + "].");
        }
    }

    /**
     * The files a question {@link #check} accepted will write, by the name of the option that
     * names each, for the options the registry marks as writing one ({@link Options.Option#writes}):
     * a caller that keeps files of its own can refuse a question that would write over one.
     */
    public static Map<String, Path> writes(final String[] question) {
        final Args args = parse(question[0], Arrays.copyOfRange(question, 1, question.length));
        final Map<String, Path> files = new LinkedHashMap<>();
        for (final Options.Use u : Options.command(question[0]).orElseThrow().all()) {
            if (u.option().writes()) {
                args.option(u.option().name()).ifPresent(v -> files.put(u.option().name(), Path.of(v)));
            }
        }
        return files;
    }

    /**
     * Whether a question {@link #check} accepted answers in JSON, by the same parser that will
     * run it: a caller that prints lines of its own around the answer moves them out of the way.
     */
    public static boolean answersInJson(final String[] question) {
        return parse(question[0], Arrays.copyOfRange(question, 1, question.length)).flag("json");
    }

    /**
     * The message for an I/O failure that names what went wrong. The JDK's file-system
     * exceptions carry only the path when the OS gave no reason, which reads as nothing at all.
     */
    public static String describe(final IOException e) {
        return switch (e) {
            case final NoSuchFileException n -> "no such file or directory: " + n.getFile();
            case final AccessDeniedException a -> "permission denied: " + a.getFile();
            case final FileAlreadyExistsException f -> "already exists: " + f.getFile();
            case final NotDirectoryException d -> "not a directory: " + d.getFile();
            case final FileSystemException f when f.getReason() == null -> "cannot use " + f.getFile();
            default -> oneLine(e.getMessage() == null ? e.toString() : e.getMessage());
        };
    }

    /** {@code text} with each line break, and the spaces around it, made one space. */
    public static String oneLine(final String text) {
        // RMI nests its cause on a new, tab-indented line, which would split a one-line report.
        return NEW_LINES.matcher(text).replaceAll(" ");
    }

    private static final Pattern NEW_LINES = Pattern.compile("\\s*\\R\\s*");

    /** Runs a command and returns the exit status without calling {@link System#exit}. */
    int run(final String[] argv) {
        final int status = answer(argv);
        if (out.checkError()) {
            // A closed or full standard output loses the report without a word; exit 0 would
            // tell a script that it has one.
            line(err, "jfrq: cannot write the report to standard output");
            return status == 0 ? 1 : status;
        }
        return status;
    }

    private int answer(final String[] argv) {
        final Optional<Options.Command> asked = argv.length == 0 ? Optional.empty() : Options.command(argv[0]);
        try {
            if (argv.length == 0 || argv[0].equals("--help") || argv[0].equals("-h")) {
                out.print(Options.usage(VERSION));
                return 0;
            }
            if (argv[0].equals("help")) {
                return help(argv);
            }
            if (argv[0].equals("--version")) {
                line(out, "jfrq " + VERSION);
                return 0;
            }
            final String command = argv[0];
            final String[] rest = Arrays.copyOfRange(argv, 1, argv.length);
            if (command.startsWith("--")) {
                throw new Args.UsageException("Give a command before " + command
                        + ". For example, run 'jfrq info FILE --json'.");
            }
            final Args args = parse(command, rest);
            if (args.flag("help")) {
                out.print(Options.usage(Options.command(command).orElseThrow(), VERSION));
                return 0;
            }
            if (args.flag("version")) {
                line(out, "jfrq " + VERSION);
                return 0;
            }
            timing = args.flag("timing");
            json = args.flag("json");
            final Path recording = recordingPath(command, args);
            window = window(args, recording);
            // Every option is resolved and checked before the recording is opened (G-9.4): a bad
            // --html target is found in a millisecond, not after the whole analysis.
            final Question question = resolve(command, args, recording);
            existing(question.recording());
            phase(null);
            return switch (question) {
                case final Info q -> info(q);
                case final Hot q -> hot(q);
                case final Procs q -> procs(q);
                case final Waits q -> waits(q);
                case final Io q -> io(q);
                case final Alloc q -> alloc(q);
                case final Locks q -> locks(q);
                case final Stalls q -> stalls(q);
                case final Health q -> health(q);
                case final Timeline q -> timeline(q);
            };
        } catch (final Args.UsageException e) {
            line(err, "jfrq: " + e.getMessage());
            line(err, asked.isPresent() ? "Run 'jfrq help " + argv[0] + "' for its options."
                    : "Run 'jfrq --help' for usage.");
            return 2;
        } catch (final Window.Outside e) {
            line(err, "jfrq: " + e.getMessage());
            return 2;
        } catch (final HtmlWriteException e) {
            line(err, "jfrq: cannot write HTML report " + e.target + ": " + describe(e.getCause()));
            return 1;
        } catch (final IOException e) {
            line(err, "jfrq: cannot read recording: " + describe(e));
            return 1;
        } catch (final RuntimeException e) {
            // The JDK parser signals a damaged file with unchecked exceptions; say so instead of a bare trace.
            line(err, "jfrq: failed while reading the recording (damaged file?): " + e);
            e.printStackTrace(err);
            return 1;
        }
    }

    /** {@code jfrq help [command]}: the whole help, or one command's. */
    private int help(final String[] argv) {
        if (argv.length > 2) {
            throw new Args.UsageException("Choose one command, for example 'jfrq help hot'.");
        }
        if (argv.length == 1 || argv[1].equals("--help") || argv[1].equals("-h")) {
            out.print(Options.usage(VERSION));
            return 0;
        }
        if (argv[1].equals("--version")) {
            line(out, "jfrq " + VERSION);
            return 0;
        }
        final Options.Command c = Options.command(argv[1])
                .orElseThrow(() -> Args.unknownCommand(argv[1], Options.names(), MEANT));
        out.print(Options.usage(c, VERSION));
        return 0;
    }

    /**
     * {@code --from} and {@code --to} as a window, before any file is read: a bound that is not one
     * of the forms is a usage error naming its option, and so is a window that holds nothing of any
     * file; one that misses only some files is found on reading each.
     */
    private static Window window(final Args args, final Path recording) {
        final Window window = new Window(boundOrNull(args, "from"), boundOrNull(args, "to"));
        // Found here, an empty or inverted window costs jfrq-live no snapshot and no cursor move.
        if (window.missesEveryFile()) {
            final Window.Bound empty = window.emptyEdgeOrNull();
            if (empty != null) {
                throw new Args.UsageException("--" + (empty == window.fromOrNull() ? "from " : "to ") + empty.text()
                        + " selects no recording time [file=" + recording + "].");
            }
            throw new Args.UsageException("Set --from earlier than --to [from=" + window.fromOrNull().text()
                    + ", to=" + window.toOrNull().text() + ", file=" + recording + "].");
        }
        return window;
    }

    private static Window.Bound boundOrNull(final Args args, final String name) {
        final Optional<String> text = args.option(name);
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Window.bound(text.orElseThrow());
        } catch (final IllegalArgumentException e) {
            throw new Args.UsageException("--" + name + " " + e.getMessage());
        }
    }

    /** A question with every option resolved into a final value, before any file is read. */
    private sealed interface Question permits Info, Hot, Procs, Waits, Io, Alloc, Locks, Stalls, Health,
            Timeline {
        Path recording();
    }

    /** {@code threads} is {@code null} without {@code --thread}. */
    private record Info(Path recording, int top, Glob threads, Path html) implements Question {
    }

    /** {@code sampleKind} is the {@code EventKinds} tag of the samples read, native under {@code --native}. */
    private record Hot(Path recording, int top, int sites, Glob threads, SiteKey key, int sampleKind, long bucket,
            Path html) implements Question {
    }

    private record Procs(Path recording, int top, int sites, Glob threads, SiteKey key, Path html)
            implements Question {
    }

    private record Waits(Path recording, int top, int sites, Glob threads, Glob monitors, long min, SiteKey key,
            long bucket, Path html) implements Question {
    }

    private record Io(Path recording, int top, int sites, Glob threads, long min, SiteKey key, long bucket,
            Path html) implements Question {
    }

    /** {@code classes} is empty without {@code --class}. */
    private record Alloc(Path recording, Path baseline, int top, int sites, Glob threads, Optional<Glob> classes,
            SiteKey key, Path html) implements Question {
    }

    private record Locks(Path recording, int top, int sites, long min, Glob threads, Glob locks,
            IdleMatcher workWaits, boolean bySite, SiteKey key, long bucket, Path html) implements Question {
    }

    private record Stalls(Path recording, int top, Glob threads, long gap, IdleMatcher idle,
            IdleMatcher workWaits, SiteKey culprit, long bucket, Path html) implements Question {
    }

    /**
     * {@code others} are the recordings after the first, compared with it; empty for one.
     * {@code throwables} names the classes whose creating paths are listed; {@code null} lists none.
     */
    private record Health(Path recording, List<Path> others, int top, int sites, Glob throwables, SiteKey key,
            Path html) implements Question {
    }

    /** {@code threads} selects the CPU samples, allocation and lock waits; GC pauses are JVM-wide. */
    private record Timeline(Path recording, Glob threads, long bucket, Path html) implements Question {
    }

    private static Question resolve(final String command, final Args args, final Path recording) throws IOException {
        return switch (command) {
            case "info" -> info(args, recording);
            case "hot" -> hot(args, recording);
            case "procs" -> procs(args, recording);
            case "waits" -> waits(args, recording);
            case "io" -> io(args, recording);
            case "alloc" -> alloc(args, recording);
            case "locks" -> locks(args, recording);
            case "stalls" -> stalls(args, recording);
            case "health" -> health(args, recording);
            case "timeline" -> new Timeline(recording, args.globs("thread").orElse(Glob.any()), bucket(args),
                    htmlTarget(args, recording, null));
            default -> throw new IllegalStateException(command);
        };
    }

    private static Hot hot(final Args args, final Path recording) {
        return new Hot(recording, args.top(), args.positive("sites", Listing.SITES_SHOWN),
                args.globs("thread").orElse(Glob.any()), siteKey(args),
                args.flag("native") ? EventKinds.NATIVE_METHOD_SAMPLE : EventKinds.EXECUTION_SAMPLE, bucket(args),
                htmlTarget(args, recording, null));
    }

    /** {@code --bucket}: a positive finite duration, or {@link Series#AUTO} for {@code auto} and when absent. */
    static long bucket(final Args args) {
        final Optional<String> value = args.option("bucket");
        if (value.isEmpty() || value.orElseThrow().equals("auto")) {
            return Series.AUTO;
        }
        final long bucket = args.durationOption("bucket", "auto", false);
        if (bucket == Durations.INFINITE) {
            throw new Args.UsageException("--bucket must be finite");
        }
        return bucket;
    }

    private static Procs procs(final Args args, final Path recording) {
        return new Procs(recording, args.top(), args.positive("sites", Listing.SITES_SHOWN),
                args.globs("thread").orElse(Glob.any()), siteKey(args), htmlTarget(args, recording, null));
    }

    private static Waits waits(final Args args, final Path recording) {
        return new Waits(recording, args.top(), args.positive("sites", Listing.SITES_SHOWN),
                args.globs("thread").orElse(Glob.any()), args.globs("class").orElse(Glob.any()),
                args.durationOption("min", "0", true), siteKey(args), bucket(args),
                htmlTarget(args, recording, null));
    }

    private static Io io(final Args args, final Path recording) {
        return new Io(recording, args.top(), args.positive("sites", Listing.SITES_SHOWN),
                args.globs("thread").orElse(Glob.any()), args.durationOption("min", "0", true), siteKey(args),
                bucket(args), htmlTarget(args, recording, null));
    }

    private static Alloc alloc(final Args args, final Path recording) throws IOException {
        final int top = args.top();
        final Optional<String> baselineOption = args.option("baseline");
        final Path baseline = baselineOption.isPresent() ? existing(Path.of(baselineOption.orElseThrow())) : null;
        return new Alloc(recording, baseline, top, args.positive("sites", Listing.SITES_SHOWN),
                args.globs("thread").orElse(Glob.any()), args.globs("class"), siteKey(args),
                htmlTarget(args, recording, baseline));
    }

    private static Health health(final Args args, final Path recording) throws IOException {
        final List<Path> others = new ArrayList<>();
        final List<String> positional = args.positional();
        for (int i = 1; i < positional.size(); i++) {
            final Path other = existing(Path.of(positional.get(i)));
            // The same file twice is one row twice: a typo, most likely, and never a comparison.
            if (sameFile(other, recording)) {
                throw new Args.UsageException(sameRecording(other, recording));
            }
            for (final Path earlier : others) {
                if (sameFile(other, earlier)) {
                    throw new Args.UsageException(sameRecording(other, earlier));
                }
            }
            others.add(other);
        }
        final Path html = htmlTarget(args, recording, null);
        for (final Path other : others) {
            if (html != null && sameFile(html, other)) {
                throw new Args.UsageException(htmlIsInput(html));
            }
        }
        if (!others.isEmpty()) {
            // The comparison table has one row per recording and no place for sites or paths.
            for (final String option : List.of("throwable", "sites")) {
                if (args.option(option).isPresent()) {
                    throw new Args.UsageException("Use --" + option + " with one recording. "
                            + "Remove the other file arguments to "
                            + ("sites".equals(option) ? "see sites." : "see creation paths."));
                }
            }
        }
        return new Health(recording, List.copyOf(others), args.top(), args.positive("sites", Listing.SITES_SHOWN),
                args.globs("throwable").orElse(null), siteKey(args), html);
    }

    private int health(final Health q) throws IOException {
        if (!q.others().isEmpty()) {
            return healthCompared(q);
        }
        final HealthCollector collector = new HealthCollector(q.key(), q.throwables());
        JfrReader.read(q.recording(), window, collector);
        phase("read");
        final HealthReport report = collector.report();
        out.print(json ? Json.health(report, q.top(), q.sites(), VERSION) : Text.health(report, q.top(), q.sites()));
        html(q.html(), () -> Html.health(report, q.top(), q.sites()));
        phase("render");
        return 0;
    }

    /** {@code health} of several recordings, read concurrently, as one table: a row each, in the order given. */
    private int healthCompared(final Health q) throws IOException {
        final List<Path> files = new ArrayList<>();
        files.add(q.recording());
        files.addAll(q.others());
        final List<HealthCollector> collectors = new ArrayList<>(files.size());
        for (int i = 0; i < files.size(); i++) {
            collectors.add(new HealthCollector(q.key(), q.throwables()));
        }
        readAll(files, window, collectors);
        phase("read");
        final List<HealthReport> reports = new ArrayList<>(files.size());
        for (final HealthCollector c : collectors) {
            reports.add(c.report());
        }
        out.print(json ? Json.healthCompared(reports, q.top(), q.sites(), VERSION) : Text.healthCompared(reports));
        html(q.html(), () -> Html.healthCompared(reports));
        phase("render");
        return 0;
    }

    private static Info info(final Args args, final Path recording) {
        return new Info(recording, args.top(), args.globs("thread").orElse(null), htmlTarget(args, recording, null));
    }

    private int info(final Info q) throws IOException {
        final ThreadCensus census = new ThreadCensus();
        final RecordingInfo info = JfrReader.read(q.recording(), window, census);
        phase("read");
        final ThreadCensus.Result result = census.result();
        final RecordingSummary.Starts starts = q.threads() == null ? null
                : RecordingSummary.starts(result, q.threads(), q.top());
        out.print(json ? Json.info(info, result, starts, q.top(), VERSION) : Text.info(info, result, starts, q.top()));
        html(q.html(), () -> Html.info(info, result, starts, q.top()));
        phase("render");
        return 0;
    }

    private int hot(final Hot q) throws IOException {
        final HotCollector collector = new HotCollector(q.threads(), q.key(), q.sampleKind(), q.bucket());
        JfrReader.read(q.recording(), window, collector);
        phase("read");
        final HotReport report = collector.report();
        out.print(json ? Json.hot(report, q.top(), VERSION) : Text.hot(report, q.top(), q.sites()));
        html(q.html(), () -> Html.hot(report, q.top(), q.sites()));
        phase("render");
        return 0;
    }

    private int timeline(final Timeline q) throws IOException {
        final TimelineCollector collector = new TimelineCollector(q.threads(), q.bucket());
        JfrReader.read(q.recording(), window, collector);
        phase("read");
        final TimelineReport report = collector.report();
        out.print(json ? Json.timeline(report, VERSION) : Text.timeline(report));
        html(q.html(), () -> Html.timeline(report));
        phase("render");
        return 0;
    }

    private int procs(final Procs q) throws IOException {
        final ProcessCollector collector = new ProcessCollector(q.threads(), q.key());
        JfrReader.read(q.recording(), window, collector);
        phase("read");
        final ProcessReport report = collector.report();
        out.print(json ? Json.procs(report, q.top(), VERSION) : Text.procs(report, q.top(), q.sites()));
        html(q.html(), () -> Html.procs(report, q.top(), q.sites()));
        phase("render");
        return 0;
    }

    private int waits(final Waits q) throws IOException {
        final WaitCollector collector = new WaitCollector(q.threads(), q.monitors(), q.key(), q.min(),
                q.bucket());
        JfrReader.read(q.recording(), window, collector);
        phase("read");
        final WaitReport report = collector.report();
        out.print(json ? Json.waits(report, q.top(), VERSION) : Text.waits(report, q.top(), q.sites()));
        html(q.html(), () -> Html.waits(report, q.top(), q.sites()));
        phase("render");
        return 0;
    }

    private int io(final Io q) throws IOException {
        final IoCollector collector = new IoCollector(q.threads(), q.key(), q.min(), q.bucket());
        JfrReader.read(q.recording(), window, collector);
        phase("read");
        final IoReport report = collector.report();
        out.print(json ? Json.io(report, q.top(), VERSION) : Text.io(report, q.top(), q.sites()));
        html(q.html(), () -> Html.io(report, q.top(), q.sites()));
        phase("render");
        return 0;
    }

    private int alloc(final Alloc q) throws IOException {
        final AllocationCollector current = new AllocationCollector(q.threads(), q.classes());
        if (q.baseline() != null) {
            final AllocationCollector baseline = new AllocationCollector(q.threads(), q.classes());
            readBoth(window, q.recording(), current, q.baseline(), baseline);
            phase("read");
            final AllocationDiff diff = new AllocationDiff(baseline.report(), current.report());
            out.print(json ? Json.allocDiff(diff, q.top(), q.key(), VERSION)
                    : Text.allocDiff(diff, q.top(), q.sites(), q.key()));
            html(q.html(), () -> Html.allocDiff(diff, q.top(), q.sites(), q.key()));
        } else {
            JfrReader.read(q.recording(), window, current);
            phase("read");
            final AllocationReport report = current.report();
            out.print(json ? Json.alloc(report, q.top(), q.key(), VERSION)
                    : Text.alloc(report, q.top(), q.sites(), q.key()));
            html(q.html(), () -> Html.alloc(report, q.top(), q.sites(), q.key()));
        }
        phase("render");
        return 0;
    }

    private static Locks locks(final Args args, final Path recording) {
        final int top = args.top();
        final long min = args.durationOption("min", "0", true);
        return new Locks(recording, top, args.positive("sites", Listing.SITES_SHOWN), min,
                args.globs("thread").orElse(Glob.any()), args.globs("class").orElse(Glob.any()), workWaits(args),
                args.flag("by-site"), siteKey(args), bucket(args), htmlTarget(args, recording, null));
    }

    private int locks(final Locks q) throws IOException {
        final Glob locks = q.locks();
        final ContentionCollector collector = new ContentionCollector(q.min(), q.threads(), q.workWaits(),
                lock -> locks.test(lock.pretty()) || locks.test(lock.prettyClass()), q.key(), q.bucket());
        JfrReader.read(q.recording(), window, collector);
        phase("read");
        out.print(json ? Json.locks(collector.report(), q.top(), q.bySite(), VERSION)
                : Text.locks(collector.report(), q.top(), q.sites(), q.bySite()));
        html(q.html(), () -> Html.locks(collector.report(), q.top(), q.sites(), q.bySite()));
        phase("render");
        return 0;
    }

    /**
     * What {@code alloc}'s site table ranks by and what {@code stalls} names a busy run after: the
     * innermost non-JDK frame, or, when {@code --app} names package prefixes, the innermost
     * frame in one of them; with {@code --lines}, that frame's line number too.
     */
    private static SiteKey siteKey(final Args args) {
        final SiteKey key = siteKeyWithoutLines(args);
        return args.flag("lines") ? key.withLines() : key;
    }

    private static SiteKey siteKeyWithoutLines(final Args args) {
        final Optional<String> app = args.option("app");
        if (app.isEmpty()) {
            return SiteKey.culpritMethod();
        }
        final List<String> prefixes = new ArrayList<>();
        for (final String prefix : app.orElseThrow().split(",", -1)) {
            if (!prefix.isBlank()) {
                prefixes.add(prefix.trim());
            }
        }
        if (prefixes.isEmpty()) {
            throw new Args.UsageException("--app needs a package or class prefix, for example 'com.example'.");
        }
        return SiteKey.inPackages(List.copyOf(prefixes));
    }

    /**
     * The patterns that decide which parks are a worker waiting for its own queue:
     * {@code --idle none} turns the split off and reports every park as contention, as
     * before this option existed.
     */
    private static IdleMatcher workWaits(final Args args) {
        final String spec = args.option("idle").orElse(null);
        if (spec == null) {
            return IdleMatcher.forWorkWaits();
        }
        if (spec.equals("none")) {
            return IdleMatcher.none();
        }
        try {
            return IdleMatcher.workWaits(spec);
        } catch (final IllegalArgumentException e) {
            throw new Args.UsageException("--idle has an invalid regular expression: " + e.getMessage());
        }
    }

    private static Stalls stalls(final Args args, final Path recording) {
        final int top = args.top();
        final Glob threads = args.globs("thread")
                .orElseThrow(() -> new Args.UsageException("stalls needs --thread GLOB. Run 'jfrq info FILE' to find a "
                        + "thread name or family pattern."));
        final long gap = args.durationOption("gap", "50ms", false);
        final Optional<String> idleOption = args.option("idle");
        // Here --idle replaces the patterns that say a *sample* is at the thread's idle point,
        // which is a different question from which parks are a worker with nothing to do. The
        // one answer that has to mean the same in both commands is "none": it is the escape
        // hatch, and an escape hatch that leaves a rule running is not one.
        final boolean none = idleOption.filter("none"::equals).isPresent();
        final IdleMatcher idle;
        try {
            idle = none ? IdleMatcher.none() : idleOption.map(IdleMatcher::of).orElse(IdleMatcher.defaults());
        } catch (final IllegalArgumentException e) {
            throw new Args.UsageException("--idle has an invalid regular expression: " + e.getMessage());
        }
        return new Stalls(recording, top, threads, gap, idle,
                none ? IdleMatcher.none() : IdleMatcher.forWorkWaits(idle), siteKey(args), bucket(args),
                htmlTarget(args, recording, null));
    }

    private int stalls(final Stalls q) throws IOException {
        final StallCollector collector = new StallCollector(q.threads(), q.idle(), q.workWaits(), q.gap(), q.culprit(),
                q.bucket());
        JfrReader.read(q.recording(), window, collector);
        phase("read");
        out.print(json ? Json.stalls(collector.report(), q.top(), VERSION)
                : Text.stalls(collector.report(), q.top()));
        html(q.html(), () -> Html.stalls(collector.report(), q.top()));
        phase("render");
        return 0;
    }

    /**
     * Reads two recordings concurrently, one per virtual thread; the parser is single-threaded
     * per file, so a diff otherwise costs two sequential passes. A failure names its file; when
     * both fail the second is suppressed into the first, and an {@link Error} stays an error.
     */
    static void readBoth(final Window window, final Path a, final JfrReader.Sink sinkA, final Path b,
            final JfrReader.Sink sinkB) throws IOException {
        readAll(List.of(a, b), window, List.of(sinkA, sinkB));
    }

    /**
     * Reads recordings concurrently, one per virtual thread, each into its own sink and each in
     * {@code window} resolved against its own span ({@code +30s} is 30 s into each). A failure
     * names its file; later failures are suppressed into the first, and an {@link Error} stays an error.
     */
    static void readAll(final List<Path> files, final Window window, final List<? extends JfrReader.Sink> sinks)
            throws IOException {
        try (final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final List<Future<RecordingInfo>> reads = new ArrayList<>(files.size());
            for (int i = 0; i < files.size(); i++) {
                final Path file = files.get(i);
                final JfrReader.Sink sink = sinks.get(i);
                reads.add(executor.submit(() -> JfrReader.read(file, window, sink)));
            }
            Throwable failure = null;
            for (int i = 0; i < files.size(); i++) {
                failure = outcome(reads.get(i), files.get(i), failure);
            }
            if (failure instanceof final IOException e) {
                throw e;
            }
            if (failure instanceof final RuntimeException e) {
                throw e;
            }
            if (failure instanceof final Error e) {
                throw e;
            }
        }
    }

    /** Waits for one read; its failure becomes {@code primary}, or is added to it as suppressed (G-4.3). */
    private static Throwable outcome(final Future<RecordingInfo> read, final Path file, final Throwable primary) {
        final Throwable failure;
        try {
            read.get();
            return primary;
        } catch (final ExecutionException e) {
            failure = switch (e.getCause()) {
                case final Error error -> error;
                // Its message names the file; exit 2, as for one recording.
                case final Window.Outside outside -> outside;
                case final IOException io -> new IOException(file + ": " + describe(io), io);
                default -> new IllegalStateException(file + ": " + e.getCause(), e.getCause());
            };
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            failure = new IOException("interrupted while reading " + file, e);
        }
        return chain(primary, failure);
    }

    /**
     * {@code primary} with {@code next} added (G-4.3): {@code next} itself when there was no
     * failure yet, else {@code primary} with {@code next} suppressed into it, unless {@code next}
     * is an {@link Error} and {@code primary} is not, which makes {@code next} the failure:
     * nothing after an {@code Error} can be trusted. The one rule for both launchers.
     */
    public static Throwable chain(final Throwable primary, final Throwable next) {
        if (primary == null) {
            return next;
        }
        if (next instanceof Error && !(primary instanceof Error)) {
            next.addSuppressed(primary);
            return next;
        }
        primary.addSuppressed(next);
        return primary;
    }

    /**
     * The recording argument, without looking at the file: {@link #check} has none yet. Only
     * {@code health} takes more than one, to compare them.
     */
    private static Path recordingPath(final String command, final Args args) {
        if (args.positional().size() > 1 && !command.equals("health")) {
            throw new Args.UsageException(command + " takes one recording. Remove the extra file '"
                    + args.positional().get(1) + "'.");
        }
        return Path.of(args.first("recording file"));
    }

    private static Path existing(final Path p) throws IOException {
        if (Files.isDirectory(p)) {
            throw new Args.UsageException(p + " is a directory, not a recording" + assembleHint(p));
        }
        if (!Files.isRegularFile(p)) {
            throw new NoSuchFileException(p.toString());
        }
        return p;
    }

    /** A chunk the JVM writes to its repository: {@code 2026_10_01_13_37_14.jfr}, {@code ..._1.jfr} after a clash. */
    private static final Pattern CHUNK = Pattern.compile("\\d{4}(_\\d{2}){5}(_\\d+)?\\.jfr");
    /** A JVM's own repository directory: its start time and pid, {@code 2026_10_01_13_37_14_53959}. */
    private static final Pattern JVM_REPOSITORY = Pattern.compile("\\d{4}(_\\d{2}){5}_\\d+");

    /**
     * The {@code jfr assemble} line for a directory of chunks: the repository of one JVM, which
     * holds chunks named by the time they began, or the repository a recording was told to use
     * ({@code repository=}), which holds one such directory per JVM, named by its start and pid.
     * Empty for anything else: a directory of finished recordings is not one recording's chunks.
     */
    private static String assembleHint(final Path dir) {
        final Path jvm;
        String more = "";
        if (chunks(dir) > 0) {
            jvm = dir;
        } else {
            final List<Path> jvms = new ArrayList<>();
            try (final DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
                for (final Path entry : entries) {
                    if (JVM_REPOSITORY.matcher(entry.getFileName().toString()).matches() && Files.isDirectory(entry)
                            && chunks(entry) > 0) {
                        jvms.add(entry);
                    }
                }
            } catch (final IOException _) {
                // Unreadable: the plain message stands.
                return "";
            }
            if (jvms.isEmpty()) {
                return "";
            }
            jvms.sort(null);
            jvm = jvms.getLast();
            more = jvms.size() == 1 ? ""
                    : " (it holds " + jvms.size() + " JVMs' directories; that is the last by name)";
        }
        // The newest chunk is the one the JVM was writing when it stopped: unfinished, and no reader,
        // the JDK's included, can read it; the ones before it are complete.
        final int n = chunks(jvm);
        return ". If this is a stopped JVM's recording repository, its final chunk is unfinished."
                + (n == 1 ? " The directory holds no other chunk."
                : " Join the " + n + " chunks with jfr assemble " + jvm + " out.jfr. jfrq reports "
                        + "the size to cut out.jfr to for reading only the finished chunks.") + more;
    }

    /** How many chunks a directory holds, by their names: a JFR repository holds the chunks of one recording. */
    private static int chunks(final Path dir) {
        int n = 0;
        try (final DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.jfr")) {
            for (final Path f : files) {
                n += CHUNK.matcher(f.getFileName().toString()).matches() ? 1 : 0;
            }
        } catch (final IOException _) {
            // Unreadable: the plain message stands.
            return 0;
        }
        return n;
    }

    /**
     * The {@code --html} target, or {@code null} without one; checked here, before the analysis,
     * so a report that cannot land costs nothing. It may not be one of the recordings being
     * read: the report would replace the file it describes.
     */
    private static Path htmlTarget(final Args args, final Path recording, final Path baseline) {
        final Optional<String> option = args.option("html");
        if (option.isEmpty()) {
            return null;
        }
        final Path target = Path.of(option.orElseThrow());
        if (Files.isDirectory(target)) {
            throw new Args.UsageException("Choose a file for --html. '" + target + "' is a directory.");
        }
        final Path parent = target.toAbsolutePath().getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            throw new Args.UsageException("Create the HTML output directory '" + parent + "' or choose an existing "
                    + "one [file=" + target + "].");
        }
        if (!Files.isWritable(parent)) {
            throw new Args.UsageException("Choose an HTML output file in a writable directory [file=" + target
                    + ", directory=" + parent + "].");
        }
        if (sameFile(target, recording) || (baseline != null && sameFile(target, baseline))) {
            throw new Args.UsageException(htmlIsInput(target));
        }
        return target;
    }

    /** The usage error for {@code later}, a name for the recording {@code earlier} already names. */
    private static String sameRecording(final Path later, final Path earlier) {
        return "'" + later + "' refers to the same recording as '" + earlier + "'. Supply each recording once.";
    }

    private static String htmlIsInput(final Path file) {
        return "Choose a different HTML output file. This path is an input recording [file=" + file + "].";
    }

    private static boolean sameFile(final Path a, final Path b) {
        if (Files.exists(a) && Files.exists(b)) {
            try {
                return Files.isSameFile(a, b);
            } catch (final IOException _) {
                // Unreadable metadata: fall back to comparing the names.
            }
        }
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    /** Writes the HTML report to {@code target} unless it is {@code null}; the page is only built then. */
    private void html(final Path target, final Supplier<String> html) throws HtmlWriteException {
        if (target == null) {
            return;
        }
        try {
            Files.writeString(target, html.get(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new HtmlWriteException(target, e);
        }
        line(err, "HTML report written to " + target);
    }

    /** Distinguishes a failed report write from a failed recording read: both are I/O. */
    private static final class HtmlWriteException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;
        private final transient Path target;

        HtmlWriteException(final Path target, final IOException cause) {
            super(cause);
            this.target = target;
        }

        @Override
        public synchronized IOException getCause() {
            return (IOException) super.getCause();
        }
    }
}
