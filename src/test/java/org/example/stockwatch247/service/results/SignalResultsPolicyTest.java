package org.example.stockwatch247.service.results;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.example.stockwatch247.service.results.StoredSignal.DAY;
import static org.example.stockwatch247.service.results.StoredSignal.START;
import static org.example.stockwatch247.service.results.StoredSignal.elliott;
import static org.example.stockwatch247.service.results.StoredSignal.harmonic;
import static org.example.stockwatch247.service.results.StoredSignal.signal;

class SignalResultsPolicyTest {
    private static final MarketCandles NO_MARKET = new MarketCandles(new TreeMap<>());

    @Test
    void aBuyGainsWhenThePriceRisesAndASellWhenItFalls() {
        assertThat(judge(signal()).result()).isCloseTo(10.0, within(1e-9));
        SignalResult stopped = judge(signal().with(s -> {
            s.buy = false; s.status = "INVALIDATED"; s.stop = 104.0; s.target = 90.0; s.exit = 104.0;
        }));
        assertThat(stopped.result()).isCloseTo(-4.0, within(1e-9));
        assertThat(stopped.ending()).isEqualTo(SignalEnding.STOPPED);
        assertThat(stopped.group()).isEqualTo(SignalResultGroup.COUNTED);
    }

    @Test
    void eachFamilysStatusWordsMapToOneEnding() {
        assertThat(ending(signal().with(s -> s.status = "CONFIRMED"))).isEqualTo(SignalEnding.TARGET);
        assertThat(ending(signal().with(s -> s.status = "INVALIDATED"))).isEqualTo(SignalEnding.STOPPED);
        assertThat(ending(signal().with(s -> s.status = "EXPIRED"))).isEqualTo(SignalEnding.TIME);
        assertThat(ending(harmonic("TARGET_REACHED"))).isEqualTo(SignalEnding.TARGET);
        assertThat(ending(harmonic("STOPPED"))).isEqualTo(SignalEnding.STOPPED);
        assertThat(ending(harmonic("TIME_STOPPED"))).isEqualTo(SignalEnding.TIME);
        assertThat(ending(elliott("TARGET_REACHED"))).isEqualTo(SignalEnding.TARGET);
        assertThat(ending(elliott("STOPPED"))).isEqualTo(SignalEnding.STOPPED);
        assertThat(ending(elliott("STRUCTURE_INVALIDATED"))).isEqualTo(SignalEnding.STOPPED);
        assertThat(ending(elliott("TIME_STOPPED"))).isEqualTo(SignalEnding.TIME);
        assertThat(ending(elliott("STAGE_COMPLETED"))).isEqualTo(SignalEnding.TIME);
        for (String open : new String[] {"POTENTIAL", "DETECTED", "REJECTED", null}) assertThat(ending(signal().with(s -> s.status = open))).isNull();
        for (String open : new String[] {"ACTIVE", "PROJECTION_ONLY", "NOT_FILLED", "REVISED", null}) {
            assertThat(ending(harmonic(open))).isNull();
            assertThat(ending(elliott(open))).isNull();
        }
    }

    @Test
    void aHarmonicTradeThatSoldHalfAtItsFirstTargetReachedTheTarget() {
        assertThat(ending(harmonic("TIME_STOPPED").with(s ->
                s.reason = "First target reached; the remaining half closed at the end of the saved horizon."))).isEqualTo(SignalEnding.TARGET);
        assertThat(ending(harmonic("TIME_STOPPED").with(s ->
                s.reason = "The saved harmonic trade horizon ended at the completed close."))).isEqualTo(SignalEnding.TIME);
    }

    @Test
    void everySignalIsInExactlyOneGroupInAFixedOrder() {
        // Everything is wrong with this one; taking the reasons away one by one shows their order.
        StoredSignal bad = elliott("NOT_FILLED").with(s -> { s.deleted = true; s.version = null; s.entry = null; s.limit = null; });
        assertThat(judge(bad).group()).isEqualTo(SignalResultGroup.DELETED);
        assertThat(judge(bad.with(s -> s.deleted = false)).group()).isEqualTo(SignalResultGroup.NO_PLAN);
        assertThat(judge(bad.with(s -> s.version = "ELLIOTT_FIB_RR_V3")).group()).isEqualTo(SignalResultGroup.OLDER_RULES);
        assertThat(judge(bad.with(s -> s.version = "ELLIOTT_FIB_RR_V4")).group()).isEqualTo(SignalResultGroup.NOT_ENTERED);
        assertThat(judge(bad.with(s -> s.status = "REVISED")).group()).isEqualTo(SignalResultGroup.REVISED);
        assertThat(judge(bad.with(s -> s.status = "PROJECTION_ONLY")).group()).isEqualTo(SignalResultGroup.OPEN);
        assertThat(judge(bad.with(s -> s.status = "TARGET_REACHED")).group()).isEqualTo(SignalResultGroup.UNUSABLE);
        assertThat(judge(bad.with(s -> s.entry = 100.0)).group()).isEqualTo(SignalResultGroup.EARLY);
        assertThat(judge(bad.with(s -> s.limit = s.end)).group()).isEqualTo(SignalResultGroup.COUNTED);

        assertThat(judge(signal().with(s -> s.status = "REJECTED")).group()).isEqualTo(SignalResultGroup.NOT_ENTERED);
        assertThat(judge(signal().with(s -> { s.status = "POTENTIAL"; s.version = null; })).group()).isEqualTo(SignalResultGroup.OPEN);
        assertThat(judge(signal().with(s -> s.version = "CANDLE_RR_V4")).group()).isEqualTo(SignalResultGroup.OLDER_RULES);
        assertThat(judge(elliott(null).with(s -> s.version = null)).group()).isEqualTo(SignalResultGroup.NO_PLAN);
    }

