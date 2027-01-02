// Copyright (C) 2026 Miguel Arregui
// SPDX-License-Identifier: Apache-2.0

package dev.jfrq.core.jfr;

import java.io.Serial;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

import dev.jfrq.core.model.Interval;
import dev.jfrq.core.util.Durations;

/**
 * The stretch of a recording a question is asked of, {@code [from, to)}: what {@code --from}
 * and {@code --to} say, before the file they apply to is known. Each bound is an offset from
 * the recording's start ({@code +30s}), from its end ({@code -2m}), a time of day in UTC
 * ({@code 15:15}, {@code 15:15:30.5}) or an instant ({@code 2026-09-22T15:15:00Z}). A bound
 * left out ({@code null}) is the file's own; {@link #resolve} turns the window into
 * nanoseconds against one file's span.
 */
public record Window(Bound fromOrNull, Bound toOrNull) {

    private static final String SIGNED_FORM = "needs a finite offset with a unit, for example +30s or -2m";

    /** The whole recording: no bound given. */
    public static final Window WHOLE = new Window(null, null);

    /**
     * {@code +D}, {@code -D}, {@code HH:MM[:SS[.fff]]} or an ISO instant.
     *
     * @throws IllegalArgumentException with the forms it takes, for anything else
     */
    public static Bound bound(final String text) {
        if (text.startsWith("+") || text.startsWith("-")) {
            final long nanos;
            try {
                nanos = Durations.parseNanos(text.substring(1));
            } catch (final IllegalArgumentException e) {
                throw new IllegalArgumentException(SIGNED_FORM + " [value=" + text + "].", e);
            }
            if (nanos == Durations.INFINITE || !Character.isLetter(text.charAt(text.length() - 1))
                    && !text.substring(1).equals("0")) {
                throw new IllegalArgumentException(SIGNED_FORM + " [value=" + text + "].");
            }
            return text.charAt(0) == '+' ? new Bound(text, Kind.FROM_START, nanos, 0, null)
                    : new Bound(text, Kind.FROM_END, nanos, 0, null);
        }
        try {
            if (text.indexOf('T') > 0) {
                return new Bound(text, Kind.INSTANT, 0, saturatedNanos(Instant.parse(text)), null);
            }
            return new Bound(text, Kind.TIME_OF_DAY, 0, 0, LocalTime.parse(text));
        } catch (final DateTimeParseException e) {
            throw new IllegalArgumentException("needs an offset such as +30s or -2m, a UTC time such as 15:15, or a "
                    + "UTC timestamp such as 2026-09-22T15:15:00Z [value=" + text + "].", e);
        }
    }

    public boolean isWhole() {
        return fromOrNull == null && toOrNull == null;
    }

    /**
     * Whether the window holds nothing of any file: a bound that ends every file's window where
     * it begins ({@code --to +0s}, {@code --from -0s}, an instant held at the far limit), or two
     * bounds out of order on any file (two offsets from the same end, or two instants).
     * {@code jfrq-live} asks before it takes a snapshot; a pair of another shape, or two times of
     * day (a recording across midnight puts 00:05 after 23:55), is known only on a file.
     */
    public boolean missesEveryFile() {
        if (emptyEdgeOrNull() != null) {
            return true;
        }
        if (fromOrNull == null || toOrNull == null || fromOrNull.kind() != toOrNull.kind()) {
            return false;
        }
        return switch (fromOrNull.kind()) {
            case FROM_START -> fromOrNull.offsetNanos() >= toOrNull.offsetNanos();
            case FROM_END -> fromOrNull.offsetNanos() <= toOrNull.offsetNanos();
            // Two instants held at the same limit miss every file; that is not an order.
            case INSTANT -> fromOrNull.epochNanos() >= toOrNull.epochNanos()
                    && !(fromOrNull.epochNanos() == toOrNull.epochNanos()
                    && (fromOrNull.epochNanos() == Long.MAX_VALUE || fromOrNull.epochNanos() == Long.MIN_VALUE));
            case TIME_OF_DAY -> false;
        };
    }

    /**
     * The bound that alone ends every file's window where it begins, or {@code null}: {@code --to +0s},
     * {@code --from -0s}, an instant held at the far limit.
     */
    public Bound emptyEdgeOrNull() {
        if (toOrNull != null && (toOrNull.kind() == Kind.FROM_START && toOrNull.offsetNanos() == 0
                || toOrNull.kind() == Kind.INSTANT && toOrNull.epochNanos() == Long.MIN_VALUE)) {
            return toOrNull;
        }
        if (fromOrNull != null && (fromOrNull.kind() == Kind.FROM_END && fromOrNull.offsetNanos() == 0
                || fromOrNull.kind() == Kind.INSTANT && fromOrNull.epochNanos() == Long.MAX_VALUE)) {
            return fromOrNull;
        }
        return null;
    }

