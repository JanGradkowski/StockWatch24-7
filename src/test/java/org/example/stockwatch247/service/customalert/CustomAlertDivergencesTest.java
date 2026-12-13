package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.service.chartindicator.TaMath;
import org.example.stockwatch247.service.customalert.CustomAlertDivergences.Hit;
import org.example.stockwatch247.service.customalert.CustomAlertDivergences.Settings;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The divergence rules of docs/custom-alert-rsi-divergence-plan.md, "Precise rules", on hand-drawn charts. */
class CustomAlertDivergencesTest {
    /** Candles before each chart's own, falling steadily, so the 14-candle ATR is known and no swing low forms. */
    private static final int W = 15;

    /** A chart drawn candle by candle: low, high, close and RSI. */
    private static final class Chart {
        final List<double[]> candles = new ArrayList<>();

        Chart() {
            for (int index = 0; index < W; index++) add(140 - 2 * index, 50);
        }

        /** A candle two wide, closing in the middle. */
        Chart add(double low, double rsi) {
            return add(low, low + 2, low + 1, rsi);
        }

        Chart add(double low, double high, double close, double rsi) {
            candles.add(new double[]{low, high, close, rsi});
            return this;
        }

        /** Sets the RSI of one of the chart's own candles (counted after the warm-up). */
        Chart rsi(int index, double rsi) {
            candles.get(W + index)[3] = rsi;
            return this;
        }

        double[] column(int column) {
            return candles.stream().mapToDouble(candle -> candle[column]).toArray();
        }

        List<Hit> find(Settings settings) {
            return CustomAlertDivergences.find(column(1), column(0), column(2), column(3), settings);
        }

        /** The same chart upside down: highs become lows around 200, and RSI r becomes 100 - r. */
        Chart mirrored() {
            Chart mirror = new Chart();
            mirror.candles.clear();
            for (double[] candle : candles) mirror.add(200 - candle[1], 200 - candle[0], 200 - candle[2], 100 - candle[3]);
            return mirror;
        }
    }

    private static Settings settings(boolean bullish, Set<String> kinds, String confirm) {
        return new Settings(bullish, !bullish, kinds, 4, 30, 3, 30.0, 70.0, confirm, 5);
    }

    private static Settings regular(String confirm) {
        return settings(true, Set.of("REGULAR"), confirm);
    }

    /**
     * A first low of 100 at candle 4 with RSI 25, a second low {@code second} at candle 10 with RSI {@code rsi}; the
     * candle after it stays inside, and the one after that closes above the second low's high (the turn). Then price
     * rises to close above 108, the highest high between the lows (the breakout), at candle 15.
     */
    private static Chart chart(double second, double rsi) {
        return new Chart()
                .add(108, 45).add(106, 40).add(104, 33).add(102, 30)
                .add(100, 25)
                .add(102, 29).add(104, 35).add(106, 45).add(105, 48).add(103, 44)
                .add(second, rsi)
                .add(second + 0.5, second + 2.5, second + 1.5, rsi + 3)
                .add(second + 1, second + 4, second + 3.5, rsi + 8)
                .add(second + 2, 106, 104, 55).add(104, 107, 106, 58).add(106, 110, 109, 62);
    }

    @Test
    void aRegularBullishDivergenceCountsOnTheTurnWithBothLows() {
        List<Hit> hits = chart(97, 35).find(regular("TURN"));

        assertThat(hits).hasSize(1);
        Hit hit = hits.getFirst();
        assertThat(hit.at()).as("candle 12 closes above 99, the second low's high").isEqualTo(W + 12);
        assertThat(hit.bullish()).isTrue();
        assertThat(hit.kind()).isEqualTo("REGULAR");
        assertThat(hit.first()).isEqualTo(new CustomAlertDivergences.Point(W + 4, 100, 25));
        assertThat(hit.second()).isEqualTo(new CustomAlertDivergences.Point(W + 10, 97, 35));
        assertThat(hit.confirm()).isEqualTo("TURN");
        assertThat(hit.confirmedAt()).isEqualTo(W + 12);
        assertThat(hit.level()).isEqualTo(99.0);
    }

