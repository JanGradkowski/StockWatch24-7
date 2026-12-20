package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.CorporateActionService;
import org.example.stockwatch247.service.ExitPlan;
import org.example.stockwatch247.service.ExitPlanPolicy;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.customalert.CustomAlertService.SaveCommand;
import org.example.stockwatch247.service.customalert.CustomAlertService.TargetCommand;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * A custom alert with a trade plan: each trigger is announced at its close, entered at the next open (or not, after a
 * gap), followed to the stop, target or the end of the follow-up window, and stored exactly as {@link ExitPlanPolicy}
 * computes it on the same candles.
 */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false"})
@Transactional
class CustomAlertTradePlanIntegrationTest {
    @Autowired private CustomAlertService alerts;
    @Autowired private CustomAlertEngine engine;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;
    @Autowired private CorporateActionService corporateActions;
    @Autowired private org.example.stockwatch247.service.AlertCheckJobStore jobs;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;

    private LocalDate nextDay = LocalDate.of(2026, 1, 5);
    private final List<Candle> written = new ArrayList<>();

    private static final String CLOSE_ABOVE_105 = """
            {"version":1,"match":"ALL","groups":[{"id":"g1","match":"ALL","conditions":[
              {"id":"c1","kind":"VALUE","subject":{"kind":"PRICE","field":"CLOSE"},"operator":"ABOVE",
               "compare":{"kind":"VALUE","value":105}}]}]}
            """;
    private static final String LONG_ATR_TIME = "{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2},\"target\":{\"kind\":\"TIME\"}}";

