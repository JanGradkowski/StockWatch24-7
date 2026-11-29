package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.TimeInterval;

import java.util.List;

/**
 * The rules that turn an {@link ExitPlan} into a paper trade, shared by the live check, the builder preview and the
 * hindsight comparison so they cannot drift apart. Pure and causal: deciding about candle {@code j} never reads a
 * candle after it, and the levels announced for a trigger never change when later candles arrive.
 *
 * <ol>
 *   <li>At the trigger close the levels are announced at the close (what a notification can say).</li>
 *   <li>The next candle's open fills the trade unless it is already at or beyond the announced stop or target
 *       ({@link Fill#notFilled()}); otherwise the levels are rebuilt at that open, so an ATR or percent stop keeps
 *       its distance.</li>
 *   <li>From the entry candle on, protective-order touches are checked with {@link TradeOutcomePolicy} (stop first
 *       when both are touched); weekly and monthly candles can be refined with reconciled daily bars.</li>
 *   <li>A trade still open after {@code horizon} candles (the entry candle is the first) closes at that close.</li>
 * </ol>
 *
 * Built on {@link TradeRiskPolicy} (ATR, pivots, buffer, rounding, risk ceilings); see docs/trade-plan-risk-model.md.
 */
public final class ExitPlanPolicy {
    /** The trade rules stored with each plan; a change of entry, fill, resolution or cost semantics needs a new one. */
    public static final String RULES = "EXIT_PLAN_V1";
    /** Round-trip costs: 10 basis points per side, as {@code TradePlanHistoricalValidationTest} applies. */
    public static final int COST_BPS = 10;
    public static final int ATR_PERIOD = 14;
    /** ATR is read over the candles ending at the trigger, so live checks, previews and replays agree. */
    static final int ATR_WINDOW = 200;

    private ExitPlanPolicy() { }

    /** Why a trigger gets no plan at all (it keeps its close-to-close measurement). */
    public enum Unavailable { NO_ATR_HISTORY, NO_POSITIVE_TARGET, INVALID_CANDLES, INVALID_STOP }

    /** The first failed qualification check; {@code QUALIFIED} when all pass. Anything else is projection only. */
    public enum Check { QUALIFIED, TOO_CLOSE, NO_ATR, RISK_PERCENT, RISK_ATR, BELOW_REWARD_RISK }

    public enum Status { UNAVAILABLE, AWAITING_FILL, ACTIVE, TARGET_REACHED, STOPPED, TIME_STOPPED, NOT_FILLED;
        public boolean ended() { return this == TARGET_REACHED || this == STOPPED || this == TIME_STOPPED; }
        public boolean open() { return this == AWAITING_FILL || this == ACTIVE; }
    }

    /** Why the next open did not fill the trade. */
    public enum NotFilled { BEYOND_STOP, BEYOND_TARGET, NO_OPEN }

    /** How a trade ended. */
    public enum ExitReason { STOP_GAP, STOP, BOTH_TOUCHED, TARGET_GAP, TARGET, TIME }

    /** A plan's prices at one reference entry (the trigger close when announced, the next open once entered). */
    public record Levels(ExitPlan.Side side, double entry, double stop, Double target, Double uncappedTarget, Double atr,
                         Check check) {
        public boolean qualified() { return check == Check.QUALIFIED; }
        public double risk() { return side.sign() * (entry - stop); }
        public Double rewardRisk() { return target == null ? null : side.sign() * (target - entry) / risk(); }
        public Double riskAtr() { return atr == null ? null : risk() / atr; }
        public double riskPercent() { return risk() / entry * 100; }
        /** The target was moved nearer by a confirmed pivot. */
        public boolean capped() { return uncappedTarget != null; }
    }

    /** Levels, or why there are none. */
    public record Built(Levels levels, Unavailable unavailable) {
        static Built of(Levels levels) { return new Built(levels, null); }
        static Built none(Unavailable reason) { return new Built(null, reason); }
        public boolean available() { return levels != null; }
    }

    /** The interval's risk ceilings: {maximum stop distance in ATR, maximum stop distance in % of the entry}. */
    public static double[] limits(TimeInterval interval) {
        var profile = TradeRiskPolicy.profile(interval);
        return new double[]{profile.maximumRiskAtr(), profile.maximumRiskPercent()};
    }

