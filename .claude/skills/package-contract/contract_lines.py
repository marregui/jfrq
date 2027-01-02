"""Keeps the code links and rule ids of a CONTRACT.md true.

A link is [`symbol:n`](File.java#Ln), the `:n` optional. `symbol` is a type, method, field, record component
or enum constant, alone or after its type (`Type.member`); a constructor is `Type.Type`. A link holds when line n
declares its symbol, so any overload can be linked; one that does not hold is moved to the nearest declaration.
A link to one overload still holds when another overload has taken its line.

Without options the links are moved. --check changes nothing and reports them. --blind prints the contract without its
code links, for somebody who must not know today's private names.
Exit 0: every contract holds; 1: a fault, each printed; 2: wrong arguments.
"""

import argparse
import re
import sys
from collections.abc import Iterator
from itertools import pairwise
from pathlib import Path
from typing import NamedTuple

ANY_LINK = re.compile(r"\[(`[^`\n]*`|[^\[\]\n]*)\]\(([^)#\s]+\.java)#([^)]*)\)")
SYMBOL = re.compile(r"`([\w.]+)(?::\d+)?`")
LINE = re.compile(r"L(\d+)")
OTHER = re.compile(r"\]\((?!http)([^)#\s]+)(?:#[^)]*)?\)")
RULE = re.compile(r"\b[RPS]\d+\b")
DEFINED = re.compile(r"^\| \*\*([RPS]\d+)\*\*", re.MULTILINE)
TOKEN = re.compile(
    r'(?P<comment>//[^\n]*|/\*.*?\*/)|(?P<text>"""(?:\\.|[^\\])*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])+\')'
    r"|(?P<name>[A-Za-z_$][\w$]*)|(?P<mark>[{}()\[\];,=<>@])",
    re.DOTALL,
)
WORD = re.compile(r"\w")
KINDS = frozenset({"class", "record", "interface", "enum"})


class Declaration(NamedTuple):
    """A declared name, the types around it from the outermost, and its 1-based line."""

    owners: tuple[str, ...]
    name: str
    line: int


class Token(NamedTuple):
    """A name or a mark, and its 1-based line."""

    text: str
    line: int


def tokens(java: str) -> Iterator[Token]:
    """The names and marks of a source, without comments, strings and annotations."""
    line, at, skip, depth = 1, 0, False, 0
    for match in TOKEN.finditer(java):
        line += java.count("\n", at, match.start())
        at = match.start()
        text = match["name"] or match["mark"]
        if text is None:
            continue
        if depth or (skip and text == "("):
            depth += (text == "(") - (text == ")")
            skip = False
        elif text == "@":
            skip = True
        elif skip and match["name"] and text != "interface":
            # The annotation's own name; its arguments follow at once or not at all.
            skip = java[match.end() : match.end() + 1] in {"(", "."}
        else:
            skip = False
            yield Token(text, line)


def names(part: list[Token]) -> Iterator[Token]:
    """The declared names of a field or a component list: each name before a comma, an `=` or the end."""
    depth, last, seen = 0, None, False
    for token in part:
        if token.text in {"<", "(", "[", "{"}:
            depth += 1
        elif token.text in {">", ")", "]", "}"}:
            depth -= 1
        elif depth == 0 and token.text in {",", "="}:
            if last and not seen:
                yield last
            last, seen = None, token.text == "="
        elif depth == 0:
            last = token
    if last and not seen:
        yield last


def kind_at(texts: list[str]) -> int | None:
    """Where the keyword of a type declaration is, or None: `record` is also a method's name, `class` a literal."""
    for i, (text, after) in enumerate(pairwise(texts)):
        if text in {"(", "="}:
            return None
        if text in KINDS and WORD.match(after):
            return i
    return None


def member(part: list[Token], owners: tuple[str, ...]) -> Iterator[Declaration]:
    """What one member of a type declares, its body left out."""
    texts = [token.text for token in part]
    kind = kind_at(texts)
    opened = texts.index("(") if "(" in texts else None
    assigned = texts.index("=") if "=" in texts else len(texts)
    if kind is not None:
        name = part[kind + 1]
        yield Declaration(owners, name.text, name.line)
        if texts[kind] == "record" and opened is not None:
            end = len(texts) - 1 - texts[::-1].index(")")
            yield from (Declaration((*owners, name.text), n.text, n.line) for n in names(part[opened + 1 : end]))
    elif opened is not None and opened < assigned:
        if opened and WORD.match(texts[opened - 1]):
            yield Declaration(owners, part[opened - 1].text, part[opened - 1].line)
    else:
        yield from (Declaration(owners, n.text, n.line) for n in names(part))


