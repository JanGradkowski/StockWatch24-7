package org.example.stockwatch247.service.results;

import org.example.stockwatch247.model.AlertEvent;
import org.example.stockwatch247.model.AlertRule;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.ElliottStageTradePlan;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.ElliottTradePlanStatus;
import org.example.stockwatch247.model.enums.SignalLifecycleStatus;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.repository.AlertEventRepository;
import org.example.stockwatch247.repository.AlertRuleRepository;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.ElliottStageTradePlanRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.AlertRuleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;

/** What the results query reads from the database: one row per signal, with the plan's own side, entry and exit. */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "email-outbox.worker-enabled=false",
        "watchlists.imports.worker-enabled=false"})
@Transactional
class SignalResultsQueryIntegrationTest {
    private static final long DAY = 86_400L;
    private static final long START = 1_704_067_200L; // 1 January 2024

    @Autowired UserRepository users;
    @Autowired StockAssetRepository assets;
    @Autowired AlertRuleRepository rules;
    @Autowired AlertEventRepository events;
    @Autowired ElliottStageTradePlanRepository plans;
    @Autowired CandleRepository candles;
    @Autowired SignalResultsQuery query;
    @Autowired AlertRuleService archives;
    @Autowired JdbcTemplate jdbc;

    private User user;
    private StockAsset asset;

