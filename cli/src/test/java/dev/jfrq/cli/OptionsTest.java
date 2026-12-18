// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.Code;
import org.commonmark.node.Heading;
import org.commonmark.node.Node;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The command × option matrix, read from the registry the parser and help are built from:
/// every cell the registry gives a command is accepted, every other option is refused, both
/// help forms list exactly the registry's options, and each command's page under
/// `docs/commands/` has the registry's options table.
class OptionsTest {

    /// The options that write a file are the ones the registry spells `FILE`, and every command that takes one
    /// reports it through `Main.writes`: a new file-writing option is either declared so, and then covered by every
    /// caller that keeps files of its own (`jfrq-live`'s cursor), or this test names it.
    @Test
    void everyOptionThatWritesAFileIsReportedByMainWrites() {
        final Set<String> writing = new LinkedHashSet<>();
        for (final Options.Command c : Options.COMMANDS) {
            for (final Options.Use u : c.all()) {
                if (u.option().writes()) {
                    writing.add(u.option().name());
                    final List<String> q = List.of(c.name(), "--" + u.option().name(), "out.file");
                    assertEquals(Map.of(u.option().name(), Path.of("out.file")), Main.writes(q.toArray(String[]::new)),
                            c.name());
                }
            }
        }
        assertEquals(Set.of("html"), writing);
    }

    @TempDir
    static Path dir;
    static Path recording;
    static Path baseline;

    @BeforeAll
    static void files() throws IOException {
        // check() parses and resolves a question without reading the recording; the baseline must exist.
        recording = Files.writeString(dir.resolve("r.jfr"), "");
        baseline = Files.writeString(dir.resolve("b.jfr"), "");
    }

    /// Every option any command takes, the common ones included.
    static Set<Options.Option> everyOption() {
        final Set<Options.Option> all = new LinkedHashSet<>();
        for (final Options.Command c : Options.COMMANDS) {
            for (final Options.Use u : c.all()) {
                all.add(u.option());
            }
        }
        return all;
    }

    /// A value of the option's syntax that the option accepts.
    static String valueFor(final Options.Option o) {
        return switch (o.valueOrNull()) {
            case "N" -> "3";
            case "D", "D|auto" -> "1s";
            case "TIME" -> "+1s";
            case "GLOB" -> "x*";
            case "PREFIX" -> "dev.jfrq";
            case "REGEX" -> "none";
            case "FILE" -> dir.resolve("out.html").toString();
            case "RECORDING" -> baseline.toString();
            default -> throw new IllegalArgumentException(o.valueOrNull());
        };
    }

    /// The question `command` with option `o` given once, and the `--thread` `stalls` requires.
    static String[] question(final Options.Command c, final Options.Option o) {
        final List<String> q = new ArrayList<>(List.of(c.name()));
        if (c == Options.STALLS && o != Options.THREAD) {
            q.addAll(List.of("--thread", "x"));
        }
        q.add("--" + o.name());
        if (!o.isFlag()) {
            q.add(valueFor(o));
        }
        return q.toArray(new String[0]);
    }

    /// A cell the registry gives a command parses and resolves; any other option is a usage error
    /// that names it, as the user sees it.
    @Test
    void everyCommandTakesExactlyTheOptionsTheRegistryGivesIt() throws IOException {
        for (final Options.Command c : Options.COMMANDS) {
            final Set<Options.Option> own = new LinkedHashSet<>();
            for (final Options.Use u : c.all()) {
                own.add(u.option());
            }
            for (final Options.Option o : everyOption()) {
                final String[] q = question(c, o);
                if (own.contains(o)) {
                    Main.check(q, recording);
                } else {
                    final MainTest.Run r = MainTest.run(withRecording(q));
                    assertEquals(2, r.status(), String.join(" ", q));
                    assertTrue(r.err().startsWith("jfrq: " + c.name() + " does not accept --" + o.name() + "."),
                            r.err());
                }
            }
        }
    }

    /// `q` with the recording after the command, as a user types it.
    static String[] withRecording(final String[] q) {
        final List<String> argv = new ArrayList<>(List.of(q));
        argv.add(1, recording.toString());
        return argv.toArray(new String[0]);
    }

    /// A 0.2.1 spelling 0.3 renamed is refused with the name that replaced it on the commands that
    /// take that name, and is an unknown option, as the new name is, on the others.
    @Test
    void aRenamedSpellingIsRefusedWithItsNewName() {
        for (final Map.Entry<String, String> moved : Options.MOVED.entrySet()) {
            for (final Options.Command c : Options.COMMANDS) {
                final List<String> q = new ArrayList<>(List.of(c.name(), recording.toString()));
                if (c == Options.STALLS) {
                    q.addAll(List.of("--thread", "x"));
                }
                q.addAll(List.of("--" + moved.getKey(), "x"));
                final MainTest.Run r = MainTest.run(q.toArray(new String[0]));
                assertEquals(2, r.status(), q.toString());
                final boolean takesClass = c.valued().contains(Options.CLASS.name());
                assertEquals(takesClass,
                        r.err().contains("Use " + moved.getValue() + " in place of --" + moved.getKey() + "."),
                        r.err());
                assertEquals(!takesClass, r.err().startsWith("jfrq: unknown option --" + moved.getKey()), r.err());
            }
        }
    }