    /** Wilder ATR(14) through {@code index}, over at most the {@value #ATR_WINDOW} candles ending there; NaN without it. */
    public static double atr(List<Candle> candles, int index) {
        if (candles == null || index < 0 || index >= candles.size()) return Double.NaN;
        int from = Math.max(0, index - ATR_WINDOW + 1);
        return TradeRiskPolicy.atr(candles.subList(from, index + 1), index - from, ATR_PERIOD);
    }

    /**
     * The plan's levels for trigger candle {@code index} at reference entry {@code entry}. ATR, the structure and the
     * pivots are read through the trigger candle, whatever the entry.
     */
    public static Built levels(ExitPlan plan, List<Candle> candles, int index, TimeInterval interval, double entry) {
        if (plan == null || candles == null || index < 0 || index >= candles.size() || !TradeRiskPolicy.positive(entry)) {
            return Built.none(Unavailable.INVALID_CANDLES);
        }
        var side = plan.side().signal();
        double sign = plan.side().sign();
        double atr = atr(candles, index);
        boolean hasAtr = TradeRiskPolicy.positive(atr);
        double raw = switch (plan.stop()) {
            case ExitPlan.AtrStop stop -> hasAtr ? entry - sign * stop.multiple() * atr : Double.NaN;
            case ExitPlan.PercentStop stop -> entry * (1 - sign * stop.percent() / 100);
            case ExitPlan.StructureStop stop -> structure(candles, index, stop.candles(), plan.side(), entry, atr, interval);
        };
        if (plan.stop() instanceof ExitPlan.AtrStop && !hasAtr) return Built.none(Unavailable.NO_ATR_HISTORY);
        if (Double.isNaN(raw)) return Built.none(Unavailable.INVALID_CANDLES);
        if (!TradeRiskPolicy.positive(raw)) return Built.none(Unavailable.INVALID_STOP);
        double stop = TradeRiskPolicy.roundStop(raw, side, entry);
        if (!TradeRiskPolicy.positive(stop)) return Built.none(Unavailable.INVALID_STOP);
        double risk = sign * (entry - stop);
        Double target = null;
        Double uncapped = null;
        if (plan.target() instanceof ExitPlan.RewardRiskTarget rr) {
            double wanted = entry + sign * rr.multiple() * risk;
            double capped = TradeRiskPolicy.nearestObjective(candles, index, side, entry, wanted);
            if (!TradeRiskPolicy.positive(capped)) return Built.none(Unavailable.NO_POSITIVE_TARGET);
            target = capped;
            if (capped != wanted) uncapped = wanted;
        }
        Check check = switch (TradeRiskPolicy.checkRisk(side, entry, stop, atr, interval)) {
            case INVALID -> Check.TOO_CLOSE;
            case NO_VOLATILITY -> Check.NO_ATR;
            case TOO_WIDE_PERCENT -> Check.RISK_PERCENT;
            case TOO_WIDE_ATR -> Check.RISK_ATR;
            case OK -> target != null && sign * (target - entry) / risk + .000001 < ((ExitPlan.RewardRiskTarget) plan.target()).multiple()
                    ? Check.BELOW_REWARD_RISK : Check.QUALIFIED;
        };
        return Built.of(new Levels(plan.side(), entry, stop, target, uncapped, hasAtr ? atr : null, check));
    }

    /** The lowest low (long) or highest high (short) of the last {@code count} candles through {@code index}, moved out by the buffer. */
    private static double structure(List<Candle> candles, int index, int count, ExitPlan.Side side, double entry, double atr,
                                     TimeInterval interval) {
        if (index - count + 1 < 0) return Double.NaN;
        double extreme = side == ExitPlan.Side.LONG ? Double.MAX_VALUE : 0;
        for (int at = index - count + 1; at <= index; at++) {
            Candle candle = candles.get(at);
            if (!TradeRiskPolicy.valid(candle)) return Double.NaN;
            extreme = side == ExitPlan.Side.LONG ? Math.min(extreme, candle.getLowPrice()) : Math.max(extreme, candle.getHighPrice());
        }
        double buffer = TradeRiskPolicy.buffer(entry, atr, interval);
        return side == ExitPlan.Side.LONG ? extreme - buffer : extreme + buffer;
    }

