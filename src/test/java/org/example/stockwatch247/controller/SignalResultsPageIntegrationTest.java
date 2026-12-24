package org.example.stockwatch247.controller;

import org.example.stockwatch247.model.AlertEvent;
import org.example.stockwatch247.model.AlertRule;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.SignalLifecycleStatus;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.repository.AlertEventRepository;
import org.example.stockwatch247.repository.AlertRuleRepository;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.AccountSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The signal results page: every state renders in both languages, filters stay in the links, and a row leads to its signals. */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false"})
@AutoConfigureMockMvc
@Transactional
class SignalResultsPageIntegrationTest {
    private static final long DAY = 86_400L;
    private static final long START = 1_704_067_200L; // 1 January 2024

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired StockAssetRepository assets;
    @Autowired AlertRuleRepository rules;
    @Autowired AlertEventRepository events;
    @Autowired CandleRepository candles;
    @Autowired JdbcTemplate jdbc;

    private User account;
    private StockAsset asset;

    @BeforeEach
    void anAccountAndAStock() {
        account = account();
        asset = new StockAsset();
        asset.setTickerSymbol("SP" + UUID.randomUUID().toString().substring(0, 6).toUpperCase());
        asset.setCompanyName("Results page fixture");
        asset.setExchange("NASDAQ");
        assets.saveAndFlush(asset);
        for (int day = 0; day < 60; day++) {
            candles.save(new Candle(asset.getTickerSymbol(), "1d", START + day * DAY, 100.0, 101.0, 99.0, 100.5, 1_000L));
        }
        candles.flush();
    }

    @Test
    void theReportShowsRowsSmallPatternsAndWhatIsLeftOut() throws Exception {
        AlertRule rule = rule(account);
        for (int i = 0; i < 12; i++) hammer(rule, i, i < 9, i % 4 != 0); // 9 at +5%, 3 at −4%; 9 qualified
        doji(rule);
        String html = page("/signals/results");
        assertThat(html).contains("<h1>Signal results</h1>").contains("How your past signals ended, added up by pattern.");
        assertThat(html).contains("9 hit target").contains("3 stopped out").contains("0 out of time");
        // Twelve hammers: mean (9 × 5 − 3 × 4) / 12 = 2.75; the thirteenth signal is a doji at +5%.
        assertThat(html).contains("+2.8%").contains("Few signals, early result").contains("9 qualified");
        assertThat(html).contains("1 pattern has fewer than 10 finished signals, too few for a row:").contains(">Doji</a>");
        assertThat(html).contains("href=\"/signals/results?pattern=candlestick.HAMMER\"").contains("What is counted: 13 of 13 signals");
        // The strict content security policy drops style attributes, so the bar must not need one.
        assertThat(html).contains("<rect ").doesNotContain("style=\"");
    }

    @Test
    void aRowLeadsToItsSignalsAndEachSignalLeadsBack() throws Exception {
        AlertRule rule = rule(account);
        for (int i = 0; i < 12; i++) hammer(rule, i, true, i < 3);
        String html = page("/signals/results?pattern=candlestick.HAMMER&plan=projection&interval=daily");
        assertThat(html).contains("<h1>Hammer: signal results</h1>").contains("The signals behind these figures");
        assertThat(html.split("class=\"sr-signal\"", -1)).hasSize(10); // nine projections
        assertThat(html).contains("Too few yet");
        assertThat(html).contains("returnTo=/signals/results?pattern%3Dcandlestick.HAMMER%26interval%3Ddaily%26plan%3Dprojection");
        // Back to the report, the other filters stay.
        assertThat(html).contains("href=\"/signals/results?interval=daily&amp;plan=projection\"");

        String signal = page("/alerts/signals/" + events.findAll().getFirst().getId() + "?returnTo=/signals/results?pattern%3Dcandlestick.HAMMER");
        assertThat(signal).contains("href=\"/signals/results?pattern=candlestick.HAMMER\"");
    }

