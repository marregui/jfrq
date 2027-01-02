"""Tests of contract_lines: what counts as a declaration, and that every kind of fault is reported."""

import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from contract_lines import align, declarations, lines_of, main

JAVA = """package p;

/// Words (R1). new Words() and size = 3 in a comment declare nothing.
@Mark(name = "class Fake {")
public final class Words<T extends Comparable<T>> {
    static final int[] SIZES = {1, 2};
    private int size, used = 1;

    enum Kind { FIRST, SECOND("}"); int code; }

    record Pair(
            @Mark Map<String, Long> left,
            int right) {
        int endNanos() { return right; }
    }

    @interface Mark { String name(); }

    public Words() {
        int headers = 0;
    }

    public <K> void add(final K word) {
        isEvent(word);
        size++;
    }

    void add(final int word) { }

    boolean isEvent(Object o) { return o instanceof Pair p && p.right() > 0; }

    int endNanos;
}
"""
RULES = "| **R1** | Adds | [`add:3`](Words.java#L3) |\n"


class ContractLinesTest(unittest.TestCase):
    """contract_lines on a package of one class."""

    def setUp(self) -> None:
        """Writes the package."""
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.contract = Path(folder.name) / "CONTRACT.md"
        (self.contract.parent / "Words.java").write_text(JAVA, encoding="utf-8")

    def run_main(self, *args: str) -> tuple[int, str]:
        """The exit status and the output of one run on the contract."""
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status = main([*args, str(self.contract)])
        return status, out.getvalue()

    def test_a_symbol_is_found_where_it_is_declared(self) -> None:
        """Declarations of every kind, and nothing that is only used."""
        found = declarations(JAVA)
        for symbol, lines in {
            "Words": [5],
            "SIZES": [6],
            "size": [7],
            "used": [7],
            "Kind": [9],
            "Kind.FIRST": [9],
            "SECOND": [9],
            "code": [9],
            "Pair": [11],
            "left": [12],
            "Pair.right": [13],
            "Mark": [17],
            "Words.Words": [19],
            "add": [23, 28],
            "isEvent": [30],
            "endNanos": [32],
            "Words.endNanos": [32],
            "Pair.endNanos": [14],
            "headers": [],
            "Gone.add": [],
            "Fake": [],
        }.items():
            with self.subTest(symbol=symbol):
                self.assertEqual(lines, lines_of(found, symbol))

    def test_a_stale_link_fails_the_check_and_is_moved_without_it(self) -> None:
        """--check changes nothing; a plain run moves the link, and leaves one at the second overload alone."""
        self.contract.write_text(RULES + "[`add:28`](Words.java#L28)\n", encoding="utf-8")
        self.assertEqual(1, self.run_main("--check")[0])
        self.assertIn("#L3)", self.contract.read_text(encoding="utf-8"))
        self.assertEqual(0, self.run_main()[0])
        text = self.contract.read_text(encoding="utf-8")
        self.assertIn("[`add:23`](Words.java#L23)", text)
        self.assertIn("[`add:28`](Words.java#L28)", text)
        self.assertEqual(0, self.run_main("--check")[0])

    def test_every_fault_is_named(self) -> None:
        """A missing symbol, a link of another form, a missing path, and rules without a definition."""
        text = "[`gone`](Words.java#L1) [add](Words.java#L1-L2) [`int[]`](Words.java#L6) [x](no.svg) R7 P2\n"
        self.contract.write_text(text, encoding="utf-8")
        self.assertEqual(
            [
                "not found: gone in Words.java",
                "not of the form [`symbol:n`](File.java#Ln): [add](Words.java#L1-L2)",
                "not of the form [`symbol:n`](File.java#Ln): [`int[]`](Words.java#L6)",
                "no such path: no.svg",
                "Words.java cites R1, not in the contract",
                "the contract cites P2 without defining it",
                "the contract cites R7 without defining it",
            ],
            align(self.contract)[1],
        )

    def test_a_blind_copy_names_no_code(self) -> None:
        """--blind leaves the rule, with the interval in it, and drops the link."""
        self.contract.write_text(RULES.replace("Adds", "In [a, b)"), encoding="utf-8")
        self.assertEqual((0, "| **R1** | In [a, b) | (code) |\n\n"), self.run_main("--blind"))


if __name__ == "__main__":
    unittest.main()
