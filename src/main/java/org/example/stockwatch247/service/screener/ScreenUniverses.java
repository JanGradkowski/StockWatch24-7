package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.market.MarketListingSymbols;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.CandleCompletionService;
import org.example.stockwatch247.service.HistoricalSignalCacheService;
import org.example.stockwatch247.service.UsListings;
import org.example.stockwatch247.service.WatchlistIndexCatalog;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a screen can run over (docs/market-screener-plan.md §1.10, §2.6, §6.4): the person's own watchlists, and the
 * three US indexes once their nightly data is prepared (PR C; until then they are offered as not prepared).
 */
@Component
public class ScreenUniverses {
    /** Members a screened universe may have (plan §4, retention and limits). */
    public static final int MAX_MEMBERS = 600;
    /** The US index universes, in the order the picker shows them. */
    public static final List<String> INDEXES = List.of("sp500", "nasdaq100", "dow");
    /**
     * Exchange names a listing carries when it has no venue code: imports create assets from reviewed index snapshots
     * with the exchange only, so a null venue code is normal for them.
     */
    private static final Set<String> US_EXCHANGE_NAMES = Set.of("NASDAQ", "NASDAQGS", "NASDAQGM", "NASDAQCM", "NYSE", "NYSE ARCA",
            "NYSEARCA", "NYSE AMERICAN", "NYSE MKT", "AMEX", "BATS", "CBOE", "CBOE BZX", "IEX", "US");

    private final JdbcTemplate jdbc;
    private final WatchlistIndexCatalog indexes;
    private final ScreenCandleLoader candles;
    private final CandleCompletionService completion;

    public ScreenUniverses(JdbcTemplate jdbc, WatchlistIndexCatalog indexes, ScreenCandleLoader candles,
                           CandleCompletionService completion) {
        this.jdbc = jdbc;
        this.indexes = indexes;
        this.candles = candles;
        this.completion = completion;
    }

    /** Whether a member can be screened: only US stocks and ETFs are (plan §9.7). */
    public enum Listing { US, NOT_US, UNVERIFIED }

    public record Member(long assetId, String symbol, String name, Listing listing) { }

    /** A watchlist's members, symbol order. */
    public record Watchlist(long id, String name, List<Member> members) {
        public List<Member> us() {
            return members.stream().filter(member -> member.listing() == Listing.US).toList();
        }

        /** {@code watchlist:<id>:<hash of the sorted member ids>}: the same list with other members is another universe. */
        public String key() {
            String ids = members.stream().map(member -> String.valueOf(member.assetId())).sorted().collect(Collectors.joining(","));
            return "watchlist:" + id + ":" + HistoricalSignalCacheService.sha256(ids).substring(0, 32);
        }
    }

