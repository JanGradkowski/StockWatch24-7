package org.example.stockwatch247.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.example.stockwatch247.model.AlertRule;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.repository.AlertRuleRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.AccountSession;
import org.example.stockwatch247.security.RequestRateLimiter;
import org.example.stockwatch247.service.*;
import org.springframework.http.*;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.util.MultiValueMap;

import java.security.Principal;
import java.time.Instant;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Controller
public class SettingsController {
    private java.time.Clock clock = java.time.Clock.systemUTC();
    @org.springframework.beans.factory.annotation.Autowired
    void setClock(java.time.Clock clock) { this.clock = clock; }

    @org.springframework.beans.factory.annotation.Autowired
    private org.example.stockwatch247.i18n.LanguagePreferenceService languagePreferences;
    @org.springframework.beans.factory.annotation.Autowired
    private org.example.stockwatch247.i18n.Messages messages;

    private final UserRepository users;
    private final AlertRuleRepository alertRules;
    private final AccountSecurityService security;
    private final PasswordSecurityCodeService passwordCodes;
    private final AccountDeletionService deletion;
    private final TotpService totp;
    private final RequestRateLimiter rateLimiter;
    private final AnalysisPreferencesService analysisPreferences;
    private final SignalScoringPreferencesService scoringPreferences;
    private final CandlestickPatternPreferencesService candlestickPatternPreferences;
    private final ElliottWavePreferencesService elliottWavePreferences;
    private final HarmonicPatternPreferencesService harmonicPatternPreferences;

