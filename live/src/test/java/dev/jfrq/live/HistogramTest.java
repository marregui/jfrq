// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.live;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Class histograms in the format `jcmd GC.class_histogram` prints, and the growth across them. The fixtures are
/// rows of two histograms of a Swing application taken an hour apart, cut to a few classes, with the module left off
/// the longest rows, and filled in by hand where a test needs a shape the real rows do not have.
class HistogramTest {

    private static final String START = """
            23059:
             num     #instances         #bytes  class name (module)
            -------------------------------------------------------
               1:         78239       23957512  [B (java.base@25)
               6:          5639        1010928  [I (java.base@25)
               3:         75790        1818960  java.lang.String (java.base@25)
             812:    698   33504  javax.swing.text.AbstractDocument$DefaultDocumentEventUndoableWrapper
            4875:             1             16  tools.jackson.databind.util.RecordUtil$$Lambda/0x00003000010b7a40
            Total        160365       26820920
            """;

    private static final String MIDDLE = """
             num     #instances         #bytes  class name (module)
            -------------------------------------------------------
               1:         85000       28000000  [B (java.base@25)
               6:          5400         600000  [I (java.base@25)
               3:         80000        1920000  java.lang.String (java.base@25)
             812:   2000   96000  javax.swing.text.AbstractDocument$DefaultDocumentEventUndoableWrapper
             900:             3             72  dev.marregui.comando.Undo$Record
            Total        172403       30616072
            """;

    private static final String END = """
            23059:
             num     #instances         #bytes  class name (module)
            -------------------------------------------------------
               1:         91408       31721472  [B (java.base@25)
               6:          5180         211456  [I (java.base@25)
               3:         88996        2135904  java.lang.String (java.base@25)
             812:   3390  162720  javax.swing.text.AbstractDocument$DefaultDocumentEventUndoableWrapper
             900:             3             72  dev.marregui.comando.Undo$Record
            Total        188977       34231624
            """;

    @TempDir
    Path dir;

    /// The rows are read with or without a module; the pid line, the header and the total are not rows.
    @Test
    void parsesTheRowsAndNothingElse() throws IOException {
        final Histogram h = Histogram.parse(START, "START");
        assertEquals(5, h.classes().size());
        assertEquals(78239, h.instances("[B"));
        assertEquals(23957512, h.bytes("[B"));
        assertEquals(1, h.instances("tools.jackson.databind.util.RecordUtil$$Lambda/0x00003000010b7a40"));
        assertEquals(0, h.instances("Total"));
        assertEquals(0, h.bytes("absent"));
    }

    /// A histogram saved with Windows line endings reads as the same histogram saved with `\n`.
    @Test
    void windowsLineEndingsReadTheSame() throws IOException {
        final Histogram crlf = Histogram.read(Files.writeString(dir.resolve("crlf.txt"), START.replace("\n", "\r\n"),
                StandardCharsets.UTF_8));
        final Histogram lf = Histogram.parse(START, "START");
        assertEquals(lf.classes().keySet(), crlf.classes().keySet());
        assertEquals(78239, crlf.instances("[B"));
        assertEquals(1010928, crlf.bytes("[I"));
    }

    /// A histogram saved as UTF-16 (PowerShell 5.1's `>`) is refused with the file's name and the likely cause.
    @Test
    void aUtf16HistogramIsNamedWithItsLikelyCause() throws IOException {
        final Path utf16 = Files.writeString(dir.resolve("utf16.txt"), "\uFEFF" + START, StandardCharsets.UTF_16LE);
        final IOException e = assertThrows(IOException.class, () -> Histogram.read(utf16));
        assertTrue(e.getMessage().startsWith(utf16 + " is not UTF-8 text: likely UTF-16"), e.getMessage());
    }

