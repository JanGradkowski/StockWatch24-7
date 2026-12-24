package org.example.stockwatch247.service;

import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Yahoo's company-name check for assets without a venue code: a member of a US index in the real, reviewed snapshot is
 * trusted by its exact ticker, and everything else still has to match by name.
 */
class YahooIndexMemberTest {
    private final RestTemplate rest = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(rest).ignoreExpectOrder(true).build();
    private final StockAssetRepository assets = mock(StockAssetRepository.class);
    private final WatchlistIndexCatalog catalog = new WatchlistIndexCatalog(new ObjectMapper());

    YahooIndexMemberTest() throws IOException { }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "KO   | Coca-Cola    | NYSE   | The Coca-Cola Company",
            "WAB  | Wabtec       | NYSE   | Westinghouse Air Brake Technologies Corporation",
            "MGM  | MGM Resorts  | NYSE   | MGM Resorts International",
            "ODFL | Old Dominion | NASDAQ | Old Dominion Freight Line, Inc."})
    void anIndexMembersShortNameNeedNotMatchYahoos(String ticker, String name, String exchange, String yahooName) {
        StockAsset asset = asset(ticker, name, exchange, "USD");
        yahooAnswers(ticker, yahooName, "USD", "EQUITY");

        assertThat(service().getTimeSeries(ticker, "1d", 10)).singleElement()
                .satisfies(bar -> assertThat(bar.providerSymbol()).isEqualTo(ticker));
        assertThat(service().getQuote(ticker)).isPresent();
        verify(assets).save(asset);
    }

    @Test
    void anAssetOutsideTheIndexesKeepsTheNameCheck() {
        assertThat(catalog.instrument("ZZTOP")).isNull();
        asset("ZZTOP", "Old Owner", "NYSE", "USD");
        yahooAnswers("ZZTOP", "New Owner Holdings, Inc.", "USD", "EQUITY");
        assertRejected("ZZTOP", "different company");
    }

    @Test
    void aNonUsListingUnderAnIndexTickerKeepsTheNameCheck() {
        // The exchange name alone says so: neither row has a venue code.
        asset("KO", "Coca-Cola", "VSE", "USD");
        yahooAnswers("KO", "The Coca-Cola Company", "USD", "EQUITY");
        assertRejected("KO", "different company");

        StockAsset inEuros = asset("KO", "Coca-Cola", "NYSE", "EUR");
        assertRejected("KO", "different company");

        // A venue code or a country outside the US decides over the exchange name.
        inEuros.setCurrency("USD");
        inEuros.setMicCode("XWBO");
        assertRejected("KO", "could not retrieve candle data");
        inEuros.setMicCode(null);
        inEuros.setCountry("Austria");
        assertRejected("KO", "different company");
    }

    @Test
    void aMemberOfANonUsIndexKeepsTheNameCheck() {
        assertThat(catalog.instrument("SAP.DE")).isNotNull();
        asset("SAP.DE", "Old Owner", "XETRA", "EUR");
        yahooAnswers("SAP.DE", "SAP SE", "EUR", "EQUITY");
        assertRejected("SAP.DE", "different company");
    }

    @Test
    void anIndexMembersCurrencyAndTypeAreStillChecked() {
        asset("KO", "Coca-Cola", "NYSE", "USD");
        yahooAnswers("KO", "The Coca-Cola Company", "EUR", "EQUITY");
        assertRejected("KO", "uses EUR instead of USD");

        asset("BA", "Boeing", "NYSE", "USD");
        yahooAnswers("BA", "The Boeing Company", "USD", "ETF");
        assertRejected("BA", "different instrument type");
    }

    @Test
    void anotherSymbolForAnIndexMemberKeepsTheNameCheck() {
        asset("KO", "Coca-Cola", "NYSE", "USD");
        server.expect(ExpectedCount.manyTimes(), requestTo(containsString("/v8/finance/chart/KO?")))
                .andRespond(withSuccess("{\"chart\":{\"result\":null,\"error\":{\"description\":\"No data found\"}}}", MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.min(1), requestTo(containsString("/v8/finance/chart/KO.MX?")))
                .andRespond(withSuccess(chart("KO.MX", "Someone Else S.A.", "USD", "EQUITY"), MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.min(1), requestTo(containsString("/v1/finance/search")))
                .andRespond(withSuccess("""
                        {"quotes":[{"symbol":"KO.MX","longname":"Someone Else S.A.","exchange":"MEX","quoteType":"EQUITY"}]}
                        """, MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> service().getTimeSeries("KO", "1d", 10)).isInstanceOf(IllegalStateException.class);
        server.verify();
        verify(assets, never()).save(any());
    }

    private void assertRejected(String ticker, String reason) {
        assertThatThrownBy(() -> service().getTimeSeries(ticker, "1d", 10)).hasMessageContaining(reason);
        assertThat(service().getQuote(ticker)).isEmpty();
        verify(assets, never()).save(any());
    }

    private YahooFinanceService service() {
        YahooFinanceService service = new YahooFinanceService(rest, new ObjectMapper(), assets, "https://query1.finance.yahoo.com", true);
        service.configureIndexCatalog(catalog);
        return service;
    }

    /** An asset as the index import creates it: an exchange name, but no venue code and no country. */
    private StockAsset asset(String ticker, String name, String exchange, String currency) {
        StockAsset asset = new StockAsset();
        asset.setTickerSymbol(ticker);
        asset.setCompanyName(name);
        asset.setExchange(exchange);
        asset.setCurrency(currency);
        asset.setInstrumentType(InstrumentType.EQUITY);
        when(assets.findByTickerSymbolIgnoreCase(ticker)).thenReturn(Optional.of(asset));
        when(assets.save(any())).thenAnswer(call -> call.getArgument(0));
        return asset;
    }

    /** Yahoo has this ticker only; its search finds nothing and other listings have no data. */
    private void yahooAnswers(String ticker, String name, String currency, String type) {
        server.reset();
        server.expect(ExpectedCount.manyTimes(), requestTo(containsString("/v8/finance/chart/" + ticker + "?")))
                .andRespond(withSuccess(chart(ticker, name, currency, type), MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.manyTimes(), requestTo(containsString("/v1/finance/search")))
                .andRespond(withSuccess("{\"quotes\":[]}", MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.manyTimes(), requestTo(containsString("/v8/finance/chart/" + ticker + ".")))
                .andRespond(withSuccess("{\"chart\":{\"result\":null,\"error\":{\"description\":\"No data found\"}}}", MediaType.APPLICATION_JSON));
    }

    private static String chart(String symbol, String name, String currency, String type) {
        return """
                {"chart":{"result":[{"meta":{"symbol":"%s","currency":"%s","longName":"%s","instrumentType":"%s",
                 "exchangeName":"NYQ","fullExchangeName":"NYSE","exchangeTimezoneName":"America/New_York",
                 "regularMarketPrice":104,"chartPreviousClose":100,"dataGranularity":"1d"},
                 "timestamp":[1790002800],"indicators":{"quote":[{"open":[100],"high":[105],"low":[99],"close":[104],"volume":[1000]}]}}],"error":null}}
                """.formatted(symbol, currency, name, type);
    }
}
