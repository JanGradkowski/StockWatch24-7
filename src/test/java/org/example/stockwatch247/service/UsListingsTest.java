package org.example.stockwatch247.service;

import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Shared charts show US-listed stocks and ETFs only (plan §4.3, N7), and anything unknown is refused. */
class UsListingsTest {
    private final StockAssetRepository assets = mock(StockAssetRepository.class);
    private final UsListings listings = new UsListings(assets);

    private void stored(String symbol, String mic, String currency, InstrumentType type) {
        StockAsset asset = new StockAsset();
        asset.setTickerSymbol(symbol);
        asset.setMicCode(mic);
        asset.setCurrency(currency);
        asset.setInstrumentType(type);
        when(assets.findByTickerSymbolIgnoreCase(symbol)).thenReturn(Optional.of(asset));
    }

    @Test
    void stocksAndEtfsOnUsExchangesInDollarsAreListed() {
        when(assets.findByTickerSymbolIgnoreCase(anyString())).thenReturn(Optional.empty());
        stored("AAPL", "XNGS", "USD", InstrumentType.EQUITY);
        stored("SPY", "ARCX", "USD", InstrumentType.ETF);
        // An ADR trades on a US exchange in dollars, so it can be shared.
        stored("ASML", "XNAS", "USD", InstrumentType.EQUITY);
        stored("BRK.B", "XNYS", "usd", InstrumentType.EQUITY);

        assertThat(listings.isUsListed("AAPL")).isTrue();
        assertThat(listings.isUsListed(" spy ")).isTrue();
        assertThat(listings.isUsListed("ASML")).isTrue();
        assertThat(listings.isUsListed("BRK.B")).isTrue();
        assertThat(listings.requireUsListed("aapl")).isEqualTo("AAPL");
    }

    @Test
    void everythingElseIsRefused() {
        when(assets.findByTickerSymbolIgnoreCase(anyString())).thenReturn(Optional.empty());
        // Non-US venues by suffix, even with metadata that looks American.
        stored("BHP.AX", "XNYS", "USD", InstrumentType.EQUITY);
        stored("VOD.L", "XLON", "GBP", InstrumentType.EQUITY);
        // Indices, futures and currency pairs pass the symbol pattern but are not stocks.
        stored("^GSPC", "XNYS", "USD", InstrumentType.INDEX);
        stored("GC=F", "XNYS", "USD", InstrumentType.OTHER);
        stored("EURUSD=X", "XNYS", "USD", InstrumentType.OTHER);
        stored("OTCX", "OTCM", "USD", InstrumentType.EQUITY);
        stored("NOMIC", null, "USD", InstrumentType.EQUITY);
        stored("EURO", "XNYS", "EUR", InstrumentType.EQUITY);
        stored("SPX", "XNYS", "USD", InstrumentType.INDEX);
        stored("ODD", "XNAS", "USD", InstrumentType.OTHER);
        stored("NOCCY", "XNAS", null, InstrumentType.EQUITY);

        for (String symbol : new String[]{"BHP.AX", "VOD.L", "^GSPC", "GC=F", "EURUSD=X", "OTCX", "NOMIC", "EURO", "SPX",
                "ODD", "NOCCY", "UNSTORED", "", "  "}) {
            assertThat(listings.isUsListed(symbol)).as(symbol).isFalse();
        }
        assertThat(listings.isUsListed(null)).isFalse();
        assertThatThrownBy(() -> listings.requireUsListed("VOD.L"))
                .isInstanceOf(UserInputException.class)
                .hasMessage("Only US-listed stocks and ETFs can be shared for now.");
    }

    @Test
    void aForeignListingIsKnownByItsCurrencyOrVenueCodeOnly() {
        assertThat(UsListings.isForeignListing("EUR", "XWBO")).isTrue();
        assertThat(UsListings.isForeignListing("EUR", null)).isTrue();
        assertThat(UsListings.isForeignListing("USD", "XLON")).isTrue();
        assertThat(UsListings.isForeignListing(" usd ", " xnys ")).isFalse();
        // An index import stores neither a venue code nor a country, and older rows can lack the currency.
        assertThat(UsListings.isForeignListing("USD", null)).isFalse();
        assertThat(UsListings.isForeignListing(null, " ")).isFalse();
    }

    private static StockAsset row(String exchange, String mic, String currency) {
        StockAsset asset = new StockAsset();
        asset.setExchange(exchange);
        asset.setMicCode(mic);
        asset.setCurrency(currency);
        return asset;
    }

    @Test
    void aUsStocksRowIsNotLookedUpOnAnotherMarket() {
        assertThat(UsListings.venueToLookUp(row("NASDAQ", "XNGS", "USD"), "XWBO")).isNull();
        // Index imports store the exchange name only, and Agilent's row says "United States".
        assertThat(UsListings.venueToLookUp(row("NYSE", null, "USD"), "XMEX")).isNull();
        assertThat(UsListings.venueToLookUp(row("United States", null, "USD"), "XWBO")).isNull();

        assertThat(UsListings.venueToLookUp(row("NASDAQ", "XNGS", "USD"), "XNAS")).as("another US venue code").isEqualTo("XNAS");
        assertThat(UsListings.venueToLookUp(row("VSE", "XWBO", "EUR"), "XWBO")).as("a stock of that market").isEqualTo("XWBO");
        assertThat(UsListings.venueToLookUp(row("UNKNOWN", null, "USD"), "XWBO")).as("nothing known yet").isEqualTo("XWBO");
        assertThat(UsListings.venueToLookUp(row("BCBA", null, "USD"), "XBUE")).as("dollars on a foreign market").isEqualTo("XBUE");
        assertThat(UsListings.venueToLookUp(null, "XWBO")).as("no row yet").isEqualTo("XWBO");
        assertThat(UsListings.venueToLookUp(row("NASDAQ", "XNGS", "USD"), null)).isNull();
    }
}