    /// The option lines of a help text: each starts two spaces in with `--name`.
    static Set<String> optionLines(final String help) {
        final Set<String> names = new LinkedHashSet<>();
        for (final String line : help.split("\n")) {
            if (line.startsWith("  --")) {
                names.add(line.strip().split(" ")[0]);
            }
        }
        return names;
    }

    /// `jfrq <command> --help` and `jfrq help <command>` print the same text, listing that command's
    /// options and the common ones and no other; the overview lists the common options.
    @Test
    void eachCommandsHelpListsExactlyItsOptions() {
        for (final Options.Command c : Options.COMMANDS) {
            final Set<String> expected = new LinkedHashSet<>();
            for (final Options.Use u : c.all()) {
                expected.add("--" + u.option().name());
            }
            assertEquals(expected, optionLines(Options.usage(c, "test")), c.name());
            final MainTest.Run viaFlag = MainTest.run(c.name(), "--help");
            assertEquals(0, viaFlag.status());
            assertEquals(Options.usage(c, Main.VERSION), viaFlag.out());
            assertEquals(viaFlag.out(), MainTest.run("help", c.name()).out());
        }
        final Set<String> common = new LinkedHashSet<>();
        for (final Options.Use u : Options.COMMON) {
            common.add("--" + u.option().name());
        }
        assertEquals(common, optionLines(Options.usage("test")));
        // help of help is the whole help, as every other form of it.
        assertEquals(Options.usage(Main.VERSION), MainTest.run("help", "--help").out());
        assertEquals(0, MainTest.run("help", "-h").status());
        // Every line, of the whole help and of each command's, fits an 80-column terminal.
        for (final String line : Options.usage(Main.VERSION).split("\n")) {
            assertTrue(line.length() <= 80, "jfrq --help: " + line);
        }
        for (final Options.Command c : Options.COMMANDS) {
            for (final String line : Options.usage(c, Main.VERSION).split("\n")) {
                assertTrue(line.length() <= 80, c.name() + ": " + line);
            }
        }
        // The margin a timed wait is held to is stated once, in the stalls help alone.
        final String margin = "% short counts as reaching the timeout.";
        assertTrue(oneLine(Options.usage(Options.STALLS, Main.VERSION)).contains("1" + margin),
                Options.usage(Options.STALLS, Main.VERSION));
        assertFalse(oneLine(Options.usage(Main.VERSION)).contains(margin), Options.usage(Main.VERSION));
        for (final Options.Command c : Options.COMMANDS) {
            assertEquals(c == Options.STALLS, oneLine(Options.usage(c, Main.VERSION)).contains(margin), c.name());
        }
        assertEquals("jfrq " + Main.VERSION + "\n", MainTest.run("hot", "--version").out());
        assertEquals("jfrq " + Main.VERSION + "\n", MainTest.run("help", "--version").out());
        final MainTest.Run unknown = MainTest.run("help", "lock");
        assertEquals(2, unknown.status());
        assertTrue(unknown.err().contains("did you mean 'locks'?"), unknown.err());
    }

    /// `help` with its wrapping undone, every run of white space one space.
    private static String oneLine(final String help) {
        return help.replaceAll("\\s+", " ");
    }

    /// Each command's page in `docs/commands` shows the registry's options table, row for row, in its
    /// Options section, as a reader sees the page: a missing page, a missing row, an extra row and a
    /// table nothing renders all fail.
    @Test
    void eachCommandsPageHasTheRegistrysOptionsTable() throws IOException {
        // The module directory is the working directory of a Gradle test run.
        final Path pages = Path.of("").toAbsolutePath().getParent().resolve("docs").resolve("commands");
        for (final Options.Command c : Options.COMMANDS) {
            final Path page = pages.resolve(c.name() + ".md");
            assertTrue(Files.isRegularFile(page), "no page for " + c.name() + ": " + page);
            final String text = Files.readString(page, StandardCharsets.UTF_8);
            assertEquals(optionsTables(OPTIONS + table(c)), optionsTables(text),
                    page + " needs this options table, shown in its Options section, and no other row:\n" + table(c));
        }
    }

    /// The heading the command pages give their Options section; the number is the section's.
    private static final String OPTIONS = "## 3. Options\n\n";

