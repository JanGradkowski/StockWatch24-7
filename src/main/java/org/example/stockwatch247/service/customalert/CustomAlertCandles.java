package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.CandleCompletionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/** A stock's stored, completed candles for replaying trades on past triggers. */
@Component
class CustomAlertCandles {
    private final JdbcTemplate db;
    private final CandleCompletionService completion;

    CustomAlertCandles(JdbcTemplate db, CandleCompletionService completion) {
        this.db = db;
        this.completion = completion;
    }

    /** Every completed candle of {@code symbol} on {@code interval}, oldest first; the one still forming is left out. */
    List<Candle> completed(String symbol, TimeInterval interval) {
        String api = CustomAlertFactsLoader.apiInterval(interval);
        return db.query("""
                select timestamp, open_price, high_price, low_price, close_price, volume from candles
                where symbol = ? and time_interval = ? and timestamp < ? order by timestamp
                """, (row, index) -> new Candle(symbol, api, row.getLong(1), row.getDouble(2), row.getDouble(3), row.getDouble(4),
                row.getDouble(5), row.getObject(6) == null ? 0L : row.getLong(6)), symbol, api,
                completion.firstIncompleteCandleTimestamp(interval));
    }

    /** The position of the candle at {@code timestamp}, or -1. */
    static int indexOf(List<Candle> candles, long timestamp) {
        int low = 0, high = candles.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            long at = candles.get(middle).getTimestamp();
            if (at == timestamp) return middle;
            if (at < timestamp) low = middle + 1; else high = middle - 1;
        }
        return -1;
    }
}