    /**
     * This window on a file whose chunks span {@code file}, clipped to it. A bound past what a
     * {@code long} of nanoseconds holds is taken as that limit, so it clips or misses the file
     * as the instant it names would.
     *
     * @throws Outside when the window and the file do not overlap, the two bounds given are not
     *                 in order, or a time of day falls on more than one day of the file
     */
    public Interval resolve(final Interval file, final String name) {
        final long startNanos = fromOrNull == null ? file.start() : at(fromOrNull, file, name);
        final long endNanos = toOrNull == null ? file.end() : at(toOrNull, file, name);
        // Two bounds held at the same limit are equal without being out of order: the clip below
        // refuses them as outside the recording.
        if (fromOrNull != null && toOrNull != null && startNanos >= endNanos && startNanos != Long.MAX_VALUE
                && endNanos != Long.MIN_VALUE) {
            throw new Outside("Set --from earlier than --to [from=" + fromOrNull.text() + ", to=" + toOrNull.text()
                    + ", file=" + name + ", start=" + Instant.ofEpochSecond(0, file.start()) + ", end="
                    + Instant.ofEpochSecond(0, file.end()) + "].");
        }
        final long clippedStartNanos = Math.max(startNanos, file.start());
        final long clippedEndNanos = Math.min(endNanos, file.end());
        if (clippedStartNanos >= clippedEndNanos) {
            throw new Outside("The selected times do not overlap this recording. Use a time within its start and end "
                    + "[from=" + describe(fromOrNull, "recording start") + ", to=" + describe(toOrNull, "recording end")
                    + ", file=" + name + ", start=" + Instant.ofEpochSecond(0, file.start()) + ", end="
                    + Instant.ofEpochSecond(0, file.end()) + "].");
        }
        return new Interval(clippedStartNanos, clippedEndNanos);
    }

    private static String describe(final Bound boundOrNull, final String omitted) {
        return boundOrNull == null ? omitted : boundOrNull.text();
    }

    private static long at(final Bound b, final Interval file, final String name) {
        return switch (b.kind()) {
            case FROM_START -> saturatedSum(file.start(), b.offsetNanos());
            case FROM_END -> saturatedSum(file.end(), -b.offsetNanos());
            case INSTANT -> b.epochNanos();
            case TIME_OF_DAY -> timeOfDay(b, file, name);
        };
    }

    /**
     * {@code HH:MM} on the UTC day of the file it falls inside, {@code [start, end)}: a recording
     * from 23:50 to 00:20 takes {@code 00:05} on its second day. When it falls inside none, the
     * last day if it lands at or after the end there, else the first day, so the clip places it
     * after or before the file.
     */
    private static long timeOfDay(final Bound b, final Interval file, final String name) {
        final LocalDate first = Instant.ofEpochSecond(0, file.start()).atZone(ZoneOffset.UTC).toLocalDate();
        final LocalDate last = Instant.ofEpochSecond(0, file.end()).atZone(ZoneOffset.UTC).toLocalDate();
        final long onLastDayNanos = Events.nanos(last.atTime(b.timeOfDayOrNull()).toInstant(ZoneOffset.UTC));
        long insideNanos = onLastDayNanos >= file.end() ? onLastDayNanos
                : Events.nanos(first.atTime(b.timeOfDayOrNull()).toInstant(ZoneOffset.UTC));
        int inside = 0;
        for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
            final long atNanos = Events.nanos(day.atTime(b.timeOfDayOrNull()).toInstant(ZoneOffset.UTC));
            if (atNanos >= file.start() && atNanos < file.end()) {
                insideNanos = atNanos;
                inside++;
            }
        }
        if (inside > 1) {
            throw new Outside("This UTC time occurs on more than one day of the recording. Include the date, for "
                    + "example 2026-09-22T15:15:00Z [value=" + b.text() + ", file=" + name + "].");
        }
        return insideNanos;
    }

    private static long saturatedSum(final long a, final long b) {
        try {
            return Math.addExact(a, b);
        } catch (final ArithmeticException _) {
            return b > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
    }

    /** {@link Events#nanos}, held at the {@code long} limits for an instant past them (1677, 2262). */
    private static long saturatedNanos(final Instant at) {
        try {
            return Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000_000L), at.getNano());
        } catch (final ArithmeticException _) {
            return at.getEpochSecond() > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
    }

    /**
     * A window bound before it meets a file: {@code offsetNanos} for {@code +D} and {@code -D},
     * {@code epochNanos} for an instant, {@code timeOfDayOrNull} for {@code HH:MM} (null for the
     * other kinds).
     */
    public record Bound(String text, Kind kind, long offsetNanos, long epochNanos, LocalTime timeOfDayOrNull) {
    }

    /** How a bound names its instant. */
    public enum Kind { FROM_START, FROM_END, TIME_OF_DAY, INSTANT }

    /** The window cannot apply to a file: no overlap, bounds out of order, or an ambiguous time of day. */
    public static final class Outside extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        Outside(final String message) {
            super(message);
        }
    }
}
