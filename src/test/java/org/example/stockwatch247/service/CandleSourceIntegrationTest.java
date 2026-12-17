package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.MarketDataProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The candle source column (V112) as the batch store writes it. */
@SpringBootTest(properties = "alerts.schedule.enabled=false")
@Transactional
class CandleSourceIntegrationTest {
    private static final String SYMBOL = "ZZSRC";

    @Autowired
    private CandleBatchStore batchStore;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CorporateActionService corporateActions;

    @Test
    void batchUpsertWritesAndReplacesTheSource() {
        Candle candle = new Candle(SYMBOL, "1d", 86_400L, 10, 11, 9, 10.5, 100L);
        candle.setSource(MarketDataProvider.YAHOO_FINANCE);
        batchStore.upsert(List.of(candle));
        assertThat(source(86_400L)).isEqualTo("YAHOO_FINANCE");

        candle.setSource(MarketDataProvider.TWELVE_DATA);
        batchStore.upsert(List.of(candle));
        assertThat(source(86_400L)).isEqualTo("TWELVE_DATA");
    }

    @Test
    void rowsWrittenWithoutASourceStayUnknown() {
        jdbcTemplate.update("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price,
                                     volume, updated_at)
                values (?, '1d', 172800, 1, 2, 0.5, 1.5, 10, current_timestamp)
                """, SYMBOL);
        Candle other = new Candle(SYMBOL, "1d", 259_200L, 10, 11, 9, 10.5, 100L);
        other.setSource(MarketDataProvider.TWELVE_DATA);
        batchStore.upsert(List.of(other));

        assertThat(source(172_800L)).isNull();
        assertThat(source(259_200L)).isEqualTo("TWELVE_DATA");
    }

    @Test
    void splitRescalingKeepsTheSource() {
        Candle before = new Candle(SYMBOL, "1d", 432_000L, 200, 210, 190, 200.0, 100L);
        before.setSource(MarketDataProvider.TWELVE_DATA);
        Candle after = new Candle(SYMBOL, "1d", 518_400L, 100, 105, 95, 100.0, 200L);
        after.setSource(MarketDataProvider.YAHOO_FINANCE);
        batchStore.upsert(List.of(before, after));

        corporateActions.apply(SYMBOL, "1d", new CorporateActionService.SplitAdjustment(432_000L, 2.0, 2, 1));

        assertThat(jdbcTemplate.queryForObject(
                "select close_price from candles where symbol = ? and time_interval = '1d' and timestamp = 432000",
                Double.class, SYMBOL)).isEqualTo(100.0);
        assertThat(source(432_000L)).isEqualTo("TWELVE_DATA");
        assertThat(source(518_400L)).isEqualTo("YAHOO_FINANCE");
    }

    @Test
    void unknownSourcesAreRejected() {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                insert into candles (symbol, time_interval, timestamp, open_price, high_price, low_price, close_price,
                                     volume, source, updated_at)
                values (?, '1d', 345600, 1, 2, 0.5, 1.5, 10, 'SCRAPED', current_timestamp)
                """, SYMBOL)).isInstanceOf(DataIntegrityViolationException.class);
    }

    private String source(long timestamp) {
        return jdbcTemplate.queryForObject(
                "select source from candles where symbol = ? and time_interval = '1d' and timestamp = ?",
                String.class, SYMBOL, timestamp);
    }
}
