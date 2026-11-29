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
        String symbol = "ZT" + UUID.randomUUID().toString().replace("-", "").substring(0, 5).toUpperCase();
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
    void aPlanEditAppliesToNewTriggersOnlyAndDoesNotStartTheRuleAgain() {
        User owner = user();
        String symbol = stock();
        calm(symbol);
        long list = watchlist(owner, symbol);
        var alert = alerts.create(owner, command(list, LONG_ATR_TIME, 3));
        engine.establishBaselines();
        candle(symbol, 101, 106, 100.5, 106);
        engine.evaluate(symbol, TimeInterval.DAILY, null);
        String firstSpec = (String) plan(alert.id()).get("spec");
        int revision = jdbc.queryForObject("select revision from custom_alerts where id = ?", Integer.class, alert.id());

        String shortPlan = "{\"side\":\"SHORT\",\"stop\":{\"kind\":\"STRUCTURE\",\"candles\":5}}";
        alerts.update(owner, alert.id(), command(list, shortPlan, 3));
        assertThat(jdbc.queryForObject("select revision from custom_alerts where id = ?", Integer.class, alert.id())).isEqualTo(revision);
        assertThat(jdbc.queryForObject("select last_evaluated_timestamp is not null from custom_alert_states where alert_id = ?",
                Boolean.class, alert.id())).as("no new baseline").isTrue();
        assertThat(plan(alert.id()).get("spec")).isEqualTo(firstSpec);

        // An update that leaves the field out keeps the plan; JSON null removes it.
        alerts.update(owner, alert.id(), new SaveCommand("Breakout", "", List.of("DAILY"), json.readTree(CLOSE_ABOVE_105), "BECOMES_TRUE",
                0, 3, false, null, false, true, null));
        assertThat(alerts.get(owner, alert.id()).plan()).isEqualTo(ExitPlan.parse(json.readTree(shortPlan)));
        alerts.update(owner, alert.id(), command(list, "null", 3));
        assertThat(alerts.get(owner, alert.id()).plan()).isNull();
        assertThat(alerts.get(owner, alert.id()).exitPlan()).isNull();

        // A copy keeps the plan.
        alerts.update(owner, alert.id(), command(list, shortPlan, 3));
        assertThat(alerts.duplicate(owner, alert.id(), null).plan()).isEqualTo(ExitPlan.parse(json.readTree(shortPlan)));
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
}
