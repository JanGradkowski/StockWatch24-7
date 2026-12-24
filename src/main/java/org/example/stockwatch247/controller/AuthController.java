package org.example.stockwatch247.controller;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.example.stockwatch247.i18n.Messages;
import org.example.stockwatch247.service.AlertRuleService;
import org.example.stockwatch247.service.AlertViews;
import org.example.stockwatch247.service.ActivityArchiveQuery;
import org.example.stockwatch247.service.SignalArchiveFilter;
import org.example.stockwatch247.service.EmailVerificationService;
import org.example.stockwatch247.service.SignalScoringPreferencesService;
import org.example.stockwatch247.service.TechnicalOutlookTrackingService;
import org.example.stockwatch247.service.congress.CongressionalActivityService;
import org.example.stockwatch247.service.insider.InsiderActivityService;
import org.example.stockwatch247.service.results.SignalResultsFilter;
import org.example.stockwatch247.service.results.SignalResultsQuery;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Controller;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.security.Principal;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;



@Controller
public class AuthController {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AuthController.class);
    @Autowired
    private org.example.stockwatch247.service.WatchlistService watchlists;
    private static final int ACTIVITY_ARCHIVE_PAGE_SIZE = 25;
    private final UserRepository userRepository;
    private final AlertRuleService alertRuleService;
    private final CongressionalActivityService congressionalActivityService;
    private final InsiderActivityService insiderActivityService;
    private final PasswordEncoder passwordEncoder;
    private final EmailVerificationService emailVerificationService;
    private final SignalScoringPreferencesService scoringPreferencesService;
    private TechnicalOutlookTrackingService technicalOutlookTrackingService;
    private final String dummyPasswordHash;
    @Autowired
    public AuthController(UserRepository userRepository,
                          AlertRuleService alertRuleService,
                          CongressionalActivityService congressionalActivityService,
                          InsiderActivityService insiderActivityService,
                          PasswordEncoder passwordEncoder,
                          EmailVerificationService emailVerificationService,
                          SignalScoringPreferencesService scoringPreferencesService) {
        this.userRepository = userRepository;
        this.alertRuleService = alertRuleService;
        this.congressionalActivityService = congressionalActivityService;
        this.insiderActivityService = insiderActivityService;
        this.passwordEncoder = passwordEncoder;
        this.emailVerificationService = emailVerificationService;
        this.scoringPreferencesService = scoringPreferencesService;
        this.dummyPasswordHash = passwordEncoder.encode("nonexistent-account-timing-equalizer");
    }

    public AuthController(UserRepository userRepository,
                          AlertRuleService alertRuleService,
                          CongressionalActivityService congressionalActivityService,
                          InsiderActivityService insiderActivityService,
                          PasswordEncoder passwordEncoder,
                          EmailVerificationService emailVerificationService) {
        this(userRepository, alertRuleService, congressionalActivityService, insiderActivityService,
                passwordEncoder, emailVerificationService, null);
    }

    @Autowired
    void configureTechnicalOutlookTracking(TechnicalOutlookTrackingService trackingService) {
        this.technicalOutlookTrackingService = trackingService;
    }

    @Autowired(required = false)
    private org.example.stockwatch247.service.ChartAlertService chartAlertService;
    @Autowired(required = false)
    private ActivityArchiveQuery activityArchiveQuery;
    @Autowired(required = false)
    private SignalResultsQuery signalResults;
    @Autowired(required = false)
    private Messages messages;
    @Autowired(required = false)
    private org.example.stockwatch247.service.UnreadCountService unreadCounts;
    @Autowired(required = false)
    private org.example.stockwatch247.service.HomeStocksService homeStocks;
    @Autowired(required = false)
    private org.example.stockwatch247.service.DemoPortfolioService demoPortfolio;
    /** Already signed in, the login and signup forms have nothing to offer, so the dashboard opens. */
    @GetMapping("/login")
    public String loginPage(Principal principal) {return principal == null ? "login" : "redirect:/home";}

    @GetMapping("/signup")
    public String signupPage(Principal principal) {return principal == null ? "signup" : "redirect:/home";}

    @GetMapping("/resend-verification")
    public String resendVerificationPage() {return "resend-verification";}

    @PostMapping("/signup")
    public String processSignup(
            @RequestParam String firstName,
            @RequestParam String lastName,
            @RequestParam String email,
            @RequestParam String password,
            @RequestParam(defaultValue = User.DEFAULT_ELLIOTT_MOTIVE_COLOR) String elliottMotiveColor,
            @RequestParam(defaultValue = User.DEFAULT_ELLIOTT_CORRECTIVE_COLOR) String elliottCorrectiveColor,
            Model model
    ){
        final String normalizedFirstName;
        final String normalizedLastName;
        final String normalizedEmail;
        final String normalizedMotiveColor;
        final String normalizedCorrectiveColor;
        try {
            normalizedFirstName = SecurityInputValidator.requirePersonName(firstName);
            normalizedLastName = SecurityInputValidator.requirePersonName(lastName);
            normalizedEmail = SecurityInputValidator.requireEmail(email);
            SecurityInputValidator.requirePassword(password);
            normalizedMotiveColor = SecurityInputValidator.requireHexColor(elliottMotiveColor);
            normalizedCorrectiveColor = SecurityInputValidator.requireHexColor(elliottCorrectiveColor);
            if (normalizedMotiveColor.equals(normalizedCorrectiveColor)) {
                throw new IllegalArgumentException("Choose two different Elliott Wave colors.");
            }
        } catch (IllegalArgumentException e) {
            model.addAttribute("error", e.getMessage());
            keepSignupInput(model, firstName, lastName, email, elliottMotiveColor, elliottCorrectiveColor);
            return "signup";
        }

        // Both outcomes hash the password and queue one email, so response time does not reveal
        // whether the address already has an account.
        String passwordHash = passwordEncoder.encode(password);
        User existing = userRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);
        if (existing != null) {
            notifyExistingAccountOwner(existing);
            return registrationRedirect();
        }

        User user = new User();
        user.setFirstName(normalizedFirstName);
        user.setLastName(normalizedLastName);
        user.setEmail(normalizedEmail);
        user.setPasswordHash(passwordHash);
        user.setElliottMotiveColor(normalizedMotiveColor);
        user.setElliottCorrectiveColor(normalizedCorrectiveColor);
        user.setVerified(false);
        // The verification email is sent before any signed-in visit, so remember the signup page's language.
        user.setDetectedLanguage(org.example.stockwatch247.i18n.AppLanguage.of(
                org.example.stockwatch247.i18n.Messages.current()).code());
        try {
            emailVerificationService.registerNewUser(user);
        } catch (org.springframework.dao.DataIntegrityViolationException concurrentSignup) {
            // Another request registered this address first; answer exactly as for an existing account.
            return registrationRedirect();
        } catch (IllegalStateException ignored) {
            model.addAttribute("error", "Verification email could not be sent. Please try again later.");
            keepSignupInput(model, firstName, lastName, email, elliottMotiveColor, elliottCorrectiveColor);
            return "signup";
        }
        return registrationRedirect();
    }

    /** A rejected form comes back with what was typed (never the password), trimmed to the field limits. */
    private static void keepSignupInput(Model model, String firstName, String lastName, String email,
                                        String motiveColor, String correctiveColor) {
        model.addAttribute("signupFirstName", clip(firstName, 100));
        model.addAttribute("signupLastName", clip(lastName, 100));
        model.addAttribute("signupEmail", clip(email, 254));
        model.addAttribute("signupMotiveColor", validColor(motiveColor));
        model.addAttribute("signupCorrectiveColor", validColor(correctiveColor));
    }

    private static String clip(String value, int length) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() <= length ? trimmed : trimmed.substring(0, length);
    }

    private static String validColor(String color) {
        try {
            return SecurityInputValidator.requireHexColor(color);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    @Autowired(required = false)
    private org.example.stockwatch247.security.RequestRateLimiter rateLimiter;
    @Autowired(required = false)
    private org.example.stockwatch247.service.AlertNotificationService notificationService;
    @org.springframework.beans.factory.annotation.Value("${app.public-base-url:http://localhost:8080}")
    private String publicBaseUrl = "http://localhost:8080";

    private void notifyExistingAccountOwner(User existing) {
        if (notificationService == null) return;
        if (rateLimiter != null && !rateLimiter.tryAcquire(
                "signup-existing:" + existing.getId(), 1, java.time.Duration.ofHours(1))) return;
        try {
            notificationService.sendExistingAccountSignupNotice(existing,
                    publicBaseUrl.replaceAll("/+$", "") + "/login");
        } catch (RuntimeException unavailable) {
            // The response must not differ when mail delivery is unavailable.
        }
    }

    @PostMapping("/resend-verification")
    public String processVerificationResend(@RequestParam String email,
                                            @RequestParam String password) {
        String normalizedEmail = null;
        try {
            normalizedEmail = SecurityInputValidator.requireEmail(email);
        } catch (IllegalArgumentException ignored) {
            // Keep the response indistinguishable for invalid and unknown accounts.
        }

        User user = normalizedEmail == null
                ? null
                : userRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);
        String storedHash = user == null ? dummyPasswordHash : user.getPasswordHash();
        String candidate = password != null
                && password.getBytes(StandardCharsets.UTF_8).length <= 72
                ? password
                : "invalid-password-timing-equalizer";
        boolean passwordMatches = passwordEncoder.matches(candidate, storedHash);

        if (user != null && passwordMatches && !user.isVerified()) {
            try {
                emailVerificationService.resendAfterPasswordConfirmation(user.getId());
            } catch (IllegalStateException exception) {
                log.warn("Verification email resend failed.");
            }
        }
        return "redirect:/login?verificationResendRequested=true";
    }

    @GetMapping("/verify-email")
    public String verifyEmail(@RequestParam(required = false) String token) {
        // A link cut short by a mail client arrives without its token; that is an invalid link too.
        return token != null && !token.isBlank() && emailVerificationService.verify(token)
                ? "redirect:/login?verified=true"
                : "redirect:/login?verificationError=true";
    }
    /** Insider and congressional filings get their own page, built from the same dashboard data. */
    @GetMapping("/ticker-alerts")
    public String tickerAlertsPage(Model model, Principal principal) {
        model.addAttribute("dashboardView", "alerts");
        return homePage(model, principal);
    }

    @GetMapping("/home")
    public String homePage(Model model, Principal principal) {
        if (!model.containsAttribute("dashboardView")) model.addAttribute("dashboardView", "technical");
        // We can fetch the full user object using the email from Principal
        User currentUser = org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).orElse(null);

        if (currentUser != null) {
            var trackedCompanies = watchlists == null ? alertRuleService.getActiveCompanyViews(currentUser)
                    : java.util.List.<AlertViews.TrackedCompanyView>of();
            var latestSignals = alertRuleService.getLatestSignalViews(currentUser);
            var latestOutlookChanges = technicalOutlookTrackingService == null
                    ? java.util.List.<TechnicalOutlookTrackingService.LatestOutlookChangeView>of()
                    : technicalOutlookTrackingService.latestUnread(currentUser, 8);
            var latestChartAlerts = chartAlertService == null
                    ? java.util.List.<org.example.stockwatch247.service.ChartAlertService.LatestChartAlertView>of()
                    : chartAlertService.latestUnread(currentUser.getId(), 8);
            var latestSignalItems = Stream.of(
                            latestSignals.stream().map(DashboardLatestSignalView::technical),
                            latestOutlookChanges.stream().map(DashboardLatestSignalView::outlook),
                            latestChartAlerts.stream().map(DashboardLatestSignalView::chartAlert))
                    .flatMap(stream -> stream)
                    .sorted(Comparator.comparing(
                            DashboardLatestSignalView::occurredAt,
                            Comparator.nullsLast(Comparator.reverseOrder())))
                    .limit(5)
                    .toList();
            var congressionalActivities = congressionalActivityService
                    .getLatestDashboardActivity(currentUser, 10);
            var congressionalFollowedStocks = congressionalActivityService
                    .getFollowedStocks(currentUser);
            var insiderActivities = insiderActivityService
                    .getLatestDashboardActivity(currentUser, 10);
            long congressionalUnreadCount = congressionalActivityService
                    .unreadActivityCount(currentUser);
            long insiderUnreadCount = insiderActivityService
                    .unreadActivityCount(currentUser);
            var insiderFollowedStocks = insiderActivityService
                    .getFollowedStocks(currentUser);
            var latestTickerNotifications = Stream.concat(
                            congressionalActivities.stream().map(this::tickerNotification),
                            insiderActivities.stream().map(this::tickerNotification))
                    .sorted(Comparator.comparing(
                            TickerNotificationView::detectedAt,
                            Comparator.nullsLast(Comparator.reverseOrder())))
                    .limit(10)
                    .toList();
            if (watchlists != null) {
                java.util.Set<String> keys = new java.util.HashSet<>();
                latestSignalItems.forEach(item -> {
                    if (item.technicalSignal() != null) keys.add("TECHNICAL:" + item.technicalSignal().id());
                    else if (item.outlookChange() != null) keys.add("OUTLOOK:" + item.outlookChange().id());
                });
                latestTickerNotifications.forEach(item -> keys.add(("INSIDER".equals(item.source()) ? "INSIDER:" : "CONGRESS:") + item.id()));
                model.addAttribute("watchlistOrigins", watchlists.notificationOrigins(currentUser, keys));
            }
            model.addAttribute("firstName", currentUser.getFirstName());
            model.addAttribute("latestSignals", latestSignals);
            model.addAttribute("latestSignalItems", latestSignalItems);
            // The list shows the newest few; the counts say how many are waiting in total.
            var unread = unreadCounts == null ? null : unreadCounts.counts(currentUser);
            model.addAttribute("latestSignalUnreadCount", unread == null ? latestSignalItems.size() : unread.latestSignals());
            model.addAttribute("technicalUnreadCount", unread == null ? latestSignalItems.size() : unread.signals());
            // Custom alerts get their own panel: the newest unread triggers, or the alerts themselves when all is read.
            model.addAttribute("customAlertUnreadCount", unread == null ? 0L : unread.custom());
            model.addAttribute("customAlertTriggers", customAlerts == null ? java.util.List.of() : customAlerts.latestUnread(currentUser, 5));
            model.addAttribute("customAlertSummaries", customAlerts == null ? java.util.List.of() : customAlerts.list(currentUser).stream().limit(6).toList());
            model.addAttribute("congressionalActivities", congressionalActivities);
            model.addAttribute("congressionalUnreadCount", congressionalUnreadCount);
            model.addAttribute("congressionalFollowedStocks", congressionalFollowedStocks);
            model.addAttribute("congressionalFollowedCount", congressionalFollowedStocks.size());
            model.addAttribute("insiderActivities", insiderActivities);
            model.addAttribute("insiderUnreadCount", insiderUnreadCount);
            model.addAttribute("insiderFollowedStocks", insiderFollowedStocks);
            model.addAttribute("insiderFollowedCount", insiderFollowedStocks.size());
            model.addAttribute("latestTickerNotifications", latestTickerNotifications);
            model.addAttribute("tickerNotificationUnreadCount",
                    congressionalUnreadCount + insiderUnreadCount);
            model.addAttribute("trackedInstrumentCount", Stream.of(
                            trackedCompanies.stream().map(AlertViews.TrackedCompanyView::symbol),
                            congressionalFollowedStocks.stream()
                                    .map(CongressionalActivityService.FollowedStockView::symbol),
                            insiderFollowedStocks.stream()
                                    .map(InsiderActivityService.FollowedStockView::symbol))
                    .flatMap(stream -> stream)
                    .map(String::toUpperCase)
                    .distinct()
                    .count());
            model.addAttribute("activeRuleCount", trackedCompanies.stream()
                    .mapToInt(AlertViews.TrackedCompanyView::ruleCount)
                    .sum());
            model.addAttribute("technicalInstrumentCount", trackedCompanies.size());
            if (watchlists != null) {
                var summary = watchlists.technicalSummary(currentUser);
                model.addAttribute("technicalInstrumentCount", summary.get("instruments"));
                model.addAttribute("activeRuleCount", summary.get("rules"));
                model.addAttribute("trackedInstrumentCount", summary.get("tracked"));
            }
            // The overview strip and the demo trading card belong to the technical view only.
            if ("technical".equals(model.getAttribute("dashboardView"))) {
                model.addAttribute("homeStocks", homeStocks == null ? java.util.List.of() : homeStocks.cards(currentUser));
                model.addAttribute("homePortfolio", demoPortfolio == null ? null : demoPortfolio.portfolio(currentUser.getId(), "day"));
            }
        } else {
            model.addAttribute("firstName", "Trader");
            model.addAttribute("technicalInstrumentCount", 0);
            model.addAttribute("latestSignals", java.util.List.of());
            model.addAttribute("latestSignalItems", java.util.List.of());
            model.addAttribute("latestSignalUnreadCount", 0L);
            model.addAttribute("technicalUnreadCount", 0L);
            model.addAttribute("customAlertUnreadCount", 0L);
            model.addAttribute("customAlertTriggers", java.util.List.of());
            model.addAttribute("customAlertSummaries", java.util.List.of());
            model.addAttribute("congressionalActivities", java.util.List.of());
            model.addAttribute("congressionalUnreadCount", 0L);
            model.addAttribute("congressionalFollowedStocks", java.util.List.of());
            model.addAttribute("congressionalFollowedCount", 0);
            model.addAttribute("insiderActivities", java.util.List.of());
            model.addAttribute("insiderUnreadCount", 0L);
            model.addAttribute("insiderFollowedStocks", java.util.List.of());
            model.addAttribute("insiderFollowedCount", 0);
            model.addAttribute("latestTickerNotifications", java.util.List.of());
            model.addAttribute("tickerNotificationUnreadCount", 0L);
            model.addAttribute("trackedInstrumentCount", 0L);
            model.addAttribute("activeRuleCount", 0);
        }

        return "home";
    }

    @GetMapping("/alerts/{alertRuleId}")
    public String alertHistoryPage(@PathVariable Long alertRuleId,
                                   @RequestParam(defaultValue = "date") String sort,
                                   @RequestParam(defaultValue = "desc") String direction,
                                   @RequestParam(defaultValue = "0") int page,
                                   @RequestParam(defaultValue = "all") String state,
                                   @RequestParam(defaultValue = "") String ticker,
                                   Model model,
                                   Principal principal) {
        User currentUser = org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).orElse(null);
        if (currentUser == null) {
            return "redirect:/login";
        }
        var filter = new SignalArchiveFilter(state, ticker);
        model.addAttribute("firstName", currentUser.getFirstName());
        AlertViews.CompanySignalArchive companyArchive = alertRuleService.getCompanySignalArchive(
                currentUser, alertRuleId, sort, direction, page, filter);
        model.addAttribute("companyArchive", companyArchive);
        model.addAttribute("archive", companyArchive.archive());
        archiveNavigation(model, companyArchive.archive(), filter, "/alerts/" + alertRuleId);
        archiveFigures(model, alertRuleService.getCompanySignalArchiveSummary(currentUser, alertRuleId, filter));
        return "all-signals";
    }

    @GetMapping("/alerts/signals/{alertEventId}")
    public String signalDetailPage(@PathVariable Long alertEventId, Model model, Principal principal,
                                   @RequestParam(defaultValue = "") String returnTo) {
        if (returnTo.length() <= 1024 && returnTo.matches("^/(signals(/results)?|alerts/[0-9]+)(\\?[^\\r\\n#]*)?$")) {
            model.addAttribute("archiveReturnUrl", returnTo);
        }
        User currentUser = org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).orElse(null);
        if (currentUser == null) {
            return "redirect:/login";
        }
        model.addAttribute("firstName", currentUser.getFirstName());
        AlertViews.SignalDetailView signal = alertRuleService.getSignalDetail(currentUser, alertEventId);
        model.addAttribute("signal", signal);
        model.addAttribute("samePointSignals", alertRuleService.getSamePointSignals(currentUser, alertEventId));
        model.addAttribute("displayScore", displayScore(currentUser, signal));
        pastSignals(model, currentUser, signal);
        return "signal-detail";
    }

    /** While a signal is open: one line about how earlier signals of its pattern ended, when there are enough of them. */
    private void pastSignals(Model model, User user, AlertViews.SignalDetailView signal) {
        if (signalResults == null || signal.lifecycle().terminal()) return;
        SignalResultsQuery.Past past = signalResults.past(user.getId(), signal.id());
        if (past == null) return;
        model.addAttribute("past", past);
        model.addAttribute("pastView", new SignalResultsView(
                SignalResultsFilter.NONE.withPattern(past.key()).withQualified(past.qualified()), messages, Messages.current()));
    }

    private SignalScoringPreferencesService.DisplayScore displayScore(
            User user,
            AlertViews.SignalDetailView signal) {
        List<SignalScoringPreferencesService.EvidenceSection> evidence = signal.reasons().stream()
                .map(reason -> new SignalScoringPreferencesService.EvidenceSection(
                        reason.category(), reason.scoreLabel(), reason.statusLabel(), reason.caution(),
                        reason.scored(), reason.details().stream()
                        .map(detail -> new SignalScoringPreferencesService.EvidenceDetail(
                                detail.label(), detail.text(), detail.scoreLabel()))
                        .toList()))
                .toList();
        if (scoringPreferencesService == null || signal.setupScore() == null) {
            int fallback = signal.setupScore() == null ? 0 : signal.setupScore();
            return new SignalScoringPreferencesService.DisplayScore(
                    fallback, signal.setupBand(), signal.setupStrengthLabel(), signal.setupExplanation(),
                    false, evidence, !evidence.isEmpty(), "Factory scoring profile.");
        }
        return scoringPreferencesService.score(
                scoringPreferencesService.profile(user, signal.patternFamily(), signal.interval()),
                signal.setupScore(), evidence);
    }

    @GetMapping("/signals")
    public String allSignalsPage(@RequestParam(defaultValue = "date") String sort,
                                 @RequestParam(defaultValue = "desc") String direction,
                                 @RequestParam(defaultValue = "0") int page,
                                 @RequestParam(defaultValue = "all") String state,
                                 @RequestParam(defaultValue = "") String ticker,
                                 @RequestParam(required = false) Long watchlistId,
                                 @RequestParam(required = false) List<String> type,
                                 @RequestParam(required = false) Long customAlertId,
                                 Model model,
                                 Principal principal) {
        User currentUser = org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).orElse(null);
        if (currentUser == null) {
            return "redirect:/login";
        }
        // One custom alert's triggers have a page of their own; older links (emails, bookmarks) go there.
        if (customAlertId != null && customAlertId > 0 && customAlerts != null) {
            customAlerts.requireOwned(currentUser, customAlertId);
            // Built without a URI template, so braces in the ticker are encoded rather than read as variables.
            var location = org.springframework.web.util.UriComponentsBuilder.fromPath("/custom-alerts/" + customAlertId);
            if (!ticker.isBlank()) location.queryParam("ticker", ticker.trim());
            return "redirect:" + location.build().encode().toUriString();
        }
        if (watchlistId != null) {
            watchlists.requireOwned(currentUser, watchlistId);
            model.addAttribute("watchlistName", watchlists.name(currentUser, watchlistId));
        }
        var filter = new SignalArchiveFilter(state, ticker, watchlistId,
                type == null ? java.util.Set.of() : java.util.Set.copyOf(type), customAlertId);
        model.addAttribute("firstName", currentUser.getFirstName());
        var archive = alertRuleService.getSignalArchive(currentUser, sort, direction, page, filter);
        model.addAttribute("archive", archive);
        archiveNavigation(model, archive, filter, "/signals");
        archiveFigures(model, alertRuleService.getSignalArchiveSummary(currentUser, filter));
        model.addAttribute("archiveTypes", customAlertId != null ? List.of()
                : watchlistId != null ? List.of("candlestick", "elliott", "harmonic", "outlook", "custom", "congress", "insider")
                : List.of("candlestick", "elliott", "harmonic", "outlook", "chart", "custom"));
        return "all-signals";
    }

    @Autowired(required = false)
    private org.example.stockwatch247.service.customalert.CustomAlertService customAlerts;

    private void archiveNavigation(Model model, AlertViews.SignalArchivePage archive,
                                   SignalArchiveFilter filter, String path) {
        model.addAttribute("archiveFilter", filter);
        var location = org.springframework.web.util.UriComponentsBuilder.fromPath(path);
        if (filter.watchlistId() != null) location.queryParam("watchlistId", filter.watchlistId());
        if (filter.customAlertId() != null) location.queryParam("customAlertId", filter.customAlertId());
        model.addAttribute("archiveClearUrl", location.build().encode().toUriString());
        location.queryParam("sort", archive.sort()).queryParam("direction", archive.direction())
                .queryParam("page", archive.page()).queryParam("state", filter.state())
                .queryParam("ticker", filter.ticker());
        if (!filter.types().isEmpty()) location.queryParam("type", filter.typeParameter());
        model.addAttribute("archiveReturnUrl", location.build().encode().toUriString());
        model.addAttribute("archivePath", path);
        // The state tabs keep the order, ticker and types; the pager keeps everything.
        java.util.Map<String, String> tabs = new java.util.LinkedHashMap<>();
        for (String state : List.of("all", "unread", "active", "completed")) {
            tabs.put(state, archiveUrl(path, filter.withState(state), archive.sort(), archive.direction(), 0));
        }
        model.addAttribute("archiveTabs", tabs);
        model.addAttribute("archiveSortUrls", sortLinks(java.util.Map.of("ticker", "asc", "interval", "asc", "date", "desc",
                "status", "asc", "confidence", "desc", "trade-return", "desc"), archive.sort(), archive.direction(),
                (key, order) -> archiveUrl(path, filter, key, order, 0)));
        if (archive.hasPrevious()) model.addAttribute("archivePreviousUrl", archiveUrl(path, filter, archive.sort(), archive.direction(), archive.page() - 1));
        if (archive.hasNext()) model.addAttribute("archiveNextUrl", archiveUrl(path, filter, archive.sort(), archive.direction(), archive.page() + 1));
        // Phones have no column titles: the order is a list of its own.
        model.addAttribute("archiveSortOptions", sortOptions(archive.sort(), archive.direction(), List.of(
                new String[] {"date", "desc", "signals.sortOption.newest"}, new String[] {"date", "asc", "signals.sortOption.oldest"},
                new String[] {"trade-return", "desc", "signals.sortOption.best"}, new String[] {"trade-return", "asc", "signals.sortOption.worst"},
                new String[] {"confidence", "desc", "signals.sortOption.score"}, new String[] {"ticker", "asc", "signals.sortOption.ticker"},
                new String[] {"status", "asc", "signals.sortOption.status"}, new String[] {"interval", "asc", "signals.sortOption.interval"}),
                (key, order) -> archiveUrl(path, filter, key, order, 0)));
        model.addAttribute("archiveBestUrl", archiveUrl(path, filter.withState("completed"), "trade-return", "desc", 0));
        // Each filter shown above the list can be taken off on its own.
        List<FilterChip> chips = new java.util.ArrayList<>();
        if (!filter.ticker().isEmpty()) {
            chips.add(new FilterChip(filter.ticker(), null, archiveUrl(path,
                    new SignalArchiveFilter(filter.state(), "", filter.watchlistId(), filter.types(), filter.customAlertId()),
                    archive.sort(), archive.direction(), 0)));
        }
        for (String type : SignalArchiveFilter.TYPES) {
            if (!filter.types().contains(type)) continue;
            var others = new java.util.HashSet<>(filter.types());
            others.remove(type);
            chips.add(new FilterChip(null, "signals.type." + type, archiveUrl(path,
                    new SignalArchiveFilter(filter.state(), filter.ticker(), filter.watchlistId(), others, filter.customAlertId()),
                    archive.sort(), archive.direction(), 0)));
        }
        model.addAttribute("archiveChips", chips);
    }

    /** A filter above an archive list: its text (a ticker) or message key (a type), and the address without it. */
    public record FilterChip(String text, String labelKey, String removeUrl) { }

    /** A choice of order for phones: its message key, address, and whether the list is in that order now. */
    public record SortOption(String labelKey, String url, boolean selected) { }

    static List<SortOption> sortOptions(String sort, String direction, List<String[]> choices,
                                        java.util.function.BiFunction<String, String, String> link) {
        return choices.stream().map(choice -> new SortOption(choice[2], link.apply(choice[0], choice[1]),
                choice[0].equals(sort) && choice[1].equals(direction))).toList();
    }

    /**
     * Each column title's link, by sort key: sorted by that column from the first page, in its natural direction, or
     * the other way round when the list is already sorted by it.
     */
    static java.util.Map<String, String> sortLinks(java.util.Map<String, String> naturalDirections, String sort, String direction,
                                                  java.util.function.BiFunction<String, String, String> link) {
        java.util.Map<String, String> links = new java.util.HashMap<>();
        naturalDirections.forEach((key, natural) -> links.put(key,
                link.apply(key, key.equals(sort) ? ("asc".equals(direction) ? "desc" : "asc") : natural)));
        return links;
    }

    /** An archive address with only the parameters that differ from the defaults. */
    static String archiveUrl(String path, SignalArchiveFilter filter, String sort, String direction, int page) {
        var location = org.springframework.web.util.UriComponentsBuilder.fromPath(path);
        if (filter.watchlistId() != null) location.queryParam("watchlistId", filter.watchlistId());
        if (!"date".equals(sort) || !"desc".equals(direction)) location.queryParam("sort", sort).queryParam("direction", direction);
        if (!"all".equals(filter.state())) location.queryParam("state", filter.state());
        if (!filter.ticker().isEmpty()) location.queryParam("ticker", filter.ticker());
        if (!filter.types().isEmpty()) location.queryParam("type", filter.typeParameter());
        if (page > 0) location.queryParam("page", page);
        return location.build().encode().toUriString();
    }

    @Autowired(required = false)
    private tools.jackson.databind.ObjectMapper json;

    /**
     * The figures above an archive, and for its script the signals per day and the latest 200 measured results
     * (kind, id, ticker, time received, result).
     */
    private void archiveFigures(Model model, org.example.stockwatch247.service.SignalArchiveQuery.Summary summary) {
        model.addAttribute("summary", summary);
        if (json == null) return;
        List<List<Object>> days = summary.days().stream().map(day -> List.<Object>of(day.day().toString(), day.count())).toList();
        List<List<Object>> outcomes = summary.outcomes().stream().limit(200)
                .map(outcome -> List.<Object>of(outcome.kind(), outcome.id(), outcome.symbol(),
                        outcome.received().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(), outcome.value()))
                .toList();
        model.addAttribute("archiveFigures", json.writeValueAsString(java.util.Map.of("days", days, "outcomes", outcomes)));
    }

    @GetMapping("/activity-signals")
    public String allActivitySignalsPage(@RequestParam(defaultValue = "date") String sort,
                                         @RequestParam(defaultValue = "desc") String direction,
                                         @RequestParam(defaultValue = "0") int page,
                                         @RequestParam(defaultValue = "all") String state,
                                         @RequestParam(defaultValue = "") String ticker,
                                         @RequestParam(defaultValue = "all") String source,
                                         Model model,
                                         Principal principal) {
        User currentUser = org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).orElse(null);
        if (currentUser == null) {
            return "redirect:/login";
        }
        var filter = new ActivityArchiveQuery.Filter(state, ticker, source);
        model.addAttribute("firstName", currentUser.getFirstName());
        ActivitySignalArchivePage archive = getActivityArchive(currentUser, sort, direction, page, filter);
        model.addAttribute("archive", archive);
        model.addAttribute("activityFilter", filter);
        var summary = activityArchiveQuery == null ? ActivityArchiveQuery.Summary.empty() : activityArchiveQuery.summary(currentUser.getId(), filter);
        model.addAttribute("summary", summary);
        if (json != null) {
            List<List<Object>> days = summary.days().stream().map(day -> List.<Object>of(day.day().toString(), day.count())).toList();
            model.addAttribute("archiveFigures", json.writeValueAsString(java.util.Map.of("days", days, "outcomes", List.of())));
        }
        java.util.Map<String, String> tabs = new java.util.LinkedHashMap<>();
        for (String tab : List.of("all", "unread", "purchase", "sale")) {
            tabs.put(tab, activityUrl(filter.withState(tab), archive.sort(), archive.direction(), 0));
        }
        model.addAttribute("archiveTabs", tabs);
        model.addAttribute("archiveSortUrls", sortLinks(java.util.Map.of("ticker", "asc", "company", "asc", "actor", "asc",
                "transaction", "asc", "type", "asc", "date", "desc"), archive.sort(), archive.direction(),
                (key, order) -> activityUrl(filter, key, order, 0)));
        model.addAttribute("archiveClearUrl", activityUrl(new ActivityArchiveQuery.Filter(filter.state(), "", filter.source()), archive.sort(), archive.direction(), 0));
        java.util.Map<String, String> sources = new java.util.LinkedHashMap<>();
        for (String choice : List.of("all", "insider", "congress")) {
            sources.put(choice, activityUrl(filter.withSource(choice), archive.sort(), archive.direction(), 0));
        }
        model.addAttribute("archiveSources", sources);
        model.addAttribute("archiveSortOptions", sortOptions(archive.sort(), archive.direction(), List.of(
                new String[] {"date", "desc", "activitySignals.sortOption.newest"}, new String[] {"date", "asc", "activitySignals.sortOption.oldest"},
                new String[] {"ticker", "asc", "signals.sortOption.ticker"}, new String[] {"company", "asc", "activitySignals.sortOption.company"},
                new String[] {"actor", "asc", "activitySignals.sortOption.actor"}, new String[] {"transaction", "asc", "activitySignals.sortOption.purchases"},
                new String[] {"type", "asc", "activitySignals.sortOption.source"}),
                (key, order) -> activityUrl(filter, key, order, 0)));
        model.addAttribute("archivePath", "/activity-signals");
        if (archive.hasPrevious()) model.addAttribute("archivePreviousUrl", activityUrl(filter, archive.sort(), archive.direction(), archive.page() - 1));
        if (archive.hasNext()) model.addAttribute("archiveNextUrl", activityUrl(filter, archive.sort(), archive.direction(), archive.page() + 1));
        return "all-activity-signals";
    }

    /** A ticker alerts address with only the parameters that differ from the defaults. */
    static String activityUrl(ActivityArchiveQuery.Filter filter, String sort, String direction, int page) {
        var location = org.springframework.web.util.UriComponentsBuilder.fromPath("/activity-signals");
        if (!"date".equals(sort) || !"desc".equals(direction)) location.queryParam("sort", sort).queryParam("direction", direction);
        if (!"all".equals(filter.state())) location.queryParam("state", filter.state());
        if (!filter.ticker().isEmpty()) location.queryParam("ticker", filter.ticker());
        if (!"all".equals(filter.source())) location.queryParam("source", filter.source());
        if (page > 0) location.queryParam("page", page);
        return location.build().encode().toUriString();
    }

    @GetMapping("/stock/{symbol}")
    public String stockPage(@PathVariable String symbol,
                            @RequestParam(required = false) String mic,
                            Model model,
                            Principal principal) {
        User currentUser = org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).orElse(null);
        if (currentUser != null) {
            model.addAttribute("firstName", currentUser.getFirstName());
        }
        model.addAttribute("symbol", SecurityInputValidator.requireMarketSymbol(symbol));
        model.addAttribute("selectedMic", SecurityInputValidator.requireOptionalMicCode(mic));
        return "stock";
    }

    private String registrationRedirect() {
        return emailVerificationService.isRequired()
                ? "redirect:/login?verificationSent=true"
                : "redirect:/login?registered=true";
    }

    private TickerNotificationView tickerNotification(
            CongressionalActivityService.DashboardActivityView activity) {
        return new TickerNotificationView(
                activity.id(),
                "CONGRESSIONAL",
                "Congressional",
                activity.symbol(),
                activity.companyName(),
                activity.memberName(),
                activity.chamber(),
                activity.transactionType(),
                activity.transactionTypeLabel(),
                activity.amountRange(),
                activity.returnPercent(),
                activity.returnAsOf(),
                activity.transactionDate(),
                activity.disclosureDate(),
                activity.detectedAt(),
                activity.deliveryStatus(),
                activity.sourceUrl(),
                activity.hasBeenRead());
    }

    private TickerNotificationView tickerNotification(
            InsiderActivityService.DashboardActivityView activity) {
        String amountLabel = activity.transactionValue() != null
                ? "$" + String.format(Locale.ROOT, "%,.0f", activity.transactionValue())
                : activity.shares() != null
                ? activity.shares().stripTrailingZeros().toPlainString() + " shares"
                : "Value not reported";
        return new TickerNotificationView(
                activity.id(),
                "INSIDER",
                "Corporate insider",
                activity.symbol(),
                activity.companyName(),
                activity.insiderName(),
                activity.ownerRole(),
                activity.transactionType(),
                activity.transactionTypeLabel(),
                amountLabel,
                activity.returnPercent(),
                activity.returnAsOf(),
                activity.transactionDate(),
                activity.filingDate(),
                activity.detectedAt(),
                activity.deliveryStatus(),
                activity.sourceUrl(),
                activity.hasBeenRead());
    }

    private ActivitySignalArchivePage getActivityArchive(User user,
                                                         String requestedSort,
                                                         String requestedDirection,
                                                         int requestedPage,
                                                         ActivityArchiveQuery.Filter filter) {
        String sort = normalizeActivitySort(requestedSort);
        String direction = "asc".equalsIgnoreCase(requestedDirection) ? "asc" : "desc";
        if (activityArchiveQuery != null) {
            // The database orders and pages the notifications; only the shown page is loaded.
            var result = activityArchiveQuery.page(user.getId(), sort, "asc".equals(direction),
                    requestedPage, ACTIVITY_ARCHIVE_PAGE_SIZE, filter);
            java.util.Map<String, TickerNotificationView> byKey = new java.util.HashMap<>();
            congressionalActivityService.getActivity(user, idsOf(result, ActivityArchiveQuery.CONGRESSIONAL))
                    .forEach(view -> byKey.put(ActivityArchiveQuery.CONGRESSIONAL + ":" + view.id(), tickerNotification(view)));
            insiderActivityService.getActivity(user, idsOf(result, ActivityArchiveQuery.INSIDER))
                    .forEach(view -> byKey.put(ActivityArchiveQuery.INSIDER + ":" + view.id(), tickerNotification(view)));
            List<TickerNotificationView> rows = result.rows().stream()
                    .map(row -> byKey.get(row.kind() + ":" + row.id()))
                    .filter(java.util.Objects::nonNull)
                    .toList();
            return new ActivitySignalArchivePage(rows, result.page(), result.pages(), result.count(),
                    sort, direction, result.page() > 0, result.page() + 1 < result.pages());
        }
        List<TickerNotificationView> notifications = Stream.concat(
                        congressionalActivityService.getAllActivity(user).stream().map(this::tickerNotification),
                        insiderActivityService.getAllActivity(user).stream().map(this::tickerNotification))
                .sorted(activityComparator(sort, direction))
                .toList();
        int totalPages = (notifications.size() + ACTIVITY_ARCHIVE_PAGE_SIZE - 1)
                / ACTIVITY_ARCHIVE_PAGE_SIZE;
        int lastPage = Math.max(0, totalPages - 1);
        int page = Math.min(Math.max(0, requestedPage), lastPage);
        int fromIndex = Math.min(page * ACTIVITY_ARCHIVE_PAGE_SIZE, notifications.size());
        int toIndex = Math.min(fromIndex + ACTIVITY_ARCHIVE_PAGE_SIZE, notifications.size());
        return new ActivitySignalArchivePage(
                notifications.subList(fromIndex, toIndex),
                page,
                totalPages,
                notifications.size(),
                sort,
                direction,
                page > 0,
                page + 1 < totalPages);
    }

    private static List<Long> idsOf(ActivityArchiveQuery.Page page, String kind) {
        return page.rows().stream().filter(row -> kind.equals(row.kind())).map(ActivityArchiveQuery.Row::id).toList();
    }

    private String normalizeActivitySort(String requestedSort) {
        if (requestedSort == null) {
            return "date";
        }
        return switch (requestedSort.toLowerCase(Locale.ROOT)) {
            case "ticker", "company", "transaction", "type", "actor" ->
                    requestedSort.toLowerCase(Locale.ROOT);
            default -> "date";
        };
    }

    private Comparator<TickerNotificationView> activityComparator(String sort, String direction) {
        Comparator<String> textOrder = Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER);
        Comparator<TickerNotificationView> primary = switch (sort) {
            case "ticker" -> Comparator.comparing(TickerNotificationView::symbol, textOrder);
            case "company" -> Comparator.comparing(TickerNotificationView::companyName, textOrder)
                    .thenComparing(TickerNotificationView::symbol, textOrder);
            case "transaction" -> Comparator.comparing(
                    TickerNotificationView::transactionTypeLabel, textOrder);
            case "type" -> Comparator.comparing(TickerNotificationView::sourceLabel, textOrder);
            case "actor" -> Comparator.comparing(TickerNotificationView::actorName, textOrder);
            default -> Comparator.comparing(
                    TickerNotificationView::transactionDate,
                    Comparator.nullsLast(Comparator.naturalOrder()));
        };
        if ("desc".equals(direction)) {
            primary = primary.reversed();
        }
        return primary
                .thenComparing(TickerNotificationView::detectedAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(TickerNotificationView::source)
                .thenComparing(TickerNotificationView::id, Comparator.reverseOrder());
    }

    public record DashboardLatestSignalView(
            String kind,
            LocalDateTime occurredAt,
            AlertViews.LatestSignalView technicalSignal,
            TechnicalOutlookTrackingService.LatestOutlookChangeView outlookChange,
            org.example.stockwatch247.service.ChartAlertService.LatestChartAlertView chartAlert) {
        private static DashboardLatestSignalView technical(AlertViews.LatestSignalView signal) {
            return new DashboardLatestSignalView("TECHNICAL", signal.sentAt(), signal, null, null);
        }

        private static DashboardLatestSignalView outlook(
                TechnicalOutlookTrackingService.LatestOutlookChangeView change) {
            return new DashboardLatestSignalView("OUTLOOK", change.createdAt(), null, change, null);
        }

        private static DashboardLatestSignalView chartAlert(
                org.example.stockwatch247.service.ChartAlertService.LatestChartAlertView alert) {
            return new DashboardLatestSignalView("CHART_ALERT", alert.createdAt(), null, null, alert);
        }
    }

    public record TickerNotificationView(
            Long id,
            String source,
            String sourceLabel,
            String symbol,
            String companyName,
            String actorName,
            String actorRole,
            String transactionType,
            String transactionTypeLabel,
            String amountLabel,
            BigDecimal returnPercent,
            LocalDate returnAsOf,
            LocalDate transactionDate,
            LocalDate filingDate,
            Instant detectedAt,
            String deliveryStatus,
            String sourceUrl,
            boolean hasBeenRead) {
        public String notificationKey() {
            return source + "-" + id;
        }

        public String readEndpoint() {
            return "INSIDER".equals(source)
                    ? "/api/insider-activity/notifications/" + id + "/read"
                    : "/api/congressional-activity/notifications/" + id + "/read";
        }

        public String detailUrl() {
            return "/activity-signals/" + source.toLowerCase(Locale.ROOT) + "/" + id;
        }
    }

    public record ActivitySignalArchivePage(
            List<TickerNotificationView> signals,
            int page,
            int totalPages,
            long totalSignals,
            String sort,
            String direction,
            boolean hasPrevious,
            boolean hasNext) {
        public int displayPage() {
            return totalPages == 0 ? 0 : page + 1;
        }

        public String groupKey(TickerNotificationView signal) {
            return switch (sort) {
                case "ticker" -> signal.symbol().toLowerCase(Locale.ROOT);
                case "company" -> signal.companyName().toLowerCase(Locale.ROOT);
                case "transaction" -> signal.transactionType();
                case "type" -> signal.source();
                case "actor" -> signal.actorName().toLowerCase(Locale.ROOT);
                default -> signal.transactionDate().toString();
            };
        }

        public String groupLabel(TickerNotificationView signal) {
            return switch (sort) {
                case "ticker" -> signal.symbol();
                case "company" -> signal.companyName();
                case "transaction" -> signal.transactionTypeLabel();
                case "type" -> signal.sourceLabel();
                case "actor" -> signal.actorName();
                default -> signal.transactionDate().format(
                        DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH));
            };
        }

        public String groupDetail(TickerNotificationView signal) {
            return switch (sort) {
                case "ticker" -> signal.companyName();
                case "company" -> signal.symbol();
                case "transaction" -> "Transaction direction";
                case "type" -> "Activity signal source";
                case "actor" -> signal.actorRole() != null
                        ? signal.actorRole()
                        : signal.companyName();
                default -> null;
            };
        }
    }
}
