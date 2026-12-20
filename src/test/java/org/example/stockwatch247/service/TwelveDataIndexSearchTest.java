package org.example.stockwatch247.service;

import tools.jackson.databind.ObjectMapper;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TwelveDataIndexSearchTest {

    @Test
    void yahooFinanceAnswersWhenTwelveDataSearchCannot() {
        StockAssetRepository repository = mock(StockAssetRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        // No key: Twelve Data refuses before any request.
        TwelveDataService service = new TwelveDataService(
                new RestTemplate(), tools.jackson.databind.json.JsonMapper.builder().build(), repository, "", "https://api.twelvedata.com");
        YahooFinanceService yahoo = mock(YahooFinanceService.class);
        when(yahoo.searchSymbols(org.mockito.ArgumentMatchers.anyString())).thenReturn(List.of(Map.of(
                "symbol", "ZXQW", "name", "Example Holdings", "region", "NASDAQ", "micCode", "XNAS", "provider", "YAHOO_FINANCE")));
        service.useYahooFinance(yahoo);

        assertThat(service.searchSymbols("ZXQW")).anySatisfy(suggestion -> assertThat(suggestion)
                .containsEntry("symbol", "ZXQW").containsEntry("provider", "YAHOO_FINANCE"));
    }

    @Test
    void returnsBuiltInIndexSuggestionWhenProviderSearchIsUnavailable() {
        StockAssetRepository repository = mock(StockAssetRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        TwelveDataService service = new TwelveDataService(
                new RestTemplate(), tools.jackson.databind.json.JsonMapper.builder().build(), repository, "", "https://api.twelvedata.com");

        List<Map<String, Object>> suggestions = service.searchSymbols("SPX");

        assertThat(suggestions).isNotEmpty();
        assertThat(suggestions.getFirst())
                .containsEntry("symbol", "^GSPC")
                .containsEntry("name", "S&P 500")
                .containsEntry("instrumentType", "INDEX");
        verify(repository, never()).save(any());
    }

    @Test
    void providerSuggestionsRemainReadOnlyUntilAListingIsOpened() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        StockAssetRepository repository = mock(StockAssetRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        server.expect(request -> assertThat(request.getURI().getPath()).endsWith("/symbol_search"))
                .andRespond(withSuccess("""
                        {
                          "data": [{
                            "symbol": "DNPW",
                            "instrument_name": "Dino Polska S.A.",
                            "exchange": "Warsaw Stock Exchange",
                            "mic_code": "XWAR",
                            "country": "Poland",
                            "currency": "PLN",
                            "instrument_type": "Common Stock"
                          }],
                          "status": "ok"
                        }
                        """, MediaType.APPLICATION_JSON));
        TwelveDataService service = new TwelveDataService(
                restTemplate, tools.jackson.databind.json.JsonMapper.builder().build(), repository, "test-key", "https://api.twelvedata.com");

        List<Map<String, Object>> suggestions = service.searchSymbols("Dino");

        assertThat(suggestions).anySatisfy(suggestion -> assertThat(suggestion)
                .containsEntry("symbol", "DNPW.WA")
                .containsEntry("micCode", "XWAR")
                .containsEntry("currency", "PLN"));
        verify(repository, never()).save(any());
        server.verify();
    }

    @Test
    void providerMetadataDoesNotMoveAnExactCatalogAliasBehindPrefixMatches() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        StockAssetRepository repository = mock(StockAssetRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        server.expect(request -> assertThat(request.getURI().getPath()).endsWith("/symbol_search"))
                .andRespond(withSuccess("""
                        {
                          "data": [
                            {
                              "symbol": "SPX3",
                              "instrument_name": "3x Long Space Index ETP",
                              "exchange": "MTA",
                              "mic_code": "XMIL",
                              "currency": "EUR",
                              "instrument_type": "ETF"
                            },
                            {
                              "symbol": "^GSPC",
                              "instrument_name": "S&P 500",
                              "exchange": "S&P Index",
                              "mic_code": "SNPX",
                              "country": "United States",
                              "currency": "USD",
                              "instrument_type": "Index"
                            }
                          ],
                          "status": "ok"
                        }
                        """, MediaType.APPLICATION_JSON));
        TwelveDataService service = new TwelveDataService(
                restTemplate, tools.jackson.databind.json.JsonMapper.builder().build(), repository, "test-key", "https://api.twelvedata.com");

        List<Map<String, Object>> suggestions = service.searchSymbols("SPX");

        assertThat(suggestions.getFirst())
                .containsEntry("symbol", "^GSPC")
                .containsEntry("micCode", "SNPX")
                .containsEntry("instrumentType", "INDEX");
        verify(repository, never()).save(any());
        server.verify();
    }

    @Test
    void qualifiedListingMetadataUsesLocalSymbolAndKeepsItsExchangeDuringFallback() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        StockAssetRepository repository = mock(StockAssetRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        server.expect(request -> {
            assertThat(request.getURI().getPath()).endsWith("/time_series");
            assertThat(request.getURI().getQuery()).contains("symbol=ASML", "mic_code=XAMS").doesNotContain("ASML.AS");
        }).andRespond(withSuccess("{\"status\":\"error\",\"message\":\"No series metadata\"}", MediaType.APPLICATION_JSON));
        server.expect(request -> {
            assertThat(request.getURI().getPath()).endsWith("/symbol_search");
            assertThat(request.getURI().getQuery()).contains("symbol=ASML").doesNotContain("ASML.AS");
        }).andRespond(withSuccess("""
                {"data":[
                  {"symbol":"ASML","instrument_name":"US ADR","exchange":"NASDAQ","mic_code":"XNAS","currency":"USD","instrument_type":"Common Stock"},
                  {"symbol":"ASML","instrument_name":"ASML Holding","exchange":"Euronext Amsterdam","mic_code":"XAMS","currency":"EUR","instrument_type":"Common Stock"}
                ]}
                """, MediaType.APPLICATION_JSON));
        TwelveDataService service = new TwelveDataService(restTemplate,
                tools.jackson.databind.json.JsonMapper.builder().build(), repository, "test-key", "https://api.twelvedata.com");
        var listing = service.refreshStockAssetMetadata("ASML.AS");
        assertThat(listing.getTickerSymbol()).isEqualTo("ASML.AS");
        assertThat(listing.getCurrency()).isEqualTo("EUR");
        assertThat(listing.getMicCode()).isEqualTo("XAMS");
        server.verify();
    }
}