    @Test
    void withoutConfirmationTheSecondLowsOwnCandleCounts() {
        List<Hit> hits = chart(97, 35).find(regular("NONE"));

        assertThat(hits).extracting(Hit::at).containsExactly(W + 10);
        assertThat(hits.getFirst().confirmedAt()).isNull();
        assertThat(hits.getFirst().level()).isNull();
    }

    @Test
    void aBreakoutWaitsForACloseAboveTheHighestHighBetweenTheLows() {
        List<Hit> hits = chart(97, 35).find(regular("BREAKOUT"));

        assertThat(hits).extracting(Hit::at).as("109 closes above 108, the high of candle 7").containsExactly(W + 15);
        assertThat(hits.getFirst().level()).isEqualTo(108.0);
    }

    @Test
    void theKindFollowsWhereTheSecondLowIs() {
        Set<String> all = Set.of("REGULAR", "HIDDEN", "EXAGGERATED");
        assertThat(chart(97, 35).find(settings(true, all, "TURN"))).extracting(Hit::kind).containsExactly("REGULAR");
        // About the same low: 0.2 apart, well inside a quarter of the candles' average range.
        assertThat(chart(100.2, 35).find(settings(true, all, "TURN"))).extracting(Hit::kind).containsExactly("EXAGGERATED");
        // A higher low with a lower RSI low.
        assertThat(chart(102, 20).find(settings(true, all, "TURN"))).extracting(Hit::kind).containsExactly("HIDDEN");
        assertThat(chart(102, 20).find(regular("TURN"))).as("only the kinds asked for").isEmpty();
        assertThat(chart(97, 20).find(settings(true, all, "TURN"))).as("a lower low with a lower RSI agrees").isEmpty();
        assertThat(chart(97, 26).find(regular("TURN"))).as("RSI only one point higher").isEmpty();
    }

    @Test
    void theOversoldFilterAppliesToRegularAndExaggeratedOnly() {
        // The first low's RSI is 35: not oversold.
        Chart regular = chart(97, 45).rsi(2, 40).rsi(3, 38).rsi(4, 35).rsi(5, 37).rsi(6, 39).rsi(7, 50).rsi(8, 52).rsi(9, 50);
        assertThat(regular.find(regular("TURN"))).isEmpty();
        assertThat(regular.find(new Settings(true, false, Set.of("REGULAR"), 4, 30, 3, null, null, "TURN", 5)))
                .as("with the filter off").hasSize(1);

        Chart hidden = chart(102, 30).rsi(2, 40).rsi(3, 38).rsi(4, 35).rsi(5, 37).rsi(6, 39).rsi(7, 50).rsi(8, 52).rsi(9, 50);
        assertThat(hidden.find(settings(true, Set.of("HIDDEN"), "TURN"))).as("hidden divergences happen above 30").hasSize(1);
    }

    @Test
    void theLowsMustBeWithinTheChosenDistance() {
        Chart chart = chart(97, 35);
        assertThat(chart.find(new Settings(true, false, Set.of("REGULAR"), 7, 30, 3, 30.0, 70.0, "TURN", 5))).as("6 apart, at least 7").isEmpty();
        assertThat(chart.find(new Settings(true, false, Set.of("REGULAR"), 2, 5, 3, 30.0, 70.0, "TURN", 5))).as("6 apart, at most 5").isEmpty();
        assertThat(chart.find(new Settings(true, false, Set.of("REGULAR"), 6, 6, 3, 30.0, 70.0, "TURN", 5))).hasSize(1);
    }

    @Test
    void anRsiDipBetweenTheLowsBreaksTheLine() {
        // Candle 7's RSI of 28 sits below the line from 25 to 35 (30 there).
        assertThat(chart(97, 35).rsi(7, 28).find(regular("TURN"))).isEmpty();
        assertThat(chart(97, 35).rsi(7, 31).find(regular("TURN"))).hasSize(1);
    }

