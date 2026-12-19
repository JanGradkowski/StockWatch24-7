package org.example.stockwatch247.controller;

import org.example.stockwatch247.service.screener.ScreenRunService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * The market screener page (docs/market-screener-plan.md §6). The page loads its lists, presets and runs from
 * {@code /api/screens}; {@code ?watchlist=} picks a list (the watchlist page's "Screen this list"), {@code ?run=} opens
 * a recent screen, and {@code /screener/saved/{id}} one of the account's saved screens (chosen, not run). It answers
 * 404 while {@code screener.enabled} is off.
 */
@Controller
public class ScreenerController {
    private final ScreenRunService runs;

    public ScreenerController(ScreenRunService runs) {
        this.runs = runs;
    }

    /**
     * PR F: {@code ?alert=} opens the "Your rule" tab on one of the account's alerts (an alert page's "Find stocks that
     * match now"), and {@code ?from=builder} on the rule the builder left in this browser.
     */
    @GetMapping("/screener")
    public String page(@RequestParam(required = false) Long watchlist, @RequestParam(required = false) String run,
                       @RequestParam(required = false) Long alert, @RequestParam(required = false) String from, Model model) {
        if (!runs.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        model.addAttribute("selectedWatchlist", watchlist);
        model.addAttribute("openedRun", run != null && run.matches("[0-9a-fA-F-]{36}") ? run : null);
        model.addAttribute("openedAlert", alert);
        model.addAttribute("fromBuilder", "builder".equals(from));
        return "screener";
    }

    /** The page with the Saved tab open on this screen; the page finds it among the account's own saved screens. */
    @GetMapping("/screener/saved/{id}")
    public String saved(@PathVariable long id, Model model) {
        if (!runs.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        model.addAttribute("openedSaved", id);
        return "screener";
    }
}
