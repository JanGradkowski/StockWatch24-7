package org.example.stockwatch247.service;

import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.AccountSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Whatever waits for a provider does so before its transaction starts: no account lock or connection is held meanwhile. */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false", "watchlists.imports.worker-enabled=false"})
@AutoConfigureMockMvc
class ProviderRequestsOutsideTransactionsIntegrationTest {
    @Autowired private VirtualTradeService trades;
    @Autowired private WatchlistService lists;
    @Autowired private WatchlistImportService imports;
    @Autowired private WatchlistBulkService bulk;
    @Autowired private WatchlistSignalSettingsService settings;
    @Autowired private TrackedInstrumentGuard guard;
    @Autowired private StockAssetRepository assets;
    @Autowired private UserRepository users;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;

    @MockitoBean private YahooFinanceService yahoo;
    @MockitoBean private TwelveDataService twelveData;
    @MockitoBean private LivePricingService prices;
    @MockitoBean private TechnicalOutlookService outlooks;

    private record Request(String what, boolean insideTransaction) { }

    private final List<Request> requests = new ArrayList<>();
    private final List<String> symbols = new ArrayList<>();
    private User account;

    @BeforeEach
    void providers() {
        account = new User();
        account.setEmail("provider-" + UUID.randomUUID() + "@example.test");
        account.setPasswordHash("unused");
        account.setFirstName("Provider");
        account.setLastName("Test");
        account.setVerified(true);
        users.saveAndFlush(account);
        verification(true);
        when(yahoo.refreshStockAssetMetadata(anyString())).thenAnswer(call -> asked("listing", () -> listing(call.getArgument(0), "NASDAQ")));
        when(yahoo.getTimeSeries(anyString(), anyString(), anyInt())).thenAnswer(call -> asked("candles",
                () -> List.of(new MarketDataBar(call.getArgument(0), 1_700_000_000L, 1, 2, 1, 2, 10L))));
        when(prices.getLatestPrice(anyString())).thenAnswer(call -> asked("price",
                () -> Map.<String, Object>of("price", 100.0, "timestamp", Instant.now().getEpochSecond(), "source", "Test quote")));
        when(outlooks.getOutlook(any(), anyString(), anyString())).thenAnswer(call -> asked("outlook", () -> outlook(call.getArgument(1))));
    }

    @AfterEach
    void cleanup() {
        verification(false);
        jdbc.update("delete from users where id = ?", account.getId());
        for (String symbol : symbols) {
            jdbc.update("delete from alert_check_jobs where symbol = ?", symbol);
            jdbc.update("delete from stock_assets where ticker_symbol = ?", symbol);
        }
    }

    @Test
    void openingAndClosingADemoTrade() {
        String symbol = symbol();
        listing(symbol, "NASDAQ");
        var command = new VirtualTradeService.CreateCommand("BUY", "1d", BigDecimal.TEN, null, UUID.randomUUID().toString());

        var opened = trades.create(account, symbol, command);
        var repeated = trades.create(account, symbol, command);
        assertThat(repeated.id()).isEqualTo(opened.id());
        assertThat(requests).extracting(Request::what).as("a repeated request asks nobody").containsExactly("price", "outlook");

        var closed = trades.close(account, opened.id());
        assertThat(closed.status()).isEqualTo("CLOSED");
        assertThat(trades.close(account, opened.id()).status()).isEqualTo("CLOSED");
        assertThat(requests).hasSize(4);
        allOutside();
    }

    @Test
    void addingANewTickerToAListThatFollowsItsMembers() throws Exception {
        String symbol = symbol();
        long list = lists.create(account, "Followed", "");
        settings.save(account, list, List.of(candlestick()));

        mvc.perform(post("/api/watchlists/memberships/" + symbol).with(csrf()).with(user(account.getEmail()))
                .sessionAttr(AccountSession.SECURITY_VERSION, account.getSecurityVersion()).contentType("application/json")
                .content("{\"watchlistIds\":[" + list + "]}")).andExpect(status().isOk());

        assertThat(lists.memberships(account, symbol)).containsExactly(list);
        assertThat(activeRules()).isEqualTo(1);
        assertThat(requests).extracting(Request::what).containsExactly("listing", "candles");
        allOutside();
    }