    /// A CommonMark parser with GFM tables, the Markdown GitHub renders.
    private static final Parser MARKDOWN = Parser.builder().extensions(List.of(TablesExtension.create())).build();

    /// The options table a command's page carries, as this test expects it: a pipe inside a cell is
    /// escaped, as GFM needs it to stay in the cell.
    static String table(final Options.Command c) {
        final StringBuilder sb = new StringBuilder("| Option | What it does |\n|---|---|\n");
        for (final Options.Use u : c.all()) {
            sb.append("| `").append(cell(u.option().spelled())).append("` | ").append(cell(u.text())).append(" |\n");
        }
        return sb.toString();
    }

    private static String cell(final String text) {
        return text.replace("|", "\\|");
    }

    /// The tables a reader sees in a page's Options section (the level-2 heading `Options`, numbered
    /// or not, up to the next level-2 heading), each as its rows of cell texts. The page is parsed,
    /// not scanned, so whatever keeps a table from rendering (a comment, a fence, closed or not)
    /// keeps it from this list too.
    static List<List<List<String>>> optionsTables(final String page) {
        final List<List<List<String>>> tables = new ArrayList<>();
        boolean inOptions = false;
        for (Node n = MARKDOWN.parse(page).getFirstChild(); n != null; n = n.getNext()) {
            if (n instanceof final Heading h && h.getLevel() == 2) {
                inOptions = text(h).matches("(\\d+\\. )?Options");
            } else if (inOptions && n instanceof TableBlock) {
                final List<List<String>> rows = new ArrayList<>();
                rows(n, rows);
                tables.add(rows);
            }
        }
        return tables;
    }

    private static void rows(final Node n, final List<List<String>> rows) {
        for (Node c = n.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof TableRow) {
                final List<String> cells = new ArrayList<>();
                for (Node cell = c.getFirstChild(); cell != null; cell = cell.getNext()) {
                    cells.add(text(cell));
                }
                rows.add(cells);
            } else {
                rows(c, rows);
            }
        }
    }

    /// The text a node renders: its literal text and code spans, with the markup left out.
    private static String text(final Node n) {
        if (n instanceof final Text t) {
            return t.getLiteral();
        }
        if (n instanceof final Code c) {
            return c.getLiteral();
        }
        final StringBuilder sb = new StringBuilder();
        for (Node c = n.getFirstChild(); c != null; c = c.getNext()) {
            sb.append(text(c));
        }
        return sb.toString();
    }

    /// A table nothing renders, or one outside the Options section, is no table; a fence that only
    /// shows comment markup hides nothing after it.
    @Test
    void aHiddenOrMisplacedTableIsNoTable() {
        final String full = table(Options.IO);
        final List<List<List<String>>> shown = optionsTables(OPTIONS + full);
        assertEquals(1, shown.size());
        assertEquals(Options.IO.all().size() + 1, shown.getFirst().size());
        assertEquals(shown, optionsTables("# io\n\n" + OPTIONS + full + "\n## 4. More\n"));
        assertEquals(shown, optionsTables("# io\n\n## Options\n\n" + full));
        assertEquals(shown, optionsTables(OPTIONS + "```\n<!--\n```\n\n" + full));
        assertEquals(List.of(), optionsTables(OPTIONS + "<!--\n" + full + "\n-->\n"));
        assertEquals(List.of(), optionsTables(OPTIONS + "<!--\n" + full));
        assertEquals(List.of(), optionsTables(OPTIONS + "```\n" + full + "```\n"));
        assertEquals(List.of(), optionsTables(OPTIONS + "```\n" + full));
        assertEquals(List.of(), optionsTables(OPTIONS + "none\n\n## 4. More\n\n" + full));
        assertEquals(List.of(), optionsTables("# io\n\n" + full));
    }

    /// The table a page carries is the whole rendered table, so a missing row and an extra row both
    /// differ, whatever form the extra row takes.
    @Test
    void aPageWithARowMissingOrAddedDoesNotPass() {
        final String full = table(Options.LOCKS);
        final List<List<List<String>>> expected = optionsTables(OPTIONS + full);
        final String min = full.lines().filter(l -> l.startsWith("| `--min")).findFirst().orElseThrow() + "\n";
        assertEquals(expected, optionsTables(OPTIONS + full + "\nmore text\n"));
        assertNotEquals(expected, optionsTables(OPTIONS + full.replace(min, "")));
        assertNotEquals(expected, optionsTables(OPTIONS + full + "| `--invented` | nothing |\n"));
        assertNotEquals(expected, optionsTables(OPTIONS + full + " | `--invented` | nothing |\n"));
        assertNotEquals(expected, optionsTables(OPTIONS + full + "`--invented` | nothing\n"));
        assertNotEquals(expected, optionsTables(OPTIONS + full + "\n" + full));
    }
}
