package org.example.stockwatch247.controller;

import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.AccountSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The trigger page with a trade: every kind of target renders, and a replayed trade says what was given at the time. */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false"})
@AutoConfigureMockMvc
@Transactional
class CustomAlertTradePageIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    private User account;

    @BeforeEach void account() {
        account = new User(); account.setEmail("trade-page-" + UUID.randomUUID() + "@example.com");
        account.setFirstName("Trade"); account.setLastName("Page"); account.setVerified(true);
        account.setPasswordHash("test-hash");
        users.saveAndFlush(account);
    }

    private MockHttpServletRequestBuilder signedIn(MockHttpServletRequestBuilder request) {
        return request.with(user(account.getEmail())).sessionAttr(AccountSession.SECURITY_VERSION, account.getSecurityVersion());
    }

    @Test
    void aTargetCappedByAResistanceRendersAndAReplaySaysWhatWasGivenAtTheTime() throws Exception {
        String symbol = "ZP" + UUID.randomUUID().toString().replace("-", "").substring(0, 5).toUpperCase();
        jdbc.update("insert into stock_assets (ticker_symbol, company_name, exchange, currency, instrument_type) values (?, ?, 'TEST', 'USD', 'EQUITY')",
                symbol, symbol + " Inc.");
        String plan = "{\"version\":1,\"side\":\"LONG\",\"stop\":{\"kind\":\"ATR\",\"multiple\":2.0},\"target\":{\"kind\":\"REWARD_RISK\",\"multiple\":2.0}}";
        long alert = jdbc.queryForObject("""
                insert into custom_alerts (user_id, name, description, intervals, definition, trigger_mode, quiet_candles, outcome_candles,
                                           email_enabled, active, exit_plan)
                values (?, 'Breakout', '', cast('{DAILY}' as varchar(16)[]), '{"version":1,"match":"ALL","groups":[]}', 'BECOMES_TRUE', 0, 10,
                        false, true, ?) returning id
                """, Long.class, account.getId(), plan);
        long event = jdbc.queryForObject("""
                insert into custom_alert_events (alert_id, stock_asset_id, interval, candle_timestamp, kind, close_price, revision,
                                                 rule_text, evidence, matched_conditions, total_conditions, outcome_candles, outcome_status)
                select ?, id, 'DAILY', 1788566400, 'TRIGGERED', 397.14, 1, 'rule', '{"conditions":[]}', 1, 1, 10, 'COMPLETE'
                from stock_assets where ticker_symbol = ? returning id
                """, Long.class, alert, symbol);
        // Entered at 392.40 with a stop at 375.09; 2 R would be 427.02, a nearer resistance makes the target 406.25.
        jdbc.update("""
                insert into custom_alert_trade_plans (event_id, plan_version, spec, side, horizon_candles, cost_bps, status, reason, atr,
                    planned_entry, planned_stop, planned_target, fill_timestamp, fill_open, entry_price, stop_price, target_price,
                    uncapped_target_price, reward_risk, risk_atr, risk_percent, qualified, qualification, exit_timestamp, exit_price,
                    candles_held, mark_price, mark_timestamp, horizon_close, return_percent, r_gross, r_net, origin, sent_spec, sent_entry,
                    sent_stop, sent_target)
                values (?, 'EXIT_PLAN_V1', ?, 'BUY', 10, 10, 'TARGET_REACHED', 'TARGET', 8.65, 397.14, 379.83, 406.25, 1788825600, 392.40,
                        392.40, 375.09, 406.25, 427.02, 0.80, 2.0, 4.4, false, 'BELOW_REWARD_RISK', 1788912000, 406.25, 2, 406.25,
                        1788912000, 405.0, 3.53, 0.80, 0.78, 'REPLAY', '{"version":1,"side":"LONG","stop":{"kind":"ATR","multiple":2.5}}',
                        397.14, 379.83, null)
                """, event, plan);

        String html = mvc.perform(signedIn(get("/custom-alerts/triggers/" + event))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("2.0 R would be 427.02; a nearer resistance makes the target 406.25, 0.80 R");
        assertThat(html).contains("Replayed").contains("Worked out after the fact with your current plan. The plan at the time gave a stop of 379.83.");
        assertThat(html.strip()).as("the whole page rendered").endsWith("</html>");
    }
}
