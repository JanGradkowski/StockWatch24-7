package org.example.stockwatch247.service.results;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

/**
 * How a group of finished signals ended.
 *
 * @param finished  how many: {@code target + stopped + time}
 * @param qualified how many of them were trades within the risk limits
 * @param average   the plain mean of their results in percent, before costs; null for none
 * @param median    the middle result; one stock with large moves cannot pull it
 * @param market    the same signals beside the index, or null without index candles
 * @param stocks    different stocks
 * @param first     the first entry date
 * @param last      the last entry date
 */
public record SignalTally(int finished, int target, int stopped, int time, int qualified, Double average, Double median,
                          Market market, int stocks, LocalDate first, LocalDate last) {
    /** No percentage and no average is shown below this many finished signals. */
    public static final int MINIMUM = 10;
    /** Below this many the figures come with a warning that they can still change a lot. */
    public static final int FEW = 30;

    /**
     * The index over the same days in the same direction.
     *
     * @param signals the signals that have index candles
     * @param index   the index's mean change for those
     * @param average the mean result of exactly those
     */
    public record Market(int signals, double index, double average) {
    }

    public static SignalTally of(Collection<SignalResult> finished) {
        List<SignalResult> compared = finished.stream().filter(signal -> signal.market() != null).toList();
        List<Double> results = finished.stream().map(SignalResult::result).toList();
        return new SignalTally(finished.size(), count(finished, SignalEnding.TARGET), count(finished, SignalEnding.STOPPED),
                count(finished, SignalEnding.TIME), (int) finished.stream().filter(SignalResult::qualified).count(),
                mean(results), median(results),
                compared.isEmpty() ? null : new Market(compared.size(), mean(compared.stream().map(SignalResult::market).toList()),
                        mean(compared.stream().map(SignalResult::result).toList())),
                (int) finished.stream().map(SignalResult::stockId).distinct().count(),
                finished.stream().map(SignalResult::started).min(LocalDate::compareTo).orElse(null),
                finished.stream().map(SignalResult::started).max(LocalDate::compareTo).orElse(null));
    }

    private static int count(Collection<SignalResult> signals, SignalEnding ending) {
        return (int) signals.stream().filter(signal -> signal.ending() == ending).count();
    }

    static Double mean(List<Double> values) {
        return values.isEmpty() ? null : values.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    }

    static Double median(List<Double> values) {
        if (values.isEmpty()) return null;
        double[] sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
    }

    public boolean any() { return finished > 0; }

    /** Enough finished signals for percentages and an average. */
    public boolean enough() { return finished >= MINIMUM; }

    public boolean few() { return finished < FEW; }

    public int projections() { return finished - qualified; }

    public int targetPercent() { return percent(target); }

    public int stoppedPercent() { return percent(stopped); }

    public int timePercent() { return percent(time); }

    private int percent(int part) { return finished == 0 ? 0 : (int) Math.round(part * 100.0 / finished); }
}
