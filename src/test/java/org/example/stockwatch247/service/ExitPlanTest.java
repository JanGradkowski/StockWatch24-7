package org.example.stockwatch247.service;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExitPlanTest {
    private final ObjectMapper json = new ObjectMapper();

    private JsonNode node(String text) {
        return json.readTree(text);
    }

    private ExitPlan parse(String text) {
        return ExitPlan.parse(node(text));
    }

    @Test
    void noNodeMeansNoPlan() {
        assertThat(ExitPlan.parse(null)).isNull();
        assertThat(ExitPlan.parse(node("null"))).isNull();
        assertThat(ExitPlan.parse(node("{}").path("missing"))).isNull();
    }

    @Test
    void readsEveryStopAndTarget() {
        ExitPlan atr = parse("{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2},\"target\":{\"kind\":\"TIME\"}}");
        assertThat(atr).isEqualTo(new ExitPlan(ExitPlan.Side.LONG, new ExitPlan.AtrStop(2), new ExitPlan.TimeExit()));
        assertThat(parse("{\"side\":\"short\",\"stop\":{\"kind\":\"percent\",\"percent\":5.5},\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2.5}}"))
                .isEqualTo(new ExitPlan(ExitPlan.Side.SHORT, new ExitPlan.PercentStop(5.5), new ExitPlan.RewardRiskTarget(2.5)));
        assertThat(parse("{\"side\":\"LONG\",\"stop\":{\"kind\":\"STRUCTURE\",\"candles\":10}}"))
                .isEqualTo(new ExitPlan(ExitPlan.Side.LONG, new ExitPlan.StructureStop(10), new ExitPlan.TimeExit()));
    }

    @Test
    void theNormalizedTextRoundTripsAndIsTheSameForEqualPlans() {
        ExitPlan plan = parse("{\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2.004},\"stop\":{\"multiple\":1.5,\"kind\":\"ATR\"},\"side\":\"BUY\"}");
        assertThat(plan.text()).isEqualTo("{\"version\":1,\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":1.5},"
                + "\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2.0}}");
        assertThat(ExitPlan.parse(node(plan.text()))).isEqualTo(plan);
        assertThat(parse("{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":1.5},\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2}}").text())
                .isEqualTo(plan.text());
    }

    @Test
    void codesNameTheRules() {
        assertThat(new ExitPlan.AtrStop(2).code()).isEqualTo("ATR_2");
        assertThat(new ExitPlan.AtrStop(2.5).code()).isEqualTo("ATR_2.5");
        assertThat(new ExitPlan.PercentStop(5).code()).isEqualTo("PERCENT_5");
        assertThat(new ExitPlan.StructureStop(10).code()).isEqualTo("STRUCTURE_10");
        assertThat(new ExitPlan.RewardRiskTarget(2).code()).isEqualTo("RR_2");
        assertThat(new ExitPlan.TimeExit().code()).isEqualTo("TIME");
    }

    @Test
    void refusesWhatItCannotFollow() {
        refuses("{\"stop\":{\"kind\":\"ATR\",\"multiple\":2}}", "Choose whether the trade plan buys or sells short.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":6}}", "Choose a stop of 0.5 to 5 ATR.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":\"2\"}}", "Choose a stop of 0.5 to 5 ATR.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"PERCENT\",\"percent\":0.2}}", "Choose a stop of 0.5% to 30%.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"STRUCTURE\",\"candles\":1}}", "Choose 2 to 60 candles for the stop.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"STRUCTURE\",\"candles\":10.5}}", "Choose 2 to 60 candles for the stop.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2},\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":0.5}}",
                "Choose a reward/risk of 1 to 5.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"TRAILING\"}}", "The trade plan is incomplete.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2},\"target\":{\"kind\":\"MOON\"}}", "The trade plan is incomplete.");
        refuses("[1]", "The trade plan is incomplete.");
        refuses("{\"version\":2,\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2}}", "This alert was saved by a newer version of StockWatch.");
        refuses("{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2},\"note\":\"" + "x".repeat(1000) + "\"}", "The trade plan is incomplete.");
    }

    private void refuses(String text, String message) {
        assertThatThrownBy(() -> parse(text)).isInstanceOf(UserInputException.class).hasMessage(message);
    }
}