    /// UTF-16 is named only when a byte-order mark or a zero byte shows it: UTF-16 without a
    /// mark is still found, and a stray Latin-1 byte is reported by its offset instead.
    @Test
    void aFileThatIsNotUtf8IsCalledUtf16OnlyWhenItLooksLikeIt() throws IOException {
        final Path bare = Files.writeString(dir.resolve("bare16.txt"), START, StandardCharsets.UTF_16LE);
        final IOException e16 = assertThrows(IOException.class, () -> Histogram.read(bare));
        assertTrue(e16.getMessage().contains("likely UTF-16"), e16.getMessage());
        final Path latin = Files.writeString(dir.resolve("latin1.txt"), START + "caf\u00e9\n",
                StandardCharsets.ISO_8859_1);
        final IOException e1 = assertThrows(IOException.class, () -> Histogram.read(latin));
        final int offset = START.length() + 3;
        assertEquals(latin + " is not UTF-8 text: the first bad byte is at offset " + offset + " (0xe9); save it as "
                + "UTF-8", e1.getMessage());
    }

    /// The tables print class names as every other jfrq table does, `int[]` for `[I`, `Object[]` for `[L...;`.
    @Test
    void theTablePrintsClassNamesPretty() throws IOException {
        final Histogram start = Histogram.parse("""
                   1:   10   100  [I (java.base@25)
                   2:   10   100  [Ljava.lang.Object; (java.base@25)
                """, "inline");
        final Histogram end = Histogram.parse("""
                   1:   20   200  [I (java.base@25)
                   2:   20   200  [Ljava.lang.Object; (java.base@25)
                """, "inline");
        final String table = Histogram.table(List.of("s", "e"), List.of(start, end), 5);
        assertTrue(table.contains("  int[]\n"), table);
        assertTrue(table.contains("  java.lang.Object[]\n"), table);
        assertFalse(table.contains("[I"), table);
        assertFalse(table.contains("[Ljava"), table);
    }

    /// Two rows of one name, a class loaded by two loaders, count as one class.
    @Test
    void twoRowsOfOneNameAreAddedTogether() throws IOException {
        final Histogram h = Histogram.parse("""
                   1:   10   100  a.B
                   2:    5    50  a.B
                """, "inline");
        assertEquals(15, h.instances("a.B"));
        assertEquals(150, h.bytes("a.B"));
    }

    /// A numbered row cut short (a histogram copied in part, a file written while it was cut off) is a failure that
    /// names the file and the line, not a class silently absent, which growth would count as 0.
    @Test
    void aNumberedRowThatDoesNotParseIsAFailure() throws IOException {
        final Path a = Files.writeString(dir.resolve("a.txt"), START, StandardCharsets.UTF_8);
        final Path cut = Files.writeString(dir.resolve("cut.txt"), END.replace(
                "   3:         88996        2135904  java.lang.String (java.base@25)", "  2:  11 110"),
                StandardCharsets.UTF_8);
        final LiveTest.Run bad = LiveTest.run("growth", a.toString(), cut.toString());
        assertEquals(1, bad.status(), bad.err());
        assertTrue(bad.err().contains(cut + " line 6: not a histogram row"), bad.err());
        assertTrue(bad.err().contains("2:  11 110"), bad.err());
        assertEquals("", bad.out());
    }

    /// Two rows of one class whose instances, or whose bytes, add up past a `long` are a failure that names the
    /// class, never a count that wrapped to a negative one.
    @Test
    void rowsOfOneClassAddingUpPast64BitsAreAFailure() throws IOException {
        final Path a = Files.writeString(dir.resolve("a.txt"), START, StandardCharsets.UTF_8);
        final Path wraps = Files.writeString(dir.resolve("wraps.txt"), """
                   1:   9223372036854775807   100  a.B
                   2:                     1    50  a.B
                """, StandardCharsets.UTF_8);
        final LiveTest.Run bad = LiveTest.run("growth", a.toString(), wraps.toString());
        assertEquals(1, bad.status(), bad.err());
        assertTrue(bad.err().contains(wraps + " line 2: the rows of a.B add up past 64 bits"), bad.err());
        assertEquals("", bad.out());
        final Path bytes = Files.writeString(dir.resolve("bytes.txt"), """
                   1:   1   9223372036854775807  a.B
                   2:   1                     1  a.B
                """, StandardCharsets.UTF_8);
        final LiveTest.Run badBytes = LiveTest.run("growth", a.toString(), bytes.toString());
        assertEquals(1, badBytes.status(), badBytes.err());
        assertTrue(badBytes.err().contains(bytes + " line 2: the rows of a.B add up past 64 bits"), badBytes.err());
        assertEquals("", badBytes.out());
    }

