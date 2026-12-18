// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.cli;

import java.io.Serial;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import dev.jfrq.core.util.Durations;
import dev.jfrq.core.util.Glob;

/**
 * Command-line arguments: positionals plus {@code --name value} / {@code --name=value}
 * options and {@code --flag} switches. Small enough that a library is not worth the
 * dependency. Unknown options are an error, so typos never pass silently, and so are an
 * option given twice (which of the two was meant is a guess), an empty value, and a
 * single-dash token such as {@code -x}; {@code -h} is {@code --help} where that flag
 * exists. Public because {@code jfrq-live} parses its own command line with it.
 */
public final class Args {

    private final List<String> positional = new ArrayList<>();
    private final Map<String, String> options = new LinkedHashMap<>();
    private final Set<String> flags;
    private final Map<String, String> notes;
    private final String command;
    private final Set<String> elsewhere;

    /** Parses {@code argv}; {@code valued} names options that take a value, {@code flags} those that do not. */
    public static Args parse(final String[] argv, final Set<String> valued, final Set<String> flags) {
        return parse(argv, valued, flags, Map.of(), null, Set.of());
    }

    /**
     * {@link #parse(String[], Set, Set)} with a note per option a release changed: for a name
     * the command no longer takes, the usage error is the note (its new spelling); for one it
     * takes, the note ends any error about its value (what the value now means). An option in
     * {@code elsewhere}, one that other commands take, is said to be not accepted by {@code command}
     * rather than unknown.
     */
    static Args parse(final String[] argv, final Set<String> valued, final Set<String> flags,
            final Map<String, String> notes, final String command, final Set<String> elsewhere) {
        final Args a = new Args(flags, notes, command, elsewhere);
        for (int i = 0; i < argv.length; i++) {
            final String arg = argv[i];
            if (arg.equals("-h") && flags.contains("help")) {
                a.put("help", "true");
                continue;
            }
            if (!arg.startsWith("--")) {
                if (arg.length() > 1 && arg.charAt(0) == '-') {
                    // A lone '-' could be a file name; '-x' is a mistyped option, not a recording.
                    throw new UsageException("unknown option " + arg);
                }
                a.positional.add(arg);
                continue;
            }
            String name = arg.substring(2);
            String value = null;
            final int eq = name.indexOf('=');
            if (eq >= 0) {
                value = name.substring(eq + 1);
                name = name.substring(0, eq);
            }
            if (flags.contains(name)) {
                if (value != null) {
                    throw new UsageException("--" + name + " takes no value");
                }
                a.put(name, "true");
            } else if (valued.contains(name)) {
                if (value == null) {
                    // The next option is not a value: '--class --json' left the filter out, and taking
                    // '--json' as a class name answered in text with nothing matched. A value that starts
                    // with '--', or is '-h', is given as --name=value.
                    if (i + 1 >= argv.length) {
                        throw a.valueError(name, "needs a value");
                    }
                    if (argv[i + 1].startsWith("--") || argv[i + 1].equals("-h") && flags.contains("help")) {
                        throw a.valueError(name, "needs a value before " + argv[i + 1] + ". If the value starts "
                                + "with '--' or is '-h', write --" + name + "=VALUE.");
                    }
                    value = argv[++i];
                }
                if (value.isEmpty()) {
                    throw a.valueError(name, "needs a value");
                }
                a.put(name, value);
            } else if (notes.containsKey(name)) {
                throw new UsageException("Use " + notes.get(name) + " in place of --" + name + ".");
            } else if (elsewhere.contains(name)) {
                throw new UsageException(command + " does not accept --" + name + ".");
            } else {
                throw new UsageException("unknown option --" + name);
            }
        }
        return a;
    }

    private Args(final Set<String> flags, final Map<String, String> notes, final String command,
            final Set<String> elsewhere) {
        this.flags = flags;
        this.notes = notes;
        this.command = command;
        this.elsewhere = elsewhere;
    }

    /** {@code --name <problem>}, with the option's note when a release changed what its value means. */
    private UsageException valueError(final String name, final String problem) {
        final String note = notes.get(name);
        return new UsageException("--" + name + " " + problem + (note == null ? "" : ". " + note));
    }

    private void put(final String name, final String value) {
        if (options.putIfAbsent(name, value) != null) {
            throw new UsageException("--" + name + " given twice");
        }
    }

    public List<String> positional() {
        return positional;
    }

    /** The first positional argument, or a usage error naming what is missing. */
    public String first(final String what) {
        if (positional.isEmpty()) {
            throw new UsageException("missing " + what);
        }
        return positional.getFirst();
    }

    public Optional<String> option(final String name) {
        return Optional.ofNullable(options.get(name));
    }

    public boolean flag(final String name) {
        return flags.contains(name) && options.containsKey(name);
    }

    /** {@code --top N}: rows per table, a positive number, 15 by default. */
    public int top() {
        return positive("top", 15);
    }

