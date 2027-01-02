// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import dev.jfrq.core.report.JsonParser;

/**
 * The installed tools, run the way a user runs them: the {@code bin/} launchers of
 * {@code jfrq} and {@code jfrq-live} in the one distribution {@code live/} builds, on recordings of
 * {@code ci/Workload.java}. The unit tests call {@code Main} in-process; this is what they cannot
 * see: the start scripts, the JVM options they pass, attaching to another JVM, and files written and
 * read back.
 *
 * <pre>
 *   java -cp core/build/libs/core-VERSION-test-fixtures.jar ci/Smoke.java live
 *   java -cp ... ci/Smoke.java offline recording.jfr
 *   java -cp ... ci/Smoke.java chunks recording.jfr...
 * </pre>
 *
 * {@code live} starts the workload under this JVM's {@code java} with NMT on, starts a
 * recording in it with {@code jfrq-live}, saves it twice with a question each time, and asks
 * every command of the two snapshots. {@code offline} asks every command of a recording made
 * elsewhere, such as by an older JDK. {@code chunks} checks that {@code jfrq info} finds every
 * chunk of recordings made elsewhere, as {@code jfr summary} counts them. Exits 1 with every
 * failed check listed.
 */
public final class Smoke {

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final Path JFRQ = launcher("jfrq");
    private static final Path LIVE = launcher("jfrq-live");
    private static final Path OUT = ROOT.resolve("build").resolve("smoke");
    private static final List<String> FAILED = new ArrayList<>();

    public static void main(final String[] args) throws Exception {
        Files.createDirectories(OUT);
        switch (args.length > 0 ? args[0] : "") {
            case "live" -> live();
            case "offline" -> offline(Path.of(args[1]).toAbsolutePath(), args.length > 2 && args[2].equals("--jdk21"));
            case "chunks" -> chunks(List.of(args).subList(1, args.length));
            default -> throw new IllegalArgumentException(
                    "usage: Smoke live | offline FILE [--jdk21] | chunks FILE...");
        }
        if (!FAILED.isEmpty()) {
            System.out.println("\n" + FAILED.size() + " check(s) failed:");
            for (final String f : FAILED) {
                System.out.println("  - " + f);
            }
            System.exit(1);
        }
        System.out.println("\nall checks passed");
    }

