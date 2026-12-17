package org.example.stockwatch247.controller;

import org.example.stockwatch247.service.screener.ScreenRunService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * The market screener page (docs/market-screener-plan.md §6). The page loads its lists, presets and runs from
 * {@code /api/screens}; {@code ?watchlist=} picks a list (the watchlist page's "Screen this list"), {@code ?run=} opens
 * a recent screen. It answers 404 while {@code screener.enabled} is off.
 */
@Controller
public class ScreenerController {
    private final ScreenRunService runs;

    public ScreenerController(ScreenRunService runs) {
        this.runs = runs;
    }

    @GetMapping("/screener")
    public String page(@RequestParam(required = false) Long watchlist, @RequestParam(required = false) String run, Model model) {
        if (!runs.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        model.addAttribute("selectedWatchlist", watchlist);
        model.addAttribute("openedRun", run != null && run.matches("[0-9a-fA-F-]{36}") ? run : null);
        return "screener";
    }
}
