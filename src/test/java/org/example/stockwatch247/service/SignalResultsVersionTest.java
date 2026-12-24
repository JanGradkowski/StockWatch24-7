package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.HarmonicStopStatus;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.service.results.SignalResultsPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The signal results page reads what these policies store, so a change here has to be a decision there. */
class SignalResultsVersionTest {
    /**
     * Fails when a trade plan gets a new version. Decide whether its results can be added to today's: the same entry at
     * the next open, stop fills and stop-first rule. Then add it to COMPARABLE_VERSIONS, or replace the old one.
     */
    @Test
    void resultsOfTheCurrentTradePlansAreCounted() {
        assertThat(SignalResultsPolicy.COMPARABLE_VERSIONS).contains(CandlestickSignalLifecyclePolicy.RISK_REWARD_VERSION,
                ElliottTradePlanPolicy.VERSION, HarmonicStopPlanPolicy.VERSION);
    }

    @Test
    void aHarmonicTradeClosedByTimeAfterItsFirstTargetSaysSo() {
        // Buy at 100, stop 95, targets 105 and 110: day two reaches the first, then neither the second nor breakeven.
        List<Candle> bars = List.of(new Candle("AAA", "1d", 86_400L, 100.0, 104.0, 99.0, 103.0, 1L),
                new Candle("AAA", "1d", 172_800L, 103.0, 106.0, 102.0, 105.0, 1L),
                new Candle("AAA", "1d", 259_200L, 105.0, 107.0, 103.0, 104.0, 1L));
        var exit = HarmonicStopPlanService.replayScaleOut(TradeSignal.BUY, 100, 95, 105, 110.0, bars, 3);
        assertThat(exit.status()).isEqualTo(HarmonicStopStatus.TIME_STOPPED);
        assertThat(exit.reason()).startsWith(SignalResultsPolicy.FIRST_TARGET_REASON);
    }
}
