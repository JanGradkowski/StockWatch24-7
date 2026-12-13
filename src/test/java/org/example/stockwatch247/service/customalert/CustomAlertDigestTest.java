package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.i18n.AppLanguage;
import org.example.stockwatch247.i18n.ServerMessages;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** One digest email per check: a stock that caught up on missed candles shows its latest trigger and the earlier dates. */
class CustomAlertDigestTest {
    private static Map<String, Object> event(String symbol, String company, LocalDate day, double close) {
        return event(symbol, company, day, close, TimeInterval.DAILY);
    }

    private static Map<String, Object> event(String symbol, String company, LocalDate day, double close, TimeInterval interval) {
        Map<String, Object> event = new java.util.HashMap<>();
        event.put("interval", interval.name());
        event.put("ticker_symbol", symbol);
        event.put("company_name", company);
        event.put("candle_timestamp", day.atStartOfDay(ZoneOffset.UTC).toEpochSecond());
        event.put("close_price", close);
        event.put("matched_conditions", 1);
        event.put("total_conditions", 1);
        event.put("rule_text", "- Close price is above 1");
        return event;
    }

    @Test
    void groupsTriggersByStockNewestFirst() {
        List<Map<String, Object>> events = new ArrayList<>();
        // As the digest query orders them: by stock, newest candle first.
        for (int day = 16; day >= 5; day--) events.add(event("INTC", "INTC", LocalDate.of(2026, 10, day), 90 + day));
        events.add(event("NVDA", "NVIDIA Corp.", LocalDate.of(2026, 10, 16), 214.13));
        String body = CustomAlertEngine.digestBody("Every close", events);

        assertThat(body).contains("Interval: Daily\n").contains("INTC\nCompleted candle: 16 Oct 2026\nClose: 106\n")
                .as("a company name that only repeats the symbol is left out").doesNotContain("INTC · INTC")
                .contains("Earlier triggers (11): 15 Oct 2026, 14 Oct 2026, 13 Oct 2026, 12 Oct 2026, 11 Oct 2026, "
                        + "10 Oct 2026, 9 Oct 2026, 8 Oct 2026, …\n")
                .contains("NVDA · NVIDIA Corp.\nCompleted candle: 16 Oct 2026\nClose: 214.13\nConditions met: 1 of 1\n\n")
                .doesNotContain("And ");
        assertThat(ServerMessages.translateLines(body, AppLanguage.PL.locale()))
                .contains("Wcześniejsze wyzwolenia (11): ").doesNotContain("Earlier triggers");
    }

    @Test
    void listsAtMostTwentyFiveStocks() {
        List<Map<String, Object>> events = new ArrayList<>();
        for (int stock = 0; stock < 30; stock++) events.add(event("S" + (100 + stock), null, LocalDate.of(2026, 10, 16), 10));
        String body = CustomAlertEngine.digestBody("Wide", events);
        assertThat(body).contains("S124\n").doesNotContain("S125\n").contains("And 5 more\n");
    }

    @Test
    void namesTheIntervalOfEachTriggerWhenAnAlertWatchesSeveral() {
        // As the digest query orders them: by stock, then daily before weekly.
        List<Map<String, Object>> events = List.of(
                event("NVDA", "NVIDIA Corp.", LocalDate.of(2026, 10, 16), 214.13, TimeInterval.DAILY),
                event("NVDA", "NVIDIA Corp.", LocalDate.of(2026, 10, 12), 210.5, TimeInterval.WEEKLY));
        String body = CustomAlertEngine.digestBody("Both", events);
        assertThat(body).contains("Intervals: Daily, Weekly\n")
                .contains("NVDA · NVIDIA Corp. · Daily\nCompleted candle: 16 Oct 2026\n")
                .contains("NVDA · NVIDIA Corp. · Weekly\nCompleted candle: 12 Oct 2026\n")
                .doesNotContain("Earlier triggers");
        assertThat(ServerMessages.translateLines(body, AppLanguage.PL.locale())).contains("Interwały: ").doesNotContain("Intervals:");
    }