    @BeforeEach
    void anAccountWithAStockAndThirtyCandles() {
        user = account();
        asset = new StockAsset();
        asset.setTickerSymbol("SR" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
        asset.setCompanyName("Signal results fixture");
        asset.setExchange("NASDAQ");
        assets.saveAndFlush(asset);
        // Day i of the stock opens at 100 + i; the index opens at 1000 + 10 i and closes 5 higher.
        for (int day = 0; day < 30; day++) {
            candles.save(new Candle(asset.getTickerSymbol(), "1d", at(day), 100.0 + day, 101.5 + day, 99.0 + day, 100.5 + day, 1_000L));
            jdbc.update("""
                    insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price)
                    values ('^GSPC', '1d', ?, ?, ?, ?, ?) on conflict do nothing
                    """, at(day), 1000 + 10 * day, 1010 + 10 * day, 990 + 10 * day, 1005 + 10 * day);
        }
        candles.flush();
    }

    @Test
    void aCandlestickAndAHarmonicSignalUseTheirModelledExitNotTheClose() {
        AlertEvent hammer = event(AlertPatternFamily.CANDLESTICK, CandlePattern.HAMMER, 4, TradeSignal.BUY, event -> {
            plan(event, "CANDLE_RR_V5", 5, 105.0, 100.0, 108.0, 8);
            event.setLifecycleStatus(SignalLifecycleStatus.CONFIRMED);
            event.setResolutionCandleTimestamp(at(7));
            event.setResolutionClosePrice(104.0); // The day closed below the target it had touched, and below the entry.
            event.setTradeResolutionPrice(108.0);
        });
        AlertEvent bat = event(AlertPatternFamily.HARMONIC_FORMATION, CandlePattern.HARMONIC_BAT, 9, TradeSignal.SELL, event -> {
            plan(event, "HARMONIC_TRADE_V3", 10, 110.0, 114.0, 104.0, 12);
            event.setTradeActionable(false);
            event.setHarmonicStopStatus("TARGET_REACHED");
            event.setHarmonicStopResolutionTimestamp(at(12));
            event.setHarmonicStopResolutionPrice(107.0);
            event.setTradeResolutionPrice(107.0); // Half at the target 104, half back at the entry 110.
            event.setHarmonicStopResolutionReason("First target reached; the remaining half was stopped at breakeven.");
        });
        List<SignalResult> results = signals();
        assertThat(results).extracting(SignalResult::id, SignalResult::key, SignalResult::group, SignalResult::ending, SignalResult::qualified)
                .containsExactly(tuple(hammer.getId(), "candlestick.HAMMER", SignalResultGroup.COUNTED, SignalEnding.TARGET, true),
                        tuple(bat.getId(), "harmonic.BAT", SignalResultGroup.COUNTED, SignalEnding.TARGET, false));
        assertThat(results.get(0).result()).isCloseTo(3 / 105.0 * 100, within(1e-9));
        assertThat(results.get(1).result()).isCloseTo(3 / 110.0 * 100, within(1e-9));
        // The index from the entry day's open to the exit day's close, in the trade's direction.
        assertThat(results.get(0).market()).isCloseTo((1075 - 1050) / 1050.0 * 100, within(1e-9));
        assertThat(results.get(1).market()).isCloseTo(-(1125 - 1100) / 1100.0 * 100, within(1e-9));

        // The archive shows the same percentages.
        var archive = archives.getSignalArchive(user, "date", "asc", 0).signals();
        assertThat(archive).hasSize(2);
        for (var entry : archive) {
            SignalResult result = results.stream().filter(signal -> signal.id() == entry.signal().id()).findFirst().orElseThrow();
            assertThat(entry.outcome().returnPercent()).isCloseTo(result.result(), within(1e-9));
        }
    }

    @Test
    void anElliottCountGivesOneSignalPerEnteredPlanWithThatPlansOwnSide() {
        AlertEvent count = event(AlertPatternFamily.ELLIOTT_WAVE, CandlePattern.ELLIOTT_BULLISH_WAVE_IV_END, 2, TradeSignal.BUY, event -> {
            event.setElliottSignalStage(ElliottSignalStage.WAVE_V_END);
            event.setElliottDevelopmentKey("count-1");
        });
        // Wave III: replaced before its entry, then sold and stopped, then a new plan that reached its target.
        elliott(count, ElliottSignalStage.WAVE_III_END, 1, TradeSignal.SELL, ElliottTradePlanStatus.NOT_FILLED, 3, 103, 107, 95, 4, 103.0, "NOT_FILLED");
        elliott(count, ElliottSignalStage.WAVE_III_END, 2, TradeSignal.SELL, ElliottTradePlanStatus.STOPPED, 4, 104, 107, 95, 6, 107.0, "FILLED");
        elliott(count, ElliottSignalStage.WAVE_III_END, 3, TradeSignal.SELL, ElliottTradePlanStatus.TARGET_REACHED, 8, 108, 112, 100, 9, 100.0, "FILLED");
        // Wave IV: redrawn while it ran, then closed when the next wave ended. Wave V, where the count is now, has no plan.
        elliott(count, ElliottSignalStage.WAVE_IV_END, 1, TradeSignal.BUY, ElliottTradePlanStatus.REVISED, 11, 111, 105, 125, 12, 112.0, "FILLED");
        elliott(count, ElliottSignalStage.WAVE_IV_END, 2, TradeSignal.BUY, ElliottTradePlanStatus.STAGE_COMPLETED, 13, 113, 105, 125, 15, 115.0, "FILLED");

        assertThat(signals()).allMatch(signal -> signal.id() == count.getId())
                .extracting(SignalResult::pattern, SignalResult::buy, SignalResult::group, SignalResult::ending)
                .containsExactlyInAnyOrder(
                        tuple("WAVE_III_END", false, SignalResultGroup.COUNTED, SignalEnding.STOPPED),
                        tuple("WAVE_III_END", false, SignalResultGroup.COUNTED, SignalEnding.TARGET),
                        tuple("WAVE_IV_END", true, SignalResultGroup.REVISED, null),
                        tuple("WAVE_IV_END", true, SignalResultGroup.COUNTED, SignalEnding.TIME),
                        tuple("WAVE_V_END", true, SignalResultGroup.NO_PLAN, null));
        assertThat(signals().stream().filter(signal -> signal.ending() == SignalEnding.STOPPED).findFirst().orElseThrow().result())
                .isCloseTo(-3 / 104.0 * 100, within(1e-9));
    }

    @Test
    void deletedSignalsStayDeletedAndACopyRemovedByAMigrationIsADuplicate() {
        Consumer<AlertEvent> count = event -> {
            event.setElliottSignalStage(ElliottSignalStage.WAVE_II_END);
            event.setElliottDevelopmentKey("count-2");
        };
        AlertEvent first = event(AlertPatternFamily.ELLIOTT_WAVE, CandlePattern.ELLIOTT_BULLISH_WAVE_II_END, 2, TradeSignal.BUY, count);
        AlertRule sell = rule(user, AlertPatternFamily.ELLIOTT_WAVE, TradeSignal.SELL);
        AlertEvent copy = event(sell, CandlePattern.ELLIOTT_BULLISH_WAVE_II_END, 2, TradeSignal.BUY, count);
        AlertEvent deleted = event(AlertPatternFamily.CANDLESTICK, CandlePattern.HAMMER, 4, TradeSignal.BUY, event -> {
            plan(event, "CANDLE_RR_V5", 5, 105.0, 100.0, 108.0, 8);
            event.setLifecycleStatus(SignalLifecycleStatus.INVALIDATED);
            event.setResolutionCandleTimestamp(at(7));
            event.setTradeResolutionPrice(100.0);
        });
        for (AlertEvent event : List.of(first, copy)) {
            elliott(event, ElliottSignalStage.WAVE_II_END, 1, TradeSignal.BUY, ElliottTradePlanStatus.STOPPED, 3, 103, 100, 110, 4, 100.0, "FILLED");
        }
        jdbc.update("update alert_events set deleted_at = now() where id in (?, ?)", copy.getId(), deleted.getId());
        assertThat(signals()).extracting(SignalResult::id, SignalResult::group).containsExactlyInAnyOrder(
                tuple(first.getId(), SignalResultGroup.COUNTED), tuple(copy.getId(), SignalResultGroup.DUPLICATE),
                tuple(deleted.getId(), SignalResultGroup.DELETED));
        assertThat(signals().stream().filter(signal -> signal.id() == deleted.getId()).findFirst().orElseThrow().result())
                .isCloseTo(-5 / 105.0 * 100, within(1e-9));
    }

    @Test
    void theTimeLimitIsCountedInTheStocksOwnCandlesAndOtherAccountsAreNeverRead() {
        // 30 candles are stored, the last one on day 29: a limit of 8 from day 25 is not over, from day 22 it is.
        for (int entry : new int[] {22, 25}) {
            event(AlertPatternFamily.CANDLESTICK, CandlePattern.HAMMER, entry - 1, TradeSignal.BUY, event -> {
                plan(event, "CANDLE_RR_V5", entry, 100.0 + entry, 95.0 + entry, 103.0 + entry, 8);
                event.setLifecycleStatus(SignalLifecycleStatus.CONFIRMED);
                event.setResolutionCandleTimestamp(at(entry + 1));
                event.setTradeResolutionPrice(103.0 + entry);
            });
        }
        AlertRule stranger = rule(account(), AlertPatternFamily.CANDLESTICK, TradeSignal.BUY);
        event(stranger, CandlePattern.HAMMER, 3, TradeSignal.BUY, event -> plan(event, "CANDLE_RR_V5", 4, 104.0, 99.0, 110.0, 8));
        assertThat(signals()).extracting(SignalResult::group).containsExactly(SignalResultGroup.COUNTED, SignalResultGroup.EARLY);
        assertThat(query.signals(-1)).isEmpty();
    }

    @Test
    void anOpenSignalIsComparedWithEnoughFinishedSignalsOfItsOwnKindOnly() {
        for (int day = 0; day < 18; day++) {
            boolean qualified = day < 10;
            int entry = day + 1;
            event(AlertPatternFamily.CANDLESTICK, CandlePattern.HAMMER, day, TradeSignal.BUY, event -> {
                plan(event, "CANDLE_RR_V5", entry, 100.0, 95.0, 110.0, 5);
                event.setTradeActionable(qualified);
                event.setLifecycleStatus(qualified && entry > 4 ? SignalLifecycleStatus.INVALIDATED : SignalLifecycleStatus.CONFIRMED);
                event.setResolutionCandleTimestamp(at(entry + 2));
                event.setTradeResolutionPrice(qualified && entry > 4 ? 95.0 : 110.0);
            });
        }
        Consumer<AlertEvent> open = event -> {
            plan(event, "CANDLE_RR_V5", 28, 128.0, 123.0, 138.0, 5);
            event.setLifecycleStatus(SignalLifecycleStatus.DETECTED);
        };
        AlertEvent qualified = event(AlertPatternFamily.CANDLESTICK, CandlePattern.HAMMER, 27, TradeSignal.BUY, open);
        AlertEvent projection = event(AlertPatternFamily.CANDLESTICK, CandlePattern.HAMMER, 26, TradeSignal.BUY,
                open.andThen(event -> {
                    event.setTradeActionable(false);
                    event.setTradeEntryTimestamp(at(27));
                }));
        AlertEvent rare = event(AlertPatternFamily.CANDLESTICK, CandlePattern.DOJI, 27, TradeSignal.BUY, open);
        AlertEvent waiting = event(AlertPatternFamily.CANDLESTICK, CandlePattern.HAMMER, 28, TradeSignal.BUY,
                event -> event.setLifecycleStatus(SignalLifecycleStatus.POTENTIAL));

        SignalResultsQuery.Past past = query.past(user.getId(), qualified.getId());
        assertThat(past.key()).isEqualTo("candlestick.HAMMER");
        assertThat(past.qualified()).isTrue();
        // Ten qualified trades: four reached +10%, six lost 5%. The eight projections, all winners, are not mixed in.
        assertThat(past.tally()).extracting(SignalTally::finished, SignalTally::target, SignalTally::targetPercent).containsExactly(10, 4, 40);
        assertThat(past.tally().average()).isCloseTo(1.0, within(1e-9));
        assertThat(query.past(user.getId(), projection.getId())).as("eight projections are too few").isNull();
        assertThat(query.past(user.getId(), rare.getId())).as("no earlier doji").isNull();
        assertThat(query.past(user.getId(), waiting.getId())).as("no plan yet, so no kind to compare with").isNull();
        assertThat(query.past(user.getId(), events.findAll().stream().filter(event -> event.getLifecycleStatus() == SignalLifecycleStatus.CONFIRMED)
                .findFirst().orElseThrow().getId())).as("already ended").isNull();
        assertThat(query.past(account().getId(), qualified.getId())).as("another account").isNull();
    }

    private List<SignalResult> signals() {
        events.flush();
        plans.flush();
        return query.signals(user.getId());
    }

    private User account() {
        User account = new User();
        account.setEmail("results-" + UUID.randomUUID() + "@example.com");
        account.setFirstName("Signal");
        account.setLastName("Results");
        account.setPasswordHash("test-only");
        account.setVerified(true);
        return users.saveAndFlush(account);
    }

    private AlertEvent event(AlertPatternFamily family, CandlePattern pattern, int day, TradeSignal side, Consumer<AlertEvent> setup) {
        AlertRule rule = rules.findAll().stream().filter(known -> known.getUser().getId().equals(user.getId())
                && known.getPatternFamily() == family).findFirst().orElseGet(() -> rule(user, family, TradeSignal.BUY));
        return event(rule, pattern, day, side, setup);
    }

    private AlertEvent event(AlertRule rule, CandlePattern pattern, int day, TradeSignal side, Consumer<AlertEvent> setup) {
        AlertEvent event = new AlertEvent();
        event.setAlertRule(rule);
        event.setPattern(pattern);
        event.setTradeSignal(side);
        event.setSignalCandleTimestamp(at(day));
        event.setClosePrice(100.5 + day);
        event.setSentAt(LocalDateTime.of(2024, 3, 1, 9, 0).plusMinutes(day));
        setup.accept(event);
        return events.saveAndFlush(event);
    }

    private AlertRule rule(User owner, AlertPatternFamily family, TradeSignal side) {
        AlertRule rule = new AlertRule();
        rule.setUser(owner);
        rule.setStockAsset(asset);
        rule.setInterval(TimeInterval.DAILY);
        rule.setPatternFamily(family);
        rule.setTradeSignal(side);
        return rules.saveAndFlush(rule);
    }

    private static void plan(AlertEvent event, String version, int entryDay, double entry, double stop, double target, int horizon) {
        event.setTradePlanVersion(version);
        event.setTradeEntryPrice(entry);
        event.setTradeEntryTimestamp(at(entryDay));
        event.setTradeFillStatus("FILLED");
        event.setTradeActionable(true);
        event.setStopLossPrice(stop);
        event.setStructuralStopPrice(stop);
        event.setProfitTargetPrice(target);
        event.setRewardRiskRatio(2.0);
        event.setTradeQualification("Fixture");
        event.setTradeHorizonCandles(horizon);
    }

    private void elliott(AlertEvent event, ElliottSignalStage stage, int revision, TradeSignal side, ElliottTradePlanStatus status,
                         int entryDay, double entry, double stop, double target, int exitDay, double exit, String fill) {
        ElliottStageTradePlan plan = new ElliottStageTradePlan();
        plan.setAlertEvent(event);
        plan.setStage(stage);
        plan.setStageRevision(revision);
        plan.setExpectedMove(side);
        plan.setStatus(status);
        plan.setPlanVersion("ELLIOTT_FIB_RR_V4");
        plan.setEntryTimestamp(at(entryDay));
        plan.setEntryPrice(entry);
        plan.setStructuralStopPrice(stop);
        plan.setStopLossPrice(stop);
        plan.setStopBuffer(0.1);
        plan.setTargetMidpoint(target);
        plan.setTargetZoneLow(target);
        plan.setTargetZoneHigh(target);
        plan.setTargetTriggerPrice(target);
        plan.setTargetBasis("Fixture");
        plan.setTargetZonePercent(1.5);
        plan.setRequiredRewardRiskRatio(2);
        plan.setActualRewardRiskRatio(2);
        plan.setActionable(true);
        plan.setQualification("Fixture");
        plan.setFillStatus(fill);
        plan.setHorizonCandles(10);
        plan.setResolutionTimestamp(at(exitDay));
        plan.setResolutionClosePrice(exit + 0.7);
        plan.setResolutionFillPrice(exit);
        plans.save(plan);
    }

    private static long at(int day) { return START + day * DAY; }
}