    @Test
    void thePageIsPolishForAPolishReader() throws Exception {
        AlertRule rule = rule(account);
        for (int i = 0; i < 12; i++) hammer(rule, i, i < 9, true);
        account.setPreferredLanguage("pl");
        users.saveAndFlush(account);
        String html = page("/signals/results");
        assertThat(html).contains("<h1>Wyniki sygnałów</h1>").contains("cel: 9").contains("stop loss: 3").contains("+2,8%")
                .contains("Mało sygnałów, wczesny wynik").contains("Młot").contains("1 spółka");
    }

    @Test
    void emptyFilteredAndMistypedPagesStillOpen() throws Exception {
        assertThat(page("/signals/results")).contains("No finished signals yet").doesNotContain("What is counted");
        hammer(rule(account), 0, true, true);
        assertThat(page("/signals/results?side=sell")).contains("No finished signals match these filters").contains("Clear filters");
        assertThat(page("/signals/results?family=moon&interval=x&side=up&from=soon&pattern=%3Cscript%3E&page=-4")).contains("What is counted: 1 of 1 signals")
                .doesNotContain("<script>\"");
        // Another account's signals are never added up.
        AlertRule stranger = rule(account());
        for (int i = 0; i < 12; i++) hammer(stranger, i, true, true);
        assertThat(page("/signals/results")).contains("What is counted: 1 of 1 signals");
    }

    @Test
    void customAlertsHaveATableOfTheirOwn() throws Exception {
        assertThat(page("/signals/results")).as("no alerts, no table").doesNotContain("Your custom alerts");
        long alert = customAlert("RSI <below> 30");
        for (int day = 0; day < 11; day++) customTrigger(alert, day, day < 7 ? 2.0 : -1.0);
        customAlert("Quiet alert");
        String html = page("/signals/results");
        // Also without a single finished signal.
        assertThat(html).contains("No finished signals yet").contains("Your custom alerts").contains("RSI &lt;below&gt; 30")
                .contains("href=\"/custom-alerts/" + alert + "\"").contains("Price after 10 candles: 7 higher, 4 lower")
                .contains("+0.9%").contains("1 alert has no counted result yet.");
        assertThat(page("/signals/results?family=harmonic")).as("alerts belong to no pattern family").doesNotContain("Your custom alerts");
        assertThat(page("/signals/results?plan=qualified")).as("neither has a trade plan").doesNotContain("Your custom alerts");
        account.setPreferredLanguage("pl");
        users.saveAndFlush(account);
        assertThat(page("/signals/results")).contains("Twoje alerty własne").contains("Cena po 10 świecach: wyżej 7, niżej 4")
                .contains("1 alert nie ma jeszcze policzonego wyniku.");
    }

    @Test
    void anOpenSignalSaysHowItsPatternDidBefore() throws Exception {
        AlertRule rule = rule(account);
        for (int i = 0; i < 12; i++) hammer(rule, i, i < 9, true);
        AlertEvent open = plan(rule, CandlePattern.HAMMER, 58, true);
        open.setLifecycleStatus(SignalLifecycleStatus.DETECTED);
        events.saveAndFlush(open);
        assertThat(page("/alerts/signals/" + open.getId()))
                .contains("Hammer, past qualified trades: 12 finished, 75% reached the target, average +2.8%.").contains("Few signals, early result.")
                .contains("href=\"/signals/results?pattern=candlestick.HAMMER&amp;plan=qualified\"");
        assertThat(page("/alerts/signals/" + events.findAll().getFirst().getId())).as("an ended signal has its own result")
                .doesNotContain("past qualified trades");
        account.setPreferredLanguage("pl");
        users.saveAndFlush(account);
        assertThat(page("/alerts/signals/" + open.getId())).contains("dotychczasowe zakwalifikowane transakcje: zakończone 12, cel osiągnęło 75%, średnio +2,8%.");
    }