    // ------------------------------------------------------------------ the fill

    /**
     * The next candle after the trigger: entered at its open with rebuilt levels, or not entered. {@code check} is the
     * plan's qualification over both moments: a projection stays one, and a qualified plan failing at the open
     * continues as a projection.
     */
    public record Fill(long timestamp, double open, NotFilled notFilled, Built entered, Check check) {
        public boolean filled() { return notFilled == null && entered != null && entered.available(); }
    }

    /** Null while the trigger candle is the latest one. */
    public static Fill fill(ExitPlan plan, Levels announced, List<Candle> candles, int index, TimeInterval interval) {
        if (index + 1 >= candles.size()) return null;
        Candle next = candles.get(index + 1);
        double open = next.getOpenPrice() == null ? Double.NaN : next.getOpenPrice();
        NotFilled gap = gap(announced, open);
        if (gap != null) return new Fill(next.getTimestamp(), open, gap, null, announced.check());
        Built entered = levels(plan, candles, index, interval, open);
        Check check = !announced.qualified() ? announced.check()
                : entered.available() ? entered.levels().check() : announced.check();
        return new Fill(next.getTimestamp(), open, null, entered, check);
    }

    /** At or beyond the announced stop, or the announced target: the trade would have been stopped, or the move was over. */
    static NotFilled gap(Levels announced, double open) {
        if (!Double.isFinite(open) || open <= 0) return NotFilled.NO_OPEN;
        double sign = announced.side().sign();
        if (sign * (open - announced.stop()) <= 0) return NotFilled.BEYOND_STOP;
        if (announced.target() != null && sign * (open - announced.target()) >= 0) return NotFilled.BEYOND_TARGET;
        return null;
    }

    // ------------------------------------------------------------------ resolution

    /** A protective-order exit inside one candle. */
    public record Exit(Status status, double price, ExitReason reason) { }

    /** Decides one candle for a trade; weekly and monthly trades can look at reconciled daily bars. */
    @FunctionalInterface
    public interface BarRefiner {
        Exit check(ExitPlan.Side side, double stop, Double target, Candle candle);
    }

    /** The candle alone decides (daily candles, previews, and replays without daily bars). */
    public static final BarRefiner PARENT_BARS = (side, stop, target, candle) ->
            exit(TradeOutcomePolicy.evaluate(side.signal(), stop, target, candle));

    /** An outcome of {@link TradeOutcomePolicy} as an exit, or null. */
    static Exit exit(TradeOutcomePolicy.Outcome outcome) {
        if (outcome == null) return null;
        String reason = outcome.reason();
        return switch (outcome.kind()) {
            case STOPPED -> new Exit(Status.STOPPED, outcome.price(), reason.contains(TradeOutcomePolicy.STOP_GAP) ? ExitReason.STOP_GAP
                    : reason.contains(TradeOutcomePolicy.BOTH_TOUCHED) ? ExitReason.BOTH_TOUCHED : ExitReason.STOP);
            case TARGET_REACHED -> new Exit(Status.TARGET_REACHED, outcome.price(),
                    reason.contains(TradeOutcomePolicy.TARGET_GAP) ? ExitReason.TARGET_GAP : ExitReason.TARGET);
            case TIME_STOPPED -> new Exit(Status.TIME_STOPPED, outcome.price(), ExitReason.TIME);
        };
    }

    /**
     * Where an entered trade stands. Ended: {@code status} with {@code exitTimestamp}, {@code exitPrice} and
     * {@code reason}. Still open: {@code ACTIVE}, marked at the latest close. {@code candlesHeld} counts the entry
     * candle; {@code horizonClose} is the close of the horizon's last candle once it exists.
     */
    public record Resolution(Status status, Long exitTimestamp, Double exitPrice, ExitReason reason, int candlesHeld,
                             double markPrice, long markTimestamp, Double horizonClose) { }

