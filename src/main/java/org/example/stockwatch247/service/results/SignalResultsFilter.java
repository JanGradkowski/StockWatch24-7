package org.example.stockwatch247.service.results;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * Which signals the results page adds up. Values come from the address; an unknown one means no filter.
 *
 * @param interval  {@code DAILY}, {@code WEEKLY}, {@code MONTHLY} or null
 * @param buy       true for buy signals, false for sell signals, null for both
 * @param qualified true for qualified trades, false for projections, null for both
 * @param from      first entry date, inclusive
 * @param to        last entry date, inclusive
 * @param early     true to count signals that ended before their time limit passed as well
 * @param pattern   one row's key, such as {@code elliott.WAVE_III_END}, or null for the whole report
 */
public record SignalResultsFilter(SignalFamily family, String interval, Boolean buy, Boolean qualified, LocalDate from, LocalDate to,
                                  boolean early, String pattern) {
    public static final List<String> INTERVALS = List.of("DAILY", "WEEKLY", "MONTHLY");
    public static final SignalResultsFilter NONE = new SignalResultsFilter(null, null, null, null, null, null, false, null);

    public static SignalResultsFilter of(String family, String interval, String side, String plan, String from, String to,
                                         String early, String pattern) {
        String span = word(interval).toUpperCase(Locale.ROOT);
        String row = pattern == null ? "" : pattern.trim();
        int dot = row.indexOf('.');
        SignalFamily rowFamily = dot < 0 ? null : SignalFamily.of(row.substring(0, dot));
        if (rowFamily != null && !rowFamily.has(row.substring(dot + 1))) rowFamily = null;
        return new SignalResultsFilter(rowFamily != null ? rowFamily : SignalFamily.of(family),
                INTERVALS.contains(span) ? span : null,
                choice(side, "buy", "sell"), choice(plan, "qualified", "projection"), date(from), date(to),
                "1".equals(early), rowFamily != null ? row : null);
    }

    private static String word(String value) { return value == null ? "" : value.trim().toLowerCase(Locale.ROOT); }

    private static Boolean choice(String value, String yes, String no) {
        String word = word(value);
        return word.equals(yes) ? Boolean.TRUE : word.equals(no) ? Boolean.FALSE : null;
    }

    private static LocalDate date(String value) {
        try {
            LocalDate date = value == null || value.isBlank() ? null : LocalDate.parse(value.trim());
            return date == null || date.getYear() < 1900 || date.getYear() > 9999 ? null : date;
        } catch (DateTimeException notADate) {
            return null;
        }
    }

    public SignalResultsFilter withFamily(SignalFamily other) {
        return new SignalResultsFilter(other, interval, buy, qualified, from, to, early, null);
    }

    public SignalResultsFilter withQualified(Boolean other) {
        return new SignalResultsFilter(family, interval, buy, other, from, to, early, pattern);
    }

    public SignalResultsFilter withPattern(String key) {
        return new SignalResultsFilter(family, interval, buy, qualified, from, to, early, key);
    }

    public SignalResultsFilter withEarly(boolean other) {
        return new SignalResultsFilter(family, interval, buy, qualified, from, to, other, pattern);
    }

    /** True when something besides the family button or the opened row narrows the signals. */
    public boolean narrowed() { return interval != null || buy != null || qualified != null || from != null || to != null; }

    /** True for a matching signal that is added up. */
    public boolean counts(SignalResult signal) {
        return accepts(signal) && (signal.group() == SignalResultGroup.COUNTED || early && signal.group() == SignalResultGroup.EARLY);
    }

    /** True for a signal the filters match, counted or not. */
    public boolean accepts(SignalResult signal) {
        return (family == null || family == signal.family())
                && (pattern == null || pattern.equals(signal.key()))
                && (interval == null || interval.equals(signal.interval()))
                && (buy == null || buy == signal.buy())
                && (qualified == null || qualified == signal.qualified())
                && (from == null || !signal.started().isBefore(from))
                && (to == null || !signal.started().isAfter(to));
    }
}
