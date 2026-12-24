package org.example.stockwatch247.service.results;

import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.customalert.CustomAlertTradePlans;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** The results page's custom alerts: the same triggers as each alert's own page, measured in percent. */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "email-outbox.worker-enabled=false",
        "watchlists.imports.worker-enabled=false"})
@Transactional
class CustomAlertResultsIntegrationTest {
    private static final long DAY = 86_400L;
    private static final long START = 1_704_067_200L; // 1 January 2024
    private static final String TO_TARGET = "{\"version\":1,\"side\":\"LONG\",\"stop\":{\"kind\":\"PERCENT\",\"percent\":5},\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2}}";
    private static final String SHORT_TO_TIME = "{\"version\":1,\"side\":\"SHORT\",\"stop\":{\"kind\":\"PERCENT\",\"percent\":5},\"target\":{\"kind\":\"TIME\"}}";

    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired CustomAlertTradePlans plans;
    @Autowired CustomAlertResults results;

    private User owner;

    @BeforeEach
    void anAccount() { owner = account(); }

    @Test
    void anAlertWithAPlanCountsTheTradesItsOwnPageCountsPlusItsProjections() {
        long alert = alert(owner, "Breakout", TO_TARGET, 5);
        long first = stock();
        long second = stock();
        trade(trigger(alert, first, 1, "TRIGGERED", null), TO_TARGET, 5, 1, 4, "TARGET_REACHED", true, 10, "LIVE");
        // Entered while the first trade of the same stock was still running, so neither page counts it.
        trade(trigger(alert, first, 2, "TRIGGERED", null), TO_TARGET, 5, 2, 5, "TARGET_REACHED", true, 9, "LIVE");
        trade(trigger(alert, first, 6, "TRIGGERED", null), TO_TARGET, 5, 6, 7, "STOPPED", true, -5, "REPLAY");
        trade(trigger(alert, second, 1, "TRIGGERED", null), TO_TARGET, 5, 1, 6, "TIME_STOPPED", false, 1, "LIVE");
        trade(trigger(alert, second, 8, "MATCHED_ON_APPLY", null), TO_TARGET, 5, 8, 9, "TARGET_REACHED", true, 10, "LIVE");
        trade(trigger(alert, second, 12, "TRIGGERED", null), TO_TARGET, 9, 12, 13, "TARGET_REACHED", true, 10, "LIVE"); // Another window.
        jdbc.update("update custom_alert_events set deleted_at = current_timestamp where id = ?",
                trade(trigger(alert, second, 20, "TRIGGERED", null), TO_TARGET, 5, 20, 21, "TARGET_REACHED", true, 10, "LIVE"));

        CustomAlertResults.Row row = only(SignalResultsFilter.NONE);
        assertThat(row.name()).isEqualTo("Breakout");
        assertThat(row.buy()).isTrue();
        assertThat(row.hasTarget()).isTrue();
        SignalTally trades = row.trades();
        assertThat(new int[]{trades.finished(), trades.target(), trades.stopped(), trades.time(), trades.qualified(), row.replayed()})
                .containsExactly(3, 1, 1, 1, 2, 1);
        assertThat(row.average()).isCloseTo((10 - 5 + 1) / 3.0, within(1e-9));
        assertThat(row.median()).isEqualTo(1);
        assertThat(row.enough()).isFalse();

        var own = plans.results(alert, plans.plan(TO_TARGET), 5);
        assertThat(trades.qualified()).as("the alert's own page counts the same trades").isEqualTo(own.counted());
        assertThat(trades.projections()).isEqualTo(own.projections());
        assertThat(own.overlapped()).isEqualTo(1);

        // A date filter does not bring the overlapping trade back; plan and side filters choose among the counted ones.
        assertThat(only(filter(null, null, "2024-01-03", null)).results()).isEqualTo(1);
        assertThat(only(filter(null, "projection", null, null)).trades().time()).isEqualTo(1);
        assertThat(only(filter("buy", "qualified", null, "2024-01-02")).trades().target()).isEqualTo(1);
        assertThat(results.report(owner.getId(), filter("sell", null, null, null)).any()).isFalse();
    }

