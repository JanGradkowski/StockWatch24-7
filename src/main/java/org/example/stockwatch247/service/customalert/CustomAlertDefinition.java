package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.HarmonicPatternType;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition.InputKind;
import org.example.stockwatch247.service.chartindicator.PriceSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A custom alert's rule: groups of conditions joined with all/any, the groups joined the same way. A group can
 * also join its conditions with "then": they become the steps of a {@link Sequence}, which must happen in order.
 *
 * <p>Stored as versioned JSON. {@link #parse} validates every field against the indicator catalog and the
 * pattern lists, so a stored rule can always be evaluated; {@link #toJson} writes the normalized form.</p>
 */
public record CustomAlertDefinition(String match, List<Group> groups) {
    public static final int VERSION = 1;
    public static final int MAX_GROUPS = 4;
    public static final int MAX_CONDITIONS = 12;
    public static final int MAX_INDICATORS = 8;
    public static final int MAX_WINDOW_CANDLES = 60;
    public static final int MAX_STEPS = 4;
    public static final int MAX_SPAN_CANDLES = 120;
    static final int DEFAULT_STEP_WITHIN = 5;
    static final int DEFAULT_SPAN_CANDLES = 30;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    static final Set<String> MATCHES = Set.of("ALL", "ANY");
    static final Set<String> GROUP_MATCHES = Set.of("ALL", "ANY", "THEN");
    static final Set<String> PRICE_FIELDS = Set.of("CLOSE", "OPEN", "HIGH", "LOW", "VOLUME");
    /** Operators that compare the subject with another value at the same candle. */
    static final Set<String> COMPARISONS = Set.of("ABOVE", "BELOW", "CROSSES_ABOVE", "CROSSES_BELOW");
    static final Set<String> OPERATORS = Set.of("ABOVE", "BELOW", "CROSSES_ABOVE", "CROSSES_BELOW", "BETWEEN", "OUTSIDE",
            "RISING", "FALLING", "CHANGE_ABOVE", "CHANGE_BELOW", "NEW_HIGH", "NEW_LOW", "DOWN_FROM_HIGH", "UP_FROM_LOW");
    /**
     * Operators that measure the subject against its own top or bottom: the highest high (lowest low) of a price, or an
     * indicator's own highest (lowest) value, over the last {@code candles} candles or, without them, all stored history.
     */
    static final Set<String> FROM_EXTREME = Set.of("DOWN_FROM_HIGH", "UP_FROM_LOW");
    /** The longest "last N candles" a top or bottom is measured over. */
    public static final int MAX_EXTREME_CANDLES = 500;
    /** Candles a rule loads when an indicator's all-time top is needed: the whole loaded history. */
    static final int ALL_LOADED_CANDLES = 1000;
    static final List<String> FAMILIES = List.of("CANDLESTICK", "ELLIOTT_WAVE", "HARMONIC_FORMATION");
    static final Set<String> DIRECTIONS = Set.of("BULLISH", "BEARISH", "ANY");
    /** The lifecycle point a candlestick condition waits for. */
    static final Set<String> PATTERN_STATUSES = Set.of("CONFIRMED", "DETECTED");
    /** An Elliott condition's status when the wave has started and not ended yet; without one, the wave has ended. */
    static final String UNDER_WAY = "UNDER_WAY";
    /** The candle sizes a condition can read instead of the alert's own, by their name in the rule. */
    static final Map<String, TimeInterval> TIMEFRAMES = Map.of("1wk", TimeInterval.WEEKLY, "1mo", TimeInterval.MONTHLY);
    static final Set<String> STRENGTHS = Set.of("SLIGHT", "MODERATE", "STRONG");
    /** Oscillators a divergence condition can read. */
    static final Set<String> DIVERGENCE_INDICATORS = Set.of("RSI");
    /** The longest distance between a divergence's two lows (highs), in candles. */
    public static final int MAX_DIVERGENCE_CANDLES = 120;
    static final int DEFAULT_DIVERGENCE_MIN = 5;
    static final int DEFAULT_DIVERGENCE_MAX = 60;
    static final int DEFAULT_DIVERGENCE_SWING = 5;
    static final int DEFAULT_DIVERGENCE_WITHIN = 10;
    static final Set<String> TRANSACTIONS = Set.of("PURCHASE", "SALE");
    static final Set<String> ROLES = Set.of("OFFICER", "DIRECTOR", "OWNER");
    static final Set<String> CHAMBERS = Set.of("HOUSE", "SENATE");

    public CustomAlertDefinition {
        groups = List.copyOf(groups);
    }

    /** {@code sequence} is set when the group joins its conditions with THEN, and null otherwise. */
    public record Group(String id, String match, List<Condition> conditions, Sequence sequence) {
        public Group {
            conditions = List.copyOf(conditions);
        }

        public Group(String id, String match, List<Condition> conditions) {
            this(id, match, conditions, null);
        }
    }

    /**
     * How the conditions of a THEN group are timed: one {@link Step} per condition, in order. Every step must happen
     * within {@code span} candles, from the first candle of step 1 to the candle the last step counts on. The group
     * holds when that last candle is the evaluated one (window LATEST) or one of the last {@code window.candles}.
     */
    public record Sequence(int span, Window window, List<Step> steps) {
        public Sequence {
            steps = List.copyOf(steps);
        }
    }

    /**
     * A step counts once its condition has held on {@code candles} candles in a row. Every step after the first must
     * start within {@code within} candles after the previous step was last true (0 for the first step).
     */
    public record Step(int candles, int within) { }

    /** One test; {@code negate} turns "is" into "is not" and "had" into "had no". */
    public sealed interface Condition permits ValueCondition, PatternCondition, DivergenceCondition, OutlookCondition, ActivityCondition {
        String id();

        boolean negate();

        /** VALUE, PATTERN, DIVERGENCE, OUTLOOK, INSIDER or CONGRESS. */
        String kind();

        /**
         * The longer candles this condition reads (WEEKLY or MONTHLY), or null for the alert's own. Everything in the
         * condition then counts those candles, its window included, and only finished ones are read (see
         * {@link CustomAlertEvaluator#finishedBefore}).
         */
        default TimeInterval timeframe() { return null; }
    }

    /**
     * What a value condition measures or compares with: a fixed number, a price field, or one output of a
     * catalog indicator with its settings.
     */
    public record Operand(String kind, Double value, String field, String type, Map<String, Object> parameters, String output) {
        public static Operand number(double value) { return new Operand("VALUE", value, null, null, null, null); }

        public static Operand price(String field) { return new Operand("PRICE", null, field, null, null, null); }

        public static Operand indicator(String type, Map<String, Object> parameters, String output) {
            return new Operand("INDICATOR", null, null, type, parameters, output);
        }

        public boolean isIndicator() { return "INDICATOR".equals(kind); }

        /** Identity of the series this operand reads, shared by equal indicator settings across alerts. */
        public String seriesKey() {
            return switch (kind) {
                case "PRICE" -> "price:" + field;
                case "INDICATOR" -> "indicator:" + type + ":" + new java.util.TreeMap<>(parameters) + ":" + output;
                default -> "value:" + value;
            };
        }
    }

    /**
     * LATEST: on the evaluated candle. ANY: at least once in the last {@code candles}. EVERY: on each of the
     * last {@code candles}. DAYS: filings in the last {@code days} calendar days.
     */
    public record Window(String mode, int candles, int days) {
        public static Window latest() { return new Window("LATEST", 1, 0); }

        public int span() { return "LATEST".equals(mode) ? 1 : Math.max(1, candles); }
    }

    public record ValueCondition(String id, boolean negate, Operand subject, String operator, Operand compare,
                                 Double lower, Double upper, Integer candles, Double percent, Window window,
                                 TimeInterval timeframe)
            implements Condition {
        public String kind() { return "VALUE"; }

        /** Measured against the subject's own top or bottom (see {@link #FROM_EXTREME}). */
        public boolean fromExtreme() { return FROM_EXTREME.contains(operator); }

        /** A top or bottom over all stored history, not over the last {@code candles}. */
        public boolean allTime() { return fromExtreme() && candles == null; }

        /** Candles this test reads at and before the one it is decided on. */
        int reach() {
            if (fromExtreme()) return candles != null ? candles : subject.isIndicator() ? ALL_LOADED_CANDLES : 1;
            return Math.max(1, candles == null ? 1 : candles);
        }
    }

    /**
     * A pattern detected (became known) within the window. {@code patterns} are CandlePattern names for
     * candlesticks, ElliottSignalStage names for Elliott waves and HarmonicPatternType names for harmonic
     * formations; empty means any. Candlesticks also have a {@code status}: CONFIRMED (its profit target
     * was reached within the window) or DETECTED (recognised within the window). An Elliott condition with the status
     * UNDER_WAY waits for a wave that has started within the window and not ended (see {@link ElliottWaveUnderWay});
     * its {@code patterns} name the wave by the end it has not reached. Null for everything else.
     */
    public record PatternCondition(String id, boolean negate, String family, String direction, List<String> patterns,
                                   Integer minScore, String status, boolean stillValid, Window window, TimeInterval timeframe)
            implements Condition {
        public PatternCondition {
            patterns = List.copyOf(patterns);
        }

        public String kind() { return "PATTERN"; }

        public boolean confirmed() { return "CONFIRMED".equals(status); }

        /** A wave that has started and not ended yet, instead of a wave end. */
        public boolean underWay() { return UNDER_WAY.equals(status); }
    }

    /**
     * Price and an oscillator (RSI) disagree at two lows or highs (docs/custom-alert-rsi-divergence-plan.md):
     * {@code direction} BULLISH (lows), BEARISH (highs) or ANY; {@code kinds} REGULAR, HIDDEN and/or EXAGGERATED. The
     * two lows are {@code minCandles} to {@code maxCandles} apart, and each is the lowest of {@code swing} candles on its
     * left (the first one on both sides). With {@code zone}, a regular or exaggerated divergence must start from the
     * indicator's own lower (upper) level: RSI 30 (70). {@code confirm} TURN or BREAKOUT waits up to
     * {@code confirmWithin} candles after the second low for a close beyond its candle or beyond the extreme between
     * the lows; NONE counts the second low's own candle. It counts on that one candle, like a pattern.
     */
    public record DivergenceCondition(String id, boolean negate, Operand indicator, String direction, List<String> kinds,
                                      int minCandles, int maxCandles, int swing, boolean zone, String confirm,
                                      int confirmWithin, Window window, TimeInterval timeframe) implements Condition {
        public DivergenceCondition {
            kinds = List.copyOf(kinds);
        }

        public String kind() { return "DIVERGENCE"; }

        /**
         * Candles a hit on the evaluated candle reads at and before it: the confirmation, the distance between the lows,
         * the first low's left side, and the oscillator's reading next to it.
         */
        int reach() {
            return ("NONE".equals(confirm) ? 0 : confirmWithin) + maxCandles + swing + CustomAlertDivergences.OSCILLATOR_REACH + 1;
        }

        /** The settings the detector runs with: the zone levels are the indicator's own (RSI's lower and upper inputs). */
        public CustomAlertDivergences.Settings settings() {
            return new CustomAlertDivergences.Settings(!"BEARISH".equals(direction), !"BULLISH".equals(direction), Set.copyOf(kinds),
                    minCandles, maxCandles, swing, zone ? level("lower") : null, zone ? level("upper") : null, confirm, confirmWithin);
        }

        private Double level(String key) {
            return indicator.parameters().get(key) instanceof Number number ? number.doubleValue() : null;
        }
    }

    /** The automated technical outlook is at least {@code strength} in {@code direction} on the latest candle. */
    public record OutlookCondition(String id, boolean negate, String direction, String strength) implements Condition {
        public String kind() { return "OUTLOOK"; }
    }

    /**
     * Insider or congressional purchases or sales made public in the last {@code days} days: at least
     * {@code minCount} different people and at least {@code minTotal} dollars (insiders: total filed value;
     * Congress: the lower bound of each reported range).
     */
    public record ActivityCondition(String id, boolean negate, String source, String transaction, int days,
                                    Double minTotal, int minCount, List<String> roles, List<String> chambers)
            implements Condition {
        public ActivityCondition {
            roles = List.copyOf(roles);
            chambers = List.copyOf(chambers);
        }

        public String kind() { return source; }
    }

    // ------------------------------------------------------------------ derived

    public List<Condition> conditions() {
        return groups.stream().flatMap(group -> group.conditions().stream()).toList();
    }

    /** A condition measures a price from its all-time top or bottom, which older stored history decides. */
    public boolean usesAllTimePrice() {
        return conditions().stream().anyMatch(condition -> condition instanceof ValueCondition value && value.allTime()
                && "PRICE".equals(value.subject().kind()) && !"VOLUME".equals(value.subject().field()));
    }

    public boolean usesActivity() {
        return conditions().stream().anyMatch(condition -> condition instanceof ActivityCondition);
    }

    /** Alerts made only of filings can be checked whenever filings arrive, without waiting for a candle. */
    public boolean activityOnly() {
        return conditions().stream().allMatch(condition -> condition instanceof ActivityCondition);
    }

    public Set<String> activitySources() {
        Set<String> sources = new HashSet<>();
        conditions().forEach(condition -> {
            if (condition instanceof ActivityCondition activity) sources.add(activity.source());
        });
        return sources;
    }

    /** The longer candles some condition reads (WEEKLY, MONTHLY), shortest first; empty when all read the alert's own. */
    public Set<TimeInterval> timeframes() {
        Set<TimeInterval> found = new java.util.TreeSet<>();
        conditions().forEach(condition -> { if (condition.timeframe() != null) found.add(condition.timeframe()); });
        return found;
    }

    /** Some condition reads Elliott waves on {@code timeframe} (null: the alert's own candles). */
    boolean usesElliott(TimeInterval timeframe) {
        return conditions().stream().anyMatch(condition -> condition instanceof PatternCondition pattern
                && pattern.timeframe() == timeframe && "ELLIOTT_WAVE".equals(pattern.family()));
    }

    /**
     * Whether a stored rule has a condition on the {@code timeframe} ("1wk" or "1mo") candles, read from its text:
     * {@link #toJson} writes a condition's timeframe right after "negate", where an indicator's own never stands.
     */
    static boolean readsCandles(String storedRule, String timeframe) {
        return storedRule.contains("\"negate\":false,\"timeframe\":\"" + timeframe + "\"")
                || storedRule.contains("\"negate\":true,\"timeframe\":\"" + timeframe + "\"");
    }

    /** Every indicator and price operand the rule reads on the alert's own candles, each once. */
    public List<Operand> operands() {
        return operands(null);
    }

    /** As above, for the conditions that read {@code timeframe} (null: the alert's own candles). */
    public List<Operand> operands(TimeInterval timeframe) {
        Map<String, Operand> found = new LinkedHashMap<>();
        for (Condition condition : conditions()) {
            if (condition.timeframe() != timeframe) continue;
            if (condition instanceof ValueCondition value) {
                found.putIfAbsent(value.subject().seriesKey(), value.subject());
                if (value.compare() != null && !"VALUE".equals(value.compare().kind())) {
                    found.putIfAbsent(value.compare().seriesKey(), value.compare());
                }
            } else if (condition instanceof DivergenceCondition divergence) {
                found.putIfAbsent(divergence.indicator().seriesKey(), divergence.indicator());
            }
        }
        return List.copyOf(found.values());
    }

    /** Completed candles the evaluation looks back over, beyond the evaluated one, on the alert's own candles. */
    public int lookbackCandles() {
        return lookbackCandles(null);
    }

    /** As above, for the conditions that read {@code timeframe}, in its candles (null: the alert's own). */
    public int lookbackCandles(TimeInterval timeframe) {
        int lookback = 1;
        for (Condition condition : conditions()) {
            if (condition.timeframe() != timeframe) continue;
            int span = switch (condition) {
                case ValueCondition value -> value.window().span() + value.reach();
                case PatternCondition pattern -> pattern.window().span();
                case DivergenceCondition divergence -> divergence.window().span() + divergence.reach();
                default -> 1;
            };
            lookback = Math.max(lookback, span);
        }
        // Sequences read the alert's own candles only.
        if (timeframe != null) return lookback;
        for (Group group : groups) {
            if (group.sequence() == null) continue;
            int inner = 1;
            for (Condition condition : group.conditions()) {
                if (condition instanceof ValueCondition value) inner = Math.max(inner, 1 + value.reach());
                if (condition instanceof DivergenceCondition divergence) inner = Math.max(inner, 1 + divergence.reach());
            }
            lookback = Math.max(lookback, group.sequence().span() + group.sequence().window().span() + inner);
        }
        return lookback;
    }

    /**
     * Completed candles pattern conditions look back over on {@code timeframe} (null: the alert's own candles):
     * candlestick detection must cover at least these.
     */
    public int patternLookbackCandles(TimeInterval timeframe) {
        int lookback = 1;
        for (Group group : groups) {
            for (Condition condition : group.conditions()) {
                if (!(condition instanceof PatternCondition pattern) || pattern.timeframe() != timeframe) continue;
                lookback = Math.max(lookback, group.sequence() == null ? pattern.window().span()
                        : group.sequence().span() + group.sequence().window().span());
            }
        }
        return lookback;
    }

    // ------------------------------------------------------------------ parsing

    /**
     * Reads and validates a rule. Indicator settings are checked against the catalog for the alert's
     * interval (a weekly alert cannot read a daily timeframe).
     */
    public static CustomAlertDefinition parse(JsonNode node, ChartIndicatorCatalog catalog, TimeInterval interval) {
        if (node == null || !node.isObject()) throw new UserInputException("Add at least one condition.");
        int version = node.path("version").asInt(VERSION);
        if (version != VERSION) throw new UserInputException("This alert was saved by a newer version of StockWatch.");
        String match = upper(node.path("match").asString("ALL"));
        if (!MATCHES.contains(match)) throw new UserInputException("Choose whether all or any of the groups must be true.");
        JsonNode groupNodes = node.path("groups");
        if (!groupNodes.isArray() || groupNodes.isEmpty()) throw new UserInputException("Add at least one condition.");
        if (groupNodes.size() > MAX_GROUPS) throw new UserInputException("An alert can have at most 4 groups.");
        Set<String> ids = new HashSet<>();
        List<Group> groups = new ArrayList<>();
        int total = 0;
        for (JsonNode groupNode : groupNodes) {
            String groupMatch = upper(groupNode.path("match").asString("ALL"));
            if (!GROUP_MATCHES.contains(groupMatch)) throw new UserInputException("Choose whether all, any or these in order must be true.");
            boolean ordered = "THEN".equals(groupMatch);
            JsonNode conditionNodes = groupNode.path("conditions");
            if (!conditionNodes.isArray() || conditionNodes.isEmpty()) throw new UserInputException("Every group needs at least one condition.");
            if (ordered && (conditionNodes.size() < 2 || conditionNodes.size() > MAX_STEPS)) {
                throw new UserInputException("A sequence needs 2 to 4 steps.");
            }
            List<Condition> conditions = new ArrayList<>();
            List<Step> steps = new ArrayList<>();
            for (JsonNode conditionNode : conditionNodes) {
                if (++total > MAX_CONDITIONS) throw new UserInputException("An alert can have at most 12 conditions.");
                TimeInterval timeframe = timeframe(conditionNode, interval);
                if (ordered && timeframe != null) throw new UserInputException("The steps of a sequence read the alert's own candles.");
                Condition condition = condition(conditionNode, catalog, interval, timeframe);
                if (!ids.add(condition.id())) throw new UserInputException("The alert definition is incomplete.");
                if (ordered) {
                    condition = asStep(condition);
                    steps.add(step(conditionNode.path("step"), condition, steps.isEmpty()));
                }
                conditions.add(condition);
            }
            String groupId = id(groupNode.path("id").asString("g" + (groups.size() + 1)));
            if (!ids.add(groupId)) throw new UserInputException("The alert definition is incomplete.");
            groups.add(new Group(groupId, groupMatch, conditions, ordered ? sequence(groupNode, steps) : null));
        }
        CustomAlertDefinition definition = new CustomAlertDefinition(match, groups);
        long indicators = definition.operands().stream().filter(Operand::isIndicator).count();
        for (TimeInterval timeframe : definition.timeframes()) {
            indicators += definition.operands(timeframe).stream().filter(Operand::isIndicator).count();
        }
        if (indicators > MAX_INDICATORS) throw new UserInputException("An alert can use at most 8 different indicators.");
        return definition;
    }

    /**
     * The longer candles a condition asks for, or null for the alert's own ("chart", or nothing). They must be longer
     * than the interval the alert is checked on: a weekly alert cannot wait for daily candles inside its week.
     */
    private static TimeInterval timeframe(JsonNode node, TimeInterval interval) {
        if (!node.hasNonNull("timeframe")) return null;
        String name = node.path("timeframe").asString("");
        if ("chart".equals(name)) return null;
        TimeInterval timeframe = TIMEFRAMES.get(name);
        if (timeframe == null) throw new UserInputException("Choose weekly or monthly candles for the condition.");
        if (timeframe.ordinal() <= interval.ordinal()) {
            throw new UserInputException("A condition can only read longer candles than the alert is checked on.");
        }
        return timeframe;
    }

    private static Condition condition(JsonNode node, ChartIndicatorCatalog catalog, TimeInterval interval, TimeInterval timeframe) {
        if (!node.isObject()) throw new UserInputException("The alert definition is incomplete.");
        // An indicator's own timeframe is checked against the candles its condition reads.
        String chartInterval = CustomAlertFactsLoader.apiInterval(timeframe == null ? interval : timeframe);
        String id = id(node.path("id").asString(""));
        boolean negate = node.path("negate").asBoolean(false);
        String kind = upper(node.path("kind").asString(""));
        if (timeframe != null && !Set.of("VALUE", "PATTERN", "DIVERGENCE").contains(kind)) {
            throw new UserInputException("Outlook, insider and Congress conditions read the alert's own candles.");
        }
        return switch (kind) {
            case "VALUE" -> valueCondition(node, id, negate, catalog, chartInterval, timeframe);
            case "PATTERN" -> patternCondition(node, id, negate, timeframe);
            case "DIVERGENCE" -> divergenceCondition(node, id, negate, catalog, chartInterval, timeframe);
            case "OUTLOOK" -> {
                String direction = upper(node.path("direction").asString("BUY"));
                String strength = upper(node.path("strength").asString("MODERATE"));
                if (!Set.of("BUY", "SELL").contains(direction) || !STRENGTHS.contains(strength)) {
                    throw new UserInputException("Choose the outlook direction and strength.");
                }
                yield new OutlookCondition(id, negate, direction, strength);
            }
            case "INSIDER", "CONGRESS" -> activityCondition(node, id, negate, kind);
            default -> throw new UserInputException("Choose what the condition checks.");
        };
    }

    private static ValueCondition valueCondition(JsonNode node, String id, boolean negate, ChartIndicatorCatalog catalog,
                                                 String chartInterval, TimeInterval timeframe) {
        Operand subject = operand(node.path("subject"), catalog, chartInterval);
        if ("VALUE".equals(subject.kind())) throw new UserInputException("Choose an indicator or price to watch.");
        String operator = upper(node.path("operator").asString(""));
        if (!OPERATORS.contains(operator)) throw new UserInputException("Choose how the value is compared.");
        Operand compare = null;
        Double lower = null;
        Double upper = null;
        Integer candles = null;
        Double percent = null;
        switch (operator) {
            case "ABOVE", "BELOW", "CROSSES_ABOVE", "CROSSES_BELOW" -> {
                compare = operand(node.path("compare"), catalog, chartInterval);
                if (compare.seriesKey().equals(subject.seriesKey())) throw new UserInputException("Compare the value with something else.");
            }
            case "BETWEEN", "OUTSIDE" -> {
                lower = number(node.path("lower"), "Enter both levels of the range.");
                upper = number(node.path("upper"), "Enter both levels of the range.");
                if (lower >= upper) throw new UserInputException("The lower level must be below the upper one.");
            }
            case "RISING", "FALLING" -> candles = integer(node.path("candles"), 1, 20, "Choose 1 to 20 candles.");
            case "CHANGE_ABOVE", "CHANGE_BELOW" -> {
                candles = integer(node.path("candles"), 1, 250, "Choose 1 to 250 candles.");
                percent = number(node.path("percent"), "Enter the percentage change.");
                if (percent < 0 || percent > 1000) throw new UserInputException("Enter a percentage from 0 to 1000.");
            }
            case "NEW_HIGH", "NEW_LOW" -> candles = integer(node.path("candles"), 2, 250, "Choose 2 to 250 candles.");
            case "DOWN_FROM_HIGH", "UP_FROM_LOW" -> {
                // Without candles the top (bottom) is the all-time one.
                if (node.hasNonNull("candles")) {
                    candles = integer(node.path("candles"), 2, MAX_EXTREME_CANDLES, "Choose 2 to " + MAX_EXTREME_CANDLES + " candles.");
                }
                boolean down = "DOWN_FROM_HIGH".equals(operator);
                percent = number(node.path("percent"), "Enter the percentage.");
                // A price cannot fall more than 100% below its top.
                if (percent < 0 || percent > (down ? 100 : 1000)) {
                    throw new UserInputException(down ? "Enter a percentage from 0 to 100." : "Enter a percentage from 0 to 1000.");
                }
            }
            default -> { }
        }
        return new ValueCondition(id, negate, subject, operator, compare, lower, upper, candles, percent,
                window(node.path("window"), false), timeframe);
    }

    private static Operand operand(JsonNode node, ChartIndicatorCatalog catalog, String chartInterval) {
        if (!node.isObject()) throw new UserInputException("The alert definition is incomplete.");
        String kind = upper(node.path("kind").asString(""));
        return switch (kind) {
            case "VALUE" -> Operand.number(number(node.path("value"), "Enter the value to compare with."));
            case "PRICE" -> {
                String field = upper(node.path("field").asString("CLOSE"));
                if (!PRICE_FIELDS.contains(field)) throw new UserInputException("Choose the close, open, high, low or volume.");
                yield Operand.price(field);
            }
            case "INDICATOR" -> indicator(node, catalog, chartInterval);
            default -> throw new UserInputException("Choose what the value is compared with.");
        };
    }

    private static Operand indicator(JsonNode node, ChartIndicatorCatalog catalog, String chartInterval) {
        String type = upper(node.path("type").asString(""));
        IndicatorDefinition definition = catalog.find(type)
                .filter(CustomAlertIndicators::alertable)
                .orElseThrow(() -> new UserInputException("This indicator cannot be used in a custom alert."));
        Map<String, Object> parameters = new LinkedHashMap<>();
        node.path("parameters").properties().forEach(entry -> {
            JsonNode value = entry.getValue();
            parameters.put(entry.getKey(), value.isNumber() ? (Object) value.numberValue()
                    : value.isBoolean() ? (Object) value.asBoolean() : value.asString());
        });
        if (parameters.size() > 16) throw new UserInputException("The alert definition is incomplete.");
        // Validates every input and fills in defaults, with the alert's interval as the chart interval.
        var values = catalog.resolve(definition, parameters, Set.of(), "custom", chartInterval);
        Map<String, Object> resolved = new LinkedHashMap<>();
        for (var input : definition.inputs()) {
            Object value = values.asMap().get(input.key());
            if (input.kind() == InputKind.SOURCE && !PriceSource.isPrice(String.valueOf(value))) {
                throw new UserInputException("A custom alert reads indicators from the price, not from other indicators.");
            }
            // A plot moved earlier would show later prices on an earlier candle.
            if ("offset".equals(input.key()) && value instanceof Number shift && shift.intValue() != 0) {
                throw new UserInputException("Set the indicator offset to 0 for an alert.");
            }
            resolved.put(input.key(), value instanceof Number number && input.kind() == InputKind.INTEGER
                    ? (Object) number.intValue() : value);
        }
        String output = node.path("output").asString("");
        List<String> outputs = CustomAlertIndicators.outputs(definition);
        if (output.isBlank()) output = outputs.getFirst();
        if (!outputs.contains(output)) throw new UserInputException("Choose the indicator line the alert watches.");
        return Operand.indicator(type, resolved, output);
    }

    private static PatternCondition patternCondition(JsonNode node, String id, boolean negate, TimeInterval timeframe) {
        String family = upper(node.path("family").asString(""));
        if (!FAMILIES.contains(family)) throw new UserInputException("Choose the pattern family.");
        String direction = upper(node.path("direction").asString("ANY"));
        if (!DIRECTIONS.contains(direction)) throw new UserInputException("Choose bullish, bearish or either.");
        Set<String> allowed = patternNames(family);
        List<String> patterns = new ArrayList<>();
        for (JsonNode item : node.path("patterns")) {
            String name = upper(item.asString(""));
            if (!allowed.contains(name)) throw new UserInputException("Choose patterns from the list.");
            if (!patterns.contains(name)) patterns.add(name);
        }
        Integer minScore = null;
        if (node.hasNonNull("minScore")) minScore = integer(node.path("minScore"), 0, 100, "Enter a minimum score from 0 to 100.");
        String status = null;
        if ("CANDLESTICK".equals(family)) {
            // Rules saved before the status existed (trigger evidence keeps them) said "confirmedOnly" or nothing.
            status = upper(node.path("status").asString(node.path("confirmedOnly").asBoolean(false) ? "CONFIRMED" : "DETECTED"));
            if (!PATTERN_STATUSES.contains(status)) throw new UserInputException("Choose confirmed or detected patterns.");
        } else if ("ELLIOTT_WAVE".equals(family) && UNDER_WAY.equals(upper(node.path("status").asString("")))) {
            // Without this status the wave has ended, which is how every rule saved before "under way" reads.
            status = UNDER_WAY;
            if (!ElliottWaveUnderWay.WAVES.containsAll(patterns)) throw new UserInputException("Wave 2 can only be watched once it has ended.");
        }
        boolean stillValid = "HARMONIC_FORMATION".equals(family) && node.path("stillValid").asBoolean(false);
        Window window = window(node.path("window"), true);
        return new PatternCondition(id, negate, family, direction, patterns, minScore, status, stillValid, window, timeframe);
    }

    /**
     * A divergence condition. Every field but the kind may be left out and takes the plan's default: RSI (14), bullish,
     * regular, 5 to 60 candles apart, swings of 5, from oversold, waiting up to 10 candles for the turn.
     */
    private static DivergenceCondition divergenceCondition(JsonNode node, String id, boolean negate, ChartIndicatorCatalog catalog,
                                                           String chartInterval, TimeInterval conditionTimeframe) {
        JsonNode indicatorNode = node.path("indicator");
        Operand indicator = indicator(indicatorNode.isObject() ? indicatorNode
                : JsonNodeFactory.instance.objectNode().put("kind", "INDICATOR").put("type", "RSI"), catalog, chartInterval);
        if (!DIVERGENCE_INDICATORS.contains(indicator.type())) throw new UserInputException("A divergence is read from the RSI.");
        // The lows are on the condition's candles, so the RSI must be too; its smoothed line lags them.
        Object timeframe = indicator.parameters().get("timeframe");
        if (timeframe != null && !"chart".equals(timeframe)) throw new UserInputException("A divergence reads the RSI of the same candles as its lows.");
        if (!"value".equals(indicator.output())) throw new UserInputException("A divergence reads the RSI line itself, not its average.");
        String direction = upper(node.path("direction").asString("BULLISH"));
        if (!DIRECTIONS.contains(direction)) throw new UserInputException("Choose bullish, bearish or either.");
        List<String> kinds = new ArrayList<>();
        JsonNode kindNodes = node.path("kinds");
        if (kindNodes.isMissingNode() || kindNodes.isNull()) kinds.add("REGULAR");
        for (JsonNode item : kindNodes) {
            String name = upper(item.asString(""));
            if (!CustomAlertDivergences.KINDS.contains(name)) throw new UserInputException("Choose regular, hidden or exaggerated divergences.");
            if (!kinds.contains(name)) kinds.add(name);
        }
        if (kinds.isEmpty()) throw new UserInputException("Choose at least one kind of divergence.");
        // Stored in a fixed order, so equal rules read the same.
        kinds.sort(java.util.Comparator.comparingInt(CustomAlertDivergences.KINDS::indexOf));
        int max = node.hasNonNull("maxCandles") ? integer(node.path("maxCandles"), 3, MAX_DIVERGENCE_CANDLES,
                "Choose at most " + MAX_DIVERGENCE_CANDLES + " candles between the two lows.") : DEFAULT_DIVERGENCE_MAX;
        int min = node.hasNonNull("minCandles") ? integer(node.path("minCandles"), 2, MAX_DIVERGENCE_CANDLES - 1,
                "Choose at least 2 candles between the two lows.") : Math.min(DEFAULT_DIVERGENCE_MIN, max - 1);
        if (min >= max) throw new UserInputException("The shortest distance between the lows must be below the longest.");
        int swing = node.hasNonNull("swing") ? integer(node.path("swing"), 2, 10, "Choose a swing of 2 to 10 candles.") : DEFAULT_DIVERGENCE_SWING;
        boolean zone = node.path("zone").asBoolean(true);
        String confirm = upper(node.path("confirm").asString("TURN"));
        if (!CustomAlertDivergences.CONFIRMATIONS.contains(confirm)) throw new UserInputException("Choose how the divergence is confirmed.");
        int within = node.hasNonNull("confirmWithin") ? integer(node.path("confirmWithin"), 1, 30, "Choose 1 to 30 candles for the confirmation.")
                : DEFAULT_DIVERGENCE_WITHIN;
        return new DivergenceCondition(id, negate, indicator, direction, kinds, min, max, swing, zone, confirm, within,
                eventWindow(node.path("window")), conditionTimeframe);
    }

    /** When a one-candle event must have happened: on the evaluated candle (the default) or in the last N candles. */
    private static Window eventWindow(JsonNode node) {
        if (!node.isObject()) return Window.latest();
        return switch (upper(node.path("mode").asString("LATEST"))) {
            case "LATEST" -> Window.latest();
            case "ANY" -> new Window("ANY", integer(node.path("candles"), 1, MAX_WINDOW_CANDLES, "Choose 1 to 60 candles."), 0);
            default -> throw new UserInputException("The alert definition is incomplete.");
        };
    }

    /** The names a pattern condition may list for each family. */
    public static Set<String> patternNames(String family) {
        return switch (family) {
            case "CANDLESTICK" -> Set.copyOf(Arrays.stream(CandlePattern.values())
                    .filter(pattern -> pattern != CandlePattern.ANY && !pattern.name().startsWith("ELLIOTT_")
                            && !pattern.name().startsWith("HARMONIC_"))
                    .map(Enum::name).toList());
            case "ELLIOTT_WAVE" -> Set.copyOf(Arrays.stream(ElliottSignalStage.values()).map(Enum::name).toList());
            case "HARMONIC_FORMATION" -> Set.copyOf(Arrays.stream(HarmonicPatternType.values()).map(Enum::name).toList());
            default -> Set.of();
        };
    }

    private static ActivityCondition activityCondition(JsonNode node, String id, boolean negate, String source) {
        String transaction = upper(node.path("transaction").asString("PURCHASE"));
        if (!TRANSACTIONS.contains(transaction)) throw new UserInputException("Choose purchases or sales.");
        boolean insider = "INSIDER".equals(source);
        int days = integer(node.path("days"), 1, insider ? 730 : 365,
                insider ? "Choose 1 to 730 days." : "Choose 1 to 365 days.");
        Double minTotal = null;
        if (node.hasNonNull("minTotal")) {
            minTotal = number(node.path("minTotal"), "Enter the minimum amount in dollars.");
            if (minTotal < 0 || minTotal > 1e12) throw new UserInputException("Enter the minimum amount in dollars.");
        }
        int minCount = node.hasNonNull("minCount") ? integer(node.path("minCount"), 1, 20, "Choose 1 to 20 people.") : 1;
        List<String> roles = new ArrayList<>();
        List<String> chambers = new ArrayList<>();
        for (JsonNode item : node.path(insider ? "roles" : "chambers")) {
            String value = upper(item.asString(""));
            if (!(insider ? ROLES : CHAMBERS).contains(value)) throw new UserInputException("The alert definition is incomplete.");
            List<String> target = insider ? roles : chambers;
            if (!target.contains(value)) target.add(value);
        }
        return new ActivityCondition(id, negate, source, transaction, days, minTotal, minCount, roles, chambers);
    }

    /** A condition as a step of a sequence: it is read on one candle at a time, so its own window does not apply. */
    private static Condition asStep(Condition condition) {
        return switch (condition) {
            case ValueCondition value -> new ValueCondition(value.id(), value.negate(), value.subject(), value.operator(), value.compare(),
                    value.lower(), value.upper(), value.candles(), value.percent(), Window.latest(), null);
            case PatternCondition pattern -> {
                // "No pattern on this candle" is true on almost every candle.
                if (pattern.negate()) throw new UserInputException("A pattern step can't be reversed.");
                // A step happens on one candle; a wave is under way for many.
                if (pattern.underWay()) throw new UserInputException("A wave under way can't be a step of a sequence.");
                yield new PatternCondition(pattern.id(), false, pattern.family(), pattern.direction(), pattern.patterns(),
                        pattern.minScore(), pattern.status(), pattern.stillValid(), new Window("ANY", 1, 0), null);
            }
            case DivergenceCondition divergence -> {
                // "No divergence on this candle" is true on almost every candle.
                if (divergence.negate()) throw new UserInputException("A divergence step can't be reversed.");
                yield new DivergenceCondition(divergence.id(), false, divergence.indicator(), divergence.direction(), divergence.kinds(),
                        divergence.minCandles(), divergence.maxCandles(), divergence.swing(), divergence.zone(), divergence.confirm(),
                        divergence.confirmWithin(), Window.latest(), null);
            }
            // The outlook is known for the latest candle only; filings are counted over calendar days.
            default -> throw new UserInputException("Outlook, insider and Congress conditions can't be steps of a sequence.");
        };
    }

    /**
     * A pattern happens on one candle, so only indicator and price steps can be required for several in a row. A cross
     * cannot happen on two candles in a row, and a rise or fall already counts its own candles, so those count one.
     */
    static boolean holdsOverCandles(Condition condition) {
        return condition instanceof ValueCondition value && !Set.of("CROSSES_ABOVE", "CROSSES_BELOW", "RISING", "FALLING").contains(value.operator());
    }

    private static Step step(JsonNode node, Condition condition, boolean first) {
        int candles = holdsOverCandles(condition) && node.hasNonNull("candles")
                ? integer(node.path("candles"), 1, MAX_WINDOW_CANDLES, "Choose 1 to 60 candles in a row.") : 1;
        int within = first ? 0 : node.hasNonNull("within")
                ? integer(node.path("within"), 1, MAX_WINDOW_CANDLES, "Choose 1 to 60 candles.") : DEFAULT_STEP_WITHIN;
        return new Step(candles, within);
    }

    /** Without a span, every step gets its full allowance (and at least {@link #DEFAULT_SPAN_CANDLES}). */
    private static Sequence sequence(JsonNode node, List<Step> steps) {
        int needed = steps.stream().mapToInt(Step::candles).sum();
        int span = node.hasNonNull("span") ? integer(node.path("span"), 2, MAX_SPAN_CANDLES, "Choose 2 to 120 candles.")
                : Math.min(MAX_SPAN_CANDLES, Math.max(DEFAULT_SPAN_CANDLES, needed + steps.stream().mapToInt(Step::within).sum()));
        if (span < needed) throw new UserInputException("The whole sequence needs at least " + needed + " candles.");
        JsonNode windowNode = node.path("window");
        Window window = switch (windowNode.isObject() ? upper(windowNode.path("mode").asString("LATEST")) : "LATEST") {
            case "LATEST" -> Window.latest();
            case "ANY" -> new Window("ANY", integer(windowNode.path("candles"), 1, MAX_WINDOW_CANDLES, "Choose 1 to 60 candles."), 0);
            default -> throw new UserInputException("The alert definition is incomplete.");
        };
        return new Sequence(span, window, steps);
    }

    private static Window window(JsonNode node, boolean pattern) {
        if (!node.isObject()) return pattern ? new Window("ANY", 5, 0) : Window.latest();
        String mode = upper(node.path("mode").asString("LATEST"));
        return switch (mode) {
            case "LATEST" -> pattern ? new Window("ANY", 1, 0) : Window.latest();
            case "ANY" -> new Window("ANY", integer(node.path("candles"), 1, MAX_WINDOW_CANDLES, "Choose 1 to 60 candles."), 0);
            case "EVERY" -> {
                if (pattern) throw new UserInputException("The alert definition is incomplete.");
                yield new Window("EVERY", integer(node.path("candles"), 1, MAX_WINDOW_CANDLES, "Choose 1 to 60 candles."), 0);
            }
            default -> throw new UserInputException("The alert definition is incomplete.");
        };
    }

    private static String id(String raw) {
        if (raw == null || !ID.matcher(raw).matches()) throw new UserInputException("The alert definition is incomplete.");
        return raw;
    }

    private static double number(JsonNode node, String message) {
        if (!node.isNumber() || !Double.isFinite(node.asDouble())) throw new UserInputException(message);
        return node.asDouble();
    }

    private static int integer(JsonNode node, int min, int max, String message) {
        if (!node.isNumber() || node.asDouble() != Math.rint(node.asDouble()) || node.asDouble() < min || node.asDouble() > max) {
            throw new UserInputException(message);
        }
        return node.asInt();
    }

    private static String upper(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ writing

    public ObjectNode toJson() {
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        ObjectNode root = nodes.objectNode();
        root.put("version", VERSION);
        root.put("match", match);
        ArrayNode groupArray = root.putArray("groups");
        for (Group group : groups) {
            ObjectNode groupNode = groupArray.addObject();
            groupNode.put("id", group.id());
            groupNode.put("match", group.match());
            Sequence sequence = group.sequence();
            if (sequence != null) {
                groupNode.put("span", sequence.span());
                groupNode.set("window", json(sequence.window()));
            }
            ArrayNode conditionArray = groupNode.putArray("conditions");
            for (int index = 0; index < group.conditions().size(); index++) {
                ObjectNode node = json(group.conditions().get(index));
                if (sequence != null) {
                    Step step = sequence.steps().get(index);
                    ObjectNode stepNode = node.putObject("step");
                    stepNode.put("candles", step.candles());
                    if (index > 0) stepNode.put("within", step.within());
                }
                conditionArray.add(node);
            }
        }
        return root;
    }

    private static ObjectNode json(Condition condition) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("id", condition.id());
        node.put("kind", condition instanceof ActivityCondition activity ? activity.source() : condition.kind());
        node.put("negate", condition.negate());
        // Right after "negate", where readsCandles looks for it.
        if (condition.timeframe() != null) node.put("timeframe", CustomAlertFactsLoader.apiInterval(condition.timeframe()));
        switch (condition) {
            case ValueCondition value -> {
                node.set("subject", json(value.subject()));
                node.put("operator", value.operator());
                if (value.compare() != null) node.set("compare", json(value.compare()));
                if (value.lower() != null) node.put("lower", value.lower());
                if (value.upper() != null) node.put("upper", value.upper());
                if (value.candles() != null) node.put("candles", value.candles());
                if (value.percent() != null) node.put("percent", value.percent());
                node.set("window", json(value.window()));
            }
            case PatternCondition pattern -> {
                node.put("family", pattern.family());
                // Right after the family: V98__candlestick_confirmed_status.sql writes it in this place.
                if (pattern.status() != null) node.put("status", pattern.status());
                node.put("direction", pattern.direction());
                ArrayNode names = node.putArray("patterns");
                pattern.patterns().forEach(names::add);
                if (pattern.minScore() != null) node.put("minScore", pattern.minScore());
                if (pattern.stillValid()) node.put("stillValid", true);
                node.set("window", json(pattern.window()));
            }
            case DivergenceCondition divergence -> {
                node.set("indicator", json(divergence.indicator()));
                node.put("direction", divergence.direction());
                ArrayNode kinds = node.putArray("kinds");
                divergence.kinds().forEach(kinds::add);
                node.put("minCandles", divergence.minCandles());
                node.put("maxCandles", divergence.maxCandles());
                node.put("swing", divergence.swing());
                node.put("zone", divergence.zone());
                node.put("confirm", divergence.confirm());
                node.put("confirmWithin", divergence.confirmWithin());
                node.set("window", json(divergence.window()));
            }
            case OutlookCondition outlook -> {
                node.put("direction", outlook.direction());
                node.put("strength", outlook.strength());
            }
            case ActivityCondition activity -> {
                node.put("transaction", activity.transaction());
                node.put("days", activity.days());
                if (activity.minTotal() != null) node.put("minTotal", activity.minTotal());
                node.put("minCount", activity.minCount());
                ArrayNode list = node.putArray("INSIDER".equals(activity.source()) ? "roles" : "chambers");
                ("INSIDER".equals(activity.source()) ? activity.roles() : activity.chambers()).forEach(list::add);
            }
        }
        return node;
    }

    private static ObjectNode json(Operand operand) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("kind", operand.kind());
        switch (operand.kind()) {
            case "VALUE" -> node.put("value", operand.value());
            case "PRICE" -> node.put("field", operand.field());
            default -> {
                node.put("type", operand.type());
                ObjectNode parameters = node.putObject("parameters");
                operand.parameters().forEach((key, value) -> {
                    switch (value) {
                        case Integer number -> parameters.put(key, number);
                        case Number number -> parameters.put(key, number.doubleValue());
                        case Boolean flag -> parameters.put(key, flag);
                        default -> parameters.put(key, String.valueOf(value));
                    }
                });
                node.put("output", operand.output());
            }
        }
        return node;
    }

    private static ObjectNode json(Window window) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("mode", window.mode());
        if (!"LATEST".equals(window.mode())) node.put("candles", window.candles());
        return node;
    }
}