    /** The person's own list, or 404 (another account's list looks like a missing one). */
    public Watchlist watchlist(long userId, long watchlistId) {
        List<String> names = jdbc.queryForList("select name from watchlists where id = ? and user_id = ?", String.class,
                watchlistId, userId);
        if (names.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Watchlist not found.");
        List<Member> members = jdbc.query("""
                select a.id, a.ticker_symbol, a.company_name, a.exchange, a.mic_code, a.currency, a.instrument_type
                from watchlist_members m join stock_assets a on a.id = m.stock_asset_id
                where m.watchlist_id = ? order by a.ticker_symbol
                """, (row, index) -> new Member(row.getLong(1), row.getString(2).toUpperCase(Locale.ROOT), row.getString(3),
                listing(row.getString(2), row.getString(4), row.getString(5), row.getString(6), row.getString(7))), watchlistId);
        return new Watchlist(watchlistId, names.getFirst(), members);
    }

    /**
     * Plan §2.6: a stock or ETF in US dollars on a US venue. A listing whose venue is not known yet is unverified, not
     * refused. Checked from stored metadata in one query per list, never by asking a provider.
     */
    static Listing listing(String ticker, String exchange, String mic, String currency, String type) {
        String symbol = ticker == null ? "" : ticker.strip().toUpperCase(Locale.ROOT);
        if (symbol.contains("^") || symbol.contains("=") || MarketListingSymbols.mic(symbol) != null) return Listing.NOT_US;
        if (!"USD".equalsIgnoreCase(currency == null ? "" : currency.strip())) return Listing.NOT_US;
        if (!"EQUITY".equals(type) && !"ETF".equals(type)) return Listing.NOT_US;
        if (mic != null && !mic.isBlank()) {
            return UsListings.US_EXCHANGES.contains(mic.strip().toUpperCase(Locale.ROOT)) ? Listing.US : Listing.NOT_US;
        }
        String venue = exchange == null ? "" : exchange.strip().toUpperCase(Locale.ROOT);
        if (venue.isEmpty() || "UNKNOWN".equals(venue)) return Listing.UNVERIFIED;
        return US_EXCHANGE_NAMES.contains(venue) ? Listing.US : Listing.NOT_US;
    }

    /** Each symbol's newest completed daily candle day; symbols without candles are left out. */
    public Map<String, LocalDate> newestDays(List<Member> members) {
        long completedBefore = completion.firstIncompleteCandleTimestamp(TimeInterval.DAILY);
        Map<String, LocalDate> days = new LinkedHashMap<>();
        candles.newestCompleted(members.stream().map(Member::symbol).toList(), completedBefore)
                .forEach((symbol, timestamp) -> days.put(symbol, ScreenDataDay.dayOf(timestamp)));
        return days;
    }

    /**
     * The day a run reads (plan §1.7). No index day is prepared before PR C, so a value rule reads the newest day half
     * the list's US members have reached. Empty when none of them has candles.
     */
    public Optional<LocalDate> dataDay(Watchlist list, boolean patternRule) {
        return ScreenDataDay.forWatchlist(new ArrayList<>(newestDays(list.us()).values()), patternRule, readyIndexDay());
    }

    /**
     * The newest prepared index day (PR C1): READY, or PARTIAL when the night's credits ran out before every member
     * was refreshed. Either way the provider had that day. Empty on a server whose nightly refresh is off.
     */
    public Optional<LocalDate> readyIndexDay() {
        return Optional.ofNullable(jdbc.queryForObject(
                "select max(trading_day) from screen_prepared_days where status in ('READY', 'PARTIAL')", LocalDate.class));
    }

    /**
     * The newest prepared day with factory outlooks. None until PR C2 computes them: until then outlook conditions and
     * presets stay off even on a server whose nightly refresh prepares index days.
     */
    public Optional<LocalDate> outlookDay() {
        return Optional.empty();
    }

    public record IndexUniverse(String id, String name, int members, String state) { }

    /** The US indexes, each "NOT_PREPARED" on a server without the nightly index data. */
    public List<IndexUniverse> indexUniverses() {
        List<IndexUniverse> result = new ArrayList<>();
        for (String id : INDEXES) {
            WatchlistIndexCatalog.Preset preset = indexes.get(id);
            result.add(new IndexUniverse(id, preset.name(), preset.constituents().size(), "NOT_PREPARED"));
        }
        return result;
    }

    /**
     * The person's lists for the picker, with how current their US members are: the newest day any of them has and
     * how many have it (plan §2.11's data-age line).
     */
    public record WatchlistUniverse(long id, String name, int members, int usMembers, LocalDate newestDay, int current) { }

    public List<WatchlistUniverse> watchlistUniverses(long userId) {
        List<Long> ids = jdbc.queryForList("select id from watchlists where user_id = ? order by pinned desc, lower(name), id",
                Long.class, userId);
        List<WatchlistUniverse> result = new ArrayList<>();
        for (long id : ids) {
            Watchlist list = watchlist(userId, id);
            List<Member> us = list.us();
            Map<String, LocalDate> days = newestDays(us);
            LocalDate newest = days.values().stream().max(LocalDate::compareTo).orElse(null);
            int current = newest == null ? 0 : (int) days.values().stream().filter(newest::equals).count();
            result.add(new WatchlistUniverse(id, list.name(), list.members().size(), us.size(), newest, current));
        }
        return result;
    }
}
