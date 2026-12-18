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

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The command × option matrix, read from the registry the parser and help are built from:
/// every cell the registry gives a command is accepted, every other option is refused, both
/// help forms list exactly the registry's options, and each command's page under
/// `docs/commands/` has the registry's options table.
class OptionsTest {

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
            case "F" -> baseline.toString();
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
                    assertTrue(r.err().startsWith("jfrq: unknown option --" + o.name()), r.err());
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
                assertEquals(takesClass, r.err().contains("--" + moved.getKey() + " is now " + moved.getValue()),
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
    /// options and the common ones and no other; the whole help lists every option.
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
        final Set<String> all = optionLines(Options.usage("test"));
        for (final Options.Option o : everyOption()) {
            assertTrue(all.contains("--" + o.name()), o.name());
        }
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
        assertEquals("jfrq " + Main.VERSION + "\n", MainTest.run("hot", "--version").out());
        assertEquals("jfrq " + Main.VERSION + "\n", MainTest.run("help", "--version").out());
        final MainTest.Run unknown = MainTest.run("help", "lock");
        assertEquals(2, unknown.status());
        assertTrue(unknown.err().contains("did you mean 'locks'?"), unknown.err());
    }

    /// Each command's page in `docs/commands` carries the registry's options table, row for row: a
    /// missing page, a missing row and an extra row all fail.
    @Test
    void eachCommandsPageHasTheRegistrysOptionsTable() throws IOException {
        // The module directory is the working directory of a Gradle test run.
        final Path pages = Path.of("").toAbsolutePath().getParent().resolve("docs").resolve("commands");
        for (final Options.Command c : Options.COMMANDS) {
            final Path page = pages.resolve(c.name() + ".md");
            assertTrue(Files.isRegularFile(page), "no page for " + c.name() + ": " + page);
            final String text = Files.readString(page, StandardCharsets.UTF_8).replace("\r\n", "\n");
            assertEquals(table(c), optionsTable(text), page + " needs this options table, as it is, and no other row");
        }
    }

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

    /// The options table of a page: from its header row to the first line that is not a table row.
    /// A line GFM renders in the table, indented, without its outer pipes or without any pipe, is
    /// kept, so the comparison sees it: the table ends where GFM ends it, at a blank line or a line
    /// that starts another block (a heading, a quote, a fence, a list item).
    static String optionsTable(final String page) {
        final int start = page.indexOf("| Option | What it does |\n");
        if (start < 0) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        for (final String line : page.substring(start).split("\n", -1)) {
            if (line.isBlank() || line.strip().matches("(#|>|```|~~~|[-*+] |\\d+[.)] ).*")) {
                break;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    /// The table a page carries is the bounded block, so a missing row and an extra row both differ.
    @Test
    void aPageWithARowMissingOrAddedDoesNotPass() {
        final String full = table(Options.LOCKS);
        final String min = full.lines().filter(l -> l.startsWith("| `--min")).findFirst().orElseThrow() + "\n";
        assertEquals(full, optionsTable("# locks\n\n" + full + "\nmore text\n"));
        assertFalse(full.equals(optionsTable(full.replace(min, ""))));
        assertFalse(full.equals(optionsTable(full + "| `--invented` | nothing |\n")));
        assertFalse(full.equals(optionsTable(full + " | `--invented` | nothing |\n")));
        assertFalse(full.equals(optionsTable(full + "`--invented` | nothing\n")));
        assertFalse(full.equals(optionsTable(full + "--invented\n")));
        assertEquals(full, optionsTable(full + "## Examples | more\n"));
    }
}
