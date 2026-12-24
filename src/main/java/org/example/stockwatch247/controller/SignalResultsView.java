package org.example.stockwatch247.controller;

import org.example.stockwatch247.i18n.Messages;
import org.example.stockwatch247.service.results.SignalFamily;
import org.example.stockwatch247.service.results.SignalResultsFilter;
import org.example.stockwatch247.service.results.SignalResultsReport;
import org.example.stockwatch247.service.results.SignalTally;
import org.springframework.web.util.UriComponentsBuilder;

import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** What the results page's template needs besides the numbers: names, addresses that keep the filters, and formats. */
public final class SignalResultsView {
    static final String PATH = "/signals/results";
    /** Gap between two parts of the bar, in hundredths of its width. */
    private static final double GAP = 0.6;

    private final SignalResultsFilter filter;
    private final Messages messages;
    private final Locale locale;

    SignalResultsView(SignalResultsFilter filter, Messages messages, Locale locale) {
        this.filter = filter;
        this.messages = messages;
        this.locale = locale;
    }

    // ---- names

    public String name(SignalResultsReport.Row row) { return name(row.family(), row.pattern()); }

    /** The name of a row's key, such as {@code elliott.WAVE_II_END}. */
    public String name(String key) {
        int dot = key.indexOf('.');
        return name(SignalFamily.of(key.substring(0, dot)), key.substring(dot + 1));
    }

    private String name(SignalFamily family, String pattern) {
        return messages.get(locale, switch (family) {
            case CANDLESTICK -> "pattern." + pattern;
            case ELLIOTT -> "signalResults.stage." + pattern;
            case HARMONIC -> "harmonic.pattern." + pattern;
        });
    }

    // ---- addresses

    public String all() { return address(filter.withFamily(null), 0); }

    public String family(String key) { return address(filter.withFamily(SignalFamily.of(key)), 0); }

    /** The signals behind a row. */
    public String pattern(SignalResultsReport.Row row) { return address(filter.withPattern(row.key()), 0); }

    /** Back from one pattern to the report. */
    public String report() { return address(filter.withFamily(null), 0); }

    /** This page with the same filters. */
    public String here() { return address(filter, 0); }

    public String early(boolean counted) { return address(filter.withEarly(counted), 0); }

    /** The same family or pattern with every other filter removed. */
    public String cleared() {
        return address(new SignalResultsFilter(filter.family(), null, null, null, null, null, false, filter.pattern()), 0);
    }

    static String address(SignalResultsFilter filter, int page) {
        var address = UriComponentsBuilder.fromPath(PATH);
        // A pattern's key names its family.
        if (filter.pattern() != null) address.queryParam("pattern", filter.pattern());
        else if (filter.family() != null) address.queryParam("family", filter.family().key());
        if (filter.interval() != null) address.queryParam("interval", filter.interval().toLowerCase(Locale.ROOT));
        if (filter.buy() != null) address.queryParam("side", filter.buy() ? "buy" : "sell");
        if (filter.qualified() != null) address.queryParam("plan", filter.qualified() ? "qualified" : "projection");
        if (filter.from() != null) address.queryParam("from", filter.from());
        if (filter.to() != null) address.queryParam("to", filter.to());
        if (filter.early()) address.queryParam("early", 1);
        if (page > 0) address.queryParam("page", page);
        return address.build().toUriString();
    }

    // ---- numbers and dates

    /** A change with its sign and one decimal, such as "+1.4%" or "−0.8%"; "0.0%" has none. */
    public String change(Double percent) {
        if (percent == null) return "—";
        NumberFormat format = NumberFormat.getNumberInstance(locale);
        format.setMinimumFractionDigits(1);
        format.setMaximumFractionDigits(1);
        format.setRoundingMode(java.math.RoundingMode.HALF_UP);
        long tenths = tenths(percent);
        return (tenths > 0 ? "+" : tenths < 0 ? "−" : "") + format.format(Math.abs(tenths) / 10.0) + "%";
    }

    /** The class that colours a gain or loss; none for a change shown as zero. */
    public String tone(Double percent) {
        long tenths = percent == null ? 0 : tenths(percent);
        return tenths > 0 ? "is-up" : tenths < 0 ? "is-down" : "";
    }

    /** An average is coloured only when enough signals stand behind it. */
    public String tone(SignalTally tally) { return tally.few() ? "" : tone(tally.average()); }

    private static long tenths(double percent) { return Math.round(Math.abs(percent) * 10) * (percent < 0 ? -1 : 1); }

    /** A date such as "2 Sep 2026", with spaces a line cannot break at. */
    public String date(LocalDate date) {
        return date == null ? "" : DateTimeFormatter.ofPattern(messages.get(locale, "signalResults.datePattern"), locale).format(date).replace(' ', '\u00a0');
    }

    // ---- the bar

    /** One part of the bar: its class and place in hundredths of the bar's width. */
    public record Segment(String kind, double x, double width) {
    }

    /** Reached target, stopped out and ran out of time, in that order, with a small gap between them. */
    public List<Segment> bar(SignalTally tally) {
        var parts = new java.util.ArrayList<Segment>();
        int[] counts = {tally.target(), tally.stopped(), tally.time()};
        String[] kinds = {"is-target", "is-stopped", "is-time"};
        double x = 0;
        for (int part = 0; part < counts.length; part++) {
            if (counts[part] == 0) continue;
            double width = counts[part] * 100.0 / tally.finished();
            boolean last = x + width > 99.999;
            parts.add(new Segment(kinds[part], round(x), round(Math.max(0.4, width - (last ? 0 : GAP)))));
            x += width;
        }
        return parts;
    }

    private static double round(double value) { return Math.round(value * 100) / 100.0; }
}
