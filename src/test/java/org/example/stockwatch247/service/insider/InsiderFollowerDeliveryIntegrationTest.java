package org.example.stockwatch247.service.insider;

import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.InsiderTradeType;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.MarketDataService;
import org.example.stockwatch247.service.insider.InsiderTradeProvider.ProviderTrade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** Every follower hears about a new filing once, whoever's action made the app look for it. */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "insider-activity.enabled=true"})
class InsiderFollowerDeliveryIntegrationTest {
    @Autowired private InsiderActivityService insiders;
    @Autowired private UserRepository users;
    @Autowired private StockAssetRepository assets;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private InsiderTradeProvider provider;
    @MockitoBean private MarketDataService marketData;

    private StockAsset stock;
    private User first;
    private User second;

    @BeforeEach
    void setUp() {
        stock = new StockAsset();
        stock.setTickerSymbol("ZZ" + UUID.randomUUID().toString().substring(0, 4).toUpperCase());
        stock.setCompanyName("Insider Inc.");
        stock.setExchange("NASDAQ");
        stock.setCurrency("USD");
        stock.setInstrumentType(InstrumentType.EQUITY);
        assets.saveAndFlush(stock);
        first = user();
        second = user();
        when(provider.providerName()).thenReturn("TEST");
        reports(filing("Known Already"));
        insiders.setFollowing(first, stock.getTickerSymbol(), true);
        assertThat(announced(first)).isEmpty();
    }

    @Test
    void someoneElseStartingToFollowDoesNotUseUpTheFiling() {
        reports(filing("Known Already"), filing("New Buyer"));

        insiders.setFollowing(second, stock.getTickerSymbol(), true);
        check();

        assertThat(announced(first)).containsExactly("New Buyer");
        assertThat(announced(second)).as("what was there before following").isEmpty();
    }

    @Test
    void aCheckThatStoppedBeforeAnnouncingIsMadeUpForOnce() {
        reports(filing("Known Already"), filing("New Buyer"));
        check();
        // As if the check had stopped after storing the filing.
        jdbc.update("delete from insider_trade_deliveries");
        check();
        check();

        assertThat(announced(first)).containsExactly("New Buyer");
    }

    @Test
    void aFilingFoundLongAgoIsNotAnnouncedLate() {
        reports(filing("Known Already"), filing("New Buyer"));
        check();
        jdbc.update("delete from insider_trade_deliveries");
        jdbc.update("update insider_trade_subscriptions set baseline_completed_at = now() - interval '30 days'");
        jdbc.update("update insider_trades set first_seen_at = now() - interval '8 days'");
        check();

        assertThat(announced(first)).isEmpty();
    }

    private void check() {
        assertThat(insiders.pollScheduledActivity(stock.getId(), stock.getTickerSymbol())).isTrue();
    }

    private void reports(ProviderTrade... filings) {
        when(provider.fetchTickerTrades(stock.getTickerSymbol())).thenReturn(List.of(filings));
    }

    private ProviderTrade filing(String insider) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        return new ProviderTrade(stock.getTickerSymbol(), insider, "CEO", InsiderTradeType.PURCHASE, "P", day, day,
                new BigDecimal("1000"), new BigDecimal("10"), null, "Common", "https://example.com/filing");
    }

    private List<String> announced(User user) {
        return jdbc.queryForList("""
                select t.insider_name from insider_trade_deliveries d join insider_trade_subscriptions s on s.id = d.subscription_id
                join insider_trades t on t.id = d.trade_id where s.user_id = ? order by d.id
                """, String.class, user.getId());
    }

    private User user() {
        User user = new User();
        user.setEmail("insider-" + UUID.randomUUID() + "@example.com");
        user.setFirstName("Insider");
        user.setLastName("Follower");
        user.setVerified(true);
        user.setPasswordHash("unused");
        return users.saveAndFlush(user);
    }
}
