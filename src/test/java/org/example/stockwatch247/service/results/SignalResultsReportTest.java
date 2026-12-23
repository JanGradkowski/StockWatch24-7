package org.example.stockwatch247.service.results;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class SignalResultsReportTest {
    private static final long DAY = 86_400L;
    private static final long START = 1_704_067_200L; // 1 January 2024
    private long next = 1;

    @Test
    void theSharesTheAverageAndTheMedianComeFromTheCountedSignals() {
        List<SignalResult> signals = new ArrayList<>();
        for (int i = 0; i < 6; i++) signals.add(result("HAMMER", SignalEnding.TARGET, 5.0, true, 1.0));
        for (int i = 0; i < 5; i++) signals.add(result("HAMMER", SignalEnding.STOPPED, -4.0, false, -1.0));
        signals.add(result("HAMMER", SignalEnding.TIME, -19.0, false, null));
        signals.add(group(result("HAMMER", SignalEnding.TARGET, 50.0, true, null), SignalResultGroup.EARLY));
        signals.add(group(result("HAMMER", SignalEnding.STOPPED, -8.0, true, null), SignalResultGroup.DELETED));
        signals.add(group(result("HAMMER", null, null, true, null), SignalResultGroup.OPEN));

        SignalResultsReport report = SignalResultsReport.of(signals, SignalResultsFilter.NONE);
        SignalTally total = report.total();
        assertThat(total.finished()).isEqualTo(12).isEqualTo(total.target() + total.stopped() + total.time());
        assertThat(List.of(total.targetPercent(), total.stoppedPercent(), total.timePercent())).containsExactly(50, 42, 8);
        assertThat(total.average()).isCloseTo((6 * 5.0 - 5 * 4.0 - 19.0) / 12, within(1e-9));
        assertThat(total.median()).isCloseTo(0.5, within(1e-9));
        assertThat(total.qualified()).isEqualTo(6);
        assertThat(total.projections()).isEqualTo(6);
        // The index is compared with exactly the signals that have index candles.
        assertThat(total.market().signals()).isEqualTo(11);
        assertThat(total.market().index()).isCloseTo(1.0 / 11, within(1e-9));
        assertThat(total.market().average()).isCloseTo(10.0 / 11, within(1e-9));
        assertThat(report.qualified().finished() + report.projections().finished()).isEqualTo(total.finished());
        assertThat(report.qualified().targetPercent()).isEqualTo(100);
        assertThat(report.projections().targetPercent()).isZero();

        assertThat(report.left(SignalResultGroup.EARLY).signals()).isEqualTo(1);
        assertThat(report.left(SignalResultGroup.OPEN)).isEqualTo(new SignalResultsReport.Left(1, 0, null));
        assertThat(report.left(SignalResultGroup.DELETED)).isEqualTo(new SignalResultsReport.Left(1, 1, -8.0));
        assertThat(report.left(SignalResultGroup.DUPLICATE).signals()).isZero();
        assertThat(report.leftOut()).isEqualTo(3);

        // Asked for, the early ones are counted and no longer listed as left out.
        SignalResultsReport early = SignalResultsReport.of(signals, SignalResultsFilter.NONE.withEarly(true));
        assertThat(early.total().finished()).isEqualTo(13);
        assertThat(early.left(SignalResultGroup.EARLY).signals()).isZero();
    }

    @Test
    void patternsUnderTenHaveNoRowButStayInTheTotals() {
        List<SignalResult> signals = new ArrayList<>();
        for (int i = 0; i < 9; i++) signals.add(result("DOJI", SignalEnding.TARGET, 1.0, true, null));
        for (int i = 0; i < 10; i++) signals.add(result("HAMMER", SignalEnding.STOPPED, -1.0, true, null));
        for (int i = 0; i < 29; i++) signals.add(result("MORNING_STAR", SignalEnding.STOPPED, -3.0, true, null));
        for (int i = 0; i < 30; i++) signals.add(result("EVENING_STAR", SignalEnding.STOPPED, -2.0, true, null));
        SignalResultsReport report = SignalResultsReport.of(signals, SignalResultsFilter.NONE);
        // Ordered by how many signals, not by how good they look.
        assertThat(report.rows()).extracting(SignalResultsReport.Row::pattern).containsExactly("EVENING_STAR", "MORNING_STAR", "HAMMER");
        assertThat(report.rows()).extracting(row -> row.tally().few()).containsExactly(false, true, true);
        assertThat(report.small()).extracting(SignalResultsReport.Row::key).containsExactly("candlestick.DOJI");
        assertThat(report.smallSignals()).isEqualTo(9);
        assertThat(report.total().finished()).isEqualTo(78);
        assertThat(report.small().getFirst().tally().enough()).isFalse();
    }

    @Test
    void theListBehindARowAddsUpToTheRow() {
        List<SignalResult> signals = new ArrayList<>();
        for (int i = 0; i < 12; i++) signals.add(result("HAMMER", SignalEnding.TARGET, 1.0, i % 2 == 0, null));
        signals.add(result("DOJI", SignalEnding.TARGET, 1.0, true, null));
        signals.add(group(result("HAMMER", SignalEnding.TARGET, 1.0, true, null), SignalResultGroup.EARLY));
        SignalResultsFilter filter = SignalResultsFilter.of(null, null, null, "qualified", null, null, null, "candlestick.HAMMER");
        List<SignalResult> listed = SignalResultsReport.listed(signals, filter);
        assertThat(listed).hasSize(SignalResultsReport.of(signals, filter).total().finished()).hasSize(6);
        assertThat(listed.getFirst().start()).isGreaterThan(listed.getLast().start());
        assertThat(SignalResultsReport.of(signals, filter.withPattern(null)).rows()).isEmpty();
    }

    @Test
    void filtersComeFromTheAddressAndAnUnknownValueMeansNoFilter() {
        SignalResultsFilter filter = SignalResultsFilter.of("Elliott", "weekly", "SELL", "projection", "2024-01-02", "2024-02-30", "1", null);
        assertThat(filter).isEqualTo(new SignalResultsFilter(SignalFamily.ELLIOTT, "WEEKLY", false, false, LocalDate.of(2024, 1, 2), null, true, null));
        assertThat(SignalResultsFilter.of("chart", "hourly", "hold", "all", "yesterday", "", "yes", "candlestick.<script>")).isEqualTo(SignalResultsFilter.NONE);
        // A row's key brings its family with it; a pattern of another family is not a row.
        assertThat(SignalResultsFilter.of("candlestick", null, null, null, null, null, null, "harmonic.AB_CD").family()).isEqualTo(SignalFamily.HARMONIC);
        assertThat(SignalResultsFilter.of(null, null, null, null, null, null, null, "candlestick.ELLIOTT_BULLISH_IMPULSE").pattern()).isNull();
        assertThat(SignalResultsFilter.of(null, null, null, null, null, null, null, "elliott.WAVE_II_END").withFamily(null)).isEqualTo(SignalResultsFilter.NONE);

        SignalResult first = result("HAMMER", SignalEnding.TARGET, 1.0, true, null);
        assertThat(between("2024-01-01", null).accepts(first)).isTrue();
        assertThat(between("2024-01-02", null).accepts(first)).isFalse();
        assertThat(between(null, "2024-01-01").accepts(first)).isTrue();
        assertThat(between(null, "2023-12-31").accepts(first)).isFalse();
    }

    private static SignalResultsFilter between(String from, String to) {
        return SignalResultsFilter.of(null, null, null, null, from, to, null, null);
    }

    private SignalResult result(String pattern, SignalEnding ending, Double result, boolean qualified, Double market) {
        long id = next++;
        long start = START + (id - 1) * DAY;
        return new SignalResult(id, SignalResultGroup.COUNTED, SignalFamily.CANDLESTICK, pattern, true, 7, "AAA", "A Inc.", "DAILY",
                qualified, start, ending == null ? null : start + DAY, ending, result, market, false);
    }

    private static SignalResult group(SignalResult s, SignalResultGroup group) {
        return new SignalResult(s.id(), group, s.family(), s.pattern(), s.buy(), s.stockId(), s.symbol(), s.company(), s.interval(),
                s.qualified(), s.start(), s.end(), s.ending(), s.result(), s.market(), s.foundLate());
    }
}
