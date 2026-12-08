package org.example.stockwatch247.controller;

import org.example.stockwatch247.config.ChartFeatures;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.example.stockwatch247.service.ReplayDates;
import org.example.stockwatch247.service.ReplayService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Candle replay (docs/charting-multichart-replay-sharing-plan.md §4.1). Every input is checked: market symbols,
 * daily/weekly/monthly intervals only, and replay days within the stored history up to yesterday. Each endpoint has
 * its own rate-limit bucket in {@code RateLimitFilter}, and all of them answer 404 while
 * {@code charts.replay.enabled} is off.
 */
@RestController
@RequestMapping("/api/replay")
public class ReplayController {
    private final ChartFeatures features;
    private final ReplayService replay;
    private final ReplayDates dates;

    public ReplayController(ChartFeatures features, ReplayService replay, ReplayDates dates) {
        this.features = features;
        this.replay = replay;
        this.dates = dates;
    }

    public record RevealRequest(String asOf, String until, List<RevealSlotRequest> slots) { }

    public record RevealSlotRequest(String symbol, String interval, List<IndicatorConfiguration> indicators) { }

    public record RevealResponse(String asOf, String until, List<ReplayService.RevealedSlot> slots) { }

    /**
     * The bars after the replay day {@code asOf} up to the end of {@code until}, at most 60 per chart, with the values
     * of the causal indicators on them.
     */
    @PostMapping("/reveal")
    public RevealResponse reveal(@RequestBody RevealRequest request) {
        requireEnabled();
        if (request == null) throw new IllegalArgumentException("A reveal request is required.");
        LocalDate asOf = SecurityInputValidator.requireAsOfDate(request.asOf());
        LocalDate until = SecurityInputValidator.requireAsOfDate(request.until());
        if (!until.isAfter(asOf)) throw new IllegalArgumentException("The reveal must end after the replay day.");
        List<ReplayService.RevealedSlot> slots = new ArrayList<>();
        for (RevealSlotRequest slot : slots(request.slots())) {
            String symbol = SecurityInputValidator.requireMarketSymbol(slot.symbol());
            String interval = SecurityInputValidator.requireChartInterval(slot.interval());
            dates.requireReplayable(asOf, symbol, interval);
            dates.requireReplayable(until, symbol, interval);
            slots.add(replay.reveal(asOf, until, new ReplayService.RevealSlot(symbol, interval, slot.indicators())));
        }
        return new RevealResponse(asOf.toString(), until.toString(), List.copyOf(slots));
    }

    public record IndicatorsRequest(String asOf, List<IndicatorSlotRequest> slots) { }

    public record IndicatorSlotRequest(String symbol, String interval, Long from, Long to, Long visibleFrom,
                                       Long visibleTo, List<IndicatorConfiguration> indicators) { }

    public record IndicatorsResponse(String asOf, List<IndicatorBatchView> slots) { }

    /** Every chart's indicators recalculated as of the replay day, in one request (the client sends at most one per 2 s). */
    @PostMapping("/indicators")
    public IndicatorsResponse indicators(@RequestBody IndicatorsRequest request) {
        requireEnabled();
        if (request == null) throw new IllegalArgumentException("An indicator request is required.");
        LocalDate asOf = SecurityInputValidator.requireAsOfDate(request.asOf());
        List<IndicatorBatchView> views = new ArrayList<>();
        for (IndicatorSlotRequest slot : slots(request.slots())) {
            String symbol = SecurityInputValidator.requireMarketSymbol(slot.symbol());
            String interval = SecurityInputValidator.requireChartInterval(slot.interval());
            dates.requireReplayable(asOf, symbol, interval);
            views.add(replay.indicatorsAsOf(asOf, new ReplayService.IndicatorSlot(symbol, interval, slot.from(), slot.to(),
                    slot.visibleFrom(), slot.visibleTo(), slot.indicators())));
        }
        return new IndicatorsResponse(asOf.toString(), List.copyOf(views));
    }

    private void requireEnabled() {
        if (!features.replay()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static <T> List<T> slots(List<T> slots) {
        if (slots == null || slots.isEmpty() || slots.size() > ReplayService.MAX_SLOTS
                || slots.stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("A replay request covers one to three charts.");
        }
        return slots;
    }
}
