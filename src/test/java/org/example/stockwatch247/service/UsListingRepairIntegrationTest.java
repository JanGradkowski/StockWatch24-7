package org.example.stockwatch247.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** V121: MNST and RTX, stored as their Vienna listings, become the US stocks. Everything else stays as it is. */
@SpringBootTest(properties = {"alerts.schedule.enabled=false", "alerts.email.enabled=false"})
@Transactional
class UsListingRepairIntegrationTest {
    private static final long DAY = 1_787_529_600L;

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    @Test
    void viennaRowsBecomeUsStocksWithoutTheirEuroDataAndKeepTheirAlerts() {
        jdbc.update("delete from candles where symbol in ('MNST', 'RTX')");
        jdbc.update("delete from stock_assets where ticker_symbol in ('MNST', 'RTX')");
        long monster = stock("MNST", "VSE", "XWBO", "EUR");
        long rtx = stock("RTX", "VSE", "XWBO", "EUR");
        String other = "VI" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        long vienna = stock(other, "VSE", "XWBO", "EUR");
        long rule = alert(monster);
        long generation = generation("MNST");

        run();

        assertThat(listing(monster)).containsEntry("exchange", "NASDAQ").containsEntry("mic_code", "XNGS")
                .containsEntry("currency", "USD").containsEntry("country", "US").containsEntry("company_name", "MNST Company");
        assertThat(listing(rtx)).containsEntry("exchange", "NYSE").containsEntry("mic_code", "XNYS").containsEntry("currency", "USD");
        assertThat(stored("MNST", monster)).isZero();
        assertThat(stored("RTX", rtx)).isZero();
        assertThat(generation("MNST")).as("cached analyses of the euro candles are out of date").isGreaterThan(generation);
        assertThat(jdbc.queryForObject("select count(*) from alert_events e join alert_rules r on r.id = e.alert_rule_id"
                + " where r.id = ? and r.stock_asset_id = ? and e.close_price = 40.13", Long.class, rule, monster)).isEqualTo(1);

        assertThat(listing(vienna)).containsEntry("exchange", "VSE").containsEntry("mic_code", "XWBO").containsEntry("currency", "EUR");
        assertThat(stored(other, vienna)).isEqualTo(8);
    }

    @Test
    void aRowThatIsAlreadyTheUsStockKeepsItsData() {
        jdbc.update("delete from candles where symbol in ('MNST', 'RTX')");
        jdbc.update("delete from stock_assets where ticker_symbol in ('MNST', 'RTX')");
        long monster = stock("MNST", "NasdaqGS", "XNAS", "USD");

        run();
        run();

        assertThat(listing(monster)).containsEntry("exchange", "NasdaqGS").containsEntry("mic_code", "XNAS");
        assertThat(stored("MNST", monster)).isEqualTo(8);
    }

    private void run() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V121__us_listings_for_mnst_and_rtx.sql")).execute(dataSource);
    }

    /** A stock with one row in each of the eight tables the migration clears. */
    private long stock(String symbol, String exchange, String mic, String currency) {
        long id = jdbc.queryForObject("""
                insert into stock_assets (ticker_symbol, company_name, exchange, mic_code, currency, country, instrument_type)
                values (?, ?, ?, ?, ?, 'Austria', 'EQUITY') returning id
                """, Long.class, symbol, symbol + " Company", exchange, mic, currency);
        jdbc.update("""
                insert into asset_provider_symbols (stock_asset_id, provider, provider_symbol, mic_code, resolution_source, verified_at)
                values (?, 'YAHOO_FINANCE', ?, ?, 'DIRECT_OR_ALIAS', current_timestamp)
                """, id, symbol + ".VI", mic);
        jdbc.update("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price, volume)
                values (?, '1d', ?, 40, 41, 39, 40, 1000)
                """, symbol, DAY);
        jdbc.update("insert into market_data_sync_state (symbol, time_interval, last_success_at) values (?, '1d', current_timestamp)", symbol);
        jdbc.update("insert into market_data_history_state (symbol, time_interval, oldest_timestamp, end_reached) values (?, '1d', ?, true)",
                symbol, DAY);
        jdbc.update("insert into market_data_analysis_state (symbol, interval, requested, received) values (?, '1d', 1000, 1)", symbol);
        jdbc.update("insert into live_quote_cache (symbol, quote_json, cached_at) values (?, '{}', current_timestamp)", symbol);
        jdbc.update("""
                insert into screen_member_facts (stock_asset_id, interval, candle_timestamp, status, close)
                values (?, 'DAILY', ?, 'FRESH', 40)
                """, id, DAY);
        jdbc.update("insert into screen_member_state (stock_asset_id, whole_download_on) values (?, current_date)", id);
        return id;
    }

    /** A switched-off alert with one past signal at a euro price. */
    private long alert(long asset) {
        long user = jdbc.queryForObject("insert into users (first_name, last_name, email, password_hash, is_verified)"
                + " values ('Listing', 'Repair', ?, 'hash', true) returning id", Long.class, "listing-" + UUID.randomUUID() + "@example.test");
        long rule = jdbc.queryForObject("""
                insert into alert_rules (user_id, stock_asset_id, interval, trade_signal, pattern_family, target_pattern, is_active, created_at)
                values (?, ?, 'WEEKLY', 'SELL', 'CANDLESTICK', 'SHOOTING_STAR', false, current_timestamp) returning id
                """, Long.class, user, asset);
        jdbc.update("""
                insert into alert_events (alert_rule_id, pattern, trade_signal, close_price, signal_candle_timestamp, sent_at)
                values (?, 'SHOOTING_STAR', 'SELL', 40.13, ?, current_timestamp)
                """, rule, DAY);
        return rule;
    }

    private Map<String, Object> listing(long id) {
        return jdbc.queryForMap("select company_name, exchange, mic_code, currency, country from stock_assets where id = ?", id);
    }

    private long stored(String symbol, long id) {
        return jdbc.queryForObject("""
                select (select count(*) from asset_provider_symbols where stock_asset_id = p.id)
                     + (select count(*) from candles where symbol = p.symbol)
                     + (select count(*) from market_data_sync_state where symbol = p.symbol)
                     + (select count(*) from market_data_history_state where symbol = p.symbol)
                     + (select count(*) from market_data_analysis_state where symbol = p.symbol)
                     + (select count(*) from live_quote_cache where symbol = p.symbol)
                     + (select count(*) from screen_member_facts where stock_asset_id = p.id)
                     + (select count(*) from screen_member_state where stock_asset_id = p.id)
                from (select ?::bigint id, ?::varchar symbol) p
                """, Long.class, id, symbol);
    }

    private long generation(String symbol) {
        return jdbc.queryForObject("select generation from candle_revisions where symbol = ? and time_interval = '1d'", Long.class, symbol);
    }
}
