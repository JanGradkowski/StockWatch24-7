package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.i18n.AppLanguage;
import org.example.stockwatch247.i18n.ServerMessages;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.customalert.CustomAlertDefinition.Operand;
import org.example.stockwatch247.service.customalert.CustomAlertDefinition.PatternCondition;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator.ActivityHit;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator.OutlookFact;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator.PatternHit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Conditions that read weekly or monthly candles inside an alert on shorter ones, and Elliott waves under way. */
class CustomAlertConditionIntervalsTest {
    private static final ChartIndicatorCatalog CATALOG = new ChartIndicatorCatalog();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** A Monday. */
    private static final LocalDate MONDAY = LocalDate.of(2026, 6, 1);

    /** One stock on one interval, with prepared candles, indicator values and patterns. */
    private static final class Stub implements CustomAlertEvaluator.Facts {
        final TimeInterval interval;
        final List<Candle> candles = new ArrayList<>();
        final Map<String, double[]> series = new HashMap<>();
        final List<PatternHit> patterns = new ArrayList<>();
        final Map<TimeInterval, Stub> longer = new EnumMap<>(TimeInterval.class);

        Stub(TimeInterval interval) { this.interval = interval; }

        Stub candle(LocalDate day, double close) {
            candles.add(new Candle("TEST", CustomAlertFactsLoader.apiInterval(interval), epoch(day), close, close + 1, close - 1, close, 1000L));
            return this;
        }

        long at(int index) { return candles.get(index).getTimestamp(); }

        @Override public CustomAlertEvaluator.Facts at(TimeInterval timeframe) { return longer.get(timeframe); }
        @Override public TimeInterval interval() { return interval; }
        @Override public List<Candle> candles() { return candles; }
        @Override public double[] series(Operand operand) {
            if ("PRICE".equals(operand.kind())) return candles.stream().mapToDouble(Candle::getClosePrice).toArray();
            return series.get(operand.type());
        }
        @Override public List<PatternHit> patterns(PatternCondition condition) {
            return patterns.stream().filter(hit -> hit.family().equals(condition.family())).toList();
        }
        @Override public double[] extremes(Operand operand, boolean highest, Integer candles) {
            return CustomAlertEvaluator.extremes(series(operand), Double.NaN, highest, candles);
        }
        @Override public boolean stillValid(PatternHit hit, int index) { return true; }
        @Override public OutlookFact outlook() { return null; }
        @Override public List<ActivityHit> activity(String source) { return List.of(); }
        @Override public boolean stock() { return true; }
    }

    private static long epoch(LocalDate day) { return day.atStartOfDay(ZoneOffset.UTC).toEpochSecond(); }