    private User user() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        long id = jdbc.queryForObject("""
                insert into users (email, password_hash, first_name, last_name, is_verified)
                values (?, 'test-hash', 'Trade', 'Plan', true) returning id
                """, Long.class, "trade-plan-" + suffix + "@example.com");
        return users.findById(id).orElseThrow();
    }

    private String stock() {
        // Eight hex digits: one test makes 50 stocks, and five digits (a million names) collided on CI.
        String symbol = "ZT" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        jdbc.update("insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type) values (?, ?, 'TEST', 'USD', 'EQUITY')",
                symbol, symbol + " Inc.");
        return symbol;
    }

    private long watchlist(User owner, String symbol) {
        long id = jdbc.queryForObject("insert into watchlists (user_id, name) values (?, 'Trades') returning id", Long.class, owner.getId());
        jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) select ?, id from stock_assets where ticker_symbol = ?", id, symbol);
        return id;
    }

    /** One weekday daily candle with its own open, high, low and close. */
    private void candle(String symbol, double open, double high, double low, double close) {
        while (nextDay.getDayOfWeek() == DayOfWeek.SATURDAY || nextDay.getDayOfWeek() == DayOfWeek.SUNDAY) nextDay = nextDay.plusDays(1);
        long time = nextDay.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
        jdbc.update("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, updated_at)
                values (?, '1d', ?, ?, ?, ?, ?, 1000000, current_timestamp)
                """, symbol, time, open, high, low, close);
        written.add(new Candle(symbol, "1d", time, open, high, low, close, 1_000_000L));
        nextDay = nextDay.plusDays(1);
    }

    /** 40 calm candles closing at their high of 100, so ATR(14) is 2 and nothing triggers "close above 105". */
    private void calm(String symbol) {
        for (int i = 0; i < 40; i++) candle(symbol, 99, 100, 98, 100);
    }

    private SaveCommand command(long list, String plan, int window) {
        JsonNode exitPlan = plan == null ? null : json.readTree(plan);
        return new SaveCommand("Breakout", "", List.of("DAILY"), json.readTree(CLOSE_ABOVE_105), "BECOMES_TRUE", 0, window, false,
                List.of(new TargetCommand(list, "ALL_MEMBERS", List.of())), false, true, null, exitPlan);
    }

    private Map<String, Object> plan(long alertId) {
        return jdbc.queryForMap("""
                select p.* from custom_alert_trade_plans p join custom_alert_events e on e.id = p.event_id
                where e.alert_id = ? order by e.id desc limit 1
                """, alertId);
    }

    private static double number(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).doubleValue();
    }

    @Test
    void aTriggerIsFollowedAsAPaperTradeToTheEndOfItsWindow() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        var alert = alerts.create(owner, command(watchlist(owner, symbol), LONG_ATR_TIME, 3));
        assertThat(alert.exitPlan().toString()).isEqualTo(ExitPlan.parse(json.readTree(LONG_ATR_TIME)).text());
        engine.establishBaselines();

        candle(symbol, 101, 106, 100.5, 106);
        assertThat(engine.evaluate(symbol, TimeInterval.DAILY, null).triggered()).isEqualTo(1);
        var announced = plan(alert.id());
        assertThat(announced.get("status")).isEqualTo("AWAITING_FILL");
        assertThat(announced.get("side")).isEqualTo("BUY");
        assertThat(announced.get("plan_version")).isEqualTo(ExitPlanPolicy.RULES);
        assertThat(announced.get("entry_price")).as("not entered before the next open").isNull();
        var expected = ExitPlanPolicy.levels(ExitPlan.parse(json.readTree(LONG_ATR_TIME)), written, written.size() - 1,
                TimeInterval.DAILY, 106).levels();
        assertThat(number(announced, "planned_entry")).isEqualTo(106.0);
        assertThat(number(announced, "planned_stop")).isEqualTo(expected.stop());
        assertThat(announced.get("planned_target")).isNull();
        assertThat(announced.get("qualification")).isEqualTo("QUALIFIED");

        candle(symbol, 106.5, 107.5, 105.5, 107);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        var entered = plan(alert.id());
        assertThat(entered.get("status")).isEqualTo("ACTIVE");
        assertThat(number(entered, "entry_price")).isEqualTo(106.5);
        assertThat(number(entered, "fill_open")).isEqualTo(106.5);
        assertThat(number(entered, "mark_price")).isEqualTo(107.0);

        candle(symbol, 107, 108, 106, 107.5);
        candle(symbol, 107.5, 109, 107, 108.5);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        var ended = plan(alert.id());
        var replay = ExitPlanPolicy.followThrough(ExitPlan.parse(json.readTree(LONG_ATR_TIME)), written, 40, TimeInterval.DAILY, 3, null);
        assertThat(ended.get("status")).isEqualTo("TIME_STOPPED");
        assertThat(ended.get("reason")).isEqualTo("TIME");
        assertThat(number(ended, "exit_price")).isEqualTo(108.5);
        assertThat(((Number) ended.get("candles_held")).intValue()).isEqualTo(3);
        assertThat(number(ended, "horizon_close")).isEqualTo(108.5);
        assertThat(number(ended, "r_net")).isCloseTo(replay.netR(ExitPlanPolicy.COST_BPS), within(1e-4));
        assertThat(number(ended, "return_percent")).isCloseTo((108.5 - 106.5) / 106.5 * 100, within(1e-4));
        // The trade ends on the candle the close-to-close outcome reads.
        var event = jdbc.queryForMap("select outcome_status, outcome_return from custom_alert_events where alert_id = ?", alert.id());
        assertThat(event.get("outcome_status")).isEqualTo("COMPLETE");
        assertThat(((Number) ended.get("exit_timestamp")).longValue()).isEqualTo(written.getLast().getTimestamp());

        // Checking again changes nothing.
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        assertThat(plan(alert.id())).isEqualTo(ended);
    }

    @Test
    void aGapThroughTheAnnouncedStopIsNotEntered() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        var alert = alerts.create(owner, command(watchlist(owner, symbol), LONG_ATR_TIME, 3));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        double stop = number(plan(alert.id()), "planned_stop");
        candle(symbol, stop - 1, stop - 0.5, stop - 2, stop - 1);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        var row = plan(alert.id());
        assertThat(row.get("status")).isEqualTo("NOT_FILLED");
        assertThat(row.get("reason")).isEqualTo("BEYOND_STOP");
        assertThat(row.get("entry_price")).isNull();
        assertThat(number(row, "fill_open")).isEqualTo(stop - 1);
        assertThat(row.get("r_net")).isNull();
    }

    @Test
    void aTriggerCaughtUpOnIsFilledAndFollowedInTheSameCheck() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        var alert = alerts.create(owner, command(watchlist(owner, symbol), "{\"side\":\"LONG\",\"stop\":{\"kind\":\"PERCENT\",\"percent\":2},"
                + "\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2}}", 5));
        engine.establishBaselines();
        // A missed check: the trigger, its entry and a target hit all arrive at once.
        candle(symbol, 101, 106, 100.5, 106);
        candle(symbol, 106, 107, 105.5, 106.8);
        candle(symbol, 107, 111, 106.9, 110.8);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        var row = plan(alert.id());
        assertThat(row.get("status")).isEqualTo("TARGET_REACHED");
        // Entry 106, stop 2% below at 103.88 (rounded down), target 2 R above.
        assertThat(number(row, "entry_price")).isEqualTo(106.0);
        assertThat(number(row, "stop_price")).isEqualTo(103.88);
        assertThat(number(row, "exit_price")).isCloseTo(106 + 2 * (106 - 103.88), within(1e-9));
        assertThat(number(row, "r_gross")).isCloseTo(2, within(1e-4));
    }

    @Test
    void aPlanEditIsAppliedToTheTriggersSoFarAndDoesNotStartTheRuleAgain() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        long list = watchlist(owner, symbol);
        var alert = alerts.create(owner, command(list, LONG_ATR_TIME, 3));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        var announced = plan(alert.id());
        String firstSpec = (String) announced.get("spec");
        assertThat(announced.get("origin")).isEqualTo("LIVE");
        int revision = jdbc.queryForObject("select revision from custom_alerts where id = ?", Integer.class, alert.id());

        String shortPlan = "{\"side\":\"SHORT\",\"stop\":{\"kind\":\"STRUCTURE\",\"candles\":5}}";
        alerts.update(owner, alert.id(), command(list, shortPlan, 3));
        assertThat(jdbc.queryForObject("select revision from custom_alerts where id = ?", Integer.class, alert.id())).isEqualTo(revision);
        assertThat(jdbc.queryForObject("select last_evaluated_timestamp is not null from custom_alert_states where alert_id = ?",
                Boolean.class, alert.id())).as("no new baseline").isTrue();
        var replayed = plan(alert.id());
        assertThat(replayed.get("spec")).isEqualTo(ExitPlan.parse(json.readTree(shortPlan)).text());
        assertThat(replayed.get("side")).isEqualTo("SELL");
        assertThat(replayed.get("origin")).isEqualTo("REPLAY");
        // What was announced at the trigger close under the first plan stays readable.
        assertThat(replayed.get("sent_spec")).isEqualTo(firstSpec);
        assertThat(replayed.get("sent_stop")).isEqualTo(announced.get("planned_stop"));
        assertThat(replayed.get("sent_entry")).isEqualTo(announced.get("planned_entry"));

        // An update that leaves the field out keeps the plan (and its trades); JSON null removes both.
        alerts.update(owner, alert.id(), new SaveCommand("Breakout", "", List.of("DAILY"), json.readTree(CLOSE_ABOVE_105), "BECOMES_TRUE",
                0, 3, false, null, false, true, null));
        assertThat(alerts.get(owner, alert.id()).plan()).isEqualTo(ExitPlan.parse(json.readTree(shortPlan)));
        assertThat(plan(alert.id()).get("updated_at")).isEqualTo(replayed.get("updated_at"));
        alerts.update(owner, alert.id(), command(list, "null", 3));
        assertThat(alerts.get(owner, alert.id()).plan()).isNull();
        assertThat(alerts.get(owner, alert.id()).exitPlan()).isNull();
        assertThat(trades(alert.id())).as("no plan, no trades").isZero();

        // A copy keeps the plan.
        alerts.update(owner, alert.id(), command(list, shortPlan, 3));
        assertThat(alerts.duplicate(owner, alert.id(), null).plan()).isEqualTo(ExitPlan.parse(json.readTree(shortPlan)));
    }

    private int trades(long alertId) {
        return jdbc.queryForObject("""
                select count(*) from custom_alert_trade_plans p join custom_alert_events e on e.id = p.event_id where e.alert_id = ?
                """, Integer.class, alertId);
    }

    @Test
    void aPlanSavedAfterTheTriggersIsWorkedOutOnThemAsALiveTradeWouldHaveGone() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        long list = watchlist(owner, symbol);
        var alert = alerts.create(owner, command(list, null, 3));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        int triggerIndex = written.size() - 1;
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        candle(symbol, 106.5, 107.5, 105.5, 107);
        candle(symbol, 107, 108, 106, 107.5);
        candle(symbol, 107.5, 109, 107, 108.5);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        assertThat(trades(alert.id())).as("no plan yet").isZero();
        var emails = jdbc.queryForList("select id, email_status, read_at from custom_alert_events where alert_id = ? order by id", alert.id());

        alerts.update(owner, alert.id(), command(list, LONG_ATR_TIME, 3));
        var row = plan(alert.id());
        var expected = ExitPlanPolicy.followThrough(ExitPlan.parse(json.readTree(LONG_ATR_TIME)), written, triggerIndex,
                TimeInterval.DAILY, 3, null);
        assertThat(row.get("origin")).isEqualTo("REPLAY");
        assertThat(row.get("sent_spec")).as("nothing was announced at the time").isNull();
        assertThat(row.get("status")).isEqualTo(expected.status().name());
        assertThat(number(row, "planned_stop")).isEqualTo(expected.announced().stop());
        assertThat(number(row, "entry_price")).isEqualTo(expected.entered().entry());
        assertThat(number(row, "stop_price")).isEqualTo(expected.entered().stop());
        assertThat(number(row, "exit_price")).isEqualTo(expected.resolution().exitPrice());
        assertThat(number(row, "r_net")).isCloseTo(expected.netR(ExitPlanPolicy.COST_BPS), within(1e-4));
        assertThat(row.get("qualified")).isEqualTo(expected.qualified());
        assertThat(jdbc.queryForList("select id, email_status, read_at from custom_alert_events where alert_id = ? order by id", alert.id()))
                .as("a replay notifies no one").isEqualTo(emails);

        // The headline counts it, and says it was worked out after the fact.
        var results = tradePlans.results(alert.id(), ExitPlan.parse(json.readTree(LONG_ATR_TIME)), 3);
        assertThat(results.counted()).isEqualTo(1);
        assertThat(results.replayed()).isEqualTo(1);
        assertThat(results.live()).isZero();
        assertThat(results.otherPlans()).isZero();

        // A longer follow-up window is worked out again.
        alerts.update(owner, alert.id(), command(list, LONG_ATR_TIME, 5));
        assertThat(((Number) plan(alert.id()).get("horizon_candles")).intValue()).isEqualTo(5);
        assertThat(plan(alert.id()).get("status")).as("the fifth candle is still to come").isEqualTo("ACTIVE");
    }

    @Test
    void goingBackToThePlanThatWasAnnouncedMakesTheTradeLiveAgain() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        long list = watchlist(owner, symbol);
        var alert = alerts.create(owner, command(list, LONG_ATR_TIME, 3));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        candle(symbol, 106.5, 107.5, 105.5, 107);
        candle(symbol, 107, 108, 106, 107.5);
        candle(symbol, 107.5, 109, 107, 108.5);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        var live = plan(alert.id());
        assertThat(live.get("status")).isEqualTo("TIME_STOPPED");

        alerts.update(owner, alert.id(), command(list, "{\"side\":\"LONG\",\"stop\":{\"kind\":\"PERCENT\",\"percent\":3},"
                + "\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":1}}", 3));
        assertThat(plan(alert.id()).get("origin")).isEqualTo("REPLAY");
        assertThat(plan(alert.id()).get("sent_stop")).isEqualTo(live.get("planned_stop"));

        alerts.update(owner, alert.id(), command(list, LONG_ATR_TIME, 3));
        var back = plan(alert.id());
        assertThat(back.get("origin")).isEqualTo("LIVE");
        assertThat(back.get("sent_spec")).isNull();
        for (String column : List.of("spec", "status", "reason", "planned_entry", "planned_stop", "entry_price", "stop_price",
                "exit_price", "exit_timestamp", "candles_held", "r_net", "qualified", "horizon_close")) {
            assertThat(back.get(column)).as(column).isEqualTo(live.get(column));
        }
    }

    @Test
    void aReplayedTradeStillOpenIsCarriedOnByTheChecks() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        long list = watchlist(owner, symbol);
        var alert = alerts.create(owner, command(list, null, 3));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        alerts.update(owner, alert.id(), command(list, LONG_ATR_TIME, 3));
        assertThat(plan(alert.id()).get("status")).as("the next open is still to come").isEqualTo("AWAITING_FILL");
        // The chart draws the stop given at the trigger close until the trade is entered.
        long eventId = jdbc.queryForObject("select id from custom_alert_events where alert_id = ?", Long.class, alert.id());
        var given = charts.chart(owner, eventId).trade();
        assertThat(given.planned()).isTrue();
        assertThat(given.replayed()).isTrue();
        assertThat(given.stop()).isEqualTo(number(plan(alert.id()), "planned_stop"));
        assertThat(given.target()).as("a time exit has no target").isNull();
        assertThat(given.from()).as("from the trigger candle, which is the latest").isEqualTo(given.to()).isEqualTo(written.getLast().getTimestamp());

        candle(symbol, 106.5, 107.5, 105.5, 107);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        var entered = plan(alert.id());
        assertThat(entered.get("status")).isEqualTo("ACTIVE");
        assertThat(number(entered, "entry_price")).isEqualTo(106.5);
        assertThat(entered.get("origin")).isEqualTo("REPLAY");
        var drawn = charts.chart(owner, eventId).trade();
        assertThat(drawn.planned()).isNull();
        assertThat(drawn.entry()).isEqualTo(106.5);
        assertThat(drawn.stop()).isEqualTo(number(entered, "stop_price"));
        assertThat(drawn.from()).isEqualTo(written.getLast().getTimestamp());
        assertThat(drawn.start()).as("the stop is drawn from the trigger candle").isEqualTo(given.start());
        assertThat(drawn.givenStop()).isEqualTo(given.stop());
    }

    @Autowired private CustomAlertTriggerChart charts;

    @Test
    void theChartDrawsBothTheStopAndTheTargetOfAPlanWithATarget() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        long list = watchlist(owner, symbol);
        var alert = alerts.create(owner, command(list, "{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2},"
                + "\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2}}", 3));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        candle(symbol, 106.5, 107.5, 105.5, 107);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        long eventId = jdbc.queryForObject("select id from custom_alert_events where alert_id = ?", Long.class, alert.id());
        var row = plan(alert.id());
        var drawn = charts.chart(owner, eventId).trade();
        assertThat(drawn.stop()).isEqualTo(number(row, "stop_price"));
        assertThat(drawn.target()).isNotNull().isEqualTo(number(row, "target_price"));
        assertThat(drawn.target()).isGreaterThan(drawn.entry()).as("a buy's target is above its entry");
        assertThat(drawn.stop()).isLessThan(drawn.entry());
        // Until the entry, the levels given at the trigger close.
        assertThat(drawn.givenStop()).isEqualTo(number(row, "planned_stop"));
        assertThat(drawn.givenTarget()).isEqualTo(number(row, "planned_target"));
        assertThat(drawn.start()).isLessThan(drawn.from());
    }

    @Test
    void savingAPlanOnAnAlertWithManyTriggersStaysQuick() {
        User owner = user();
        String first = stock();
        long list = watchlist(owner, first);
        var alert = alerts.create(owner, command(list, null, 10));
        // 50 stocks with 300 daily candles each, and 40 triggers on each: 2,000 triggers.
        List<String> symbols = new ArrayList<>();
        for (int s = 0; s < 50; s++) symbols.add(s == 0 ? first : stock());
        for (String symbol : symbols) {
            jdbc.update("""
                    insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume, updated_at)
                    select ?, '1d', ? + d * 86400, 100 + sin(d / 7.0) * 5, 102 + sin(d / 7.0) * 5, 98 + sin(d / 7.0) * 5,
                           100.5 + sin(d / 7.0) * 5, 1000000, current_timestamp from generate_series(0, 299) d
                    """, symbol, START);
            jdbc.update("""
                    insert into custom_alert_events (alert_id, stock_asset_id, interval, candle_timestamp, kind, close_price, revision,
                                                     rule_text, evidence, matched_conditions, total_conditions, outcome_candles, outcome_status)
                    select ?, s.id, 'DAILY', ? + d * 86400, 'TRIGGERED', 100, 1, 'rule', '{}', 1, 1, 10, 'COMPLETE'
                    from stock_assets s, generate_series(20, 254, 6) d where s.ticker_symbol = ? limit 40
                    """, alert.id(), START, symbol);
        }
        assertThat(jdbc.queryForObject("select count(*) from custom_alert_events where alert_id = ?", Integer.class, alert.id()))
                .isEqualTo(2_000);
        long started = System.nanoTime();
        alerts.update(owner, alert.id(), command(list, LONG_ATR_TIME, 10));
        long millis = (System.nanoTime() - started) / 1_000_000;
        assertThat(trades(alert.id())).isEqualTo(2_000);
        assertThat(millis).as("saving with 2,000 past triggers took %d ms", millis).isLessThan(5_000);
        System.out.println("REPLAYTIMING 2000 triggers, 50 stocks: " + millis + " ms");
    }

    @Test
    void theTriggerPageCanTellWhetherTheAlertHasAPlanNow() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        long list = watchlist(owner, symbol);
        var alert = alerts.create(owner, command(list, null, 3));
        assertThat(alerts.hasExitPlan(owner, alert.id())).isFalse();
        alerts.update(owner, alert.id(), command(list, LONG_ATR_TIME, 3));
        assertThat(alerts.hasExitPlan(owner, alert.id())).isTrue();
        assertThat(alerts.hasExitPlan(user(), alert.id())).as("another user's alert").isFalse();
    }

    @Test
    void anInvalidPlanIsRefusedOnSave() {
        User owner = user();
        String symbol = stock();
        assertThatThrownBy(() -> alerts.create(owner, command(watchlist(owner, symbol),
                "{\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":9}}", 3)))
                .isInstanceOf(UserInputException.class).hasMessage("Choose a stop of 0.5 to 5 ATR.");
    }

    @Test
    void aSplitRescalesTheTriggerCloseAndItsPlanButNotItsResults() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        var alert = alerts.create(owner, command(watchlist(owner, symbol), LONG_ATR_TIME, 5));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        candle(symbol, 106.5, 107.5, 105.5, 107);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        var before = plan(alert.id());
        long cutoff = written.getLast().getTimestamp();

        corporateActions.apply(symbol, "1d", new CorporateActionService.SplitAdjustment(cutoff, 2, 2, 1));
        // The test is one transaction: candles read before the split are still cached as entities.
        entityManager.flush();
        entityManager.clear();
        var after = plan(alert.id());
        assertThat(number(after, "planned_entry")).isEqualTo(53.0);
        assertThat(number(after, "entry_price")).isEqualTo(53.25);
        assertThat(number(after, "stop_price")).isCloseTo(number(before, "stop_price") / 2, within(1e-9));
        assertThat(number(after, "atr")).isCloseTo(number(before, "atr") / 2, within(1e-9));
        assertThat(number(after, "r_net")).isEqualTo(number(before, "r_net"));
        assertThat(number(after, "risk_percent")).isEqualTo(number(before, "risk_percent"));
        assertThat(jdbc.queryForObject("select close_price from custom_alert_events where alert_id = ?", Double.class, alert.id()))
                .isEqualTo(53.0);

        // The next check measures both from the new basis: no false 50% drop.
        candle(symbol, 53.5, 54, 53, 53.8);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        assertThat(number(plan(alert.id()), "r_net")).isGreaterThan(0);
        var returns = jdbc.queryForObject("select forward_returns from custom_alert_events where alert_id = ?", String.class, alert.id());
        assertThat(json.readTree(returns).path("1").asDouble()).isCloseTo((107 - 106) / 106.0 * 100, within(0.01));
    }

    @Test
    void openTradesKeepTheirStockScheduledAndKeepGoingWhileTheAlertIsPaused() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        var alert = alerts.create(owner, command(watchlist(owner, symbol), LONG_ATR_TIME, 3));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        alerts.setActive(owner, alert.id(), false);
        // Even with the close-to-close measurement done, an open trade keeps the stock in the scheduled check.
        jdbc.update("update custom_alert_events set outcome_status = 'COMPLETE' where alert_id = ?", alert.id());
        java.time.Instant run = java.time.Instant.parse("2099-01-02T23:00:00Z");
        jobs.enqueueScheduledRun(TimeInterval.DAILY, run);
        assertThat(jdbc.queryForList("select symbol from alert_check_jobs where scheduled_for = ?", String.class,
                java.sql.Timestamp.from(run))).contains(symbol);

        candle(symbol, 106.5, 107.5, 105.5, 107);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        assertThat(plan(alert.id()).get("status")).isEqualTo("ACTIVE");
    }

    @Test
    void alertsWithoutAPlanRecordNoTrades() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        var alert = alerts.create(owner, command(watchlist(owner, symbol), null, 3));
        assertThat(alert.exitPlan()).isNull();
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        assertThat(engine.evaluate(symbol, TimeInterval.DAILY, null).triggered()).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select count(*) from custom_alert_trade_plans p join custom_alert_events e on e.id = p.event_id where e.alert_id = ?
                """, Integer.class, alert.id())).isZero();
    }

    @Autowired private CustomAlertTradePlans tradePlans;
    @Autowired private org.example.stockwatch247.service.AlertRuleService archive;

    private static final long DAY = 86_400L;
    private static final long START = 1_767_225_600L;

    /** A trigger of {@code alertId} for {@code symbol} on day {@code day}, recorded directly. */
    private long event(long alertId, String symbol, int day, String kind) {
        return jdbc.queryForObject("""
                insert into custom_alert_events (alert_id, stock_asset_id, interval, candle_timestamp, kind, close_price, revision,
                                                 rule_text, evidence, matched_conditions, total_conditions, outcome_candles, outcome_status)
                select ?, id, 'DAILY', ?, ?, 100, 1, 'rule', '{}', 1, 1, 3, 'COMPLETE' from stock_assets where ticker_symbol = ?
                returning id
                """, Long.class, alertId, START + day * DAY, kind, symbol);
    }

    /** An ended long trade entered at 100 with a stop at 98 (risk 2), filled the day after its trigger. */
    private void ended(long eventId, String spec, int day, int exitDay, String status, boolean qualified, double exit) {
        double rNet = ExitPlanPolicy.netR(ExitPlan.Side.LONG, 100, exit, 2, 10);
        jdbc.update("""
                insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status, reason,
                    planned_entry, planned_stop, fill_timestamp, fill_open, entry_price, stop_price, qualified, qualification,
                    exit_timestamp, exit_price, candles_held, horizon_close, return_percent, r_gross, r_net)
                values (?, 'EXIT_PLAN_V1', ?, 'BUY', 3, 10, ?, 'TIME', 100, 98, ?, 100, 100, 98, ?, ?, ?, ?, 3, 101, ?, ?, ?)
                """, eventId, spec, status, START + (day + 1) * DAY, qualified, qualified ? "QUALIFIED" : "RISK_ATR",
                START + exitDay * DAY, exit, (exit - 100), (exit - 100) / 2, rNet);
    }

    @Test
    void theHeadlineCountsQualifiedEndedTradesOnePositionPerStockAndCountsTheRestApart() {
        User owner = user();
        String first = stock();
        String second = stock();
        long list = watchlist(owner, first);
        jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) select ?, id from stock_assets where ticker_symbol = ?", list, second);
        var alert = alerts.create(owner, command(list, LONG_ATR_TIME, 3));
        ExitPlan plan = alert.plan();
        String spec = plan.text();

        ended(event(alert.id(), first, 1, "TRIGGERED"), spec, 1, 4, "TIME_STOPPED", true, 102);
        // Entered while the first trade of the same stock was still running: not counted in the headline.
        ended(event(alert.id(), first, 2, "TRIGGERED"), spec, 2, 5, "TIME_STOPPED", true, 104);
        ended(event(alert.id(), first, 6, "TRIGGERED"), spec, 6, 7, "STOPPED", true, 98);
        ended(event(alert.id(), second, 1, "MATCHED_ON_APPLY"), spec, 1, 4, "TIME_STOPPED", true, 110);
        ended(event(alert.id(), second, 5, "TRIGGERED"), spec, 5, 8, "TIME_STOPPED", false, 90);
        ended(event(alert.id(), second, 9, "TRIGGERED"), "{\"version\":1,\"side\":\"LONG\",\"stop\":{\"kind\":\"PERCENT\",\"percent\":5.0},"
                + "\"target\":{\"kind\":\"TIME\"}}", 9, 12, "TIME_STOPPED", true, 120);
        long notEntered = event(alert.id(), second, 13, "TRIGGERED");
        jdbc.update("""
                insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status, reason,
                    planned_entry, planned_stop, qualified, qualification, fill_timestamp, fill_open)
                values (?, 'EXIT_PLAN_V1', ?, 'BUY', 3, 10, 'NOT_FILLED', 'BEYOND_STOP', 100, 98, true, 'QUALIFIED', ?, 97)
                """, notEntered, spec, START + 14 * DAY);

        var results = tradePlans.results(alert.id(), plan, 3);
        assertThat(results.counted()).isEqualTo(2);
        assertThat(results.overlapped()).isEqualTo(1);
        assertThat(results.atSave()).isEqualTo(1);
        assertThat(results.projections()).isEqualTo(1);
        assertThat(results.notEntered()).isEqualTo(1);
        assertThat(results.otherPlans()).isEqualTo(1);
        assertThat(results.stops()).isEqualTo(1);
        assertThat(results.timeExits()).isEqualTo(1);
        assertThat(results.showMean()).as("no average below 10 trades").isFalse();
        assertThat(results.apart()).extracting(CustomAlertTradePlans.Part::key).containsExactly("customAlerts.kpi.apart.overlapped",
                "customAlerts.kpi.apart.atSave", "customAlerts.kpi.apart.projectionsNoMean", "customAlerts.kpi.apart.notEntered",
                "customAlerts.kpi.apart.other");

        // Ten more stocks' trades: now the mean shows, with "held to the time limit" next to it.
        for (int stock = 0; stock < 10; stock++) {
            String symbol = stock();
            jdbc.update("insert into watchlist_members (watchlist_id, stock_asset_id) select ?, id from stock_assets where ticker_symbol = ?", list, symbol);
            ended(event(alert.id(), symbol, 1, "TRIGGERED"), spec, 1, 4, "TIME_STOPPED", true, 101);
        }
        results = tradePlans.results(alert.id(), plan, 3);
        assertThat(results.counted()).isEqualTo(12);
        assertThat(results.showMean()).isTrue();
        assertThat(results.few()).isTrue();
        double expected = (ExitPlanPolicy.netR(ExitPlan.Side.LONG, 100, 102, 2, 10) + ExitPlanPolicy.netR(ExitPlan.Side.LONG, 100, 98, 2, 10)
                + 10 * ExitPlanPolicy.netR(ExitPlan.Side.LONG, 100, 101, 2, 10)) / 12;
        assertThat(results.meanNetR()).isCloseTo(expected, within(0.005));
        assertThat(results.holdNetR()).isCloseTo(ExitPlanPolicy.netR(ExitPlan.Side.LONG, 100, 101, 2, 10), within(0.005));
        assertThat(results.holdCount()).isEqualTo(12);
    }

    @Test
    void theArchiveShowsATradesReturnAndKeepsItRunningWhileTheTradeIs() {
        User owner = user();
        String symbol = stock();
        long list = watchlist(owner, symbol);
        var alert = alerts.create(owner, command(list, LONG_ATR_TIME, 3));
        String spec = alert.plan().text();
        long endedEvent = event(alert.id(), symbol, 1, "TRIGGERED");
        ended(endedEvent, spec, 1, 4, "TIME_STOPPED", true, 103);
        long notEntered = event(alert.id(), symbol, 6, "TRIGGERED");
        jdbc.update("""
                insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status, reason,
                    planned_entry, planned_stop, qualified, qualification, fill_timestamp, fill_open)
                values (?, 'EXIT_PLAN_V1', ?, 'BUY', 3, 10, 'NOT_FILLED', 'BEYOND_STOP', 100, 98, true, 'QUALIFIED', ?, 97)
                """, notEntered, spec, START + 7 * DAY);
        long waiting = event(alert.id(), symbol, 10, "TRIGGERED");
        jdbc.update("""
                insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status,
                    planned_entry, planned_stop, qualified, qualification)
                values (?, 'EXIT_PLAN_V1', ?, 'BUY', 3, 10, 'AWAITING_FILL', 100, 98, true, 'QUALIFIED')
                """, waiting, spec);

        var page = archive.getSignalArchive(owner, "date", "desc", 0, new org.example.stockwatch247.service.SignalArchiveFilter(
                "all", "", null, java.util.Set.of(), alert.id()));
        Map<Long, org.example.stockwatch247.service.SignalArchiveQuery.AlertTrigger> rows = new java.util.HashMap<>();
        page.signals().forEach(entry -> rows.put(entry.trigger().id(), entry.trigger()));
        assertThat(rows.get(endedEvent).outcomeReturn()).isCloseTo(3.0, within(1e-6));
        assertThat(rows.get(endedEvent).open()).isFalse();
        assertThat(rows.get(endedEvent).trade().rNet()).isCloseTo(ExitPlanPolicy.netR(ExitPlan.Side.LONG, 100, 103, 2, 10), within(1e-6));
        assertThat(rows.get(notEntered).outcomeReturn()).isEqualTo(0.0);
        assertThat(rows.get(notEntered).trade().entered()).isFalse();
        assertThat(rows.get(waiting).outcomeReturn()).as("pending until the next open").isNull();
        assertThat(rows.get(waiting).open()).isTrue();

        var active = archive.getSignalArchive(owner, "date", "desc", 0, new org.example.stockwatch247.service.SignalArchiveFilter(
                "active", "", null, java.util.Set.of(), alert.id()));
        assertThat(active.signals()).extracting(entry -> entry.trigger().id()).containsExactly(waiting);
    }
}