    @Test
    void anEntryOutsideStopAndTargetOrAMissingPriceIsNotATrade() {
        assertThat(judge(signal().with(s -> s.entry = 111.0)).group()).isEqualTo(SignalResultGroup.UNUSABLE);
        assertThat(judge(signal().with(s -> s.entry = 95.0)).group()).isEqualTo(SignalResultGroup.UNUSABLE);
        assertThat(judge(signal().with(s -> s.stop = null)).group()).isEqualTo(SignalResultGroup.UNUSABLE);
        assertThat(judge(signal().with(s -> s.exit = null)).group()).isEqualTo(SignalResultGroup.UNUSABLE);
        assertThat(judge(signal().with(s -> s.end = null)).result()).isNull();
    }

    @Test
    void aSignalCountsOnlyOnceTheLastCandleOfItsTimeLimitIsComplete() {
        long today = START + 7 * DAY;
        // The limit's last candle is today's: not complete yet, though the target was reached days ago.
        SignalResult early = SignalResultsPolicy.judge(List.of(signal().build()), NO_MARKET, "^GSPC", interval -> today).getFirst();
        assertThat(early.group()).isEqualTo(SignalResultGroup.EARLY);
        assertThat(early.result()).isCloseTo(10.0, within(1e-9));
        SignalResult nextDay = SignalResultsPolicy.judge(List.of(signal().build()), NO_MARKET, "^GSPC", interval -> today + DAY).getFirst();
        assertThat(nextDay.group()).isEqualTo(SignalResultGroup.COUNTED);
    }

    @Test
    void ofTheSameTradeTheFirstReceivedIsKeptWhateverBecomesOfEither() {
        // The first one still runs; the later copy already reached its target and must not take its place.
        List<SignalResult> results = judge(elliott("TARGET_REACHED").with(s -> s.id = 9), elliott("PROJECTION_ONLY").with(s -> s.id = 2),
                elliott("STOPPED").with(s -> { s.id = 10; s.pattern = "WAVE_V_END"; s.exit = 95.0; }),
                elliott("TARGET_REACHED").with(s -> { s.id = 1; s.deleted = true; }));
        assertThat(results).extracting(SignalResult::id).containsExactly(1L, 2L, 9L, 10L);
        assertThat(results).extracting(SignalResult::group).containsExactly(SignalResultGroup.DELETED, SignalResultGroup.OPEN,
                SignalResultGroup.DUPLICATE, SignalResultGroup.COUNTED);
        // A plan that was never entered is no trade, so it does not hide one with the same entry candle.
        assertThat(judge(elliott("NOT_FILLED"), elliott("STOPPED").with(s -> { s.id = 2; s.exit = 95.0; }))).extracting(SignalResult::group)
                .containsExactly(SignalResultGroup.NOT_ENTERED, SignalResultGroup.COUNTED);
        // Two entered plans of one stage are two trades when they started on different candles.
        assertThat(judge(elliott("STOPPED").with(s -> s.exit = 95.0), elliott("TARGET_REACHED").with(s -> {
            s.revision = 3; s.start = START + 3 * DAY; s.end = START + 5 * DAY;
        }))).extracting(SignalResult::group).containsOnly(SignalResultGroup.COUNTED);
    }

    @Test
    void aCopyAMigrationRemovedIsADuplicateNotADeletedSignal() {
        assertThat(judge(elliott("STOPPED").with(s -> { s.deleted = true; s.copy = true; })).group()).isEqualTo(SignalResultGroup.DUPLICATE);
    }