    private static Map<String, Object> planned(Map<String, Object> event, String plan, String side, Double stop, Double target,
                                               String qualification) {
        event.put("plan", org.example.stockwatch247.service.ExitPlan.parse(new tools.jackson.databind.ObjectMapper().readTree(plan)));
        event.put("plan_side", side);
        event.put("plan_status", "AWAITING_FILL");
        event.put("plan_horizon", 10);
        event.put("planned_entry", event.get("close_price"));
        event.put("planned_stop", stop);
        event.put("planned_target", target);
        event.put("plan_qualified", "QUALIFIED".equals(qualification));
        event.put("plan_qualification", qualification);
        return event;
    }

    @Test
    void aTradePlanIsDescribedAsARuleWithItsLevelAtTheCloseAsAnExample() {
        var buy = planned(event("CSCO", "Cisco", LocalDate.of(2026, 11, 5), 95.72),
                "{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2}}", "BUY", 88.73, null, "QUALIFIED");
        String body = CustomAlertEngine.digestBody("Bounce", List.of(buy));
        assertThat(body).contains("Conditions met: 1 of 1\nTrade plan: buy at the next open\n"
                        + "Stop: 2 × ATR below the entry (88.73 if it opens at 95.72)\n"
                        + "Target: none, the trade closes at the close of candle 10 after the trigger\n"
                        + "Within the interval's risk limits.\n")
                .as("the trigger close is never called the entry").doesNotContain("Entry:");

        var capped = planned(event("CSCO", "Cisco", LocalDate.of(2026, 11, 5), 95.72),
                "{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2},\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2}}",
                "BUY", 88.73, 108.64, "BELOW_REWARD_RISK");
        capped.put("plan_uncapped", 109.7);
        capped.put("plan_reward_risk", 1.8455);
        assertThat(CustomAlertEngine.digestBody("Bounce", List.of(capped)))
                .contains("Target: 108.64, capped by a nearer resistance (1.85 R)\n")
                .contains("Projection only: the capped target is below the reward/risk you chose.\n");

        var shortPlan = planned(event("XYZ", "XYZ", LocalDate.of(2026, 11, 5), 50),
                "{\"side\":\"SHORT\",\"stop\":{\"kind\":\"STRUCTURE\",\"candles\":10},\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2}}",
                "SELL", 53.2, 43.6, "RISK_ATR");
        String shortBody = CustomAlertEngine.digestBody("Fade", List.of(shortPlan));
        assertThat(shortBody).contains("Trade plan: sell short at the next open\n")
                .contains("Stop: above the highest high of the last 10 candles (53.2)\n")
                .contains("Target: 2 R (43.6 if it opens at 50)\n")
                .contains("Projection only: the stop is further away than the interval's ATR limit.\n");

        // Every line reads in Polish.
        for (String text : List.of(body, CustomAlertEngine.digestBody("Bounce", List.of(capped)), shortBody)) {
            String polish = ServerMessages.translateLines(text, AppLanguage.PL.locale());
            assertThat(polish).doesNotContain("Trade plan:").doesNotContain("Stop:").doesNotContain("Target:")
                    .doesNotContain("Projection only").doesNotContain("Within the");
        }
        assertThat(ServerMessages.translateLines(body, AppLanguage.PL.locale()))
                .contains("Stop loss: 2 × ATR poniżej ceny wejścia (88,73, jeśli otwarcie wypadnie na 95,72)");
    }

    @Test
    void aTriggerWithoutAPossibleTradeSaysWhy() {
        var event = planned(event("NEW", "New listing", LocalDate.of(2026, 11, 5), 12),
                "{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2}}", "BUY", null, null, null);
        event.put("plan_status", "UNAVAILABLE");
        event.put("plan_reason", "NO_ATR_HISTORY");
        assertThat(CustomAlertEngine.digestBody("Bounce", List.of(event)))
                .contains("Trade plan: buy at the next open\nNo trade for this trigger: not enough history for the 14-candle ATR.\n")
                .doesNotContain("Stop:");
    }