    @Test
    void anAlertWithoutAPlanShowsHowThePriceMovedAndHasNoSide() {
        long alert = alert(owner, "RSI below 30", null, 10);
        double[] changes = {4, -2, 0, 7};
        for (int i = 0; i < changes.length; i++) trigger(alert, stock(), i, i == 0 ? "MATCHED_ON_APPLY" : "TRIGGERED", changes[i]);
        trigger(alert, stock(), 9, "TRIGGERED", null); // Its window has not ended.

        CustomAlertResults.Row row = only(SignalResultsFilter.NONE);
        assertThat(row.trades()).isNull();
        assertThat(row.moves()).isEqualTo(new CustomAlertResults.Moves(4, 2, 1, 2.25, 2.0));
        assertThat(row.window()).isEqualTo(10);
        assertThat(results.report(owner.getId(), filter("buy", null, null, null)).any()).isFalse();
        assertThat(results.report(owner.getId(), filter(null, "projection", null, null)).any()).isFalse();
    }

    @Test
    void alertsWithMostResultsComeFirstAndThoseWithoutAreOnlyCounted() {
        long few = alert(owner, "Few", SHORT_TO_TIME, 3);
        trade(trigger(few, stock(), 1, "TRIGGERED", null), SHORT_TO_TIME, 3, 1, 3, "TIME_STOPPED", true, 2, "LIVE");
        long many = alert(owner, "Many", null, 3);
        for (int i = 0; i < 12; i++) trigger(many, stock(), i, "TRIGGERED", 1.0);
        alert(owner, "Nothing yet", TO_TARGET, 3);
        trigger(alert(account(), "Somebody else's", null, 3), stock(), 1, "TRIGGERED", 50.0);

        CustomAlertResults.Report report = results.report(owner.getId(), SignalResultsFilter.NONE);
        assertThat(report.rows()).extracting(CustomAlertResults.Row::name).containsExactly("Many", "Few");
        assertThat(report.waiting()).isEqualTo(1);
        assertThat(report.rows().getFirst().enough()).isTrue();
        assertThat(report.rows().getLast()).matches(row -> !row.buy() && !row.hasTarget());
    }

    private CustomAlertResults.Row only(SignalResultsFilter filter) {
        CustomAlertResults.Report report = results.report(owner.getId(), filter);
        assertThat(report.rows()).hasSize(1);
        return report.rows().getFirst();
    }

    private static SignalResultsFilter filter(String side, String plan, String from, String to) {
        return SignalResultsFilter.of(null, null, side, plan, from, to, null, null);
    }

    private User account() {
        User user = new User();
        user.setEmail("alert-results-" + UUID.randomUUID() + "@example.com");
        user.setFirstName("Alert");
        user.setLastName("Results");
        user.setPasswordHash("test-only");
        user.setVerified(true);
        return users.saveAndFlush(user);
    }

    private long stock() {
        return jdbc.queryForObject("insert into stock_assets (ticker_symbol, company_name, exchange) values (?, 'Alert results fixture', 'NASDAQ') returning id",
                Long.class, "AR" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
    }

    private long alert(User user, String name, String plan, int window) {
        return jdbc.queryForObject("""
                insert into custom_alerts (user_id, name, intervals, definition, outcome_candles, exit_plan)
                values (?, ?, '{DAILY}', '{}', ?, ?) returning id
                """, Long.class, user.getId(), name, window, plan == null ? null : plans.plan(plan).text());
    }

    private long trigger(long alert, long stock, int day, String kind, Double change) {
        return jdbc.queryForObject("""
                insert into custom_alert_events (alert_id, stock_asset_id, interval, candle_timestamp, kind, close_price, revision, rule_text,
                                                 evidence, matched_conditions, total_conditions, outcome_candles, outcome_return, outcome_status)
                values (?, ?, 'DAILY', ?, ?, 100, 1, 'rule', '{}', 1, 1, 10, ?, ?) returning id
                """, Long.class, alert, stock, START + day * DAY, kind, change, change == null ? "PENDING" : "COMPLETE");
    }

    /** A trade entered at 100 the day after its trigger; returns the trigger. */
    private long trade(long event, String plan, int window, int day, int exitDay, String status, boolean qualified, double percent, String origin) {
        jdbc.update("""
                insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status, planned_entry,
                    planned_stop, fill_timestamp, fill_open, entry_price, stop_price, qualified, qualification, exit_timestamp, exit_price,
                    candles_held, return_percent, r_gross, r_net, origin)
                values (?, 'EXIT_PLAN_V1', ?, 'BUY', ?, 10, ?, 100, 95, ?, 100, 100, 95, ?, ?, ?, ?, 2, ?, ?, ?, ?)
                """, event, plans.plan(plan).text(), window, status, START + (day + 1) * DAY, qualified, qualified ? "QUALIFIED" : "RISK_ATR",
                START + exitDay * DAY, 100 + percent, percent, percent / 5, percent / 5, origin);
        return event;
    }
}
