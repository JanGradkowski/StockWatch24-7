package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.service.ExitPlan.AtrStop;
import org.example.stockwatch247.service.ExitPlan.PercentStop;
import org.example.stockwatch247.service.ExitPlan.RewardRiskTarget;
import org.example.stockwatch247.service.ExitPlan.Side;
import org.example.stockwatch247.service.ExitPlan.StructureStop;
import org.example.stockwatch247.service.ExitPlan.TimeExit;
import org.example.stockwatch247.service.ExitPlanPolicy.Check;
import org.example.stockwatch247.service.ExitPlanPolicy.ExitReason;
import org.example.stockwatch247.service.ExitPlanPolicy.NotFilled;
import org.example.stockwatch247.service.ExitPlanPolicy.Status;
import org.example.stockwatch247.service.ExitPlanPolicy.Unavailable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class ExitPlanPolicyTest {
    private static final TimeInterval DAILY = TimeInterval.DAILY;

    /**
     * 30 calm candles closing at their high of 100 (range 98–100), so ATR(14) is 2 and no pivot high lies above an
     * entry of 100: a long's reward/risk target is not capped.
     */
    private static List<Candle> calm() {
        List<Candle> candles = new ArrayList<>();
        for (int i = 0; i < 30; i++) candles.add(candle(i, 99, 100, 98, 100));
        return candles;
    }

    /** The mirror for shorts: closing at their low of 100 (range 100–102), so no pivot low lies below 100. */
    private static List<Candle> calmShort() {
        List<Candle> candles = new ArrayList<>();
        for (int i = 0; i < 30; i++) candles.add(candle(i, 101, 102, 100, 100));
        return candles;
    }

    private static Candle candle(int day, double open, double high, double low, double close) {
        return new Candle("TEST", "1d", 1_700_000_000L + day * 86_400L, open, high, low, close, 1_000L);
    }

    private static List<Candle> with(List<Candle> candles, Candle... more) {
        List<Candle> all = new ArrayList<>(candles);
        all.addAll(List.of(more));
        return all;
    }

    private static ExitPlan plan(Side side, ExitPlan.Stop stop, ExitPlan.Target target) {
        return new ExitPlan(side, stop, target);
    }

    @Test
    void anAtrStopIsAnnouncedAtTheCloseAndRebuiltAtTheOpen() {
        List<Candle> candles = with(calm(), candle(30, 101, 102, 100.5, 101.5));
        ExitPlan plan = plan(Side.LONG, new AtrStop(2), new TimeExit());
        var announced = ExitPlanPolicy.levels(plan, candles, 29, DAILY, 100).levels();
        assertThat(announced.atr()).isCloseTo(2, within(1e-9));
        assertThat(announced.stop()).isEqualTo(96.0);
        assertThat(announced.target()).isNull();
        assertThat(announced.check()).isEqualTo(Check.QUALIFIED);

        var fill = ExitPlanPolicy.fill(plan, announced, candles, 29, DAILY);
        assertThat(fill.filled()).isTrue();
        assertThat(fill.open()).isEqualTo(101);
        // ATR is still read through the trigger candle, so the stop keeps its 2 × ATR distance from the real entry.
        assertThat(fill.entered().levels().stop()).isEqualTo(97.0);
        assertThat(fill.entered().levels().riskAtr()).isCloseTo(2, within(1e-9));
    }

    @Test
    void aGapThroughTheAnnouncedStopIsNotEnteredForEveryStopKind() {
        for (ExitPlan.Stop stop : List.of(new AtrStop(2), new PercentStop(4), new StructureStop(5))) {
            ExitPlan plan = plan(Side.LONG, stop, new TimeExit());
            var announced = ExitPlanPolicy.levels(plan, calm(), 29, DAILY, 100).levels();
            List<Candle> candles = with(calm(), candle(30, announced.stop() - 0.5, announced.stop() - 0.4, 94, 95));
            var fill = ExitPlanPolicy.fill(plan, announced, candles, 29, DAILY);
            // Candlestick V5 rebuilds a percent stop from the open first, so its gap check cannot fire; this one can.
            assertThat(fill.notFilled()).as(stop.code()).isEqualTo(NotFilled.BEYOND_STOP);
            assertThat(fill.filled()).isFalse();
        }
    }

    @Test
    void anOpenBeyondTheAnnouncedTargetIsNotEntered() {
        ExitPlan plan = plan(Side.LONG, new PercentStop(2), new RewardRiskTarget(2));
        var announced = ExitPlanPolicy.levels(plan, calm(), 29, DAILY, 100).levels();
        assertThat(announced.target()).isEqualTo(104.0);
        var fill = ExitPlanPolicy.fill(plan, announced, with(calm(), candle(30, 104.5, 106, 104, 105)), 29, DAILY);
        assertThat(fill.notFilled()).isEqualTo(NotFilled.BEYOND_TARGET);
    }

    @Test
    void shortsMirrorLongs() {
        ExitPlan plan = plan(Side.SHORT, new AtrStop(2), new RewardRiskTarget(2));
        var levels = ExitPlanPolicy.levels(plan, calmShort(), 29, DAILY, 100).levels();
        assertThat(levels.stop()).isEqualTo(104.0);
        assertThat(levels.target()).isEqualTo(92.0);
        assertThat(levels.risk()).isEqualTo(4.0);
        assertThat(levels.rewardRisk()).isCloseTo(2, within(1e-9));
        assertThat(ExitPlanPolicy.fill(plan, levels, with(calmShort(), candle(30, 104, 105, 103, 104)), 29, DAILY).notFilled())
                .isEqualTo(NotFilled.BEYOND_STOP);
        var entered = ExitPlanPolicy.followThrough(plan, with(calmShort(), candle(30, 100, 100.5, 99.5, 100),
                candle(31, 99, 99.5, 91.5, 92)), 29, DAILY, 10, null);
        assertThat(entered.status()).isEqualTo(Status.TARGET_REACHED);
        assertThat(entered.netR(0)).isCloseTo(2, within(1e-9));
    }

    @Test
    void aTimeExitClosesAtTheHorizonCandleCountingTheEntryCandle() {
        List<Candle> candles = with(calm(), candle(30, 100.2, 101, 99.5, 100.5), candle(31, 100.5, 101, 99.6, 100.8),
                candle(32, 100.8, 101.5, 100, 101.2), candle(33, 101, 102, 100, 101.9));
        ExitPlan plan = plan(Side.LONG, new AtrStop(2), new TimeExit());
        var result = ExitPlanPolicy.followThrough(plan, candles, 29, DAILY, 3, ExitPlanPolicy.PARENT_BARS);
        assertThat(result.status()).isEqualTo(Status.TIME_STOPPED);
        assertThat(result.resolution().exitPrice()).isEqualTo(101.2);
        assertThat(result.resolution().candlesHeld()).isEqualTo(3);
        assertThat(result.resolution().horizonClose()).isEqualTo(101.2);
        assertThat(result.resolution().exitTimestamp()).isEqualTo(candles.get(32).getTimestamp());
    }

    @Test
    void anOpenTradeIsMarkedAtTheLatestClose() {
        List<Candle> candles = with(calm(), candle(30, 100.2, 101, 99.5, 100.5), candle(31, 100.5, 101, 99.6, 100.8));
        var result = ExitPlanPolicy.followThrough(plan(Side.LONG, new AtrStop(2), new TimeExit()), candles, 29, DAILY, 5, null);
        assertThat(result.status()).isEqualTo(Status.ACTIVE);
        assertThat(result.resolution().markPrice()).isEqualTo(100.8);
        assertThat(result.resolution().candlesHeld()).isEqualTo(2);
        assertThat(result.resolution().horizonClose()).isNull();
        assertThat(ExitPlanPolicy.followThrough(plan(Side.LONG, new AtrStop(2), new TimeExit()), calm(), 29, DAILY, 5, null).status())
                .isEqualTo(Status.AWAITING_FILL);
    }

    @Test
    void stopsAndTargetsAreTouchedGappedOrBoth() {
        ExitPlan plan = plan(Side.LONG, new AtrStop(2), new RewardRiskTarget(2));
        // Entry 100 → stop 96, target 108.
        Candle entry = candle(30, 100, 100.5, 99.5, 100);
        var touched = ExitPlanPolicy.followThrough(plan, with(calm(), entry, candle(31, 99, 99.5, 95.5, 97)), 29, DAILY, 10, null);
        assertThat(touched.status()).isEqualTo(Status.STOPPED);
        assertThat(touched.resolution().exitPrice()).isEqualTo(96.0);
        assertThat(touched.resolution().reason()).isEqualTo(ExitReason.STOP);
        assertThat(touched.netR(10)).isCloseTo((-4 - 0.001 * 196) / 4, within(1e-9));

        var gapped = ExitPlanPolicy.followThrough(plan, with(calm(), entry, candle(31, 93, 94, 92, 93.5)), 29, DAILY, 10, null);
        assertThat(gapped.resolution().reason()).isEqualTo(ExitReason.STOP_GAP);
        assertThat(gapped.resolution().exitPrice()).isEqualTo(93.0);
        // A gap can lose more than the planned risk.
        assertThat(gapped.netR(0)).isCloseTo(-1.75, within(1e-9));

        var both = ExitPlanPolicy.followThrough(plan, with(calm(), entry, candle(31, 100, 109, 95, 101)), 29, DAILY, 10, null);
        assertThat(both.resolution().reason()).isEqualTo(ExitReason.BOTH_TOUCHED);
        assertThat(both.status()).isEqualTo(Status.STOPPED);

        var target = ExitPlanPolicy.followThrough(plan, with(calm(), entry, candle(31, 101, 108.5, 100.5, 108)), 29, DAILY, 10, null);
        assertThat(target.status()).isEqualTo(Status.TARGET_REACHED);
        assertThat(target.resolution().exitPrice()).isEqualTo(108.0);
        assertThat(target.netR(0)).isCloseTo(2, within(1e-9));

        // The entry candle itself counts.
        var onEntry = ExitPlanPolicy.followThrough(plan, with(calm(), candle(30, 100, 100.5, 95, 97)), 29, DAILY, 10, null);
        assertThat(onEntry.status()).isEqualTo(Status.STOPPED);
        assertThat(onEntry.resolution().candlesHeld()).isEqualTo(1);
    }

    @Test
    void aNearerPivotCapsTheTargetAndCanMakeThePlanAProjection() {
        List<Candle> candles = calm();
        // A confirmed pivot high at 103 (index 20) is nearer than the 2 R target (about 108).
        candles.set(20, candle(20, 99, 103, 98, 100));
        var levels = ExitPlanPolicy.levels(plan(Side.LONG, new AtrStop(2), new RewardRiskTarget(2)), candles, 29, DAILY, 100).levels();
        assertThat(levels.target()).isEqualTo(103.0);
        assertThat(levels.uncappedTarget()).isCloseTo(100 + 2 * levels.risk(), within(1e-9));
        assertThat(levels.capped()).isTrue();
        assertThat(levels.rewardRisk()).isCloseTo(3 / levels.risk(), within(1e-9));
        assertThat(levels.check()).isEqualTo(Check.BELOW_REWARD_RISK);
        // A time exit is not capped and qualifies on its risk alone.
        assertThat(ExitPlanPolicy.levels(plan(Side.LONG, new AtrStop(2), new TimeExit()), candles, 29, DAILY, 100).levels().check())
                .isEqualTo(Check.QUALIFIED);
    }

    @Test
    void missingVolatilityMeansNoPlanForAnAtrStopAndAProjectionOtherwise() {
        List<Candle> short10 = calm().subList(0, 10);
        assertThat(ExitPlanPolicy.levels(plan(Side.LONG, new AtrStop(2), new TimeExit()), short10, 9, DAILY, 100).unavailable())
                .isEqualTo(Unavailable.NO_ATR_HISTORY);
        var percent = ExitPlanPolicy.levels(plan(Side.LONG, new PercentStop(5), new TimeExit()), short10, 9, DAILY, 100).levels();
        assertThat(percent.check()).isEqualTo(Check.NO_ATR);
        assertThat(percent.atr()).isNull();
        var structure = ExitPlanPolicy.levels(plan(Side.LONG, new StructureStop(5), new TimeExit()), short10, 9, DAILY, 100).levels();
        // Without ATR the buffer is 0.1% of the entry.
        assertThat(structure.stop()).isEqualTo(97.9);
        assertThat(structure.check()).isEqualTo(Check.NO_ATR);
    }

    @Test
    void theIntervalCeilingsApplyAtAndJustPastTheLimit() {
        // Daily: 12.5% and 3 ATR (ATR is 2 here).
        assertThat(check(new AtrStop(2.5), DAILY)).isEqualTo(Check.QUALIFIED);
        assertThat(check(new AtrStop(3.5), DAILY)).isEqualTo(Check.RISK_ATR);
        // 12.5% is within the percent limit but 6.25 ATR.
        assertThat(check(new PercentStop(12.5), DAILY)).isEqualTo(Check.RISK_ATR);
        assertThat(check(new PercentStop(13), DAILY)).isEqualTo(Check.RISK_PERCENT);
        // Weekly allows 4 ATR and 20%; monthly 5 ATR and 30%.
        assertThat(check(new AtrStop(3.5), TimeInterval.WEEKLY)).isEqualTo(Check.QUALIFIED);
        assertThat(check(new AtrStop(4.5), TimeInterval.MONTHLY)).isEqualTo(Check.QUALIFIED);
        assertThat(check(new PercentStop(21), TimeInterval.WEEKLY)).isEqualTo(Check.RISK_PERCENT);
        assertThat(check(new PercentStop(31), TimeInterval.MONTHLY)).isEqualTo(Check.RISK_PERCENT);
        // A stop of exactly the ceiling in ATR is rounded against the trader, which can tip it just past the limit.
        var atTheLimit = ExitPlanPolicy.levels(plan(Side.LONG, new AtrStop(3), new TimeExit()), calm(), 29, DAILY, 100).levels();
        assertThat(atTheLimit.riskAtr()).isGreaterThanOrEqualTo(3 - 1e-9);
    }

    private static Check check(ExitPlan.Stop stop, TimeInterval interval) {
        return ExitPlanPolicy.levels(plan(Side.LONG, stop, new TimeExit()), calm(), 29, interval, 100).levels().check();
    }

    @Test
    void aStructureStopSitsBeyondTheLowestLowPlusTheIntervalBuffer() {
        List<Candle> candles = calm();
        candles.set(27, candle(27, 99, 100, 97, 100));
        var levels = ExitPlanPolicy.levels(plan(Side.LONG, new StructureStop(5), new TimeExit()), candles, 29, DAILY, 100).levels();
        // Lowest low 97, buffer 0.2 × ATR. ATR includes the wider candle, so read it from the result.
        assertThat(levels.stop()).isCloseTo(97 - 0.2 * levels.atr(), within(0.01));
        assertThat(levels.stop()).isLessThan(97);
        var shortLevels = ExitPlanPolicy.levels(plan(Side.SHORT, new StructureStop(5), new TimeExit()), candles, 29, DAILY, 100).levels();
        assertThat(shortLevels.stop()).isGreaterThan(100);
        // Not enough candles for the lookback: no plan.
        assertThat(ExitPlanPolicy.levels(plan(Side.LONG, new StructureStop(40), new TimeExit()), candles, 29, DAILY, 100).unavailable())
                .isEqualTo(Unavailable.INVALID_CANDLES);
    }

    @Test
    void stopsAreRoundedAgainstTheTrader() {
        List<Candle> candles = calm();
        var levels = ExitPlanPolicy.levels(plan(Side.LONG, new PercentStop(3.33), new TimeExit()), candles, 29, DAILY, 100.07).levels();
        // 100.07 × (1 − 0.0333) = 96.7376…, rounded down for a long.
        assertThat(levels.stop()).isEqualTo(96.73);
        var shortLevels = ExitPlanPolicy.levels(plan(Side.SHORT, new PercentStop(3.33), new TimeExit()), candles, 29, DAILY, 100.07).levels();
        assertThat(shortLevels.stop()).isEqualTo(103.41);
    }

    @Test
    void aShortWithNoPositiveTargetHasNoPlan() {
        List<Candle> rising = new ArrayList<>();
        for (int i = 0; i < 30; i++) rising.add(candle(i, 10 + i * 0.1, 10.2 + i * 0.1, 9.9 + i * 0.1, 10.1 + i * 0.1));
        double close = rising.getLast().getClosePrice();
        assertThat(ExitPlanPolicy.levels(plan(Side.SHORT, new PercentStop(30), new RewardRiskTarget(5)), rising, 29, TimeInterval.MONTHLY, close)
                .unavailable()).isEqualTo(Unavailable.NO_POSITIVE_TARGET);
    }

    @Test
    void aProjectionStaysOneAndAQualifiedPlanFailingAtTheOpenBecomesOne() {
        List<Candle> candles = calm();
        candles.set(20, candle(20, 99, 103, 98, 100));
        ExitPlan capped = plan(Side.LONG, new AtrStop(2), new RewardRiskTarget(2));
        var announced = ExitPlanPolicy.levels(capped, candles, 29, DAILY, 100).levels();
        var fill = ExitPlanPolicy.fill(capped, announced, with(candles, candle(30, 99.5, 100, 98.5, 99.5)), 29, DAILY);
        assertThat(fill.filled()).isTrue();
        assertThat(fill.check()).isEqualTo(Check.BELOW_REWARD_RISK);

        // A 5% stop is 2.5 ATR at a close of 100, but 3.1 ATR at an open of 125: the same percentage, more volatility units.
        ExitPlan percent = plan(Side.LONG, new PercentStop(5), new TimeExit());
        var fivePercent = ExitPlanPolicy.levels(percent, calm(), 29, DAILY, 100).levels();
        assertThat(fivePercent.check()).isEqualTo(Check.QUALIFIED);
        var gapUp = ExitPlanPolicy.fill(percent, fivePercent, with(calm(), candle(30, 125, 126, 124, 125)), 29, DAILY);
        assertThat(gapUp.filled()).isTrue();
        assertThat(gapUp.entered().levels().check()).isEqualTo(Check.RISK_ATR);
        assertThat(gapUp.check()).isEqualTo(Check.RISK_ATR);
    }

    @Test
    void appendingCandlesNeverChangesATriggersAnnouncedLevels() {
        Random random = new Random(7);
        List<Candle> series = randomSeries(random, 260, 50);
        ExitPlan plan = plan(Side.LONG, new StructureStop(10), new RewardRiskTarget(2));
        var before = ExitPlanPolicy.levels(plan, series.subList(0, 231), 230, DAILY, series.get(230).getClosePrice()).levels();
        var after = ExitPlanPolicy.levels(plan, series, 230, DAILY, series.get(230).getClosePrice()).levels();
        assertThat(after).isEqualTo(before);
    }

    @Test
    void stepwiseFollowingEqualsFollowingThrough() {
        Random random = new Random(11);
        for (int run = 0; run < 200; run++) {
            List<Candle> series = randomSeries(random, 240, 20 + random.nextInt(200));
            int index = 200 + random.nextInt(20);
            int horizon = 1 + random.nextInt(15);
            ExitPlan plan = randomPlan(random);
            var whole = ExitPlanPolicy.followThrough(plan, series, index, DAILY, horizon, null);
            var announced = ExitPlanPolicy.levels(plan, series, index, DAILY, series.get(index).getClosePrice());
            if (!announced.available()) {
                assertThat(whole.status()).isEqualTo(Status.UNAVAILABLE);
                continue;
            }
            var fill = ExitPlanPolicy.fill(plan, announced.levels(), series, index, DAILY);
            if (!fill.filled()) {
                assertThat(whole.status()).isIn(Status.NOT_FILLED, Status.UNAVAILABLE);
                continue;
            }
            var entered = fill.entered().levels();
            var resolution = ExitPlanPolicy.resolve(plan.side(), entered.stop(), entered.target(), series, index + 1, horizon, null);
            assertThat(whole.resolution()).isEqualTo(resolution);
            // Resolving on a longer history gives the same ended result.
            if (resolution.status().ended() && index + 1 + horizon < series.size()) {
                assertThat(ExitPlanPolicy.resolve(plan.side(), entered.stop(), entered.target(), series.subList(0, index + 1 + horizon),
                        index + 1, horizon, null).status()).isEqualTo(resolution.status());
            }
        }
    }

    /** For the same stop, ATR and reward/risk the levels are the candlestick plan's, so candlesticks could move over unchanged. */
    @Test
    void levelsEqualTheCandlestickPlanAtTheSameStop() {
        Random random = new Random(3);
        for (int run = 0; run < 300; run++) {
            List<Candle> series = randomSeries(random, 230, 5 + random.nextInt(300));
            int index = 220 + random.nextInt(10);
            Side side = random.nextBoolean() ? Side.LONG : Side.SHORT;
            double percent = 0.5 + random.nextInt(40) * 0.5;
            double rr = 1 + random.nextInt(9) * 0.5;
            TimeInterval interval = List.of(TimeInterval.DAILY, TimeInterval.WEEKLY, TimeInterval.MONTHLY).get(random.nextInt(3));
            double entry = series.get(index).getClosePrice();
            var built = ExitPlanPolicy.levels(plan(side, new PercentStop(percent), new RewardRiskTarget(rr)), series, index, interval, entry);
            if (!built.available()) continue;
            var levels = built.levels();
            double atr = ExitPlanPolicy.atr(series, index);
            var candle = CandlestickSignalLifecyclePolicy.planAtStop(side.signal(), entry, levels.stop(), interval, rr, atr, null, series, index);
            assertThat(levels.target()).as("target, run " + run).isEqualTo(candle.profitTargetPrice());
            assertThat(levels.qualified()).as("qualified, run " + run).isEqualTo(candle.actionable());
            assertThat(levels.rewardRisk()).as("reward/risk, run " + run).isCloseTo(candle.rewardRiskRatio(), within(1e-9));
            assertThat(levels.uncappedTarget()).isEqualTo(candle.secondaryTarget());
        }
    }

    /** Resolution equals the candlestick plan's {@code resolveProtective} on the same levels. */
    @Test
    void resolutionEqualsTheCandlestickResolution() {
        Random random = new Random(5);
        for (int run = 0; run < 300; run++) {
            List<Candle> series = randomSeries(random, 240, 10 + random.nextInt(200));
            int index = 210 + random.nextInt(10);
            int horizon = 1 + random.nextInt(12);
            ExitPlan plan = plan(random.nextBoolean() ? Side.LONG : Side.SHORT, new AtrStop(1 + random.nextInt(4) * 0.5), new RewardRiskTarget(2));
            var built = ExitPlanPolicy.levels(plan, series, index, DAILY, series.get(index + 1).getOpenPrice());
            if (!built.available()) continue;
            var levels = built.levels();
            var ours = ExitPlanPolicy.resolve(plan.side(), levels.stop(), levels.target(), series, index + 1, horizon, null);
            var theirs = CandlestickSignalLifecyclePolicy.resolveProtective(plan.side().signal(), levels.target(), levels.stop(),
                    series.subList(index + 1, series.size()), horizon);
            assertThat(theirs).isNotNull();
            assertThat(ours.exitPrice()).as("exit, run " + run).isEqualTo(theirs.fillPrice());
            assertThat(ours.candlesHeld()).isEqualTo(theirs.candleOffset());
        }
    }

    @Test
    void netRTakesTheRoundTripCostsOffTheMove() {
        // The validation test's formula: (reward − 0.001 × (entry + exit)) / risk.
        assertThat(ExitPlanPolicy.netR(Side.LONG, 96.63, 94.70, 6.99, 10))
                .isCloseTo((94.70 - 96.63 - 0.001 * (96.63 + 94.70)) / 6.99, within(1e-12));
        assertThat(ExitPlanPolicy.netR(Side.SHORT, 100, 90, 5, 10)).isCloseTo((10 - 0.19) / 5, within(1e-12));
        assertThat(ExitPlanPolicy.grossR(Side.SHORT, 100, 90, 5)).isEqualTo(2.0);
        assertThat(ExitPlanPolicy.returnPercent(Side.SHORT, 100, 90)).isEqualTo(10.0);
    }

    @Test
    void theCandlestickQualificationIsUnchangedByTheExtractedRiskCheck() {
        assertThat(TradeRiskPolicy.qualify(TradeSignal.BUY, 100, 96, 108, 2, DAILY, 2).actionable()).isTrue();
        assertThat(TradeRiskPolicy.qualify(TradeSignal.BUY, 100, 96, 0, 2, DAILY, 2).reason()).startsWith("Projection only: invalid prices");
        assertThat(TradeRiskPolicy.qualify(TradeSignal.BUY, 100, 99.995, 108, 2, DAILY, 2).reason()).startsWith("Projection only: invalid prices");
        assertThat(TradeRiskPolicy.qualify(TradeSignal.BUY, 100, 96, 108, Double.NaN, DAILY, 2).reason()).contains("volatility");
        assertThat(TradeRiskPolicy.qualify(TradeSignal.BUY, 100, 86, 130, 5, DAILY, 2).reason()).startsWith("Valid pattern; entry risk too wide");
        assertThat(TradeRiskPolicy.qualify(TradeSignal.BUY, 100, 92, 120, 2, DAILY, 2).reason()).startsWith("Valid pattern; entry risk too wide");
        assertThat(TradeRiskPolicy.qualify(TradeSignal.BUY, 100, 96, 106, 2, DAILY, 2).reason()).contains("minimum reward/risk");
    }

    private static ExitPlan randomPlan(Random random) {
        ExitPlan.Stop stop = switch (random.nextInt(3)) {
            case 0 -> new AtrStop(0.5 + random.nextInt(10) * 0.5);
            case 1 -> new PercentStop(0.5 + random.nextInt(20) * 0.5);
            default -> new StructureStop(2 + random.nextInt(30));
        };
        ExitPlan.Target target = random.nextBoolean() ? new TimeExit() : new RewardRiskTarget(1 + random.nextInt(9) * 0.5);
        return plan(random.nextBoolean() ? Side.LONG : Side.SHORT, stop, target);
    }

    /** A random walk with gaps, positive prices and valid candles. */
    static List<Candle> randomSeries(Random random, int size, double start) {
        List<Candle> candles = new ArrayList<>();
        double close = start;
        for (int i = 0; i < size; i++) {
            double open = Math.max(0.5, close * (1 + random.nextGaussian() * 0.01));
            close = Math.max(0.5, open * (1 + random.nextGaussian() * 0.02));
            double high = Math.max(open, close) * (1 + Math.abs(random.nextGaussian()) * 0.01);
            double low = Math.min(open, close) * (1 - Math.abs(random.nextGaussian()) * 0.01);
            candles.add(candle(i, round(open), round(high) + 0.01, Math.max(0.01, round(low) - 0.01), round(close)));
        }
        return candles;
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }
}
