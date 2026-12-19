package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.WatchlistIndexCatalog;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Index membership for prepared screens (docs/market-screener-plan.md §2.10, §2.12): the snapshot in
 * {@code market/watchlist-indexes.json}, copied into {@code screen_universe_members} for the universes the nightly job
 * prepares. Members without an asset row get one, as a watchlist import would create it. Nothing is downloaded here.
 */
@Service
public class ScreenUniverseMembers {
    private final JdbcTemplate jdbc;
    private final WatchlistIndexCatalog catalog;
    private final StockAssetRepository assets;
    private final TwelveDataService market;

    public ScreenUniverseMembers(JdbcTemplate jdbc, WatchlistIndexCatalog catalog, StockAssetRepository assets, TwelveDataService market) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.assets = assets;
        this.market = market;
    }

    /** Rebuilds the given universes' rows from the snapshot; universes the server does not prepare are left alone. */
    @Transactional
    public void rebuild(List<String> universes) {
        for (String universe : universes) {
            WatchlistIndexCatalog.Preset preset = catalog.get(universe);
            List<Long> ids = new ArrayList<>();
            for (WatchlistIndexCatalog.Instrument instrument : preset.constituents()) {
                String symbol = instrument.symbol().toUpperCase(Locale.ROOT);
                long id = assets.findByTickerSymbolIgnoreCase(symbol).map(asset -> asset.getId())
                        .orElseGet(() -> market.upsertStockAsset(symbol, instrument.name(), instrument.exchange(), instrument.currency(),
                                InstrumentType.valueOf(instrument.type())).getId());
                ids.add(id);
            }
            jdbc.update("delete from screen_universe_members where universe_id = ? and not (stock_asset_id = any (?))",
                    universe, ids.toArray(Long[]::new));
            jdbc.batchUpdate("insert into screen_universe_members (universe_id, stock_asset_id) values (?, ?) on conflict do nothing",
                    ids.stream().map(id -> new Object[]{universe, id}).toList());
        }
    }

    /** Decision 8: the universe of watchlist members screened in the last week that no index prepares. */
    public static final String SCREENED = "screened-lists";

    /**
     * Plan §2.11, decision 8: rebuilds {@link #SCREENED} from the watchlists screened in the last 7 days. Their US members
     * that the {@code indexes} don't hold, ranked by how many accounts screened a list holding them, at most {@code max}
     * in all and {@code perAccount} for any one account: a stock several accounts screen is counted toward the one that
     * has used least, so a single account's large lists can't take the whole night. Returns the member count.
     */
    @Transactional
    public int rebuildScreened(List<String> indexes, int max, int perAccount) {
        record Row(long account, long assetId) { }
        List<Row> rows = new ArrayList<>();
        jdbc.query("""
                select distinct r.user_id, a.id, a.ticker_symbol, a.exchange, a.mic_code, a.currency, a.instrument_type
                from screen_runs r
                join watchlists w on w.id = r.watchlist_id and w.user_id = r.user_id
                join watchlist_members m on m.watchlist_id = w.id
                join stock_assets a on a.id = m.stock_asset_id
                where r.universe_kind = 'WATCHLIST' and r.created_at > now() - interval '7 days'
                  and not exists (select 1 from screen_universe_members u where u.stock_asset_id = a.id and u.universe_id = any (?))
                """, row -> {
            if (ScreenUniverses.listing(row.getString(3), row.getString(4), row.getString(5), row.getString(6), row.getString(7))
                    == ScreenUniverses.Listing.US) {
                rows.add(new Row(row.getLong(1), row.getLong(2)));
            }
        }, (Object) indexes.toArray(String[]::new));
        java.util.Map<Long, java.util.Set<Long>> accounts = new java.util.HashMap<>();
        rows.forEach(row -> accounts.computeIfAbsent(row.assetId(), id -> new java.util.TreeSet<>()).add(row.account()));
        List<Long> ranked = accounts.keySet().stream()
                .sorted(java.util.Comparator.<Long>comparingInt(id -> -accounts.get(id).size()).thenComparing(id -> id))
                .toList();
        java.util.Map<Long, Integer> used = new java.util.HashMap<>();
        List<Long> chosen = new ArrayList<>();
        for (long assetId : ranked) {
            if (chosen.size() >= max) break;
            accounts.get(assetId).stream()
                    .filter(account -> used.getOrDefault(account, 0) < perAccount)
                    .min(java.util.Comparator.<Long>comparingInt(account -> used.getOrDefault(account, 0)).thenComparing(account -> account))
                    .ifPresent(account -> {
                        used.merge(account, 1, Integer::sum);
                        chosen.add(assetId);
                    });
        }
        jdbc.update("delete from screen_universe_members where universe_id = ? and not (stock_asset_id = any (?))",
                SCREENED, chosen.toArray(Long[]::new));
        jdbc.batchUpdate("insert into screen_universe_members (universe_id, stock_asset_id) values (?, ?) on conflict do nothing",
                chosen.stream().map(id -> new Object[]{SCREENED, id}).toList());
        return chosen.size();
    }

    /** Switched off: screened lists are no longer prepared. */
    public void clearScreened() {
        jdbc.update("delete from screen_universe_members where universe_id = ?", SCREENED);
    }

    /** Distinct stocks in the snapshot for the given universes, before any rebuild. */
    public int snapshotSize(List<String> universes) {
        java.util.Set<String> symbols = new java.util.HashSet<>();
        for (String universe : universes) {
            for (WatchlistIndexCatalog.Instrument instrument : catalog.get(universe).constituents()) symbols.add(instrument.symbol().toUpperCase(Locale.ROOT));
        }
        return symbols.size();
    }

    public int count(String universe) {
        Integer count = jdbc.queryForObject("select count(*) from screen_universe_members where universe_id = ?", Integer.class, universe);
        return count == null ? 0 : count;
    }
}