    /// After a row, a line cut down to its number is a row cut short, a failure that names the file and the line.
    @Test
    void aBareNumberAfterARowIsAFailure() throws IOException {
        final Path a = Files.writeString(dir.resolve("a.txt"), START, StandardCharsets.UTF_8);
        final Path bare = Files.writeString(dir.resolve("bare.txt"), """
                   1:   11   110  a.B
                   2:
                """, StandardCharsets.UTF_8);
        final LiveTest.Run bad = LiveTest.run("growth", a.toString(), bare.toString());
        assertEquals(1, bad.status(), bad.err());
        assertTrue(bad.err().startsWith("jfrq-live: " + bare + " line 2: not a histogram row (num: #instances "
                + "#bytes class name): 2:\n"), bad.err());
        assertEquals("", bad.out());
    }

    /// A file cut off mid-row, its last line only the row's number with no colon and no line end, is a row cut
    /// short too, not a line to skip.
    @Test
    void aNumberAloneAtTheEndOfTheFileIsAFailure() throws IOException {
        final Path a = Files.writeString(dir.resolve("a.txt"), START, StandardCharsets.UTF_8);
        final Path cut = Files.writeString(dir.resolve("cut.txt"), "   1:   11   110  a.B\n  2",
                StandardCharsets.UTF_8);
        final LiveTest.Run bad = LiveTest.run("growth", a.toString(), cut.toString());
        assertEquals(1, bad.status(), bad.err());
        assertTrue(bad.err().startsWith("jfrq-live: " + cut + " line 2: not a histogram row (num: #instances "
                + "#bytes class name): 2\n"), bad.err());
        assertEquals("", bad.out());
    }

    /// The pid line `jcmd` prints before the rows is a number alone too, and is skipped there.
    @Test
    void aBareNumberBeforeTheRowsIsThePidLine() throws IOException {
        final Histogram h = Histogram.parse("""
                23059:
                   1:   11   110  a.B
                """, "PID");
        assertEquals(1, h.classes().size());
        assertEquals(110, h.bytes("a.B"));
    }

    /// A bare number is the pid line only on the first line that is not blank. After the header, or after the pid
    /// line, it is a first row cut down to its number, a failure that names the file and the line.
    @Test
    void aBareNumberAfterTheFirstLineIsAFailure() throws IOException {
        final Path a = Files.writeString(dir.resolve("a.txt"), START, StandardCharsets.UTF_8);
        final Path cut = Files.writeString(dir.resolve("cut.txt"), """

                23059:
                 num     #instances         #bytes  class name (module)
                -------------------------------------------------------
                   1:
                   2:   20   200  a.C
                """, StandardCharsets.UTF_8);
        final LiveTest.Run bad = LiveTest.run("growth", a.toString(), cut.toString());
        assertEquals(1, bad.status(), bad.err());
        assertTrue(bad.err().startsWith("jfrq-live: " + cut + " line 5: not a histogram row (num: #instances "
                + "#bytes class name): 1:\n"), bad.err());
        assertEquals("", bad.out());
        final Path twice = Files.writeString(dir.resolve("twice.txt"), """
                23059:
                4242:
                   1:   20   200  a.B
                """, StandardCharsets.UTF_8);
        final LiveTest.Run second = LiveTest.run("growth", a.toString(), twice.toString());
        assertEquals(1, second.status(), second.err());
        assertTrue(second.err().startsWith("jfrq-live: " + twice + " line 2: not a histogram row"), second.err());
    }