    /** Weekdays from {@link #MONDAY} for {@code weeks} weeks, with that many weekly candles beside them. */
    private static Stub daily(int weeks, double... weeklyCloses) {
        Stub daily = new Stub(TimeInterval.DAILY);
        for (LocalDate day = MONDAY; day.isBefore(MONDAY.plusWeeks(weeks)); day = day.plusDays(1)) {
            if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY) daily.candle(day, 100);
        }
        Stub weekly = new Stub(TimeInterval.WEEKLY);
        for (int week = 0; week < weeklyCloses.length; week++) weekly.candle(MONDAY.plusWeeks(week), weeklyCloses[week]);
        daily.longer.put(TimeInterval.WEEKLY, weekly);
        return daily;
    }

    private static CustomAlertDefinition rule(String... conditions) {
        return rule(TimeInterval.DAILY, conditions);
    }

    private static CustomAlertDefinition rule(TimeInterval interval, String... conditions) {
        return CustomAlertDefinition.parse(JSON.readTree("{\"version\":1,\"match\":\"ALL\",\"groups\":[{\"id\":\"g1\",\"match\":\"ALL\",\"conditions\":["
                + String.join(",", conditions) + "]}]}"), CATALOG, interval);
    }

    private static final String CLOSE = "{\"kind\":\"PRICE\",\"field\":\"CLOSE\"}";

    private static String closeAbove(String id, double level, String extra) {
        return "{\"id\":\"" + id + "\",\"kind\":\"VALUE\",\"subject\":" + CLOSE + ",\"operator\":\"ABOVE\",\"compare\":{\"kind\":\"VALUE\",\"value\":"
                + level + "}" + extra + "}";
    }

    private static String wave(String id, String extra) {
        return "{\"id\":\"" + id + "\",\"kind\":\"PATTERN\",\"family\":\"ELLIOTT_WAVE\",\"direction\":\"BULLISH\"," + extra + "}";
    }

    private static List<Integer> matches(CustomAlertDefinition definition, Stub facts) {
        List<Integer> found = new ArrayList<>();
        for (int index = 0; index < facts.candles.size(); index++) {
            if (CustomAlertEvaluator.evaluate(definition, facts, index).matched()) found.add(index);
        }
        return found;
    }

    // ------------------------------------------------------------------ longer candles

    @Test
    void aWeeklyConditionReadsTheLastWeekThatHadFinished() {
        // Weeks close at 90, 110, 90: only the second is above 100, and it counts from the Monday after it.
        Stub facts = daily(4, 90, 110, 90, 200);
        var rule = rule(closeAbove("c1", 100, ",\"timeframe\":\"1wk\""));

        assertThat(matches(rule, facts)).as("the third week's five days").containsExactly(10, 11, 12, 13, 14);
        Map<String, Object> found = CustomAlertEvaluator.evaluate(rule, facts, 12).conditions().getFirst().facts();
        assertThat(found).containsEntry("value", 110.0).containsEntry("timeframe", "1wk").containsEntry("candle", epoch(MONDAY.plusWeeks(1)));
        assertThat(CustomAlertEvaluator.evaluate(rule, facts, 17).conditions().getFirst().facts()).as("the fourth week reads the third, never itself")
                .containsEntry("value", 90.0);
    }

    @Test
    void aWindowCountsTheConditionsOwnCandles() {
        Stub facts = daily(5, 90, 110, 90, 90, 90);
        var rule = rule(closeAbove("c1", 100, ",\"timeframe\":\"1wk\",\"window\":{\"mode\":\"ANY\",\"candles\":2}"));
        assertThat(matches(rule, facts)).as("two weeks after the week that was above, not two days")
                .containsExactly(10, 11, 12, 13, 14, 15, 16, 17, 18, 19);
    }

    @Test
    void theRuleIsTrueOnTheDayTheLastMissingPartComesTrue() {
        Stub facts = daily(4, 90, 110, 110, 110);
        facts.series.put("RSI", new double[20]);
        java.util.Arrays.fill(facts.series.get("RSI"), 50);
        facts.series.get("RSI")[3] = 20;
        facts.series.get("RSI")[12] = 20;
        String oversold = "{\"id\":\"c2\",\"kind\":\"VALUE\",\"subject\":{\"kind\":\"INDICATOR\",\"type\":\"RSI\"},\"operator\":\"BELOW\","
                + "\"compare\":{\"kind\":\"VALUE\",\"value\":30}}";
        assertThat(matches(rule(closeAbove("c1", 100, ",\"timeframe\":\"1wk\""), oversold), facts))
                .as("daily RSI dips on days 3 and 12, the weekly part holds only from day 10").containsExactly(12);
    }

    @Test
    void monthsCountFromTheFirstCandleOfTheNextOne() {
        Stub facts = new Stub(TimeInterval.DAILY).candle(LocalDate.of(2026, 6, 30), 100).candle(LocalDate.of(2026, 7, 1), 100);
        Stub monthly = new Stub(TimeInterval.MONTHLY).candle(LocalDate.of(2026, 5, 1), 90).candle(LocalDate.of(2026, 6, 1), 110);
        facts.longer.put(TimeInterval.MONTHLY, monthly);
        assertThat(matches(rule(closeAbove("c1", 100, ",\"timeframe\":\"1mo\"")), facts)).containsExactly(1);

        // A week that spans two months belongs to the month its Monday is in: it reads the month before that one.
        Stub weekly = new Stub(TimeInterval.WEEKLY).candle(LocalDate.of(2026, 6, 29), 100).candle(LocalDate.of(2026, 7, 6), 100);
        weekly.longer.put(TimeInterval.MONTHLY, monthly);
        assertThat(matches(rule(TimeInterval.WEEKLY, closeAbove("c1", 100, ",\"timeframe\":\"1mo\"")), weekly)).containsExactly(1);
    }

    @Test
    void withoutAFinishedLongerCandleNeitherTheConditionNorItsOppositeIsTrue() {
        Stub facts = daily(2, 110);
        for (String negate : List.of("false", "true")) {
            var result = CustomAlertEvaluator.evaluate(rule(closeAbove("c1", 100, ",\"timeframe\":\"1wk\",\"negate\":" + negate)), facts, 2);
            assertThat(result.matched()).as("first week, negate " + negate).isFalse();
            assertThat(result.conditions().getFirst().facts()).containsEntry("unavailable", true);
        }
        facts.longer.clear();
        assertThat(CustomAlertEvaluator.evaluate(rule(closeAbove("c1", 100, ",\"timeframe\":\"1wk\",\"negate\":true")), facts, 9).matched())
                .as("no weekly candles at all").isFalse();
    }

    @Test
    void anAnswerNeverChangesWhenLaterCandlesArrive() {
        double[] closes = {90, 110, 90, 120, 95, 130, 80, 105};
        Stub full = daily(8, closes);
        var rule = rule(closeAbove("c1", 100, ",\"timeframe\":\"1wk\",\"window\":{\"mode\":\"ANY\",\"candles\":2}"));
        List<Integer> all = matches(rule, full);
        for (int weeks = 1; weeks <= 8; weeks++) {
            int days = weeks * 5;
            assertThat(matches(rule, daily(weeks, java.util.Arrays.copyOf(closes, weeks)))).as("%d weeks", weeks)
                    .isEqualTo(all.stream().filter(index -> index < days).toList());
        }
    }

    // ------------------------------------------------------------------ waves under way

    private static PatternHit turn(Stub facts, String stage, boolean bullish, int anchor, int confirmed, double price) {
        return new PatternHit("ELLIOTT_WAVE", "ELLIOTT_" + (bullish ? "BULLISH_" : "BEARISH_") + stage, stage, bullish, 70,
                facts.at(confirmed), facts.at(anchor), null, null, price, null);
    }

    private static Stub flat(int candles, double close) {
        Stub facts = new Stub(TimeInterval.DAILY);
        for (int index = 0; index < candles; index++) facts.candle(MONDAY.plusDays(index), close);
        return facts;
    }

    private static String underWay(String waves, int candles) {
        return wave("c1", "\"patterns\":[" + waves + "],\"status\":\"UNDER_WAY\",\"window\":{\"mode\":\"ANY\",\"candles\":" + candles + "}");
    }

    @Test
    void waveThreeIsUnderWayFromTheKnownEndOfWaveTwoUntilItsOwnEnd() {
        Stub facts = flat(20, 100);
        facts.patterns.add(turn(facts, "WAVE_II_END", true, 3, 5, 90));
        facts.patterns.add(turn(facts, "WAVE_III_END", true, 11, 13, 130));
        var rule = rule(underWay("\"WAVE_III_END\"", 20));

        assertThat(matches(rule, facts)).as("known on candle 5, its end known on candle 13").containsExactly(5, 6, 7, 8, 9, 10, 11, 12);
        Map<String, Object> found = CustomAlertEvaluator.evaluate(rule, facts, 8).conditions().getFirst().facts();
        assertThat(found).containsEntry("type", "WAVE_III_END").containsEntry("startType", "WAVE_II_END").containsEntry("bullish", true)
                .containsEntry("anchorAt", facts.at(3)).containsEntry("candlesAgo", 5).containsEntry("price", 90.0).containsEntry("score", 70);

        assertThat(matches(rule(underWay("\"WAVE_III_END\"", 6)), facts)).as("started in the last 6 candles").containsExactly(5, 6, 7, 8);
        assertThat(matches(rule(underWay("\"WAVE_IV_END\"", 20)), facts)).as("wave IV follows").containsExactly(13, 14, 15, 16, 17, 18, 19);
        assertThat(matches(rule(underWay("", 20)), facts)).as("any wave").hasSize(15);
        assertThat(matches(rule(underWay("\"WAVE_III_END\"", 20).replace("BULLISH", "BEARISH")), facts)).isEmpty();
        assertThat(matches(rule(underWay("\"WAVE_III_END\"", 20).replace("}}", "},\"minScore\":80}")), facts)).isEmpty();
        assertThat(matches(rule(underWay("\"WAVE_III_END\"", 20).replace("\"id\":\"c1\"", "\"id\":\"c1\",\"negate\":true")), facts))
                .containsExactly(0, 1, 2, 3, 4, 13, 14, 15, 16, 17, 18, 19);
    }

    @Test
    void aCloseBeyondTheStartEndsTheWaveInItsOwnDirection() {
        record Turn(String start, String wave, boolean bullish, double broken, double kept) { }
        for (Turn turn : List.of(new Turn("WAVE_II_END", "WAVE_III_END", true, 89, 111), new Turn("WAVE_III_END", "WAVE_IV_END", true, 111, 89),
                new Turn("WAVE_IV_END", "WAVE_V_END", true, 89, 111), new Turn("WAVE_V_END", "CORRECTION_END", true, 111, 89),
                new Turn("WAVE_II_END", "WAVE_III_END", false, 111, 89), new Turn("WAVE_V_END", "CORRECTION_END", false, 89, 111))) {
            boolean up = turn.kept() > turn.broken();
            double start = up ? 90 : 110;
            for (boolean breaks : List.of(true, false)) {
                Stub facts = flat(10, 100);
                facts.patterns.add(turn(facts, turn.start(), turn.bullish(), 2, 3, start));
                facts.candles.get(6).setClosePrice(breaks ? turn.broken() : turn.kept());
                var rule = rule(underWay("\"" + turn.wave() + "\"", 20).replace("BULLISH", turn.bullish() ? "BULLISH" : "BEARISH"));
                assertThat(matches(rule, facts)).as("%s, breaks: %s", turn, breaks)
                        .isEqualTo(breaks ? List.of(3, 4, 5) : List.of(3, 4, 5, 6, 7, 8, 9));
            }
        }
    }

    @Test
    void onlyTurnsOfTheSameCountEndAWave() {
        Stub facts = flat(20, 100);
        facts.patterns.add(turn(facts, "WAVE_II_END", true, 3, 5, 90));
        facts.patterns.add(turn(facts, "WAVE_III_END", false, 7, 8, 80));
        facts.patterns.add(turn(facts, "CORRECTION_END", true, 9, 10, 95));
        var rule = rule(underWay("\"WAVE_III_END\"", 20));
        assertThat(matches(rule, facts)).as("a bearish count and the end of an earlier cycle's correction say nothing about it").hasSize(15);

        facts.patterns.add(turn(facts, "WAVE_V_END", true, 11, 12, 140));
        assertThat(matches(rule, facts)).as("a later wave's end means it is over").containsExactly(5, 6, 7, 8, 9, 10, 11);

        Stub later = flat(20, 100);
        later.patterns.add(turn(later, "WAVE_II_END", true, 3, 5, 90));
        later.patterns.add(turn(later, "WAVE_II_END", true, 8, 10, 95));
        assertThat(CustomAlertEvaluator.evaluate(rule, later, 15).conditions().getFirst().facts()).as("the latest start counts")
                .containsEntry("anchorAt", later.at(8));
    }

    @Test
    void theClientsExampleFiresWhenTheDailyWaveFiveEndsInsideAWeeklyWaveThree() {
        Stub facts = daily(8, 100, 95, 100, 105, 110, 120, 125, 130);
        Stub weekly = facts.longer.get(TimeInterval.WEEKLY);
        weekly.patterns.add(turn(weekly, "WAVE_II_END", true, 1, 3, 94));
        weekly.patterns.add(turn(weekly, "WAVE_III_END", true, 6, 7, 131));
        facts.patterns.add(turn(facts, "WAVE_V_END", true, 6, 8, 108));
        facts.patterns.add(turn(facts, "WAVE_V_END", true, 25, 27, 121));
        String weeklyThree = wave("c1", "\"timeframe\":\"1wk\",\"patterns\":[\"WAVE_III_END\"],\"status\":\"UNDER_WAY\",\"window\":{\"mode\":\"ANY\",\"candles\":26}");
        String dailyFive = wave("c2", "\"patterns\":[\"WAVE_V_END\"],\"window\":{\"mode\":\"ANY\",\"candles\":3}");
        var rule = rule(weeklyThree, dailyFive);

        assertThat(matches(rule, facts)).as("the first daily wave V ended before the weekly wave III was known").containsExactly(27, 28, 29);
        var conditions = CustomAlertEvaluator.evaluate(rule, facts, 27).conditions();
        assertThat(conditions.getFirst().facts()).containsEntry("timeframe", "1wk").containsEntry("candle", epoch(MONDAY.plusWeeks(4)))
                .containsEntry("startType", "WAVE_II_END").containsEntry("candlesAgo", 3);
        assertThat(conditions.getLast().facts()).doesNotContainKeys("timeframe", "candle").containsEntry("candlesAgo", 0);

        assertThat(CustomAlertText.rule(rule, CATALOG)).isEqualTo("""
                All of these:
                - On weekly candles: Bullish Elliott Wave under way, started in the last 26 candles. Waves: wave III.
                - Bullish Elliott Wave signal detected in the last 3 candles. Patterns: Wave V end.""");
        assertThat(ServerMessages.translateLines(CustomAlertText.rule(rule, CATALOG), AppLanguage.PL.locale())).isEqualTo("""
                Wszystkie poniższe warunki:
                - Na świecach tygodniowych: Fala wzrostowego układu Elliotta w toku, rozpoczęta w ostatnich 26 świecach. Fale: fala III.
                - Sygnał wzrostowego układu fal Elliotta wykryty w ostatnich 3 świecach. Formacje: Koniec fali V.""");
    }

    // ------------------------------------------------------------------ the rule itself

    @Test
    void theCandleSizeIsWrittenBackAndFoundInTheStoredText() {
        var rule = rule(closeAbove("c1", 100, ",\"timeframe\":\"1wk\",\"window\":{\"mode\":\"ANY\",\"candles\":9}"),
                "{\"id\":\"c2\",\"kind\":\"VALUE\",\"subject\":{\"kind\":\"INDICATOR\",\"type\":\"RSI\",\"parameters\":{\"timeframe\":\"1mo\"}},"
                        + "\"operator\":\"BELOW\",\"compare\":{\"kind\":\"VALUE\",\"value\":30}}",
                "{\"id\":\"c3\",\"kind\":\"DIVERGENCE\",\"timeframe\":\"1mo\",\"negate\":true}",
                wave("c4", "\"timeframe\":\"1wk\",\"window\":{\"mode\":\"ANY\",\"candles\":30}"),
                wave("c5", "\"timeframe\":\"chart\",\"status\":\"ENDED\",\"window\":{\"mode\":\"ANY\",\"candles\":4}"));
        String stored = rule.toJson().toString();
        var again = CustomAlertDefinition.parse(JSON.readTree(stored), CATALOG, TimeInterval.DAILY);
        assertThat(again).isEqualTo(rule);
        assertThat(again.toJson().toString()).isEqualTo(stored);

        assertThat(rule.timeframes()).containsExactly(TimeInterval.WEEKLY, TimeInterval.MONTHLY);
        assertThat(rule.conditions().get(4).timeframe()).as("the alert's own candles").isNull();
        assertThat(((PatternCondition) rule.conditions().get(4)).status()).as("an ended wave keeps the form of rules saved before").isNull();
        assertThat(rule.operands()).extracting(Operand::type).containsExactly("RSI");
        assertThat(rule.operands(TimeInterval.WEEKLY)).extracting(Operand::field).containsExactly("CLOSE");
        assertThat(rule.operands(TimeInterval.MONTHLY)).extracting(Operand::type).containsExactly("RSI");
        assertThat(rule.patternLookbackCandles(TimeInterval.WEEKLY)).isEqualTo(30);
        assertThat(rule.patternLookbackCandles(null)).isEqualTo(4);
        assertThat(rule.lookbackCandles(TimeInterval.WEEKLY)).isGreaterThanOrEqualTo(30);
        assertThat(rule.usesElliott(TimeInterval.WEEKLY)).isTrue();
        assertThat(rule.usesElliott(TimeInterval.MONTHLY)).isFalse();

        assertThat(CustomAlertDefinition.readsCandles(stored, "1wk")).isTrue();
        assertThat(CustomAlertDefinition.readsCandles(stored, "1mo")).as("reversed conditions too").isTrue();
        String indicatorOnly = rule("{\"id\":\"c2\",\"kind\":\"VALUE\",\"subject\":{\"kind\":\"INDICATOR\",\"type\":\"RSI\",\"parameters\":"
                + "{\"timeframe\":\"1wk\"}},\"operator\":\"BELOW\",\"compare\":{\"kind\":\"VALUE\",\"value\":30}}").toJson().toString();
        assertThat(indicatorOnly).contains("\"timeframe\":\"1wk\"");
        assertThat(CustomAlertDefinition.readsCandles(indicatorOnly, "1wk")).as("an indicator's own timeframe is not the condition's").isFalse();
    }

    @Test
    void anIndicatorInsideAWeeklyConditionCanStillReadMonthlyCandles() {
        String rsi = "{\"id\":\"c1\",\"kind\":\"VALUE\",\"timeframe\":\"1wk\",\"subject\":{\"kind\":\"INDICATOR\",\"type\":\"RSI\",\"parameters\":"
                + "{\"timeframe\":\"%s\"}},\"operator\":\"BELOW\",\"compare\":{\"kind\":\"VALUE\",\"value\":30}}";
        assertThat(rule(rsi.formatted("1mo")).operands(TimeInterval.WEEKLY).getFirst().parameters()).containsEntry("timeframe", "1mo");
        assertThat(rule(rsi.formatted("1wk")).operands(TimeInterval.WEEKLY).getFirst().parameters()).as("weekly is already the condition's own")
                .containsEntry("timeframe", "chart");
    }

    @Test
    void ruleTextsNameTheCandles() {
        Map<String, String> texts = new LinkedHashMap<>();
        texts.put(closeAbove("c1", 100, ",\"timeframe\":\"1wk\""), "- On weekly candles: Close price is above 100");
        texts.put(closeAbove("c1", 100, ",\"timeframe\":\"1mo\",\"negate\":true,\"window\":{\"mode\":\"EVERY\",\"candles\":3}"),
                "- On monthly candles, not: Close price is above 100 on each of the last 3 candles");
        texts.put("{\"id\":\"c1\",\"kind\":\"DIVERGENCE\",\"timeframe\":\"1wk\",\"direction\":\"ANY\",\"confirm\":\"NONE\"}",
                "- On weekly candles: RSI (14) divergence, bullish or bearish. Kinds: regular. Lows or highs between 5 and 60 candles apart. "
                        + "First low at or below RSI 30, first high at or above RSI 70. Without confirmation.");
        texts.put(wave("c1", "\"timeframe\":\"1mo\",\"status\":\"UNDER_WAY\",\"minScore\":60,\"window\":{\"mode\":\"ANY\",\"candles\":12}")
                .replace("BULLISH", "ANY"), "- On monthly candles: Elliott Wave under way, started in the last 12 candles. Score at least 60.");
        texts.forEach((condition, text) -> {
            assertThat(CustomAlertText.rule(rule(condition), CATALOG)).isEqualTo(text);
            assertThat(ServerMessages.translateLines(text, AppLanguage.PL.locale())).startsWith("- Na świecach ")
                    .doesNotContain("candles").doesNotContain("under way").doesNotContain("divergence").doesNotContain("Close");
        });
    }

    @Test
    void rulesThatCannotWorkAreRefusedWithAnExplanationInBothLanguages() {
        String own = "The steps of a sequence read the alert's own candles.";
        String longer = "A condition can only read longer candles than the alert is checked on.";
        refused(() -> rule(closeAbove("c1", 100, ",\"timeframe\":\"4h\"")), "Choose weekly or monthly candles for the condition.");
        refused(() -> rule(TimeInterval.WEEKLY, closeAbove("c1", 100, ",\"timeframe\":\"1wk\"")), longer);
        refused(() -> rule(TimeInterval.MONTHLY, closeAbove("c1", 100, ",\"timeframe\":\"1wk\"")), longer);
        assertThat(rule(TimeInterval.WEEKLY, closeAbove("c1", 100, ",\"timeframe\":\"1mo\"")).timeframes()).containsExactly(TimeInterval.MONTHLY);
        refused(() -> rule("{\"id\":\"c1\",\"kind\":\"OUTLOOK\",\"timeframe\":\"1wk\",\"direction\":\"BUY\",\"strength\":\"MODERATE\"}"),
                "Outlook, insider and Congress conditions read the alert's own candles.");
        refused(() -> rule(underWay("\"WAVE_II_END\"", 5)), "Wave 2 can only be watched once it has ended.");
        refused(() -> sequence(closeAbove("c1", 100, ",\"timeframe\":\"1wk\"")), own);
        refused(() -> sequence(underWay("\"WAVE_III_END\"", 5)), "A wave under way can't be a step of a sequence.");
    }

    /** A refresh that keeps failing leaves old weeks behind: they decide nothing, met or reversed. */
    @Test
    void aWeekThatEndedLongAgoIsNotReadAsCurrent() {
        Stub facts = daily(8, 110, 110);
        assertThat(matches(rule(closeAbove("c1", 105, ",\"timeframe\":\"1wk\"")), facts))
                .as("weeks 2 to 5; the second week's candle is too old from week 6 on")
                .containsExactlyElementsOf(java.util.stream.IntStream.range(5, 25).boxed().toList());
        assertThat(matches(rule(closeAbove("c1", 200, ",\"negate\":true,\"timeframe\":\"1wk\"")), facts))
                .containsExactlyElementsOf(java.util.stream.IntStream.range(5, 25).boxed().toList());
        assertThat(CustomAlertEvaluator.outdated(epoch(LocalDate.of(2026, 3, 1)), TimeInterval.MONTHLY, epoch(LocalDate.of(2026, 6, 15)))).isFalse();
        assertThat(CustomAlertEvaluator.outdated(epoch(LocalDate.of(2026, 2, 1)), TimeInterval.MONTHLY, epoch(LocalDate.of(2026, 6, 15)))).isTrue();
    }

    private static void sequence(String first) {
        String step = first.substring(0, first.length() - 1) + ",\"step\":{\"candles\":1}}";
        String second = closeAbove("c2", 101, ",\"step\":{\"candles\":1,\"within\":3}");
        CustomAlertDefinition.parse(JSON.readTree("{\"version\":1,\"match\":\"ALL\",\"groups\":[{\"id\":\"g1\",\"match\":\"THEN\",\"span\":10,\"conditions\":["
                + step + "," + second + "]}]}"), CATALOG, TimeInterval.DAILY);
    }

    private static void refused(org.assertj.core.api.ThrowableAssert.ThrowingCallable rule, String message) {
        assertThatThrownBy(rule).isInstanceOf(UserInputException.class).hasMessage(message);
        assertThat(ServerMessages.translate(message, AppLanguage.PL.locale())).as(message).isNotEqualTo(message);
    }

    @Test
    void emailsSayWhichLongerCandleWasReadAndSinceWhenAWaveRuns() {
        String evidence = "{\"conditions\":[{\"id\":\"c1\",\"kind\":\"PATTERN\",\"passed\":true,\"facts\":{\"bullish\":true,\"type\":\"WAVE_III_END\","
                + "\"startType\":\"WAVE_II_END\",\"anchorAt\":" + epoch(LocalDate.of(2026, 10, 5)) + ",\"timeframe\":\"1wk\",\"candle\":"
                + epoch(LocalDate.of(2026, 12, 14)) + "}},{\"id\":\"c2\",\"kind\":\"VALUE\",\"passed\":true,\"facts\":{\"value\":1,\"timeframe\":\"1wk\","
                + "\"candle\":" + epoch(LocalDate.of(2026, 12, 14)) + "}},{\"id\":\"c3\",\"kind\":\"VALUE\",\"passed\":false,\"facts\":{\"value\":1,"
                + "\"timeframe\":\"1mo\",\"candle\":" + epoch(LocalDate.of(2026, 11, 1)) + "}}]}";
        Map<String, Object> event = Map.of("evidence", evidence);
        assertThat(CustomAlertEngine.longerCandleLines(event)).as("each candle once, and only of met conditions").containsExactly("Weekly candle read: 14 Dec 2026");
        assertThat(CustomAlertEngine.waveLines(event)).containsExactly("Bullish wave III under way since 5 Oct 2026");
        assertThat(CustomAlertEngine.waveLines(Map.of("evidence", "{}"))).isEmpty();
        var pl = AppLanguage.PL.locale();
        assertThat(ServerMessages.translateLines("Weekly candle read: 14 Dec 2026", pl)).isEqualTo("Odczytana świeca tygodniowa: 14 gru 2026");
        assertThat(ServerMessages.translateLines("Bullish wave III under way since 5 Oct 2026", pl))
                .isEqualTo("Układ wzrostowy, w toku: fala III (od 5 paź 2026)");
    }
}
