package org.example.stockwatch247.controller;

import org.example.stockwatch247.i18n.Messages;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.CurrentAccount;
import org.example.stockwatch247.service.results.CustomAlertResults;
import org.example.stockwatch247.service.results.SignalResult;
import org.example.stockwatch247.service.results.SignalResultGroup;
import org.example.stockwatch247.service.results.SignalResultsFilter;
import org.example.stockwatch247.service.results.SignalResultsQuery;
import org.example.stockwatch247.service.results.SignalResultsReport;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.security.Principal;
import java.util.List;

/**
 * Signal results (docs/signal-results-plan.md): how the account's past signals ended, added up by pattern. With
 * {@code ?pattern=} it shows one pattern and the signals behind its figures.
 */
@Controller
public class SignalResultsController {
    static final int PAGE_SIZE = 50;

    private final UserRepository users;
    private final SignalResultsQuery query;
    private final CustomAlertResults alerts;
    private final Messages messages;

    public SignalResultsController(UserRepository users, SignalResultsQuery query, CustomAlertResults alerts, Messages messages) {
        this.users = users;
        this.query = query;
        this.alerts = alerts;
        this.messages = messages;
    }

    /** Unknown filter values mean no filter, so an old or mistyped address still opens the page. */
    @GetMapping(SignalResultsView.PATH)
    public String page(@RequestParam(required = false) String family, @RequestParam(required = false) String interval,
                       @RequestParam(required = false) String side, @RequestParam(required = false) String plan,
                       @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                       @RequestParam(required = false) String early, @RequestParam(required = false) String pattern,
                       @RequestParam(required = false) String page, Model model, Principal principal) {
        User user = CurrentAccount.find(users, principal.getName()).orElse(null);
        if (user == null) return "redirect:/login";
        SignalResultsFilter filter = SignalResultsFilter.of(family, interval, side, plan, from, to, early, pattern);
        List<SignalResult> signals = query.signals(user.getId());
        SignalResultsReport report = SignalResultsReport.of(signals, filter);
        List<SignalResult> counted = SignalResultsReport.listed(signals, filter);
        model.addAttribute("filter", filter);
        model.addAttribute("report", report);
        model.addAttribute("view", new SignalResultsView(filter, messages, Messages.current()));
        model.addAttribute("anySignals", !signals.isEmpty());
        model.addAttribute("marketName", SignalResultsQuery.MARKET_NAME);
        model.addAttribute("earlyCounted", counted.stream().filter(signal -> signal.group() == SignalResultGroup.EARLY).count());
        // The user's own alerts belong to no pattern family.
        if (filter.family() == null) model.addAttribute("alerts", alerts.report(user.getId(), filter));
        if (filter.pattern() != null) list(model, filter, counted, page);
        return "signal-results";
    }

    private static void list(Model model, SignalResultsFilter filter, List<SignalResult> counted, String asked) {
        int pages = Math.max(1, (counted.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.min(pages - 1, asked != null && asked.matches("\\d{1,6}") ? Integer.parseInt(asked) : 0);
        model.addAttribute("listed", counted.subList(page * PAGE_SIZE, Math.min(counted.size(), (page + 1) * PAGE_SIZE)));
        model.addAttribute("listPage", page + 1);
        model.addAttribute("listPages", pages);
        model.addAttribute("listUrl", SignalResultsView.address(filter, page));
        model.addAttribute("previousUrl", page > 0 ? SignalResultsView.address(filter, page - 1) : null);
        model.addAttribute("nextUrl", page + 1 < pages ? SignalResultsView.address(filter, page + 1) : null);
    }
}
