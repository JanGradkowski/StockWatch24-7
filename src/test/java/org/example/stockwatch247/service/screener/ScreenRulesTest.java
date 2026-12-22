package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScreenRulesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ChartIndicatorCatalog CATALOG = new ChartIndicatorCatalog();

    static final String RSI_BELOW_30 = """
            {"id":"c1","kind":"VALUE","subject":{"kind":"INDICATOR","type":"RSI","parameters":{"period":14},"output":"value"},
             "operator":"BELOW","compare":{"kind":"VALUE","value":30}}""";

    static JsonNode rule(String... conditions) {
        return JSON.readTree("{\"version\":1,\"match\":\"ALL\",\"groups\":[{\"id\":\"g1\",\"match\":\"ALL\",\"conditions\":["
                + String.join(",", conditions) + "]}]}");
    }

    private static String indicator(String id, String type, String parameters) {
        return """
                {"id":"%s","kind":"VALUE","subject":{"kind":"INDICATOR","type":"%s","parameters":%s,"output":"value"},
                 "operator":"ABOVE","compare":{"kind":"VALUE","value":1}}""".formatted(id, type, parameters);
    }

    @Test
    void acceptsValueDivergencePatternAndOutlookConditions() {
        ScreenRules.ScreenRule rule = ScreenRules.parse(rule(RSI_BELOW_30,
                """
                {"id":"c2","kind":"PATTERN","negate":false,"family":"CANDLESTICK","direction":"BULLISH","patterns":[],
                 "window":{"mode":"ANY","candles":3}}""",
                """
                {"id":"c3","kind":"DIVERGENCE","swing":3,"minCandles":4,"maxCandles":30,"confirmWithin":5}""",
                """
                {"id":"c4","kind":"OUTLOOK","direction":"BUY","strength":"STRONG"}"""), CATALOG);

        assertThat(rule.families()).containsExactly("CANDLESTICK");
        assertThat(rule.usesPatterns()).isTrue();
        assertThat(rule.usesOutlook()).isTrue();
    }

    @Test
    void namesTheConditionsAScreenCannotRun() {
        String allTimeHigh = """
                {"id":"c2","kind":"VALUE","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"DOWN_FROM_HIGH","percent":20}""";
        String insiders = """
                {"id":"c3","kind":"INSIDER","transaction":"PURCHASE","days":30}""";

        String weekly = """
                {"id":"c4","kind":"VALUE","timeframe":"1wk","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE",
                 "compare":{"kind":"VALUE","value":10}}""";

        assertThatThrownBy(() -> ScreenRules.parse(rule(RSI_BELOW_30, allTimeHigh, insiders, weekly), CATALOG))
                .isInstanceOfSatisfying(ScreenRules.UnsupportedConditionsException.class,
                        unsupported -> assertThat(unsupported.conditionIds()).containsExactly("c2", "c3", "c4"));
    }

    @Test
    void aHighWithinSomeCandlesIsScreenable() {
        String withinYear = """
                {"id":"c1","kind":"VALUE","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"DOWN_FROM_HIGH","percent":20,
                 "candles":250}""";

        assertThat(ScreenRules.parse(rule(withinYear), CATALOG).usesPatterns()).isFalse();
    }

    @Test
    void equalRulesShareOneHashWhateverTheirIdsAndKeyOrder() {
        String reordered = """
                {"compare":{"value":30,"kind":"VALUE"},"operator":"BELOW","kind":"VALUE","id":"x9",
                 "subject":{"output":"value","parameters":{"period":14},"type":"RSI","kind":"INDICATOR"}}""";
        ScreenRules.ScreenRule first = ScreenRules.parse(rule(RSI_BELOW_30), CATALOG);
        ScreenRules.ScreenRule second = ScreenRules.parse(JSON.readTree(
                "{\"match\":\"ALL\",\"groups\":[{\"match\":\"ALL\",\"id\":\"other\",\"conditions\":[" + reordered + "]}]}"), CATALOG);
        ScreenRules.ScreenRule different = ScreenRules.parse(rule(RSI_BELOW_30.replace("30}", "25}")), CATALOG);

        assertThat(second.hash()).isEqualTo(first.hash());
        assertThat(second.canonicalJson()).isEqualTo(first.canonicalJson()).contains("\"id\":\"c1\"").contains("\"id\":\"g1\"");
        assertThat(different.hash()).isNotEqualTo(first.hash());
    }

    @Test
    void warmUpIsTheLongestPeriodAndThreeTimesItForSlowlySettlingIndicators() {
        assertThat(ScreenRules.parse(rule(indicator("c1", "SMA", "{\"period\":200}")), CATALOG).warmUpCandles()).isEqualTo(200);
        assertThat(ScreenRules.parse(rule(indicator("c1", "EMA", "{\"period\":200}")), CATALOG).warmUpCandles()).isEqualTo(600);
        // Defaults count too: RSI(14) settles over 42 candles.
        assertThat(ScreenRules.parse(rule(indicator("c1", "RSI", "{}")), CATALOG).warmUpCandles()).isEqualTo(42);
        // A weekly indicator counts weekly candles, not daily ones.
        assertThat(ScreenRules.parse(rule(indicator("c1", "SMA", "{\"period\":200,\"timeframe\":\"1wk\"}")), CATALOG)
                .warmUpCandles()).isLessThan(200);
    }
}