    public SettingsController(UserRepository users, AlertRuleRepository alertRules,
                              AccountSecurityService security, PasswordSecurityCodeService passwordCodes,
                              AccountDeletionService deletion, TotpService totp,
                              RequestRateLimiter rateLimiter,
                              AnalysisPreferencesService analysisPreferences,
                              SignalScoringPreferencesService scoringPreferences,
                              CandlestickPatternPreferencesService candlestickPatternPreferences,
                              ElliottWavePreferencesService elliottWavePreferences,
                              HarmonicPatternPreferencesService harmonicPatternPreferences) {
        this.users = users; this.alertRules = alertRules; this.security = security;
        this.passwordCodes = passwordCodes; this.deletion = deletion; this.totp = totp;
        this.rateLimiter = rateLimiter;
        this.analysisPreferences = analysisPreferences;
        this.scoringPreferences = scoringPreferences;
        this.candlestickPatternPreferences = candlestickPatternPreferences;
        this.elliottWavePreferences = elliottWavePreferences;
        this.harmonicPatternPreferences = harmonicPatternPreferences;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.stockwatch247.config.ChartFeatures chartFeatures;

    @GetMapping({"/settings", "/settings/appearance", "/settings/analysis-alerts", "/settings/detection",
            "/settings/scoring", "/settings/candlestick-patterns", "/settings/elliott-waves",
            "/settings/harmonic-formations", "/settings/language", "/settings/alert-delivery", "/settings/shared-charts"})
    public String page(Model model, Principal principal, HttpSession session, HttpServletRequest request) {
        User user = current(principal);
        // A form that answers with the page itself (a new Telegram link) names its tab.
        String settingsTab = request.getAttribute("settingsTab") instanceof String forced ? forced
                : request.getRequestURI().endsWith("/appearance") ? "appearance"
                : request.getRequestURI().endsWith("/alert-delivery") ? "delivery"
                : request.getRequestURI().endsWith("/shared-charts") ? "shared-charts"
                : request.getRequestURI().endsWith("/language") ? "language"
                : request.getRequestURI().endsWith("/analysis-alerts") ? "analysis"
                : request.getRequestURI().endsWith("/scoring") ? "scoring"
                : request.getRequestURI().endsWith("/candlestick-patterns") ? "candlestick-patterns"
                : request.getRequestURI().endsWith("/elliott-waves") ? "elliott-waves"
                : request.getRequestURI().endsWith("/harmonic-formations") ? "harmonic-formations"
                : request.getRequestURI().endsWith("/detection") ? "detection" : "general";
        boolean deliveryShown = alertChannels != null && alertChannels.enabled();
        if ("delivery".equals(settingsTab) && !deliveryShown) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        // The owner's shared chart links (docs/charting-multichart-replay-sharing-plan.md §5), while sharing is on.
        if ("shared-charts".equals(settingsTab) && (chartFeatures == null || !chartFeatures.sharing())) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        model.addAttribute("deliveryShown", deliveryShown);
        model.addAttribute("settingsTab", settingsTab);
        model.addAttribute("firstName", user.getFirstName());
        model.addAttribute("user", user);
        model.addAttribute("securityEvents", security.recentEvents(user.getId()));
        if ("general".equals(settingsTab)) {
            var expiry = passwordCodes.activeChangeCodeExpiry(user.getId());
            model.addAttribute("passwordCodePending", expiry.isPresent());
            model.addAttribute("passwordCodeExpiresAt", expiry.map(Instant::toString).orElse(""));
        }
        if ("analysis".equals(settingsTab) || "detection".equals(settingsTab)) {
            model.addAttribute("analysisPreferences", analysisPreferences.get(user));
        }
        if ("scoring".equals(settingsTab)) {
            model.addAttribute("scoringPreferences", scoringPreferences.get(user));
        }
        if ("candlestick-patterns".equals(settingsTab)) {
            CandlestickPatternPreferencesService.PreferencesView preferences =
                    candlestickPatternPreferences.get(user);
            model.addAttribute("candlestickPatternPreferences", preferences);
            model.addAttribute("candlestickRewardRiskProfiles", preferences.rewardRiskProfiles());
            model.addAttribute("candlestickCircuitBreakerProfiles", preferences.circuitBreakerProfiles());
            model.addAttribute("trendRequirements", CandlestickPatternPreferencesService.TrendRequirement.values());
            model.addAttribute("stopLossModes", CandlestickPatternPreferencesService.StopLossMode.values());
        }
        if ("elliott-waves".equals(settingsTab)) {
            model.addAttribute("elliottWavePreferences", elliottWavePreferences.get(user));
        }
        if ("harmonic-formations".equals(settingsTab)) {
            model.addAttribute("harmonicPatternPreferences", harmonicPatternPreferences.get(user));
        }
        if ("delivery".equals(settingsTab)) {
            java.util.Locale locale = org.example.stockwatch247.i18n.Messages.current();
            model.addAttribute("deliveryChannels", alertChannels.views(user.getId(), locale));
            model.addAttribute("deliveryStopped", alertChannels.stoppedOnTheirOwn(user.getId()));
            java.util.Map<String, Boolean> available = new java.util.LinkedHashMap<>();
            for (var type : org.example.stockwatch247.service.channel.ChannelType.values()) {
                available.put(type.name(), alertChannels.available(type));
            }
            model.addAttribute("deliveryAvailable", available);
            if (vapidKeys != null) model.addAttribute("vapidPublicKey", vapidKeys.publicKey());
            model.addAttribute("deliveryAnyAvailable", available.entrySet().stream()
                    .anyMatch(entry -> entry.getValue() && !entry.getKey().equals("PUSH")));
        }
        if ("language".equals(settingsTab)) {
            model.addAttribute("languageChoice", org.example.stockwatch247.i18n.LanguagePreferenceService.settingsChoice(user));
            model.addAttribute("browserLanguageName", messages.get("language.name."
                    + org.example.stockwatch247.i18n.AppLanguage.fromBrowser(request).code()));
        }
        Object setup = session.getAttribute(AccountSession.MFA_SETUP_SECRET);
        Object setupAt = session.getAttribute(AccountSession.MFA_SETUP_AT);
        if (setup instanceof String secret && setupAt instanceof Long started
                && started >= clock.instant().minusSeconds(600).getEpochSecond() && !user.isMfaEnabled()) {
            String uri = totp.provisioningUri(user.getEmail(), secret);
            model.addAttribute("mfaSetupSecret", secret);
            model.addAttribute("mfaQrDataUri", totp.qrDataUri(uri));
        } else {
            session.removeAttribute(AccountSession.MFA_SETUP_SECRET);
            session.removeAttribute(AccountSession.MFA_SETUP_AT);
        }
        return "settings";
    }

    @PostMapping("/settings/analysis-alerts")
    public String analysisAlerts(@RequestParam MultiValueMap<String, String> form,
                                 Principal principal,
                                 RedirectAttributes redirect) {
        try {
            analysisPreferences.save(current(principal), form);
            redirect.addFlashAttribute("success", "Analysis and alert preferences applied to future signals.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", exception.getMessage());
        }
        return "redirect:/settings/analysis-alerts";
    }

    @PostMapping("/settings/analysis-alerts/reset")
    public String resetAnalysisAlerts(@RequestParam(defaultValue = "all") String scope,
                                      Principal principal,
                                      RedirectAttributes redirect) {
        if ("analysis".equalsIgnoreCase(scope)) {
            analysisPreferences.resetAnalysis(current(principal));
            redirect.addFlashAttribute("success", "Shared analysis settings were restored to factory values.");
        } else if ("all".equalsIgnoreCase(scope)) {
            analysisPreferences.resetAll(current(principal));
            redirect.addFlashAttribute("success", "Analysis and alert preferences were restored to factory settings.");
        } else {
            redirect.addFlashAttribute("error", "Choose a valid factory-reset scope.");
        }
        return "redirect:/settings/analysis-alerts";
    }

    @PostMapping("/settings/detection")
    public String detection(@RequestParam MultiValueMap<String, String> form,
                            Principal principal,
                            RedirectAttributes redirect) {
        try {
            analysisPreferences.updateDetectionRules(current(principal), form);
            redirect.addFlashAttribute("success", "Candlestick detection rules applied to future detections.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", exception.getMessage());
        }
        return "redirect:/settings/detection";
    }

    @PostMapping("/settings/detection/reset")
    public String resetDetection(Principal principal,
                                 RedirectAttributes redirect) {
        analysisPreferences.resetDetectionRules(current(principal));
        redirect.addFlashAttribute("success", "Candlestick detection rules were restored to factory settings.");
        return "redirect:/settings/detection";
    }

    @PostMapping("/settings/scoring")
    public String scoring(@RequestParam MultiValueMap<String, String> form,
                          Principal principal,
                          RedirectAttributes redirect) {
        try {
            scoringPreferences.save(current(principal), form);
            redirect.addFlashAttribute("success", "Scoring and cross-pattern confluence changes applied.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", exception.getMessage());
        }
        return "redirect:/settings/scoring";
    }

    @PostMapping("/settings/scoring/reset")
    public String resetScoring(@RequestParam(defaultValue = "all") String family,
                               Principal principal,
                               RedirectAttributes redirect) {
        try {
            AlertPatternFamily selectedFamily = "all".equalsIgnoreCase(family)
                    ? null : AlertPatternFamily.valueOf(family.trim().toUpperCase());
            scoringPreferences.reset(current(principal), selectedFamily);
            redirect.addFlashAttribute("success", selectedFamily == null
                    ? "All scoring profiles were restored to factory settings."
                    : "The selected scoring profile was restored to factory settings.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", "Choose a valid scoring profile to reset.");
        }
        return "redirect:/settings/scoring";
    }

    @PostMapping("/settings/candlestick-patterns")
    public String candlestickPatterns(@RequestParam MultiValueMap<String, String> form,
                                      Principal principal, RedirectAttributes redirect) {
        try {
            candlestickPatternPreferences.save(current(principal), form);
            redirect.addFlashAttribute("success", "Candlestick definitions and trade plans applied to future signals.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", exception.getMessage());
        }
        return "redirect:/settings/candlestick-patterns";
    }

    @PostMapping("/settings/candlestick-patterns/reset")
    public String resetCandlestickPatterns(@RequestParam(defaultValue = "all") String pattern,
                                           Principal principal, RedirectAttributes redirect) {
        try {
            CandlePattern selected = "all".equalsIgnoreCase(pattern) ? null
                    : CandlePattern.valueOf(pattern.trim().toUpperCase());
            candlestickPatternPreferences.reset(current(principal), selected);
            redirect.addFlashAttribute("success", selected == null
                    ? "All candlestick definitions and trade plans were restored to factory settings."
                    : "The selected candlestick definition and stop-loss rule were restored to factory settings.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", "Choose a valid candlestick pattern to reset.");
        }
        return "redirect:/settings/candlestick-patterns";
    }

    @PostMapping("/settings/elliott-waves")
    public String elliottWaves(@RequestParam MultiValueMap<String, String> form,
                               Principal principal,
                               RedirectAttributes redirect) {
        try {
            elliottWavePreferences.save(current(principal), form);
            redirect.addFlashAttribute("success",
                    "Shared Elliott Wave definitions applied to future detections.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", exception.getMessage());
        }
        return "redirect:/settings/elliott-waves";
    }

    @PostMapping("/settings/elliott-waves/reset")
    public String resetElliottWaves(Principal principal,
                                    RedirectAttributes redirect) {
        elliottWavePreferences.reset(current(principal));
        redirect.addFlashAttribute("success", "Elliott Wave definitions were restored to factory settings.");
        return "redirect:/settings/elliott-waves";
    }

    @PostMapping("/settings/harmonic-formations")
    public String harmonicFormations(@RequestParam MultiValueMap<String, String> form,
                                     Principal principal,
                                     RedirectAttributes redirect) {
        try {
            harmonicPatternPreferences.save(current(principal), form);
            redirect.addFlashAttribute("success",
                    "Harmonic Formation definitions applied to future detections and reconstructed overlays.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", exception.getMessage());
        }
        return "redirect:/settings/harmonic-formations";
    }

    @PostMapping("/settings/harmonic-formations/reset")
    public String resetHarmonicFormations(@RequestParam(defaultValue = "all") String pattern,
                                          Principal principal,
                                          RedirectAttributes redirect) {
        try {
            org.example.stockwatch247.model.enums.HarmonicPatternType selected = "all".equalsIgnoreCase(pattern)
                    ? null : org.example.stockwatch247.model.enums.HarmonicPatternType.valueOf(
                    pattern.trim().toUpperCase());
            harmonicPatternPreferences.reset(current(principal), selected);
            redirect.addFlashAttribute("success", selected == null
                    ? "All Harmonic Formation definitions were restored to factory settings."
                    : selected.displayName() + " definitions were restored to factory settings.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", "Choose a valid Harmonic Formation profile to reset.");
        }
        return "redirect:/settings/harmonic-formations";
    }

    @PostMapping("/settings/theme")
    public String theme(@RequestParam String theme, Principal principal) {
        security.updateTheme(current(principal).getId(), theme);
        return "redirect:/settings/appearance?appearanceSaved=true";
    }

    @PostMapping("/settings/appearance")
    public String appearance(@RequestParam String theme,
                             @RequestParam String elliottMotiveColor,
                             @RequestParam String elliottCorrectiveColor,
                             @RequestParam String elliottSubwaveColor,
                             @RequestParam(required = false) String harmonicFormationColor,
                             Principal principal,
                             RedirectAttributes redirect) {
        try {
            User user = current(principal);
            String harmonicColor = harmonicFormationColor == null || harmonicFormationColor.isBlank()
                    ? user.getHarmonicFormationColor() : harmonicFormationColor;
            security.updateAppearance(user.getId(), theme,
                    elliottMotiveColor, elliottCorrectiveColor, elliottSubwaveColor,
                    harmonicColor);
            redirect.addFlashAttribute("success", "Appearance preferences applied.");
        } catch (IllegalArgumentException exception) {
            redirect.addFlashAttribute("error", exception.getMessage());
        }
        return "redirect:/settings/appearance";
    }

    @PostMapping("/settings/language")
    public String language(@RequestParam String language, Principal principal) {
        languagePreferences.save(current(principal).getId(), language);
        // The confirmation is rendered after the redirect, so it already appears in the new language.
        return "redirect:/settings/language?languageSaved=true";
    }

    @PostMapping(path = "/api/settings/theme", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, String> themeApi(@RequestParam String theme, Principal principal) {
        security.updateTheme(current(principal).getId(), theme);
        return Map.of("theme", "light".equalsIgnoreCase(theme) ? "light" : "dark");
    }

    @PostMapping(path = "/api/settings/learning-mode", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public Map<String, Boolean> learningModeApi(@RequestParam boolean enabled, Principal principal) {
        security.updateLearningMode(current(principal).getId(), enabled);
        return Map.of("enabled", enabled);
    }

    @PostMapping("/settings/password/code")
    public String passwordCode(@RequestParam String currentPassword, Principal principal,
                               HttpServletRequest request, RedirectAttributes redirect) {
        User user = current(principal);
        if (!security.currentPasswordMatches(user, currentPassword)) {
            redirect.addFlashAttribute("error", "Current password is incorrect.");
        } else try {
            boolean sent = passwordCodes.issue(user, PasswordSecurityCodeService.CHANGE, request.getRemoteAddr());
            redirect.addFlashAttribute(sent ? "success" : "error", sent
                    ? "Email code requested. Check your inbox and continue with step 2."
                    : "Too many code requests. Please wait before trying again.");
        } catch (IllegalStateException exception) {
            redirect.addFlashAttribute("error", "We could not send your code. Please try again later.");
        }
        return "redirect:/settings#password";
    }

    @PostMapping("/settings/password")
    public String changePassword(@RequestParam String currentPassword, @RequestParam String code,
                                 @RequestParam String newPassword, @RequestParam String confirmPassword,
                                 Principal principal, HttpSession session, RedirectAttributes redirect) {
        if (!newPassword.equals(confirmPassword)) {
            redirect.addFlashAttribute("error", "The new passwords do not match."); return "redirect:/settings#password";
        }
        try {
            var result = security.changePassword(current(principal).getId(), currentPassword, code, newPassword, passwordCodes);
            if (!result.successful()) {
                redirect.addFlashAttribute("error", "The security code is invalid, expired, or has too many failed attempts.");
                return "redirect:/settings#password";
            }
            session.setAttribute(AccountSession.SECURITY_VERSION, result.securityVersion());
            redirect.addFlashAttribute("success", "Password changed. All other sessions were signed out.");
        } catch (IllegalArgumentException exception) { redirect.addFlashAttribute("error", exception.getMessage()); }
        return "redirect:/settings#password";
    }

    @PostMapping("/settings/mfa/start")
    public String startMfa(@RequestParam String currentPassword, Principal principal,
                           HttpSession session, RedirectAttributes redirect) {
        User user = current(principal);
        if (!security.currentPasswordMatches(user, currentPassword)) {
            redirect.addFlashAttribute("error", "Current password is incorrect.");
        } else if (user.isMfaEnabled()) {
            redirect.addFlashAttribute("error", "Authenticator verification is already enabled.");
        } else {
            session.setAttribute(AccountSession.MFA_SETUP_SECRET, totp.newSecret());
            session.setAttribute(AccountSession.MFA_SETUP_AT, clock.instant().getEpochSecond());
            redirect.addFlashAttribute("success", "Scan the QR code, then enter the current authenticator code.");
        }
        return "redirect:/settings#mfa";
    }

    @PostMapping("/settings/mfa/confirm")
    public String confirmMfa(@RequestParam String code, Principal principal, HttpSession session,
                             HttpServletRequest request,
                             RedirectAttributes redirect) {
        Object secret = session.getAttribute(AccountSession.MFA_SETUP_SECRET);
        Object started = session.getAttribute(AccountSession.MFA_SETUP_AT);
        if (!(secret instanceof String rawSecret) || !(started instanceof Long at)
                || at < clock.instant().minusSeconds(600).getEpochSecond()) {
            redirect.addFlashAttribute("error", "Authenticator setup expired. Start again.");
            return "redirect:/settings#mfa";
        }
        Long userId = current(principal).getId();
        if (!allowFactorAttempt(userId, request)) {
            redirect.addFlashAttribute("error", "Too many verification attempts. Please wait before trying again.");
            return "redirect:/settings#mfa";
        }
        try {
            List<String> recoveryCodes = security.enableMfa(userId, rawSecret, code);
            session.removeAttribute(AccountSession.MFA_SETUP_SECRET); session.removeAttribute(AccountSession.MFA_SETUP_AT);
            User refreshed = current(principal);
            session.setAttribute(AccountSession.SECURITY_VERSION, refreshed.getSecurityVersion());
            redirect.addFlashAttribute("recoveryCodes", recoveryCodes);
            redirect.addFlashAttribute("success", "Authenticator verification is enabled. Save your recovery codes now.");
        } catch (IllegalArgumentException exception) { redirect.addFlashAttribute("error", exception.getMessage()); }
        return "redirect:/settings#mfa";
    }

    @PostMapping("/settings/mfa/disable")
    public String disableMfa(@RequestParam String currentPassword, @RequestParam String code,
                             Principal principal, HttpSession session, HttpServletRequest request,
                             RedirectAttributes redirect) {
        Long userId = current(principal).getId();
        if (!allowFactorAttempt(userId, request)) {
            redirect.addFlashAttribute("error", "Too many verification attempts. Please wait before trying again.");
            return "redirect:/settings#mfa";
        }
        try {
            long version = security.disableMfa(userId, currentPassword, code);
            session.setAttribute(AccountSession.SECURITY_VERSION, version);
            redirect.addFlashAttribute("success", "Authenticator verification was disabled and other sessions were signed out.");
        } catch (IllegalArgumentException exception) { redirect.addFlashAttribute("error", exception.getMessage()); }
        return "redirect:/settings#mfa";
    }

    @PostMapping("/settings/mfa/recovery-codes")
    public String recoveryCodes(@RequestParam String currentPassword, @RequestParam String code,
                                Principal principal, HttpServletRequest request, RedirectAttributes redirect) {
        Long userId = current(principal).getId();
        if (!allowFactorAttempt(userId, request)) {
            redirect.addFlashAttribute("error", "Too many verification attempts. Please wait before trying again.");
            return "redirect:/settings#mfa";
        }
        try {
            redirect.addFlashAttribute("recoveryCodes",
                    security.regenerateRecoveryCodes(userId, currentPassword, code));
            redirect.addFlashAttribute("success", "New recovery codes generated. Previous codes no longer work.");
        } catch (IllegalArgumentException exception) { redirect.addFlashAttribute("error", exception.getMessage()); }
        return "redirect:/settings#mfa";
    }

    @PostMapping("/settings/sessions/revoke")
    public String revokeSessions(Principal principal, HttpSession session, RedirectAttributes redirect) {
        long version = security.revokeOtherSessions(current(principal).getId());
        session.setAttribute(AccountSession.SECURITY_VERSION, version);
        redirect.addFlashAttribute("success", "All other sessions were signed out.");
        return "redirect:/settings#sessions";
    }

    @PostMapping("/settings/delete")
    public String delete(@RequestParam String confirmation, @RequestParam String currentPassword,
                         @RequestParam(required = false) String code, Principal principal,
                         HttpSession session, HttpServletRequest request, RedirectAttributes redirect) {
        User user = current(principal);
        if (!"DELETE".equals(confirmation)) {
            redirect.addFlashAttribute("error", "Type DELETE exactly to confirm account deletion.");
            return "redirect:/settings#danger";
        }
        if (!allowFactorAttempt(user.getId(), request)) {
            redirect.addFlashAttribute("error", "Too many verification attempts. Please wait before trying again.");
            return "redirect:/settings#danger";
        }
        if (!security.authorizeSensitiveAction(user.getId(), currentPassword, code)) {
            redirect.addFlashAttribute("error", user.isMfaEnabled()
                    ? "The password or authenticator/recovery code is invalid." : "Current password is incorrect.");
            return "redirect:/settings#danger";
        }
        try { deletion.schedule(user.getId()); }
        catch (IllegalStateException exception) {
            redirect.addFlashAttribute("error", "The confirmation email could not be sent, so deletion was not scheduled.");
            return "redirect:/settings#danger";
        }
        session.invalidate();
        return "redirect:/login?deletionScheduled=true";
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.stockwatch247.service.AccountDataExportService accountDataExport;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.stockwatch247.service.NotificationEmailLinks notificationEmails;

    /** The one switch that pauses every alert email, the same one the email's unsubscribe link sets. */
    @PostMapping("/settings/notification-emails")
    public String notificationEmails(@RequestParam boolean paused, Principal principal, RedirectAttributes redirect) {
        if (notificationEmails != null && notificationEmails.setPaused(current(principal).getId(), paused)) {
            redirect.addFlashAttribute("success", paused
                    ? "Alert emails paused. Everything stays on the website."
                    : "Alert emails switched back on.");
        }
        return "redirect:/settings/analysis-alerts#alert-emails";
    }

    /** One email per alert, or one summary per check run for signal, lifecycle and outlook emails. */
    @PostMapping("/settings/alert-email-digest")
    public String alertEmailDigest(@RequestParam boolean digest, Principal principal, RedirectAttributes redirect) {
        if (notificationEmails != null && notificationEmails.setDigest(current(principal).getId(), digest)) {
            redirect.addFlashAttribute("success", digest
                    ? "Signal emails now arrive as one summary per check run."
                    : "Signal emails now arrive one by one.");
        }
        return "redirect:/settings/analysis-alerts#alert-emails";
    }

    @GetMapping(value = "/settings/export", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<Map<String, Object>> export(Principal principal) {
        User user = current(principal);
        List<Map<String, Object>> rules = alertRules
                .findByUserAndIsActiveTrueOrderByStockAsset_TickerSymbolAscIntervalAscPatternFamilyAscTradeSignalAsc(user)
                .stream().map(this::ruleExport).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("exportedAt", clock.instant().toString()); data.put("email", user.getEmail());
        data.put("firstName", user.getFirstName()); data.put("lastName", user.getLastName());
        data.put("createdAt", user.getCreatedAt()); data.put("theme", user.getThemePreference());
        data.put("learningMode", user.isLearningMode());
        data.put("alertEmailsPaused", user.isNotificationEmailsPaused());
        data.put("alertEmailSummary", user.isAlertEmailDigest());
        data.put("elliottMotiveColor", user.getElliottMotiveColor());
        data.put("elliottCorrectiveColor", user.getElliottCorrectiveColor());
        data.put("elliottSubwaveColor", user.getElliottSubwaveColor());
        data.put("harmonicFormationColor", user.getHarmonicFormationColor());
        data.put("analysisPreferences", analysisPreferences.get(user));
        data.put("signalScoringPreferences", scoringPreferences.get(user));
        data.put("candlestickPatternPreferences", candlestickPatternPreferences.get(user));
        data.put("elliottWavePreferences", elliottWavePreferences.get(user));
        data.put("harmonicPatternPreferences", harmonicPatternPreferences.get(user));
        data.put("mfaEnabled", user.isMfaEnabled()); data.put("activeAlertRules", rules);
        if (accountDataExport != null) data.putAll(accountDataExport.collect(user.getId()));
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=stockwatch-account-data.json").body(data);
    }

    private Map<String, Object> ruleExport(AlertRule rule) {
        Map<String, Object> item = new LinkedHashMap<>(); item.put("symbol", rule.getStockAsset().getTickerSymbol());
        item.put("interval", rule.getInterval()); item.put("family", rule.getPatternFamily());
        item.put("signal", rule.getTradeSignal()); item.put("createdAt", rule.getCreatedAt()); return item;
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.stockwatch247.service.channel.ChannelSettingsService alertChannels;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.stockwatch247.service.channel.VapidKeys vapidKeys;

    private User current(Principal principal) {
        return org.example.stockwatch247.security.CurrentAccount.find(users, principal.getName()).orElseThrow(() -> new IllegalArgumentException("Account not found."));
    }
    private boolean allowFactorAttempt(Long userId, HttpServletRequest request) {
        String client = request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
        return rateLimiter.tryAcquire("settings-factor:user:" + userId, 8, Duration.ofMinutes(10))
                && rateLimiter.tryAcquire("settings-factor:client:" + client, 20, Duration.ofMinutes(10));
    }
}