    private static void live() throws Exception {
        final Run version = run(JFRQ, "--version");
        expect(version, 0);
        check(version.out().startsWith("jfrq "), "jfrq --version prints its name: " + version.out());

        final Path java = Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java");
        final Process workload = new ProcessBuilder(java.toString(), "-XX:NativeMemoryTracking=summary",
                ROOT.resolve("ci").resolve("Workload.java").toString(), "120")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            awaitReady(workload);
            final String pid = Long.toString(workload.pid());
            final Path state = Files.createDirectories(OUT.resolve("state"));
            final Path a = OUT.resolve("a.jfr");
            final Path b = OUT.resolve("b.jfr");

            final Run start = run(LIVE, pid, "start");
            expect(start, 0);
            check(start.out().contains("RUNNING"), "jfrq-live start shows the recording running");
            // Two ThreadCPULoad periods (10 s in the profile settings) and a dozen bursts.
            Thread.sleep(25_000);

            final Run full = run(LIVE, pid, "full", "--state", state.toString(), "--out", a.toString(), "--",
                    "info", "--thread", "worker-*");
            expect(full, 0);
            check(full.out().contains("STARTS OF worker-*"), "full -- info --thread lists the starts");
            check(full.out().contains("CREATED BY"), "full -- info --thread lists the creators");
            check(Files.size(a) > 0, "the full snapshot is written");
            Thread.sleep(12_000);

            final Run delta = run(LIVE, pid, "delta", "--state", state.toString(), "--out", b.toString(), "--",
                    "locks");
            expect(delta, 0);
            check(delta.out().contains("LOCKS BY TOTAL WAIT"), "delta -- locks prints the lock table");
            check(delta.out().contains("java.lang.Object@"), "the housekeeper's lock is in the delta");

            final Run compared = run(JFRQ, "health", a.toString(), b.toString(), "--json");
            expect(compared, 0);
            final List<Object> reports = list(json(compared, "health a b --json"), "reports");
            check(reports.size() == 2, "health of two recordings has two reports: " + reports.size());
            if (!reports.isEmpty()) {
                final Map<String, Object> first = map(reports.getFirst());
                check(number(map(first.get("threadCpu")), "readings") > 0, "the full snapshot has thread CPU readings");
                check(!list(first, "nativeMemory").isEmpty(), "NMT was on: native memory is reported");
            }
            // UTF-8 on every OS: the arrow of a range survives the launcher, also on Windows.
            final Run text = run(JFRQ, "health", a.toString(), b.toString());
            expect(text, 0);
            check(text.out().contains(" \u2192 "),
                    "health of two recordings prints its ranges with an arrow, in UTF-8");
            final Path html = OUT.resolve("health.html");
            expect(run(JFRQ, "health", a.toString(), b.toString(), "--html", html.toString()), 0);
            check(Files.exists(html) && Files.readString(html).contains("</html>"), "the HTML comparison is written");

            final Run stop = run(LIVE, pid, "stop");
            expect(stop, 0);

            commands(a, "a.jfr");
            // Mistakes a user makes: the exit status says which kind.
            expect(run(JFRQ, "info", OUT.resolve("missing.jfr").toString()), 1);
            expect(run(JFRQ, "health", a.toString(), a.toString()), 2);
            // Options 0.3 renamed or changed: the new forms answer, the old ones name the new.
            expect(run(JFRQ, "info", "--top", "3", a.toString()), 0);
            final Run monitor = run(JFRQ, "waits", a.toString(), "--monitor", "*");
            expect(monitor, 2);
            check(monitor.err().contains("Use --class GLOB in place of --monitor"), "waits --monitor names --class");
            final Run lock = run(JFRQ, "locks", a.toString(), "--lock", "*");
            expect(lock, 2);
            check(lock.err().contains("Use --class GLOB in place of --lock"), "locks --lock names --class");
            final Run sites = run(JFRQ, "alloc", a.toString(), "--sites");
            expect(sites, 2);
            check(sites.err().contains("Give a site limit, for example --sites 4"),
                    "alloc --sites without a number says why");
            final Run help = run(JFRQ, "help", "locks");
            expect(help, 0);
            check(help.out().contains("--class GLOB") && !help.out().contains("--gap"), "help locks is locks' alone");
            // --from/--to: a window inside the file answers and says so; one outside it is a usage error.
            final Run window = run(JFRQ, "health", a.toString(), "--from", "+1s", "--to", "-1s");
            expect(window, 0);
            check(window.out().contains("\nWindow     +1.000s "), "health --from names its window");
            expect(run(JFRQ, "io", a.toString(), "--from", "+1s", "--to", "-1s"), 0);
            final Path ioHtml = OUT.resolve("io.html");
            expect(run(JFRQ, "io", a.toString(), "--html", ioHtml.toString()), 0);
            check(Files.exists(ioHtml) && Files.readString(ioHtml).contains("</html>"), "io's HTML report is written");
            expect(run(JFRQ, "io", "--help"), 0);
            // waits' object filter is not io's: an operation has no class.
            expect(run(JFRQ, "io", a.toString(), "--class", "x"), 2);
            final Run outside = run(JFRQ, "locks", a.toString(), "--from", "+10h");
            expect(outside, 2);
            check(outside.err().contains("do not overlap this recording"), "a window outside the recording says so");
        } finally {
            workload.destroy();
            if (!workload.waitFor(20, TimeUnit.SECONDS)) {
                workload.destroyForcibly();
            }
        }
    }

    private static void offline(final Path recording, final boolean jdk21) throws Exception {
        commands(recording, recording.getFileName().toString());
        final Run health = run(JFRQ, "health", recording.toString());
        expect(health, 0);
        if (jdk21) {
            // JDK 21's profile settings leave jdk.JavaExceptionThrow off; health names the setting.
            check(health.out().contains("jdk.JavaExceptionThrow#enabled=true"), "health names the setting that "
                    + "records throwables, which JDK 21's profile leaves off");
        }
        final Map<String, Object> info = json(run(JFRQ, "info", recording.toString(), "--json"), "info --json");
        check(number(map(info.get("threadCpu")), "readings") > 0, "the recording has thread CPU readings");
    }

    /**
     * Each recording's chunk count as {@code jfrq info} prints it, against the count the JDK's own
     * {@code jfr summary} prints, and no warning: a whole chunk the scan took for damage shows here.
     */
    private static void chunks(final List<String> recordings) throws Exception {
        final Path jfr = Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "jfr.exe" : "jfr");
        for (final String recording : recordings) {
            final Run summary = run(jfr, "summary", recording);
            final Run info = run(JFRQ, "info", recording);
            expect(summary, 0);
            expect(info, 0);
            final String expected = field(summary.out(), "Chunks:");
            final String actual = field(info.out(), "Chunks ");
            check(expected.equals(actual), recording + ": jfrq info counts " + actual + " chunk(s), jfr summary "
                    + expected);
            check(!(info.out() + info.err()).contains("WARNING"), recording + ": jfrq info warns\n" + tail(info.out()));
            check(!actual.matches("[01]"), recording + ": " + actual + " chunk(s): a rotated recording has at least 2");
            System.out.println(recording + ": " + actual + " chunk(s), as jfr summary counts");
        }
    }

    /** The rest of the first line that starts with {@code name} once stripped, or "none". */
    private static String field(final String out, final String name) {
        for (final String line : out.split("\n")) {
            if (line.strip().startsWith(name)) {
                return line.strip().substring(name.length()).strip();
            }
        }
        return "none";
    }

    /** Every command on one recording, and each filter once, text and JSON, each answering with exit status 0. */
    private static void commands(final Path recording, final String name) throws Exception {
        final String file = recording.toString();
        for (final String[] question : new String[][] {
                {"info", file}, {"info", file, "--thread", "event-loop-*"}, {"health", file}, {"locks", file},
                {"locks", file, "--by-site"}, {"alloc", file}, {"alloc", file, "--sites", "2"},
                {"stalls", file, "--thread", "event-loop-*"}, {"hot", file, "--thread", "worker-*"},
                {"hot", file, "--lines"}, {"alloc", file, "--class", "byte[]"}, {"waits", file, "--min", "10ms"},
                {"procs", file, "--sites", "2"}, {"locks", file, "--app", "Workload", "--sites", "2"},
                {"locks", file, "--lines"}, {"health", file, "--app", "Workload", "--lines"},
                {"io", file}, {"io", file, "--thread", "worker-*", "--min", "1ms"},
                {"io", file, "--app", "Workload", "--lines", "--sites", "2", "--top", "3", "--timing"},
                {"health", file, "--throwable", "java.*", "--sites", "2"},
                {"waits", file, "--bucket", "1s"}, {"locks", file, "--bucket", "auto"},
                {"stalls", file, "--thread", "event-loop-*", "--bucket", "500ms"}, {"hot", file},
                {"hot", file, "--native"},
                {"timeline", file}, {"timeline", file, "--bucket", "1s"}, {"timeline", file, "--thread", "worker-*"},
                {"timeline", file, "--from", "+1s", "--to", "-1s"}}) {
            final Run text = run(JFRQ, question);
            expect(text, 0);
            final String[] withJson = new String[question.length + 1];
            System.arraycopy(question, 0, withJson, 0, question.length);
            withJson[question.length] = "--json";
            final Map<String, Object> doc = json(run(JFRQ, withJson), String.join(" ", question) + " --json");
            check(question[0].equals(doc.get("command")), name + ": " + question[0] + " --json names its command");
        }
        final Run paths = run(JFRQ, "health", file, "--throwable", "java.*", "--sites", "2");
        check(paths.out().contains("CREATING PATHS (java.*"), name + ": health --throwable lists the creating paths");
        final Run stalls = run(JFRQ, "stalls", file, "--thread", "event-loop-*");
        check(stalls.out().contains("Threads    2 matched"), name + ": stalls finds both event loops");
        final Run locks = run(JFRQ, "locks", file);
        check(locks.out().contains("housekeeper"), name + ": locks names the housekeeper as the holder");
        final Run sites = run(JFRQ, "locks", file, "--app", "Workload", "--sites", "2");
        check(sites.out().contains("sites: Workload"), name + ": locks --app names the workload's waiting sites");
        final Run waits = run(JFRQ, "waits", file, "--bucket", "1s");
        check(waits.out().contains("TIMELINE (wait time per 1.00 s from the window's start, UTC)"),
                name + ": waits --bucket 1s prints its timeline");
        final Map<String, Object> hot = json(run(JFRQ, "hot", file, "--json"), "hot --json");
        check(!list(hot, "families").isEmpty() && map(list(hot, "families").getFirst()).containsKey("series"),
                name + ": hot --json gives each family its series");
        final Map<String, Object> inNative = json(run(JFRQ, "hot", file, "--native", "--json"), "hot --native --json");
        check("jdk.NativeMethodSample".equals(inNative.get("event")),
                name + ": hot --native counts jdk.NativeMethodSample");
        final Run timeline = run(JFRQ, "timeline", file, "--bucket", "1s");
        check(timeline.out().contains("TIMELINE (per 1.00 s from the window's start, UTC)")
                && timeline.out().contains("\n  Total "), name + ": timeline --bucket 1s prints its rows and totals");
        final Path html = OUT.resolve(name + "-timeline.html");
        expect(run(JFRQ, "timeline", file, "--html", html.toString()), 0);
        check(Files.readString(html, StandardCharsets.UTF_8).contains("<svg"), name + ": timeline --html draws charts");
        final Run timing = run(JFRQ, "timeline", file, "--timing");
        check(timing.status() == 0 && timing.err().contains("timing: "), name + ": timeline --timing prints phases");
        final Run help = run(JFRQ, "timeline", "--help");
        check(help.status() == 0 && help.out().contains("--bucket"), name + ": timeline --help lists its options");
        expect(run(JFRQ, "timeline", file, "--class", "x"), 2);
    }

    // ---------------------------------------------------------------------------- plumbing

    private record Run(String command, int status, String out, String err) {
    }

    private static Run run(final Path tool, final String... args) throws IOException, InterruptedException {
        final List<String> command = new ArrayList<>();
        command.add(tool.toString());
        command.addAll(List.of(args));
        final Path out = Files.createTempFile(OUT, "out", ".txt");
        final Path err = Files.createTempFile(OUT, "err", ".txt");
        final Process p = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile()).start();
        if (!p.waitFor(180, TimeUnit.SECONDS)) {
            FAILED.add(String.join(" ", command) + ": no answer in 180 s");
            p.destroyForcibly().waitFor();
        }
        final Run r = new Run(String.join(" ", command), p.exitValue(), Files.readString(out, StandardCharsets.UTF_8),
                Files.readString(err, StandardCharsets.UTF_8));
        System.out.println("$ " + r.command() + "  -> " + r.status());
        return r;
    }

    private static void expect(final Run r, final int status) {
        if (r.status() != status) {
            FAILED.add(r.command() + ": exit " + r.status() + ", expected " + status + "\n" + tail(r.out())
                    + tail(r.err()));
        }
    }

    private static void check(final boolean ok, final String what) {
        if (!ok) {
            FAILED.add(what);
        }
    }

    private static Map<String, Object> json(final Run r, final String what) {
        expect(r, 0);
        try {
            return JsonParser.object(r.out());
        } catch (final RuntimeException e) {
            FAILED.add(what + ": not one JSON document: " + e.getMessage());
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(final Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(final Map<String, Object> doc, final String key) {
        return doc.get(key) instanceof List<?> l ? (List<Object>) l : List.of();
    }

    private static long number(final Map<String, Object> doc, final String key) {
        return doc.get(key) instanceof Number n ? n.longValue() : -1;
    }

    private static void awaitReady(final Process workload) throws IOException {
        final BufferedReader lines = new BufferedReader(new InputStreamReader(workload.getInputStream(),
                StandardCharsets.UTF_8));
        final String first = lines.readLine();
        if (!"ready".equals(first)) {
            throw new IllegalStateException("the workload did not start: " + first);
        }
    }

    private static String tail(final String s) {
        return s.isEmpty() ? "" : "    " + s.substring(Math.max(0, s.length() - 2_000)).replace("\n", "\n    ") + "\n";
    }

    private static Path launcher(final String name) {
        return ROOT.resolve("live").resolve("build").resolve("install").resolve("jfrq").resolve("bin")
                .resolve(WINDOWS ? name + ".bat" : name);
    }

    private Smoke() {
    }
}
