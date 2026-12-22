package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.HistoricalSignalCacheService;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition;
import org.example.stockwatch247.service.customalert.CustomAlertDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Which custom alert rules a market screen can run, and the canonical form two equal rules share. A screen runs on
 * stored daily candles only, so it refuses conditions that need more: an all-time top or bottom (read from monthly
 * history the preview downloads), conditions on weekly or monthly candles and insider or congressional filings (stored only for followed stocks).
 */
public final class ScreenRules {
    /** Indicators whose values settle slowly from their first candle: they need three times their period. */
    private static final Set<String> EXPONENTIAL = Set.of("EMA", "RSI", "MACD", "STOCHASTIC_RSI", "CONNORS_RSI", "TSI", "TRIX",
            "PRICE_OSCILLATOR", "SMI", "SMI_ERGODIC", "SCHAFF_TREND_CYCLE", "ELDER_FORCE_INDEX", "KLINGER_OSCILLATOR",
            "CHAIKIN_OSCILLATOR");
    private static final Set<String> EXPONENTIAL_CHOICES = Set.of("EMA", "DEMA", "TEMA", "SMMA", "RMA", "ZLEMA");

    private ScreenRules() {
    }

    /**
     * A rule a screen can run. {@code hash} identifies its canonical JSON (keys sorted, ids renumbered); a screen's
     * results are shared by every run of an equal rule.
     */
    public record ScreenRule(CustomAlertDefinition definition, String canonicalJson, String hash, Set<String> families,
                             boolean usesOutlook, int warmUpCandles) {
        public boolean usesPatterns() {
            return !families.isEmpty();
        }
    }

    /** Thrown for a rule with conditions screens cannot evaluate; {@link #conditionIds()} names them. */
    public static final class UnsupportedConditionsException extends UserInputException {
        private final List<String> conditionIds;

        UnsupportedConditionsException(List<String> conditionIds) {
            super("Screens can't use all-time highs and lows, conditions on weekly or monthly candles, or insider and congressional filings.");
            this.conditionIds = List.copyOf(conditionIds);
        }

        public List<String> conditionIds() {
            return conditionIds;
        }
    }

    /** Reads a rule as the daily custom alert builder writes it and checks that a screen can run it. */
    public static ScreenRule parse(JsonNode node, ChartIndicatorCatalog catalog) {
        CustomAlertDefinition definition = CustomAlertDefinition.parse(node, catalog, TimeInterval.DAILY);
        List<String> unsupported = new ArrayList<>();
        java.util.Set<String> families = new java.util.TreeSet<>();
        boolean outlook = false;
        for (CustomAlertDefinition.Condition condition : definition.conditions()) {
            if (condition.timeframe() != null) {
                unsupported.add(condition.id());
                continue;
            }
            switch (condition) {
                case CustomAlertDefinition.ActivityCondition activity -> unsupported.add(activity.id());
                case CustomAlertDefinition.ValueCondition value when value.allTime() && "PRICE".equals(value.subject().kind())
                        && !"VOLUME".equals(value.subject().field()) -> unsupported.add(value.id());
                case CustomAlertDefinition.PatternCondition pattern -> families.add(pattern.family());
                case CustomAlertDefinition.OutlookCondition ignored -> outlook = true;
                default -> { }
            }
        }
        if (!unsupported.isEmpty()) throw new UnsupportedConditionsException(unsupported);
        String canonical = canonicalJson(definition);
        return new ScreenRule(definition, canonical, HistoricalSignalCacheService.sha256(canonical), Set.copyOf(families),
                outlook, warmUpCandles(definition, catalog));
    }

    /**
     * The rule's JSON with group and condition ids renumbered in order and object keys sorted, so the same rule
     * written twice (or saved under another alert) gives the same text. Names are not part of a definition.
     */
    static String canonicalJson(CustomAlertDefinition definition) {
        ObjectNode json = definition.toJson();
        int group = 0;
        int condition = 0;
        for (JsonNode groupNode : json.path("groups")) {
            ((ObjectNode) groupNode).put("id", "g" + ++group);
            for (JsonNode conditionNode : groupNode.path("conditions")) {
                ((ObjectNode) conditionNode).put("id", "c" + ++condition);
            }
        }
        StringBuilder text = new StringBuilder();
        write(json, text);
        return text.toString();
    }

    private static void write(JsonNode node, StringBuilder text) {
        if (node instanceof ObjectNode object) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            object.properties().forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
            text.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonNode> entry : sorted.entrySet()) {
                if (!first) text.append(',');
                first = false;
                text.append(quoted(entry.getKey())).append(':');
                write(entry.getValue(), text);
            }
            text.append('}');
        } else if (node instanceof ArrayNode array) {
            text.append('[');
            for (int index = 0; index < array.size(); index++) {
                if (index > 0) text.append(',');
                write(array.get(index), text);
            }
            text.append(']');
        } else {
            text.append(node.toString());
        }
    }

    private static String quoted(String key) {
        return tools.jackson.databind.node.JsonNodeFactory.instance.stringNode(key).toString();
    }

    /**
     * Candles a stock needs before the rule's indicators can be trusted: the largest period of its indicators on the
     * daily chart, three times that for indicators that settle slowly (EMA, RSI and those built on them), and at least
     * what the rule looks back over. Indicators on a weekly timeframe count weekly candles and are left out here; an
     * unknown weekly value is reported as unavailable instead.
     */
    static int warmUpCandles(CustomAlertDefinition definition, ChartIndicatorCatalog catalog) {
        int needed = definition.lookbackCandles() + 1;
        for (CustomAlertDefinition.Operand operand : definition.operands()) {
            if (!operand.isIndicator()) continue;
            IndicatorDefinition indicator = catalog.find(operand.type()).orElse(null);
            if (indicator == null) continue;
            Map<String, Object> parameters = operand.parameters() == null ? Map.of() : operand.parameters();
            int period = 0;
            boolean exponential = EXPONENTIAL.contains(operand.type().toUpperCase(Locale.ROOT));
            boolean higherTimeframe = false;
            for (IndicatorDefinition.InputSpec spec : indicator.inputs()) {
                Object value = parameters.getOrDefault(spec.key(), spec.defaultValue());
                switch (spec.kind()) {
                    case INTEGER -> {
                        if (value instanceof Number number) period = Math.max(period, number.intValue());
                    }
                    case CHOICE -> {
                        if (value != null && EXPONENTIAL_CHOICES.contains(String.valueOf(value).toUpperCase(Locale.ROOT))) {
                            exponential = true;
                        }
                    }
                    case TIMEFRAME -> higherTimeframe = value != null && !"chart".equals(String.valueOf(value));
                    default -> { }
                }
            }
            if (higherTimeframe) continue;
            needed = Math.max(needed, exponential ? period * 3 : period);
        }
        return needed;
    }
}