    /// A file that starts with a UTF-8 byte-order mark and then a row reads that row: the mark is not part of it.
    @Test
    void aByteOrderMarkBeforeTheFirstRowIsNotPartOfIt() throws IOException {
        final Path bom = Files.writeString(dir.resolve("bom.txt"), "\uFEFF" + """
                   1:   20   200  a.B
                   2:   20   200  a.C
                """, StandardCharsets.UTF_8);
        final Histogram h = Histogram.read(bom);
        assertEquals(2, h.classes().size());
        assertEquals(20, h.instances("a.B"));
        assertEquals(200, h.bytes("a.B"));
    }

    /// A grower grew in instances and bytes at every step; a class that shrank once, or held still once, is not one.
    @Test
    void growersGrewAtEveryStep() throws IOException {
        final List<Histogram.Grower> growers = Histogram.growers(threeSteps());
        // [I shrank; Undo$Record held still from the middle to the end; the lambda left.
        assertEquals(List.of("[B", "java.lang.String",
                "javax.swing.text.AbstractDocument$DefaultDocumentEventUndoableWrapper"),
                growers.stream().map(Histogram.Grower::name).toList());
        assertArrayEquals(new long[] {698, 2000, 3390}, growers.get(2).instances());
        assertArrayEquals(new long[] {33504, 96000, 162720}, growers.get(2).bytes());
    }

    /// A class absent from the first histogram counts as 0 there, so a class that appeared and kept growing is a
    /// grower.
    @Test
    void anAbsentClassCountsAsZero() throws IOException {
        final List<Histogram.Grower> growers = Histogram.growers(
                List.of(Histogram.parse(START, "START"), Histogram.parse(MIDDLE, "MIDDLE")));
        assertTrue(growers.stream().anyMatch(g -> g.name().equals("dev.marregui.comando.Undo$Record")));
        assertThrows(IllegalArgumentException.class, () -> Histogram.growers(List.of(Histogram.parse(START, "START"))));
    }

    /// The table names the files in order, ranks growers by bytes and lists each one's counts per file.
    @Test
    void theTableListsEachGrowersCountsPerFile() throws IOException {
        final String table = Histogram.table(List.of("start.txt", "middle.txt", "end.txt"),
                threeSteps(), 2);
        assertTrue(table.contains("   1  start.txt\n   2  middle.txt\n   3  end.txt\n"), table);
        assertTrue(table.contains("Growers    3 of 6 classes grew in instances and bytes from each histogram to "
                + "the next (top 2 by bytes)"), table);
        assertTrue(table.contains("instances 78,239 -> 85,000 -> 91,408"), table);
        assertTrue(table.contains("instances 75,790 -> 80,000 -> 88,996"), table);
        assertFalse(table.contains("DefaultDocumentEventUndoableWrapper"), table);
        assertTrue(table.contains("\n  (1 more class, --top to list them)\n"), table);
        assertTrue(table.indexOf("byte[]") < table.indexOf("java.lang.String"), table);
        // [I shrank and Undo$Record held still: nothing grew in bytes alone at every step.
        assertTrue(table.contains("Bytes only 0 of 6 classes\n"), table);
    }

