package org.example.stockwatch247.service;

import org.example.stockwatch247.model.enums.TradeSignal;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.Objects;

/**
 * What a user chose to do after a trigger: a side, a stop rule and a target rule. It is a description, not a
 * price: {@link ExitPlanPolicy} turns it into levels for one candle. The JSON form is versioned and normalized, so
 * two equal plans have equal text (results are grouped by that text).
 *
 * <pre>{ "version": 1, "side": "LONG", "stop": { "kind": "ATR", "multiple": 2 }, "target": { "kind": "TIME" } }</pre>
 *
 * The horizon is not part of the plan: each signal family passes its own (custom alerts use their follow-up window).
 */
public record ExitPlan(Side side, Stop stop, Target target) {
    public static final int VERSION = 1;
    static final int MAX_LENGTH = 1000;

    public ExitPlan {
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(stop, "stop");
        Objects.requireNonNull(target, "target");
    }

    public enum Side {
        LONG, SHORT;

        public TradeSignal signal() { return this == LONG ? TradeSignal.BUY : TradeSignal.SELL; }

        /** +1 for a long, −1 for a short: profit is σ·(exit − entry). */
        public double sign() { return this == LONG ? 1 : -1; }
    }

    /** How far from the entry the protective stop sits. */
    public sealed interface Stop permits AtrStop, PercentStop, StructureStop {
        /** A stable short name, such as {@code ATR_2}, {@code PERCENT_5} or {@code STRUCTURE_10}. */
        String code();
    }

    /** {@code multiple} × ATR(14) beyond the entry. */
    public record AtrStop(double multiple) implements Stop {
        public String code() { return "ATR_" + plain(multiple); }
    }

    /** {@code percent} % of the entry beyond it. */
    public record PercentStop(double percent) implements Stop {
        public String code() { return "PERCENT_" + plain(percent); }
    }

    /** Beyond the lowest low (long) or highest high (short) of the last {@code candles} candles, plus a small buffer. */
    public record StructureStop(int candles) implements Stop {
        public String code() { return "STRUCTURE_" + candles; }
    }

    /** Where the trade takes its profit, if anywhere. */
    public sealed interface Target permits RewardRiskTarget, TimeExit {
        String code();
    }

    /** {@code multiple} times the risk beyond the entry, or less when a confirmed pivot is nearer. */
    public record RewardRiskTarget(double multiple) implements Target {
        public String code() { return "RR_" + plain(multiple); }
    }

    /** No target: the trade ends at the stop or at the horizon's close. */
    public record TimeExit() implements Target {
        public String code() { return "TIME"; }
    }

    // ------------------------------------------------------------------ JSON

    /** Reads and validates a plan; null, a missing node or JSON null means no plan. */
    public static ExitPlan parse(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        if (!node.isObject() || node.toString().length() > MAX_LENGTH) throw new UserInputException("The trade plan is incomplete.");
        int version = node.path("version").asInt(VERSION);
        if (version != VERSION) throw new UserInputException("This alert was saved by a newer version of StockWatch.");
        Side side = switch (upper(node.path("side").asString(""))) {
            case "LONG", "BUY" -> Side.LONG;
            case "SHORT", "SELL" -> Side.SHORT;
            default -> throw new UserInputException("Choose whether the trade plan buys or sells short.");
        };
        JsonNode stopNode = node.path("stop");
        Stop stop = switch (upper(stopNode.path("kind").asString(""))) {
            case "ATR" -> new AtrStop(range(stopNode.path("multiple"), 0.5, 5, "Choose a stop of 0.5 to 5 ATR."));
            case "PERCENT" -> new PercentStop(range(stopNode.path("percent"), 0.5, 30, "Choose a stop of 0.5% to 30%."));
            case "STRUCTURE" -> new StructureStop((int) range(stopNode.path("candles"), 2, 60, "Choose 2 to 60 candles for the stop."));
            default -> throw new UserInputException("The trade plan is incomplete.");
        };
        if (stop instanceof StructureStop && stopNode.path("candles").asDouble() % 1 != 0) {
            throw new UserInputException("Choose 2 to 60 candles for the stop.");
        }
        JsonNode targetNode = node.path("target");
        Target target = switch (upper(targetNode.path("kind").asString("TIME"))) {
            case "TIME" -> new TimeExit();
            case "REWARD_RISK" -> new RewardRiskTarget(range(targetNode.path("multiple"), 1, 5, "Choose a reward/risk of 1 to 5."));
            default -> throw new UserInputException("The trade plan is incomplete.");
        };
        return new ExitPlan(side, stop, target);
    }

    /** The normalized form: fixed field order, numbers rounded to two decimals. */
    public ObjectNode toJson() {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("version", VERSION);
        node.put("side", side.name());
        ObjectNode stopNode = node.putObject("stop");
        switch (stop) {
            case AtrStop atr -> { stopNode.put("kind", "ATR"); stopNode.put("multiple", atr.multiple()); }
            case PercentStop percent -> { stopNode.put("kind", "PERCENT"); stopNode.put("percent", percent.percent()); }
            case StructureStop structure -> { stopNode.put("kind", "STRUCTURE"); stopNode.put("candles", structure.candles()); }
        }
        ObjectNode targetNode = node.putObject("target");
        switch (target) {
            case TimeExit ignored -> targetNode.put("kind", "TIME");
            case RewardRiskTarget rr -> { targetNode.put("kind", "REWARD_RISK"); targetNode.put("multiple", rr.multiple()); }
        }
        return node;
    }

    /** The normalized JSON text, as stored. */
    public String text() {
        return toJson().toString();
    }

    private static double range(JsonNode value, double min, double max, String message) {
        if (value == null || !value.isNumber()) throw new UserInputException(message);
        double number = value.asDouble();
        if (!Double.isFinite(number) || number < min - 1e-9 || number > max + 1e-9) throw new UserInputException(message);
        return BigDecimal.valueOf(number).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static String upper(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    /** 2.0 → "2", 2.5 → "2.5". */
    static String plain(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }
}
