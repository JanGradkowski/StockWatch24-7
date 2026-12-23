package org.example.stockwatch247.service.results;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * The report card: past signals added up by pattern. It only adds up the {@link SignalResult}s it is given and does
 * not know where they came from.
 *
 * @param total       every counted signal that matches the filter
 * @param qualified   the trades among them, always shown beside the projections
 * @param projections the plans that broke their risk limits, followed by the same rules
 * @param rows        patterns with at least {@link SignalTally#MINIMUM} finished signals, most signals first
 * @param small       the other patterns: part of the totals, but without a row
 * @param left        the matching signals that were not counted, by reason
 * @param foundLate   counted signals recorded only after their exit candle
 */
public record SignalResultsReport(SignalTally total, SignalTally qualified, SignalTally projections, List<Row> rows, List<Row> small,
                                  Map<SignalResultGroup, Left> left, int foundLate) {
    /** One pattern. */
    public record Row(SignalFamily family, String pattern, SignalTally tally) {
        public String key() { return family.key() + "." + pattern; }
    }

    /**
     * Signals left out for one reason.
     *
     * @param signals  how many
     * @param finished how many of them had a result under today's rules
     * @param average  the mean of those results in percent; null for none
     */
    public record Left(int signals, int finished, Double average) {
        static final Left NONE = new Left(0, 0, null);
    }

    public static SignalResultsReport of(Collection<SignalResult> signals, SignalResultsFilter filter) {
        List<SignalResult> counted = new ArrayList<>();
        Map<SignalResultGroup, List<SignalResult>> others = new EnumMap<>(SignalResultGroup.class);
        for (SignalResult signal : signals) {
            if (filter.counts(signal)) counted.add(signal);
            else if (filter.accepts(signal)) others.computeIfAbsent(signal.group(), group -> new ArrayList<>()).add(signal);
        }
        Map<String, List<SignalResult>> byPattern = counted.stream()
                .collect(Collectors.groupingBy(SignalResult::key, LinkedHashMap::new, Collectors.toList()));
        // Most signals first, never by result: with a handful of patterns the best-looking one is mostly luck.
        List<Row> rows = byPattern.values().stream()
                .map(group -> new Row(group.getFirst().family(), group.getFirst().pattern(), SignalTally.of(group)))
                .sorted(Comparator.comparingInt((Row row) -> -row.tally().finished()).thenComparing(Row::family).thenComparing(Row::pattern))
                .toList();
        Map<SignalResultGroup, Left> left = new EnumMap<>(SignalResultGroup.class);
        others.forEach((group, members) -> {
            List<Double> results = members.stream().map(SignalResult::result).filter(Objects::nonNull).toList();
            left.put(group, new Left(members.size(), results.size(), SignalTally.mean(results)));
        });
        return new SignalResultsReport(SignalTally.of(counted),
                SignalTally.of(counted.stream().filter(SignalResult::qualified).toList()),
                SignalTally.of(counted.stream().filter(signal -> !signal.qualified()).toList()),
                rows.stream().filter(row -> row.tally().enough()).toList(), rows.stream().filter(row -> !row.tally().enough()).toList(),
                left, (int) counted.stream().filter(SignalResult::foundLate).count());
    }

    /** The counted signals behind the figures, the newest entry first. */
    public static List<SignalResult> listed(Collection<SignalResult> signals, SignalResultsFilter filter) {
        return signals.stream().filter(filter::counts)
                .sorted(Comparator.comparingLong(SignalResult::start).thenComparingLong(SignalResult::id).reversed()).toList();
    }

    public Left left(SignalResultGroup group) { return left.getOrDefault(group, Left.NONE); }

    /** Counted signals in patterns without a row. */
    public int smallSignals() { return small.stream().mapToInt(row -> row.tally().finished()).sum(); }

    /** Matching signals that are not counted, for whatever reason. */
    public int leftOut() { return left.values().stream().mapToInt(Left::signals).sum(); }
}