    @Test
    void aTurnThatComesTooLateDoesNotCount() {
        Chart chart = chart(97, 35);
        assertThat(chart.find(new Settings(true, false, Set.of("REGULAR"), 4, 30, 3, 30.0, 70.0, "TURN", 1))).isEmpty();
        assertThat(chart.find(new Settings(true, false, Set.of("REGULAR"), 4, 30, 3, 30.0, 70.0, "TURN", 2))).hasSize(1);
    }

    @Test
    void aBrokenSecondLowHandsOverToTheNewLow() {
        // Candle 11 undercuts 97; candle 12 closes above 99 (97's high) and above 98 (the new low's high).
        Chart chart = new Chart()
                .add(108, 45).add(106, 40).add(104, 33).add(102, 30)
                .add(100, 25)
                .add(102, 29).add(104, 35).add(106, 45).add(105, 48).add(103, 44)
                .add(97, 35).add(96.5, 98, 97.5, 36).add(97, 99.5, 99.2, 42);

        List<Hit> hits = chart.find(regular("TURN"));
        assertThat(hits).hasSize(1);
        assertThat(hits.getFirst().second().index()).isEqualTo(W + 11);
        assertThat(hits.getFirst().second().price()).isEqualTo(96.5);
        assertThat(hits.getFirst().level()).isEqualTo(98.0);
    }

    @Test
    void bearishDivergencesAreTheBullishRulesUpsideDown() {
        for (String confirm : List.of("TURN", "BREAKOUT", "NONE")) {
            for (double[] second : new double[][]{{97, 35}, {100.2, 35}, {102, 20}}) {
                Chart chart = chart(second[0], second[1]);
                Set<String> all = Set.of("REGULAR", "HIDDEN", "EXAGGERATED");
                List<Hit> bullish = chart.find(settings(true, all, confirm));
                List<Hit> bearish = chart.mirrored().find(settings(false, all, confirm));

                assertThat(bearish).as(confirm + " " + second[0]).hasSameSizeAs(bullish).isNotEmpty();
                for (int index = 0; index < bullish.size(); index++) {
                    Hit up = bullish.get(index);
                    Hit down = bearish.get(index);
                    assertThat(down.bullish()).isFalse();
                    assertThat(down.at()).isEqualTo(up.at());
                    assertThat(down.kind()).isEqualTo(up.kind());
                    assertThat(down.first().index()).isEqualTo(up.first().index());
                    assertThat(down.first().price()).as("the first high").isEqualTo(200 - up.first().price());
                    assertThat(down.first().oscillator()).isEqualTo(100 - up.first().oscillator());
                    assertThat(down.second().price()).isEqualTo(200 - up.second().price());
                    if (up.level() != null) assertThat(down.level()).isEqualTo(200 - up.level());
                }
            }
        }
    }

    @Test
    void aHitReadsNothingAfterItsCandle() {
        Random random = new Random(7);
        int size = 700;
        double[] close = new double[size];
        double[] high = new double[size];
        double[] low = new double[size];
        double price = 100;
        for (int at = 0; at < size; at++) {
            price = Math.max(5, price * (1 + random.nextGaussian() * 0.02));
            close[at] = price;
            high[at] = price * (1 + random.nextDouble() * 0.015);
            low[at] = price * (1 - random.nextDouble() * 0.015);
        }
        double[] rsi = TaMath.rsi(close, 14);
        Set<String> all = Set.of("REGULAR", "HIDDEN", "EXAGGERATED");
        for (String confirm : List.of("TURN", "BREAKOUT", "NONE")) {
            Settings settings = new Settings(true, true, all, 5, 60, 5, null, null, confirm, 10);
            List<Hit> full = CustomAlertDivergences.find(high, low, close, rsi, settings);
            assertThat(full).as(confirm + ": a random walk diverges now and then").hasSizeGreaterThan(5);
            for (int length = 40; length <= size; length += 9) {
                int n = length;
                List<Hit> prefix = CustomAlertDivergences.find(java.util.Arrays.copyOf(high, n), java.util.Arrays.copyOf(low, n),
                        java.util.Arrays.copyOf(close, n), java.util.Arrays.copyOf(rsi, n), settings);
                assertThat(prefix).as(confirm + " after " + n + " candles").isEqualTo(full.stream().filter(hit -> hit.at() < n).toList());
            }
        }
    }
}
