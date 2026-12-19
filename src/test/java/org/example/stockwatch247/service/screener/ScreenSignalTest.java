package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Plan §6.6, PR G: a match's signal is its newest passed event, and its age the closes that came after it. */
class ScreenSignalTest {

    private static final long DAY = 86_400;
    private static final List<Candle> SERIES = IntStream.range(0, 10)
            .mapToObj(day -> new Candle("AAPL", "1d", day * DAY, 1, 1, 1, 1.0, 1L)).toList();

    @Test
    void theSignalIsTheNewestPassedDetectionConfirmationOrCandle() {
        CustomAlertEvaluator.Result result = result(
                condition(true, Map.of("detectedAt", 3 * DAY, "confirmedAt", 6 * DAY)),
                condition(true, Map.of("at", 5 * DAY)),
                condition(false, Map.of("at", 9 * DAY)));
        assertThat(ScreenEvaluator.latestSignal(result)).as("a confirmed pattern counts its confirmation; failed conditions don't count")
                .isEqualTo(6 * DAY);
        assertThat(ScreenEvaluator.latestSignal(result(condition(true, Map.of("value", 12.5))))).isNull();
    }

    @Test
    void theAgeCountsTheClosesAfterTheSignal() {
        assertThat(ScreenEvaluator.signalAge(SERIES, 9 * DAY)).isZero();
        assertThat(ScreenEvaluator.signalAge(SERIES, 6 * DAY)).isEqualTo(3);
        assertThat(ScreenEvaluator.signalAge(SERIES, null)).isNull();
    }

    @Test
    void aRowsSparklineDrawsItsLast30Closes() {
        List<Candle> series = IntStream.range(0, 40)
                .mapToObj(day -> new Candle("AAPL", "1d", day * DAY, 1, 1, 1, day == 35 ? null : 100.0 + day, 1L)).toList();
        List<Double> closes = ScreenEvaluator.recentCloses(series);
        assertThat(closes).as("the last 30 candles, without the one with no close").hasSize(29).startsWith(110.0).endsWith(139.0);
        assertThat(ScreenEvaluator.recentCloses(SERIES.subList(0, 1))).hasSize(1);
    }

    private static CustomAlertEvaluator.ConditionResult condition(boolean passed, Map<String, Object> facts) {
        return new CustomAlertEvaluator.ConditionResult("c", "PATTERN", passed, true, facts);
    }

    private static CustomAlertEvaluator.Result result(CustomAlertEvaluator.ConditionResult... conditions) {
        return new CustomAlertEvaluator.Result(true, true, conditions.length, conditions.length, List.of(conditions), List.of());
    }
}
