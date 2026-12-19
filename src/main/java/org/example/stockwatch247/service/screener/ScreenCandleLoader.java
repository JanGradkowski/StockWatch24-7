package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.MarketDataProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the stored daily candles a screen evaluates, many stocks per query. Rows come back as detached
 * {@link Candle} objects with their source, oldest first; nothing is written and no provider is called.
 */
@Component
public class ScreenCandleLoader {
    /** Symbols per query: 50 stocks of 1,199 rows is about 60,000 rows. */
    static final int SYMBOLS_PER_QUERY = 50;

    private final JdbcTemplate jdbc;

    public ScreenCandleLoader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A stock's newest rows before the screen's cut, oldest first, and the start of its newest completed candle. */
    public record MemberRows(List<Candle> rows, Long newestCompleted) {
        public MemberRows {
            rows = List.copyOf(rows);
        }

        public boolean isEmpty() {
            return rows.isEmpty();
        }
    }

    /**
     * For each symbol: its newest {@code limit} daily rows that start before {@code before} (the screen's cut) and the
     * start of its newest daily candle before {@code completedBefore} (where today's still-forming candle begins). A
     * symbol with no rows maps to empty rows. Symbols are matched exactly; pass them upper-case.
     */
    public Map<String, MemberRows> load(Collection<String> symbols, long before, long completedBefore, int limit) {
        List<String> all = symbols.stream().distinct().toList();
        Map<String, List<Candle>> rows = new HashMap<>();
        Map<String, Long> newest = new HashMap<>();
        for (int start = 0; start < all.size(); start += SYMBOLS_PER_QUERY) {
            List<String> batch = all.subList(start, Math.min(all.size(), start + SYMBOLS_PER_QUERY));
            readRows(batch, before, limit, rows);
            readNewest(batch, completedBefore, newest);
        }
        Map<String, MemberRows> result = new LinkedHashMap<>();
        for (String symbol : all) {
            result.put(symbol, new MemberRows(rows.getOrDefault(symbol, List.of()), newest.get(symbol)));
        }
        return result;
    }

    /**
     * Each symbol's newest daily candle start before {@code completedBefore}; symbols without one are left out. Used
     * to choose a run's data day and to count members with newer data, without reading their rows.
     */
    public Map<String, Long> newestCompleted(Collection<String> symbols, long completedBefore) {
        List<String> all = symbols.stream().distinct().toList();
        Map<String, Long> newest = new HashMap<>();
        for (int start = 0; start < all.size(); start += SYMBOLS_PER_QUERY) {
            readNewest(all.subList(start, Math.min(all.size(), start + SYMBOLS_PER_QUERY)), completedBefore, newest);
        }
        return newest;
    }

    private void readRows(List<String> symbols, long before, int limit, Map<String, List<Candle>> into) {
        // One index range scan per symbol (the unique key is symbol, time_interval, timestamp).
        jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    select s.symbol, c.timestamp, c.open_price, c.high_price, c.low_price, c.close_price, c.volume, c.source
                    from unnest(?) as s(symbol)
                    cross join lateral (
                        select timestamp, open_price, high_price, low_price, close_price, volume, source
                        from candles
                        where symbol = s.symbol and time_interval = '1d' and timestamp < ?
                        order by timestamp desc
                        limit ?
                    ) c
                    """);
            Array array = connection.createArrayOf("varchar", symbols.toArray());
            statement.setArray(1, array);
            statement.setLong(2, before);
            statement.setInt(3, limit);
            return statement;
        }, (ResultSet result) -> {
            String symbol = result.getString(1);
            into.computeIfAbsent(symbol, ignored -> new ArrayList<>()).add(candle(symbol, result));
        });
        for (String symbol : symbols) {
            List<Candle> list = into.get(symbol);
            if (list != null) list.sort(java.util.Comparator.comparing(Candle::getTimestamp));
        }
    }

    private void readNewest(List<String> symbols, long completedBefore, Map<String, Long> into) {
        jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    select s.symbol, (select max(timestamp) from candles
                                      where symbol = s.symbol and time_interval = '1d' and timestamp < ?)
                    from unnest(?) as s(symbol)
                    """);
            statement.setLong(1, completedBefore);
            statement.setArray(2, connection.createArrayOf("varchar", symbols.toArray()));
            return statement;
        }, (ResultSet result) -> {
            long newest = result.getLong(2);
            if (!result.wasNull()) into.put(result.getString(1), newest);
        });
    }

    /** As the entity would read it: a null price stays null, so store fingerprints match the checks' exactly. */
    private static Candle candle(String symbol, ResultSet result) throws SQLException {
        Candle candle = new Candle();
        candle.setSymbol(symbol);
        candle.setTimeInterval("1d");
        candle.setTimestamp(result.getLong(2));
        candle.setOpenPrice(nullableNumber(result, 3));
        candle.setHighPrice(nullableNumber(result, 4));
        candle.setLowPrice(nullableNumber(result, 5));
        candle.setClosePrice(nullableNumber(result, 6));
        candle.setVolume(nullableLong(result, 7));
        String source = result.getString(8);
        candle.setSource(source == null ? null : MarketDataProvider.valueOf(source));
        return candle;
    }

    private static Double nullableNumber(ResultSet result, int column) throws SQLException {
        double value = result.getDouble(column);
        return result.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet result, int column) throws SQLException {
        long value = result.getLong(column);
        return result.wasNull() ? null : value;
    }
}