    @Test
    void theArchiveLinksToThePageWhichBelongsToItsSection() throws Exception {
        assertThat(page("/signals")).contains("href=\"/signals/results\"");
        assertThat(UserViewModelAdvice.navigationSection("/signals/results")).isEqualTo("signals");
    }

    private String page(String address) throws Exception {
        String html = mvc.perform(get(java.net.URI.create(address)).with(user(account.getEmail()))
                        .sessionAttr(AccountSession.SECURITY_VERSION, account.getSecurityVersion()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(html.strip()).as("the whole page rendered").endsWith("</html>");
        assertThat(html).as("every text exists").doesNotContain("??");
        return html;
    }

    private User account() {
        User user = new User();
        user.setEmail("results-page-" + UUID.randomUUID() + "@example.com");
        user.setFirstName("Results");
        user.setLastName("Page");
        user.setPasswordHash("test-only");
        user.setVerified(true);
        return users.saveAndFlush(user);
    }

    private AlertRule rule(User owner) {
        AlertRule rule = new AlertRule();
        rule.setUser(owner);
        rule.setStockAsset(asset);
        rule.setInterval(TimeInterval.DAILY);
        rule.setPatternFamily(AlertPatternFamily.CANDLESTICK);
        rule.setTradeSignal(TradeSignal.BUY);
        return rules.saveAndFlush(rule);
    }

    private void doji(AlertRule rule) { signal(rule, CandlePattern.DOJI, 30, true, true); }

    private void hammer(AlertRule rule, int day, boolean reached, boolean qualified) { signal(rule, CandlePattern.HAMMER, day, reached, qualified); }

    private void signal(AlertRule rule, CandlePattern pattern, int day, boolean reached, boolean qualified) {
        AlertEvent event = plan(rule, pattern, day, qualified);
        event.setLifecycleStatus(reached ? SignalLifecycleStatus.CONFIRMED : SignalLifecycleStatus.INVALIDATED);
        event.setResolutionCandleTimestamp(START + (day + 3) * DAY);
        event.setTradeResolutionPrice(reached ? 105.0 : 96.0);
        events.saveAndFlush(event);
    }

    private long customAlert(String name) {
        return jdbc.queryForObject("insert into custom_alerts (user_id, name, intervals, definition) values (?, ?, '{DAILY}', '{}') returning id",
                Long.class, account.getId(), name);
    }

    private void customTrigger(long alert, int day, double change) {
        jdbc.update("""
                insert into custom_alert_events (alert_id, stock_asset_id, interval, candle_timestamp, kind, close_price, revision, rule_text,
                                                 evidence, matched_conditions, total_conditions, outcome_candles, outcome_return, outcome_status)
                values (?, ?, 'DAILY', ?, 'TRIGGERED', 100, 1, 'rule', '{}', 1, 1, 10, ?, 'COMPLETE')
                """, alert, asset.getId(), START + day * DAY, change);
    }

    /** A daily buy at 100 with its stop at 96 and its target at 105. */
    private AlertEvent plan(AlertRule rule, CandlePattern pattern, int day, boolean qualified) {
        AlertEvent event = new AlertEvent();
        event.setAlertRule(rule);
        event.setPattern(pattern);
        event.setTradeSignal(TradeSignal.BUY);
        event.setSignalCandleTimestamp(START + day * DAY);
        event.setClosePrice(100.5);
        event.setSentAt(LocalDateTime.of(2024, 3, 1, 9, 0).plusMinutes(day));
        event.setTradePlanVersion("CANDLE_RR_V5");
        event.setTradeEntryPrice(100.0);
        event.setTradeEntryTimestamp(START + (day + 1) * DAY);
        event.setTradeFillStatus("FILLED");
        event.setTradeActionable(qualified);
        event.setTradeQualification("Fixture");
        event.setStopLossPrice(96.0);
        event.setStructuralStopPrice(96.0);
        event.setProfitTargetPrice(105.0);
        event.setRewardRiskRatio(1.25);
        event.setTradeHorizonCandles(8);
        return event;
    }
}