    @Test
    void addingToSomeoneElsesListAsksNobody() throws Exception {
        mvc.perform(post("/api/watchlists/memberships/" + symbol()).with(csrf()).with(user(account.getEmail()))
                .sessionAttr(AccountSession.SECURITY_VERSION, account.getSecurityVersion()).contentType("application/json")
                .content("{\"watchlistIds\":[-1]}")).andExpect(status().isNotFound());
        assertThat(requests).isEmpty();
    }

    @Test
    void importingANewTickerWithAlerts() {
        String symbol = symbol();
        long list = lists.create(account, "Imported", "");
        long job = imports.enqueue(account, list, new WatchlistImportService.ImportRequest(List.of(symbol), List.of(), true,
                List.of("CANDLESTICK"), List.of("DAILY")));

        imports.process(imports.claim().orElseThrow());

        assertThat(imports.status(account, job).completed()).isEqualTo(1);
        assertThat(activeRules()).isEqualTo(2);
        assertThat(requests).extracting(Request::what).containsExactly("listing", "candles");
        allOutside();
    }

    @Test
    void anImportedTickerNobodyKnowsIsNotKept() {
        String symbol = symbol();
        doThrow(new IllegalStateException("No data")).when(yahoo).refreshStockAssetMetadata(symbol);
        when(twelveData.refreshStockAssetMetadata(symbol)).thenAnswer(call -> asked("fallback", () -> listing(symbol, "UNKNOWN")));
        long list = lists.create(account, "Unknown", "");
        imports.enqueue(account, list, new WatchlistImportService.ImportRequest(List.of(symbol), List.of(), false, List.of(), List.of()));
        var work = imports.claim().orElseThrow();

        for (int attempt = 1; attempt <= 2; attempt++) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> imports.process(work)).hasMessageContaining("metadata is unavailable");
            assertThat(assets.findByTickerSymbolIgnoreCase(symbol)).isEmpty();
            assertThat(requests).as("a retry asks again").hasSize(attempt);
        }
        allOutside();
    }

    @Test
    void followingSeveralMembersAtOnce() {
        long list = lists.create(account, "Bulk", "");
        List<String> members = List.of(symbol(), symbol());
        for (String member : members) {
            listing(member, "NASDAQ");
            lists.attach(account, member, List.of(list), null);
        }

        bulk.apply(account, list, members, List.of(candlestick()));

        assertThat(activeRules()).isEqualTo(2);
        assertThat(requests).extracting(Request::what).containsExactly("candles", "candles");
        allOutside();
    }

    private void allOutside() {
        assertThat(requests).isNotEmpty().allSatisfy(request -> assertThat(request.insideTransaction()).as(request.what()).isFalse());
    }

    private <T> T asked(String what, Supplier<T> answer) {
        requests.add(new Request(what, TransactionSynchronizationManager.isActualTransactionActive()));
        return answer.get();
    }

    private static WatchlistSignalSettingsService.Selection candlestick() {
        return new WatchlistSignalSettingsService.Selection("CANDLESTICK", "DAILY", "BUY", true, false);
    }

    private long activeRules() {
        return jdbc.queryForObject("select count(*) from alert_rules where user_id = ? and is_active", Long.class, account.getId());
    }

    private String symbol() {
        String symbol = "PV" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        symbols.add(symbol);
        return symbol;
    }

    private StockAsset listing(String symbol, String exchange) {
        StockAsset asset = new StockAsset();
        asset.setTickerSymbol(symbol);
        asset.setCompanyName("Provider test");
        asset.setExchange(exchange);
        asset.setCurrency("USD");
        asset.setInstrumentType(InstrumentType.EQUITY);
        return assets.saveAndFlush(asset);
    }

    private void verification(boolean required) {
        ReflectionTestUtils.setField((Object) AopTestUtils.getUltimateTargetObject(guard), "verificationRequired", required);
    }

    private static TechnicalOutlookService.OutlookView outlook(String symbol) {
        var score = new TechnicalOutlookService.ScoreView(5, 2, 1, 3, 8, 0.375, "Moderate buy outlook");
        return new TechnicalOutlookService.OutlookView(symbol, "Provider test", "1d", "Daily", true, 1_769_900_000L,
                "Current completed candle", score, score, List.of(), List.of(), List.of(), List.of(), List.of(),
                new TechnicalOutlookService.MarketComparisonView(false, "^GSPC", "S&P 500", "UNAVAILABLE", 0, 0, "UNAVAILABLE",
                        List.of(), List.of()),
                new TechnicalOutlookService.MethodologyView("raw", "category", "thresholds", "descriptive"));
    }
}