    @Test
    void channelsGetThePlansSideAndFactsWithoutAnEntryField() {
        var buy = planned(event("CSCO", "Cisco", LocalDate.of(2026, 11, 5), 95.72),
                "{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2}}", "BUY", 88.73, null, "QUALIFIED");
        assertThat(CustomAlertEngine.direction(List.of(buy))).isEqualTo("BUY");
        assertThat(CustomAlertEngine.direction(List.of(buy, event("MSFT", "Microsoft", LocalDate.of(2026, 11, 5), 400))))
                .as("a trigger without a plan goes to every channel").isNull();
        var facts = CustomAlertEngine.planFacts(buy);
        assertThat(facts).containsEntry("planSide", "LONG").containsEntry("planStopRule", "ATR_2").containsEntry("planTargetRule", "TIME")
                .containsEntry("planStopAtClose", 88.73).containsEntry("entryReference", "NEXT_OPEN").containsEntry("horizonCandles", 10)
                .doesNotContainKeys("entry", "stop", "target");
    }

    private static long day(int year, int month, int day) {
        return LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    @Test
    void aDivergenceTriggerNamesBothLowsTheirRsiAndTheConfirmation() {
        Map<String, Object> event = event("AAPL", "Apple Inc.", LocalDate.of(2026, 4, 7), 50.3);
        event.put("evidence", "{\"conditions\":[{\"id\":\"c1\",\"kind\":\"DIVERGENCE\",\"passed\":true,\"applicable\":true,\"facts\":"
                + "{\"bullish\":true,\"type\":\"REGULAR\",\"first\":{\"at\":" + day(2026, 3, 3) + ",\"price\":50.0,\"rsi\":27.4381},"
                + "\"second\":{\"at\":" + day(2026, 4, 2) + ",\"price\":48.1,\"rsi\":34.94},\"at\":" + day(2026, 4, 7)
                + ",\"confirm\":\"TURN\",\"confirmedAt\":" + day(2026, 4, 7) + ",\"level\":49.2,\"candlesAgo\":0}},"
                + "{\"id\":\"c2\",\"kind\":\"DIVERGENCE\",\"passed\":true,\"applicable\":true,\"facts\":{\"negated\":true}}]}");
        assertThat(CustomAlertEngine.divergenceLines(event)).containsExactly("Bullish regular divergence",
                "Lows: 50 on 3 Mar 2026, then 48.1 on 2 Apr 2026", "RSI: 27.4, then 34.9", "Confirmed on 7 Apr 2026: close above 49.2");
        assertThat(CustomAlertEngine.digestBody("Divergences", List.of(event)))
                .contains("Close: 50.3\nConditions met: 1 of 1\nBullish regular divergence\nLows: 50 on 3 Mar 2026");

        Map<String, Object> bearish = event("MSFT", null, LocalDate.of(2026, 4, 2), 400);
        bearish.put("evidence", "{\"conditions\":[{\"kind\":\"DIVERGENCE\",\"passed\":true,\"facts\":{\"bullish\":false,"
                + "\"type\":\"HIDDEN\",\"first\":{\"at\":" + day(2026, 3, 3) + ",\"price\":410,\"rsi\":71.25},\"second\":{\"at\":"
                + day(2026, 4, 2) + ",\"price\":405.5,\"rsi\":76.0},\"confirm\":\"NONE\"}}]}");
        assertThat(CustomAlertEngine.divergenceLines(bearish)).containsExactly("Bearish hidden divergence",
                "Highs: 410 on 3 Mar 2026, then 405.5 on 2 Apr 2026", "RSI: 71.3, then 76");
        assertThat(CustomAlertEngine.divergenceLines(event("X", null, LocalDate.of(2026, 4, 2), 1))).isEmpty();
    }
}