def declarations(java: str) -> list[Declaration]:
    """Every type and member a source declares; nothing inside a method body."""
    found: list[Declaration] = []
    # One entry per open type: its names, and whether enum constants are still being read.
    types: list[tuple[tuple[str, ...], bool]] = [((), False)]
    part: list[Token] = []
    body = 0
    for token in tokens(java):
        owners, constants = types[-1]
        if body:
            body += (token.text == "{") - (token.text == "}")
            continue
        if token.text == "{":
            new = list(member(part, owners))
            kind = kind_at([t.text for t in part])
            if kind is not None:
                found += new
                types.append(((*owners, new[0].name), part[kind].text == "enum"))
                part = []
            elif constants or any(t.text == "=" for t in part):
                body = 1
            else:
                found += new
                part, body = [], 1
        elif token.text in {";", "}"}:
            if constants:
                found += [Declaration(owners, n.text, n.line) for n in names(part)]
            elif owners:  # Outside every type there are only the package and the imports.
                found += member(part, owners)
            part = []
            if token.text == "}":
                types.pop()
            else:
                types[-1] = (owners, False)
        else:
            part.append(token)
    return found


def lines_of(found: list[Declaration], symbol: str) -> list[int]:
    """The lines that declare `symbol`: the members of the outermost type that has it, unless its type is named."""
    *owners, name = symbol.split(".")
    fits = [d for d in found if d.name == name and (not owners or d.owners[-len(owners) :] == tuple(owners))]
    outermost = min((len(d.owners) for d in fits), default=0)
    return [d.line for d in fits if owners or len(d.owners) == outermost]


def align(contract: Path) -> tuple[str, list[str], str]:
    """The contract's text with every link at its line, its faults, and a summary."""
    text = contract.read_text(encoding="utf-8")
    faults: list[str] = []
    sources: dict[str, list[Declaration]] = {}

    def point(match: re.Match[str]) -> str:
        label, file, anchor = match.groups()
        symbol, line = SYMBOL.fullmatch(label), LINE.fullmatch(anchor)
        if not symbol or not line:
            faults.append(f"not of the form [`symbol:n`](File.java#Ln): {match[0]}")
            return match[0]
        path = contract.parent / file
        if file not in sources:
            sources[file] = declarations(path.read_text(encoding="utf-8")) if path.is_file() else []
        at = lines_of(sources[file], symbol[1])
        if not at:
            faults.append(f"not found: {symbol[1]} in {file}")
            return match[0]
        nearest = min(at, key=lambda n: abs(n - int(line[1])))
        return f"[`{symbol[1]}:{nearest}`]({file}#L{nearest})"

    new = ANY_LINK.sub(point, text)
    faults += [f"no such path: {p}" for p in sorted(set(OTHER.findall(new))) if not (contract.parent / p).exists()]
    defined = set(DEFINED.findall(new))
    cited = {
        (source.name, rule)
        for source in contract.parent.glob("*.java")
        for match in TOKEN.finditer(source.read_text(encoding="utf-8"))
        for rule in RULE.findall(match["comment"] or "")
    }
    faults += [f"{name} cites {rule}, not in the contract" for name, rule in sorted(cited) if rule not in defined]
    faults += [f"the contract cites {rule} without defining it" for rule in sorted(set(RULE.findall(new)) - defined)]
    return new, faults, f"{len(ANY_LINK.findall(new))} code links, {len(defined)} rules, {len(cited)} citations"


def main(argv: list[str] | None = None) -> int:
    """Moves the links, checks them or leaves them out, and prints every fault."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="change nothing; a link at another line is a fault")
    mode.add_argument("--blind", action="store_true", help="print the contracts without their code links")
    parser.add_argument("contracts", nargs="+", type=Path, help="the CONTRACT.md files")
    args = parser.parse_args(argv)
    failed = False
    for contract in (path.resolve() for path in args.contracts):
        if args.blind:
            print(ANY_LINK.sub("(code)", contract.read_text(encoding="utf-8")))
            continue
        new, faults, summary = align(contract)
        if args.check and new != contract.read_text(encoding="utf-8"):
            faults.append("a link is not at its symbol: run without --check")
        elif not args.check:
            contract.write_text(new, encoding="utf-8")
        print(f"{contract.parent.name}: {summary}: {'faults' if faults else 'ok'}")
        for fault in faults:
            print(f"  {fault}")
        failed = failed or bool(faults)
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
