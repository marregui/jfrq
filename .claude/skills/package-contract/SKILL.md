---
name: package-contract
description: >-
  Writes the CONTRACT.md of one jfrq package, proves it by rebuilding the package from it blind, and merges the result.
  Use when a package of jfrq gets a contract, or when its contract or the code under it is rebuilt ("the contract for
  core.health", "do the next package"). Only for this repository.
---

# package-contract

Argument: a package of `core`, as `coll` or `dev.jfrq.core.coll`.

**The contract is the product; the Java is one implementation of it.** A package is done when somebody who has seen
only its `CONTRACT.md` can rebuild it, and the rebuild passes every check below. The model is
[`alloc/CONTRACT.md`](../../../core/src/main/java/dev/jfrq/core/alloc/CONTRACT.md): read it whole before you start.

## Time

The box is 35 minutes for one package. Note the start; when a phase overruns, cut what the last column names and say so
in the report. Correctness is never cut: a rule that was not proved is listed as not proved.

| Minute | Phase | Done when | Cut first |
|---|---|---|---|
| 0–12 | 1 Write | every public behaviour has a rule, every rule a code link | pictures beyond the first |
| 12–22 | 2 Judge, and 3 Rebuild, at the same time | every difference between the judge and today's code is on the list; the rebuild compiles | the number of rebuilds, to one |
| 22–27 | 4 Compare and correct | every difference is explained | |
| 27–32 | 5 Review and full build, at the same time | no open finding, all tests pass | |
| 32–35 | 6 Merge | main holds the branch, all contracts check | |

## Ground rules

- Work in your own clone, on the branch `contract-<package>`. Write only the package, its tests, its pictures
  (`docs/images/contract-<package>-*.svg`), and the design page of the package when the rules change it.
- In the contract of another package, change nothing but line numbers, and only through `contract_lines.py`: its rules link
  to tests you may move.
- `CLAUDE.md`, `CODING-GUIDELINES.md`, the workflows and this skill belong to whoever coordinates: put what should
  change there in your report.
- The public interface stays as it is: other packages compile against it. So does the output of every command, except
  where a defect is corrected.
- The code follows `CODING-GUIDELINES.md` and the Java Coding Standard it names. In a package with a contract the
  comments are `///`, short, and cite the rule they serve: `(R9)`.
- jfrq is public. Nothing private goes into a file or a commit message: no employer, no colleague, no private tool,
  no path of this machine, no name taken from a real recording.
- Files under `ci/` run on older JDKs too; leave them alone.

## 1. Write the contract

Read the code, its tests, its callers and its design page. Then write `CONTRACT.md` beside the source, with the sections
of the model. Leave out a section that has nothing to say; keep the order of the rest.

| Section | Holds |
|---|---|
| opening | one sentence: given what, the package answers what; then a picture of the package |
| Inputs | types, units, order, what the input guarantees, and what happens when it does not |
| Outputs | every value that comes out, and who reads it |
| Rules | `R1`…: one behaviour each, with its edges; a link to the code and one to a test |
| Interface | every public and package-visible signature that callers or tests use, in a folded block |
| Exact texts | messages and labels that users or tests see |
| Worked cases | input and expected output, each naming its rules and its test |
| Performance | `P1`…: what is hot, what it may allocate, its limits, what "best" means |
| Code standard | `S1`…: the rules of the standard that decide the shape of this package |
| Rebuilding | what is given, free and fixed; afterwards, what the rebuild showed |
| Known defects and gaps | what is wrong or unproven today |

How to write it:

- For a reader who wants to understand the package without reading Java: the model first, pictures before prose, tables
  before paragraphs, no adjectives of praise.
- A rule says what is observable, never how. State the boundary: inclusive or not, empty, 0, negative, absent, a tie, an
  overflow, the wrong order of calls.
- When two readings of a sentence are possible, rewrite it. That is what the rebuild punishes.
- Write down what the code should do. When it does something else, that is a defect: correct it here first, then in
  the code, with a test that failed before.
- Pictures follow the style of `docs/images/contract-alloc-*.svg`. Render each one and look at it.
- Every rule gets a test at its edges, in `<Package>ContractTest`, unless an existing test holds it. A test may define
  events of its own under a `jdk.` name to reach an exact edge; it unregisters them, or they change the settings that other
  tests record.

A link names its symbol: `` [`add:41`](LongList.java#L41) ``, `Type.member` for a nested type, `Type.Type` for a constructor.
The tool cannot tell two overloads apart once one stands where the other was: look at those links after moving code.
Point the links at their lines, and check ids and paths:

```sh
python3 .claude/skills/package-contract/contract_lines.py core/src/main/java/dev/jfrq/core/<package>/CONTRACT.md
```

**Then freeze the contract** until the rebuild is in. What you find meanwhile, defects included, goes on a list and is
corrected in phase 4.

## 2. Build the judge

Two independent checks, written from the contract and not from the code:

- **A literal model**: the rules in their slowest and plainest form (a `java.util` map beside a hash table, a sorted
  list beside an index). Random operations or events from a printed seed go to the model and to the code; they must
  agree. Draw the edges often: ties, 0, −1, the largest value, empty, duplicates, keys that collide.
- **Real recordings**, where the package reads them: the JSON of every command that uses the package, before and after,
  byte for byte. The recordings stay outside the repository.

A difference between the model and today's code is a defect of one of them, or a hole in the contract. Say which.

## 3. Rebuild blind

One fresh writer gets the contract, the packages it builds on and the coding guidelines. It does not get the package's
code, its tests, `CLAUDE.md`, `docs/` (but for the pictures of this contract), the git history, compiled classes of the package, or your opinion of the contract.
Give it a copy of the repository with those removed, `.git` and every `build` folder included, and the contract without its code
links, which name today's private methods: `contract_lines.py --blind <contract>` prints that.

- Where speed decides, and time allows, up to three writers with different designs, each design named in its task.
  Otherwise one. A large package is split between writers by classes that do not know each other.
- A class that is not rebuilt but is needed to compile stays in the copy, without its comments.
- The writer reports every guess: the rule, what it assumed, what the contract should say. Ask for names, ties and the order
  of sums too: those guesses are made without noticing. **The guesses are the
  result**; the code is the proof.
- The rebuild is judged by the tests it never saw, the model and the recordings.

## 4. Compare and correct

Always in this order: the contract, then the model and the tests, then the code. **Run the new tests against the old code**
before you correct it: the contract calls a defect proved only when its test failed there.

Choose between today's code and the rebuilds as the contract defines "best": correct; within its limits; cheapest, where
10 % counts as equal; then the fewest lines. **When the rebuild is not clearly better, today's code stays**, with its
comments cut down to the rules they serve. A rewrite nobody needs is not a result.

Other work runs on the same machine, so a single timing proves nothing. Compare allocation per operation, which load
does not change, and time only as a ratio of runs that alternate. A synthetic load never decides alone.

Write what the rebuild showed into the section *Rebuilding*: how many, what they got wrong, what changed in the
contract. Name the classes that were not rebuilt.

## 5. Review and build

- An independent reviewer, who wrote none of it, checks the Java against the standard and the contract against the
  code. Close every finding. At most two rounds.
- `./gradlew build installDist`, with no test skipped, then `java ci/TestReport.java --no-skips`.

## 6. Merge

1. Commit on your branch. One line says what a user of the package gains; corrected defects are named.
2. Rebase your branch on the current `main` of the main checkout: two packages can land in the same minutes. A merge commit
   would publish the path of the checkout in its message.
3. Run the full build again if that brought anything, and always the check of **every** contract, because tests of one
   package are linked from others:

   ```sh
   python3 .claude/skills/package-contract/contract_lines.py --check $(git ls-files '*CONTRACT.md')
   ```

4. Bring the branch into `main` of the main checkout, on this machine and fast-forward only:
   `git -C <main checkout> pull --ff-only <your clone> contract-<package>`. If that is refused, go back to step 2.
5. Do not push. The coordinator pushes once, when every package is in, and waits for CI.

## Report

At most 40 lines: done or not, and minutes per phase; defects found, each with its evidence; what the rebuild guessed and
what the contract now says; which code won, and why; what was cut or not proved; lines for the files of the coordinator;
what should change in this skill.
