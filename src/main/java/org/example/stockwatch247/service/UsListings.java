package org.example.stockwatch247.service;

import org.example.stockwatch247.market.MarketListingSymbols;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * Whether a symbol is a stock or ETF listed on a US exchange, the only data a shared chart may show for now
 * (docs/charting-multichart-replay-sharing-plan.md §4.3, §9: other markets need extra data licences). It fails
 * closed: a symbol without stored metadata, on an unknown or OTC venue, in another currency or of another
 * instrument type is refused. It deliberately does not reuse the chart's metadata-repair heuristic, which accepts
 * OTC and country-only matches.
 */
@Component
public class UsListings {
    /** US exchanges: Nasdaq (all tiers), NYSE, NYSE American, NYSE Arca, Cboe BZX and IEX. OTC venues are not listed. */
    public static final Set<String> US_EXCHANGES = Set.of("XNAS", "XNCM", "XNMS", "XNGS", "XNYS", "XASE", "ARCX", "BATS", "IEXG");
    /**
     * Exchange names a US listing carries when it has no venue code: imports create assets from reviewed index snapshots
     * with the exchange only, so a null venue code is normal for them.
     */
    public static final Set<String> US_EXCHANGE_NAMES = Set.of("NASDAQ", "NASDAQGS", "NASDAQGM", "NASDAQCM", "NYSE", "NYSE ARCA",
            "NYSEARCA", "NYSE AMERICAN", "NYSE MKT", "AMEX", "BATS", "CBOE", "CBOE BZX", "IEX", "US");

    /**
     * Whether stored metadata places a listing outside the US exchanges: another currency, or another venue's code. This is
     * for tickers known to be US ones, such as index members, whose stored row may be another market's listing under the
     * same ticker (RTX in Vienna). Missing details, unfamiliar exchange names ("United States") and the country don't
     * count: US stocks can have them, and a Nasdaq stock's stored country can be wrong (SPCX said Switzerland). False is
     * no proof of a US listing: for that, see {@link #isUsListed}.
     */
    public static boolean isForeignListing(String currency, String micCode) {
        String money = currency == null ? "" : currency.strip();
        String mic = micCode == null ? "" : micCode.strip().toUpperCase(Locale.ROOT);
        return !money.isEmpty() && !"USD".equalsIgnoreCase(money) || !mic.isEmpty() && !US_EXCHANGES.contains(mic);
    }

    /**
     * The venue to look a stock up on when someone opens a search result that names {@code requestedMic}; null means the
     * stored one. One row holds a ticker and its candles, so a US stock's row is not looked up on another market: that
     * turned MNST and RTX into their Vienna listings, in euros.
     */
    public static String venueToLookUp(StockAsset stored, String requestedMic) {
        if (stored == null || requestedMic == null || US_EXCHANGES.contains(requestedMic)) return requestedMic;
        return isStoredAsUs(stored) ? null : requestedMic;
    }

    /** In dollars, and on a US venue code or, without a code, under a US exchange name. */
    private static boolean isStoredAsUs(StockAsset asset) {
        if (asset.getCurrency() == null || !"USD".equalsIgnoreCase(asset.getCurrency().strip())) return false;
        String mic = asset.getMicCode() == null ? "" : asset.getMicCode().strip().toUpperCase(Locale.ROOT);
        if (!mic.isEmpty()) return US_EXCHANGES.contains(mic);
        String exchange = asset.getExchange() == null ? "" : asset.getExchange().strip().toUpperCase(Locale.ROOT);
        return US_EXCHANGE_NAMES.contains(exchange) || "UNITED STATES".equals(exchange);
    }

    private final StockAssetRepository assets;

    public UsListings(StockAssetRepository assets) {
        this.assets = assets;
    }

    public boolean isUsListed(String symbol) {
        if (symbol == null || symbol.isBlank()) return false;
        String ticker = symbol.strip().toUpperCase(Locale.ROOT);
        // Indices (^GSPC), futures and currency pairs (GC=F, EURUSD=X) and non-US venue suffixes (.AX, .L).
        if (ticker.contains("^") || ticker.contains("=") || MarketListingSymbols.mic(ticker) != null) return false;
        StockAsset asset = assets.findByTickerSymbolIgnoreCase(ticker).orElse(null);
        if (asset == null) return false;
        String mic = asset.getMicCode() == null ? "" : asset.getMicCode().strip().toUpperCase(Locale.ROOT);
        InstrumentType type = asset.getInstrumentType();
        return US_EXCHANGES.contains(mic)
                && "USD".equalsIgnoreCase(asset.getCurrency() == null ? "" : asset.getCurrency().strip())
                && (type == InstrumentType.EQUITY || type == InstrumentType.ETF);
    }

    /** The symbol, if it may be shared; otherwise the message the share dialog shows. */
    public String requireUsListed(String symbol) {
        if (!isUsListed(symbol)) throw new UserInputException("Only US-listed stocks and ETFs can be shared for now.");
        return symbol.strip().toUpperCase(Locale.ROOT);
    }
}