    @Test
    void deletedAndRedrawnTradesKeepTheirResultOnlyUnderTodaysRules() {
        assertThat(judge(signal().with(s -> s.deleted = true)).result()).isCloseTo(10.0, within(1e-9));
        assertThat(judge(signal().with(s -> { s.deleted = true; s.version = "CANDLE_RR_V4"; })).result()).isNull();
        assertThat(judge(signal().with(s -> { s.deleted = true; s.status = "DETECTED"; })).result()).isNull();
        assertThat(judge(elliott("REVISED").with(s -> s.exit = 103.0)).result()).isCloseTo(3.0, within(1e-9));
        assertThat(judge(signal().with(s -> s.version = "CANDLE_RR_V4")).result()).isNull();
    }

    @Test
    void anElliottPlanStoredAfterItsExitCandleWasFoundLate() {
        LocalDate exit = LocalDate.of(2024, 1, 3);
        assertThat(judge(elliott("STOPPED").with(s -> s.recorded = exit)).foundLate()).isFalse();
        assertThat(judge(elliott("STOPPED").with(s -> s.recorded = exit.plusDays(1))).foundLate()).isTrue();
        // A weekly exit candle runs to its Sunday.
        assertThat(judge(elliott("STOPPED").with(s -> {
            s.interval = "WEEKLY"; s.end = START; s.recorded = LocalDate.of(2024, 1, 7);
        })).foundLate()).isFalse();
        assertThat(judge(signal()).foundLate()).isFalse();
    }

    @Test
    void theIndexIsMeasuredOverTheSameDaysInTheTradesDirection() {
        var days = new TreeMap<LocalDate, MarketCandles.Bar>();
        days.put(LocalDate.of(2023, 12, 29), new MarketCandles.Bar(900, 1_000));
        days.put(LocalDate.of(2024, 1, 2), new MarketCandles.Bar(1_000, 1_005));
        days.put(LocalDate.of(2024, 1, 4), new MarketCandles.Bar(1_010, 1_020));
        days.put(LocalDate.of(2024, 1, 5), new MarketCandles.Bar(1_020, 990));
        days.put(LocalDate.of(2024, 1, 31), new MarketCandles.Bar(1_030, 1_100));
        var market = new MarketCandles(days);
        long second = START + DAY;
        assertThat(market.change("DAILY", true, second, second + 2 * DAY)).isCloseTo(2.0, within(1e-9));
        assertThat(market.change("DAILY", false, second, second + 2 * DAY)).isCloseTo(-2.0, within(1e-9));
        // One candle: its own open to its own close.
        assertThat(market.change("DAILY", true, second, second)).isCloseTo(0.5, within(1e-9));
        // Closed on the entry date (1 January): the next open. Closed on the exit date (3 January): the close before it.
        assertThat(market.change("DAILY", true, START, START + 2 * DAY)).isCloseTo(0.5, within(1e-9));
        // A week runs from its first open to its last close; the week and the month use daily candles too.
        assertThat(market.change("WEEKLY", true, START, START)).isCloseTo(-1.0, within(1e-9));
        assertThat(market.change("MONTHLY", true, START, START)).isCloseTo(10.0, within(1e-9));
        // Closed on every day of the trade, before the stored days, or after the index stopped updating.
        assertThat(market.change("DAILY", true, START + 5 * DAY, START + 6 * DAY)).isNull();
        assertThat(market.change("DAILY", true, START - 10 * DAY, START)).isNull();
        assertThat(market.change("DAILY", true, second, START + 31 * DAY)).isNull();
        assertThat(market.change("WEEKLY", true, second, START + 35 * DAY)).isNull();
        assertThat(new MarketCandles(new TreeMap<>()).change("DAILY", true, START, START)).isNull();
    }

    @Test
    void theIndexIsNotComparedWithItself() {
        var days = new TreeMap<LocalDate, MarketCandles.Bar>();
        for (int day = 1; day < 8; day++) days.put(LocalDate.of(2024, 1, day), new MarketCandles.Bar(100, 100 + day));
        var market = new MarketCandles(days);
        assertThat(judge(market, signal()).market()).isCloseTo(3.0, within(1e-9));
        assertThat(judge(market, signal().with(s -> s.symbol = "^GSPC")).market()).isNull();
        assertThat(judge(market, signal().with(s -> s.deleted = true)).market()).isNull();
    }

    private static SignalEnding ending(StoredSignal signal) { return SignalResultsPolicy.ending(signal.build()); }

    private static SignalResult judge(StoredSignal signal) { return judge(NO_MARKET, signal); }

    private static SignalResult judge(MarketCandles market, StoredSignal signal) {
        return SignalResultsPolicy.judge(List.of(signal.build()), market, "^GSPC", interval -> Long.MAX_VALUE).getFirst();
    }

    private static List<SignalResult> judge(StoredSignal first, StoredSignal second, StoredSignal... more) {
        var all = new java.util.ArrayList<>(List.of(first.build(), second.build()));
        Arrays.stream(more).map(StoredSignal::build).forEach(all::add);
        return SignalResultsPolicy.judge(all, NO_MARKET, "^GSPC", interval -> Long.MAX_VALUE);
    }
}
