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