    /** {@code --<name> N}: a positive number, {@code fallback} when the option is not given. */
    public int positive(final String name, final int fallback) {
        final String v = options.get(name);
        if (v == null) {
            return fallback;
        }
        try {
            final int n = Integer.parseInt(v);
            if (n <= 0) {
                throw valueError(name, "must be positive");
            }
            return n;
        } catch (final NumberFormatException e) {
            throw valueError(name, "needs a whole number from 1 to " + Integer.MAX_VALUE + " [value=" + v + "]");
        }
    }

    /**
     * {@code --<name> GLOB}: the comma-separated patterns, empty when the option is not given; a
     * value that names no pattern ({@code ","}) is a usage error rather than a filter that matches nothing.
     */
    public Optional<Glob> globs(final String name) {
        final String v = options.get(name);
        if (v == null) {
            return Optional.empty();
        }
        final Glob glob = Glob.of(v);
        if (glob.isEmpty()) {
            throw new UsageException("--" + name + " needs at least one pattern, for example '" + example(name)
                    + "'.");
        }
        return Optional.of(glob);
    }

    /** A pattern that shows the syntax of {@code --<name>}'s filter. */
    private static String example(final String name) {
        return switch (name) {
            case "class" -> "*ReentrantLock*";
            case "throwable" -> "*TimeoutException";
            default -> "event-loop-*";
        };
    }

    /** What {@code --<name>}'s duration must be, as its error says it; {@code null} where the name has none. */
    private static String durationForm(final String name) {
        return switch (name) {
            case "min" -> "0 or a non-negative duration with a unit, for example 10ms";
            case "bucket" -> "a positive duration such as 10ms or 'auto'";
            case "gap" -> "a positive duration with a unit, for example 50ms";
            default -> null;
        };
    }

    public long durationOption(final String name, final String fallback, final boolean zeroAllowed) {
        final String v = options.getOrDefault(name, fallback);
        if (!v.equals(v.strip())) {
            // The parser would forgive the space and read the rest; a quoted "50 " is a slip, not a value.
            throw new UsageException("Remove spaces around --" + name + " [value=" + v + "]");
        }
        if (Character.isDigit(v.charAt(v.length() - 1)) && !v.equals("0")) {
            // A bare number would be nanoseconds, which nobody means on a command line.
            throw new UsageException("--" + name + " needs a unit. For example, use " + v + "ms or " + v + "s.");
        }
        try {
            final long nanos = Durations.parseNanos(v);
            if (nanos < 0 || (nanos == 0 && !zeroAllowed)) {
                throw new UsageException("--" + name + " must be " + (zeroAllowed ? "zero or more" : "positive"));
            }
            return nanos;
        } catch (final IllegalArgumentException e) {
            final String form = durationForm(name);
            if (form == null) {
                throw new UsageException("--" + name + ": " + e.getMessage());
            }
            final String maximum = e instanceof Durations.OutOfRange
                    ? " Maximum duration: about " + Durations.format(Durations.INFINITE - 1) + "." : "";
            throw new UsageException("--" + name + " needs " + form + " [value=" + v + "]." + maximum);
        }
    }

    /**
     * The usage error for {@code word}, which names none of {@code commands}. A question quoted
     * into one argument is said to be one; a word in {@code meant} (another tool's word for a
     * command, such as jcmd's {@code dump}) gets its entry; a word two edits or fewer from a
     * command gets that command; anything else gets the list.
     */
    public static UsageException unknownCommand(final String word, final List<String> commands,
            final Map<String, String> meant) {
        final String head = "unknown command '" + word + "'";
        if (word.chars().anyMatch(Character::isWhitespace)) {
            return new UsageException(head + ": pass the command, file and options as separate "
                    + "arguments. Keep quotes around individual values that need them.");
        }
        final String hint = meant.get(word);
        if (hint != null) {
            return new UsageException(head + ": " + hint);
        }
        final String closest = closest(word, commands);
        return new UsageException(head + (closest != null ? "; did you mean '" + closest + "'?"
                : "; the commands are " + String.join(", ", commands)));
    }

    /**
     * The command {@code word} most likely abbreviates or misspells, or null: a command it
     * begins, else one with the same first letter within one edit for a word of up to four
     * letters and two for a longer one. Without the first letter and the shorter reach, short
     * words matched commands nobody meant ({@code top} to {@code stop}, {@code kill} to {@code full}).
     */
    private static String closest(final String word, final List<String> commands) {
        for (final String c : commands) {
            if (!word.isEmpty() && c.startsWith(word)) {
                return c;
            }
        }
        final int reach = word.length() <= 4 ? 1 : 2;
        String closest = null;
        int best = reach + 1;
        for (final String c : commands) {
            if (!word.isEmpty() && c.charAt(0) == word.charAt(0)) {
                final int d = edits(word, c);
                if (d < best) {
                    best = d;
                    closest = c;
                }
            }
        }
        return closest;
    }

    /** Levenshtein distance; command words are short, so the quadratic table costs nothing. */
    private static int edits(final String a, final String b) {
        final int[] previous = new int[b.length() + 1];
        final int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                final int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j], current[j - 1]) + 1);
            }
            System.arraycopy(current, 0, previous, 0, current.length);
        }
        return previous[b.length()];
    }

    /** A usage error: the message is printed with the command's help and exit code 2. */
    public static final class UsageException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        public UsageException(final String message) {
            super(message);
        }
    }
}