    /**
     * Follows a trade entered at {@code entryIndex} (the candle after the trigger) with fixed levels, for at most
     * {@code horizon} candles counting the entry candle.
     */
    public static Resolution resolve(ExitPlan.Side side, double stop, Double target, List<Candle> candles, int entryIndex,
                                     int horizon, BarRefiner refiner) {
        int last = Math.min(candles.size() - 1, entryIndex + horizon - 1);
        Double horizonClose = entryIndex + horizon - 1 < candles.size() ? candles.get(entryIndex + horizon - 1).getClosePrice() : null;
        BarRefiner bars = refiner == null ? PARENT_BARS : refiner;
        for (int at = entryIndex; at <= last; at++) {
            Candle candle = candles.get(at);
            Exit exit = bars.check(side, stop, target, candle);
            if (exit != null) {
                return new Resolution(exit.status(), candle.getTimestamp(), exit.price(), exit.reason(), at - entryIndex + 1,
                        exit.price(), candle.getTimestamp(), horizonClose);
            }
        }
        Candle latest = candles.get(last);
        if (horizonClose != null) {
            return new Resolution(Status.TIME_STOPPED, latest.getTimestamp(), latest.getClosePrice(), ExitReason.TIME, horizon,
                    latest.getClosePrice(), latest.getTimestamp(), horizonClose);
        }
        return new Resolution(Status.ACTIVE, null, null, null, last - entryIndex + 1, latest.getClosePrice(), latest.getTimestamp(), null);
    }

    // ------------------------------------------------------------------ results

    /** σ·(exit − entry)/risk, before costs. */
    public static double grossR(ExitPlan.Side side, double entry, double exit, double risk) {
        return side.sign() * (exit - entry) / risk;
    }

    /** (σ·(exit − entry) − c·(entry + exit))/risk: the round trip's costs come off the move. */
    public static double netR(ExitPlan.Side side, double entry, double exit, double risk, int costBps) {
        return (side.sign() * (exit - entry) - costBps / 10_000.0 * (entry + exit)) / risk;
    }

    /** σ·(exit − entry)/entry in percent, before costs, like every other archive result. */
    public static double returnPercent(ExitPlan.Side side, double entry, double exit) {
        return side.sign() * (exit - entry) / entry * 100;
    }

    // ------------------------------------------------------------------ all at once

    /** A trigger followed from its close to wherever its trade stands, as a replay sees it. */
    public record FollowThrough(Status status, Unavailable unavailable, Levels announced, Fill fill, Resolution resolution) {
        public Levels entered() { return fill == null || !fill.filled() ? null : fill.entered().levels(); }
        public boolean qualified() { return fill != null && fill.filled() ? fill.check() == Check.QUALIFIED : announced != null && announced.qualified(); }
        public Check check() { return fill != null ? fill.check() : announced == null ? null : announced.check(); }
        /** Net R of an ended trade, or so far for an open one; null when nothing was entered. */
        public Double netR(int costBps) {
            Levels entry = entered();
            if (entry == null || resolution == null) return null;
            double exit = resolution.exitPrice() != null ? resolution.exitPrice() : resolution.markPrice();
            return ExitPlanPolicy.netR(entry.side(), entry.entry(), exit, entry.risk(), costBps);
        }
    }

    /** Announce at the close of {@code index}, fill at the next open, resolve over {@code horizon} candles. */
    public static FollowThrough followThrough(ExitPlan plan, List<Candle> candles, int index, TimeInterval interval, int horizon,
                                              BarRefiner refiner) {
        Built announced = levels(plan, candles, index, interval, candles.get(index).getClosePrice() == null ? Double.NaN
                : candles.get(index).getClosePrice());
        if (!announced.available()) return new FollowThrough(Status.UNAVAILABLE, announced.unavailable(), null, null, null);
        Fill fill = fill(plan, announced.levels(), candles, index, interval);
        if (fill == null) return new FollowThrough(Status.AWAITING_FILL, null, announced.levels(), null, null);
        if (fill.notFilled() != null) return new FollowThrough(Status.NOT_FILLED, null, announced.levels(), fill, null);
        if (!fill.filled()) return new FollowThrough(Status.UNAVAILABLE, fill.entered().unavailable(), announced.levels(), fill, null);
        Levels entered = fill.entered().levels();
        Resolution resolution = resolve(plan.side(), entered.stop(), entered.target(), candles, index + 1, horizon, refiner);
        return new FollowThrough(resolution.status(), null, announced.levels(), fill, resolution);
    }
}