    /// Arrays that grew in bytes at every step while their number fell are listed in a table of their own: `int[]`
    /// and `long[]` between the two histograms an hour apart (the real rows), next to `byte[]`, which grew in both.
    @Test
    void bytesThatGrewWhileInstancesDidNotHaveTheirOwnTable() throws IOException {
        final Histogram start = Histogram.parse("""
                   1:         78239       23957512  [B (java.base@25)
                   6:          5639        1010928  [I (java.base@25)
                  17:           889         181752  [J (java.base@25)
                """, "inline");
        final Histogram end = Histogram.parse("""
                   1:         91408       31721472  [B (java.base@25)
                   5:          5180        1810640  [I (java.base@25)
                  18:           686         222992  [J (java.base@25)
                """, "inline");
        assertEquals(List.of("[B"), Histogram.growers(List.of(start, end)).stream().map(Histogram.Grower::name)
                .toList());
        assertEquals(List.of("[I", "[J"), Histogram.bytesOnly(List.of(start, end)).stream()
                .map(Histogram.Grower::name).toList());
        final String table = Histogram.table(List.of("start", "end"), List.of(start, end), 15);
        final int heading = table.indexOf("BYTES GREW AT EVERY STEP (instances did not)");
        assertTrue(heading > table.indexOf("  byte[]"), table);
        assertTrue(table.indexOf("int[]", heading) > heading, table);
        assertTrue(table.contains("Bytes only 2 of 3 classes"), table);
        assertTrue(table.contains("instances 5,639 -> 5,180"), table);
        assertTrue(table.contains("bytes     1.01 MB -> 1.81 MB"), table);
    }

    /// `jfrq-live growth` reads the files; fewer than two is a usage error, a file with no rows a failure.
    @Test
    void theGrowthCommand() throws IOException {
        final Path a = Files.writeString(dir.resolve("a.txt"), START, StandardCharsets.UTF_8);
        final Path b = Files.writeString(dir.resolve("b.txt"), END, StandardCharsets.UTF_8);
        final LiveTest.Run ok = LiveTest.run("growth", a.toString(), b.toString(), "--top", "1");
        assertEquals(0, ok.status(), ok.err());
        assertTrue(ok.out().contains("instances 78,239 -> 91,408"), ok.out());
        assertTrue(ok.out().contains("(top 1 by bytes)"), ok.out());
        // [B, String, the undo wrapper and Undo$Record (absent at the start) grew: three are left out.
        assertTrue(ok.out().contains("\n  (3 more classes, --top to list them)\n"), ok.out());
        assertEquals(2, LiveTest.run("growth", a.toString()).status());
        final Path empty = Files.writeString(dir.resolve("empty.txt"), "nothing\n", StandardCharsets.UTF_8);
        final LiveTest.Run none = LiveTest.run("growth", a.toString(), empty.toString());
        assertEquals(1, none.status());
        assertTrue(none.err().contains("holds no class histogram rows"), none.err());
        final Path huge = Files.writeString(dir.resolve("huge.txt"), "   2:  99999999999999999999  10  Foo\n",
                StandardCharsets.UTF_8);
        final LiveTest.Run bad = LiveTest.run("growth", a.toString(), huge.toString());
        assertEquals(1, bad.status());
        assertTrue(bad.err().contains(huge + " line 1: a count does not fit 64 bits"), bad.err());
        assertFalse(bad.err().contains("the JVM"), bad.err());
        assertTrue(LiveTest.run("growth", "--help").out().contains("growth H1 H2"));
    }

    /// The GC's heap filler grows with the GC's work, not the program's: it is left out of both tables, and said so.
    @Test
    void theGcsHeapFillerIsLeftOut() throws IOException {
        final Histogram start = Histogram.parse("""
                   1:   10   1000  [Ljdk.internal.vm.FillerElement; (java.base@25)
                   2:   10    100  a.B
                """, "inline");
        final Histogram end = Histogram.parse("""
                   1:   99  90000  [Ljdk.internal.vm.FillerElement; (java.base@25)
                   2:   20    200  a.B
                """, "inline");
        assertEquals(List.of("a.B"), Histogram.growers(List.of(start, end)).stream().map(Histogram.Grower::name)
                .toList());
        final String table = Histogram.table(List.of("s", "e"), List.of(start, end), 5);
        assertTrue(table.contains("Left out   jdk.internal.vm.FillerElement[]: the GC's heap filler"), table);
    }

    private static List<Histogram> threeSteps() throws IOException {
        return List.of(Histogram.parse(START, "START"), Histogram.parse(MIDDLE, "MIDDLE"), Histogram.parse(END, "END"));
    }
}
