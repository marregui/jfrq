// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArgsTest {

    static final Set<String> VALUED = Set.of("top", "gap", "thread");
    static final Set<String> FLAGS = Set.of("sites", "help");

    static Args parse(final String... argv) {
        return Args.parse(argv, VALUED, FLAGS);
    }

    @Test
    void positionalsOptionsAndFlags() {
        final Args a = parse("rec.jfr", "--top", "5", "--gap=20ms", "--sites", "second");
        assertEquals(List.of("rec.jfr", "second"), a.positional());
        assertEquals("rec.jfr", a.first("file"));
        assertEquals(5, a.top());
        assertEquals(20_000_000L, a.durationOption("gap", "50ms", false));
        assertTrue(a.flag("sites"));
        assertFalse(a.flag("nope"));
        assertTrue(a.option("thread").isEmpty());
    }

    /// A missing value is a usage error, not the next option taken as the value (issue #40: `--class
    /// --json` filtered on a class named `--json` and answered in text); `--name=--x` still gives one.
    @Test
    void aMissingValueNeverTakesTheNextOption() {
        assertThrows(Args.UsageException.class, () -> parse("rec.jfr", "--thread", "--sites"));
        assertThrows(Args.UsageException.class, () -> parse("rec.jfr", "--thread", "--bogus"));
        assertThrows(Args.UsageException.class, () -> parse("rec.jfr", "--thread", "-h"));
        // The error the user reads says how to give such a value.
        assertTrue(assertThrows(Args.UsageException.class, () -> parse("rec.jfr", "--thread", "--odd"))
                .getMessage().contains("--thread=VALUE"));
        assertEquals("-h", parse("rec.jfr", "--thread=-h").option("thread").orElseThrow());
        assertEquals("--odd", parse("rec.jfr", "--thread=--odd").option("thread").orElseThrow());
        assertEquals("-x", parse("rec.jfr", "--thread", "-x").option("thread").orElseThrow());
    }

    /// A duration option says the form it takes, with the value it was given; one beyond the largest
    /// duration also says that largest; a name with no stated form keeps the parser's own words.
    @Test
    void aBadDurationSaysTheFormTheOptionTakes() {
        final Args a = parse("--gap", "1x");
        final String gap = assertThrows(Args.UsageException.class, () -> a.durationOption("gap", "50ms", false))
                .getMessage();
        assertEquals("--gap needs a positive duration with a unit, for example 50ms [value=1x].", gap);
        final Args huge = parse("--gap", "999999999999d");
        final String maximum = assertThrows(Args.UsageException.class,
                () -> huge.durationOption("gap", "50ms", false)).getMessage();
        assertTrue(maximum.startsWith("--gap needs a positive duration with a unit, for example 50ms "
                + "[value=999999999999d]. Maximum duration: about "), maximum);
        final Args other = parse("--top", "1x");
        assertTrue(assertThrows(Args.UsageException.class, () -> other.durationOption("top", "5ms", false))
                .getMessage().startsWith("--top: "));
    }

    /// A whole number that does not fit says the range it has to be in, with the value given.
    @Test
    void aBadCountSaysItsRange() {
        final Args a = parse("--top", "two");
        assertEquals("--top needs a whole number from 1 to 2147483647 [value=two]",
                assertThrows(Args.UsageException.class, a::top).getMessage());
    }

    @Test
    void defaultsApplyWhenAbsent() {
        final Args a = parse();
        assertEquals(15, a.top());
        assertEquals(50_000_000L, a.durationOption("gap", "50ms", false));
        assertThrows(Args.UsageException.class, () -> a.first("recording file"));
    }

    @Test
    void usageErrors() {
        assertThrows(Args.UsageException.class, () -> parse("--bogus"));
        assertThrows(Args.UsageException.class, () -> parse("--top"));
        assertThrows(Args.UsageException.class, () -> parse("--sites=yes"));
        assertThrows(Args.UsageException.class, () -> parse("--top", "abc").top());
        assertThrows(Args.UsageException.class, () -> parse("--top", "0").top());
        assertThrows(Args.UsageException.class, () -> parse("--gap", "soon").durationOption("gap", "1s", false));
        assertThrows(Args.UsageException.class, () -> parse("--gap", "0ms").durationOption("gap", "1s", false));
        assertEquals(0, parse("--gap", "0ms").durationOption("gap", "1s", true));
        assertEquals(0, parse("--gap", "0").durationOption("gap", "1s", true));
        assertThrows(Args.UsageException.class, () -> parse("--gap", "50").durationOption("gap", "1s", false));
        assertThrows(Args.UsageException.class, () -> parse("--gap", "-1ms").durationOption("gap", "1s", true));
        final String message = assertThrows(Args.UsageException.class, () -> parse("--bogus")).getMessage();
        assertEquals("unknown option --bogus", message);
    }

    @Test
    void slipsThatUsedToPassAreUsageErrors() {
        assertEquals("Remove spaces around --gap [value=50ms ]",
                assertThrows(Args.UsageException.class, () -> parse("--gap", "50ms ").durationOption("gap", "1s", false))
                        .getMessage());
        assertThrows(Args.UsageException.class, () -> parse("--gap", " 50ms").durationOption("gap", "1s", false));
        assertThrows(Args.UsageException.class, () -> parse("--gap", "50 ").durationOption("gap", "1s", false));
        assertEquals("--thread needs a value", assertThrows(Args.UsageException.class, () -> parse("--thread=")).getMessage());
        assertThrows(Args.UsageException.class, () -> parse("--thread", ""));
        assertEquals("--top given twice", assertThrows(Args.UsageException.class, () -> parse("--top", "1", "--top=2"))
                .getMessage());
        assertThrows(Args.UsageException.class, () -> parse("--sites", "--sites"));
        assertEquals("unknown option -x", assertThrows(Args.UsageException.class, () -> parse("-x", "rec.jfr")).getMessage());
        // -h is --help where there is one; a lone '-' stays a positional.
        assertTrue(parse("rec.jfr", "-h").flag("help"));
        assertThrows(Args.UsageException.class, () -> Args.parse(new String[] {"-h"}, VALUED, Set.of()));
        assertEquals(List.of("-"), parse("-").positional());
        // A value that looks like an option is still the value of the option before it.
        assertEquals("-1", parse("--top", "-1").option("top").orElseThrow());
    }

    /// A glob option is absent, a set of patterns, or a usage error when its value names no pattern.
    @Test
    void globsNameAtLeastOnePattern() {
        assertTrue(parse().globs("thread").isEmpty());
        assertTrue(parse("--thread", "edt-*,pool-?").globs("thread").orElseThrow().test("pool-1"));
        final Args.UsageException e = assertThrows(Args.UsageException.class,
                () -> parse("--thread", ",").globs("thread"));
        assertEquals("--thread needs at least one pattern, for example 'event-loop-*'.", e.getMessage());
    }

    /// A word that names no command gets the likeliest one meant: a question quoted into one
    /// argument is said to be one, another tool's word gets its entry, a near miss the nearest
    /// command, and anything else the list.
    @Test
    void anUnknownCommandSaysWhatWasLikelyMeant() {
        final List<String> commands = List.of("locks", "stalls", "health");
        final Map<String, String> meant = Map.of("gc", "collections are in 'health'");
        assertEquals("unknown command 'locks --top 5': pass the command, file and options as separate arguments. "
                        + "Keep quotes around individual values that need them.",
                Args.unknownCommand("locks --top 5", commands, meant).getMessage());
        assertEquals("unknown command 'gc': collections are in 'health'",
                Args.unknownCommand("gc", commands, meant).getMessage());
        assertEquals("unknown command 'lcoks'; did you mean 'locks'?",
                Args.unknownCommand("lcoks", commands, meant).getMessage());
        assertEquals("unknown command 'stall'; did you mean 'stalls'?",
                Args.unknownCommand("stall", commands, meant).getMessage());
        assertEquals("unknown command 'frobnicate'; the commands are locks, stalls, health",
                Args.unknownCommand("frobnicate", commands, meant).getMessage());
        // A short word reaches one edit, and only commands with its first letter; a prefix wins.
        final List<String> live = List.of("status", "start", "stop", "full", "delta", "histo");
        assertEquals("unknown command 'stat'; did you mean 'status'?",
                Args.unknownCommand("stat", live, Map.of()).getMessage());
        for (final String word : List.of("top", "kill", "list")) {
            assertEquals("unknown command '" + word + "'; the commands are status, start, stop, full, delta, histo",
                    Args.unknownCommand(word, live, Map.of()).getMessage());
        }
    }
}
