package org.example.stockwatch247.controller;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.ElliottWaveDetectionService;
import org.example.stockwatch247.service.ElliottWaveHierarchyService;
import org.example.stockwatch247.service.ElliottWavePreferencesService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

@RestController
@RequestMapping("/api/stocks")
public class ElliottWaveHierarchyController {
    private final ElliottWaveHierarchyService hierarchyService;
    private UserRepository userRepository;
    private ElliottWavePreferencesService preferencesService;

    public ElliottWaveHierarchyController(ElliottWaveHierarchyService hierarchyService) {
        this.hierarchyService = hierarchyService;
    }

    @Autowired
    void configurePreferences(UserRepository userRepository,
                              ElliottWavePreferencesService preferencesService) {
        this.userRepository = userRepository;
        this.preferencesService = preferencesService;
    }

    private org.example.stockwatch247.service.ReplayPatternRanges replayRanges;

    @Autowired(required = false)
    void configureReplayOverlays(org.example.stockwatch247.service.ReplayPatternRanges replayRanges) {
        this.replayRanges = replayRanges;
    }

    /**
     * The hierarchy as of a candle replay day (plan §8 row 12): the candles complete by the end of {@code asOf}, through
     * the replay job runner, so the request answers 202 while the count runs.
     */
    @GetMapping(value = "/{symbol}/elliott-waves/hierarchy", params = "asOf")
    public org.springframework.http.ResponseEntity<Object> hierarchyAsOf(@PathVariable String symbol,
                                                                        @RequestParam String asOf,
                                                                        Principal principal) {
        if (replayRanges == null) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        long cutoff = replayRanges.hierarchyCutoff(symbol, asOf);
        var rules = rules(principal);
        return replayRanges.answerHierarchy(symbol, cutoff, rules, ElliottWaveHierarchyService.HierarchyView.class,
                principal, () -> hierarchyService.build(symbol, cutoff, rules.get(0), rules.get(1), rules.get(2)));
    }

    /** The account's monthly, weekly and daily Elliott rules (factory rules are null). */
    private java.util.List<ElliottWaveDetectionService.DetectionRules> rules(Principal principal) {
        java.util.List<ElliottWaveDetectionService.DetectionRules> rules = new java.util.ArrayList<>(
                java.util.Arrays.asList(null, null, null));
        if (principal != null && userRepository != null && preferencesService != null) {
            var user = org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).orElse(null);
            if (user != null) {
                var preferences = preferencesService.get(user);
                rules.set(0, preferences.profile(TimeInterval.MONTHLY).rules());
                rules.set(1, preferences.profile(TimeInterval.WEEKLY).rules());
                rules.set(2, preferences.profile(TimeInterval.DAILY).rules());
            }
        }
        return rules;
    }

    @GetMapping("/{symbol}/elliott-waves/hierarchy")
    public ElliottWaveHierarchyService.HierarchyView hierarchy(
            @PathVariable String symbol,
            @RequestParam(required = false) Long asOfExclusive,
            Principal principal) {
        ElliottWaveDetectionService.DetectionRules monthlyRules = null;
        ElliottWaveDetectionService.DetectionRules weeklyRules = null;
        ElliottWaveDetectionService.DetectionRules dailyRules = null;
        if (principal != null && userRepository != null && preferencesService != null) {
            var user = org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).orElse(null);
            if (user != null) {
                var preferences = preferencesService.get(user);
                monthlyRules = preferences.profile(TimeInterval.MONTHLY).rules();
                weeklyRules = preferences.profile(TimeInterval.WEEKLY).rules();
                dailyRules = preferences.profile(TimeInterval.DAILY).rules();
            }
        }
        return hierarchyService.build(symbol, asOfExclusive, monthlyRules, weeklyRules, dailyRules);
    }
}
