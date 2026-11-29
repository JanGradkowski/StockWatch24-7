package org.example.stockwatch247.service;

import org.example.stockwatch247.model.AlertEvent;
import org.example.stockwatch247.model.AlertRule;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.ElliottStageTradePlan;
import org.example.stockwatch247.model.InsiderTrade;
import org.example.stockwatch247.model.InsiderTradeDelivery;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.SignalStength;
import org.example.stockwatch247.model.enums.CongressionalTradeType;
import org.example.stockwatch247.model.enums.SignalLifecycleStatus;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.service.CandlePatternDetectionService.DetectedSignal;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.service.congress.CongressionalTradeStore.ClaimedDelivery;
import org.example.stockwatch247.service.channel.AlertKind;
import org.example.stockwatch247.service.channel.AlertNotice;
import org.example.stockwatch247.service.channel.ChannelFanout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Service
public class AlertNotificationService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AlertNotificationService.class);
    @Autowired
    private WatchlistEmailPolicy watchlistEmails;

    private boolean allowsWatchlistEmail(AlertRule rule, TradeSignal direction) {
        return watchlistEmails==null || watchlistEmails.allows(rule,direction);
    }
    private EmailOutboxService outbox;
    @Autowired
    void setOutbox(EmailOutboxService outbox) { this.outbox = outbox; }

    private void queueAccount(SimpleMailMessage message, long lifetimeSeconds) {
        if (outbox == null) send(message);
        else outbox.enqueue(message, null, java.time.Duration.ofSeconds(lifetimeSeconds));
    }

    @Autowired(required = false)
    private org.example.stockwatch247.i18n.LanguagePreferenceService languages;

    @Autowired(required = false)
    private NotificationEmailLinks links;

    private void localize(SimpleMailMessage message) {
        localize(message, null);
    }

    /**
     * Alert emails end with where to see the alert, how to change which emails arrive and a one-click
     * way to stop them all. They are written in English and go out in the recipient's language,
     * translated line by line.
     */
    private void localize(SimpleMailMessage message, String viewPath) {
        localize(message, viewPath, true);
    }

    /** {@code settingsLinks} is false for an email held for a summary, which carries those links once. */
    private void localize(SimpleMailMessage message, String viewPath, boolean settingsLinks) {
        String[] recipients = message.getTo();
        if (links != null && recipients != null && recipients.length > 0) {
            StringBuilder text = new StringBuilder(message.getText() == null ? "" : message.getText().stripTrailing())
                    .append("\n\n");
            if (viewPath != null) text.append("View in StockWatch: ").append(links.baseUrl()).append(viewPath).append('\n');
            if (settingsLinks) {
                text.append("Manage alert emails: ").append(links.baseUrl()).append(NotificationEmailLinks.MANAGE_PATH).append('\n');
                links.account(recipients[0]).ifPresent(account ->
                        text.append("Stop all alert emails: ").append(links.unsubscribeUrl(account.getId())).append('\n'));
            }
            message.setText(text.toString());
        }
        if (languages == null || recipients == null || recipients.length == 0) return;
        java.util.Locale locale = languages.localeForEmail(recipients[0]);
        message.setSubject(org.example.stockwatch247.i18n.ServerMessages.translate(message.getSubject(), locale));
        message.setText(org.example.stockwatch247.i18n.ServerMessages.translateLines(message.getText(), locale));
    }

    private static String signalPath(AlertEvent event) {
        return event == null || event.getId() == null ? null : "/alerts/signals/" + event.getId();
    }

    /** True when the recipient switched off all alert emails (the unsubscribe link or settings). */
    private boolean notificationEmailsPaused(String recipient) {
        return links != null && links.account(recipient).map(User::isNotificationEmailsPaused).orElse(false);
    }

    /** The recipient's account when it collects signal, lifecycle and outlook emails into summaries. */
    private java.util.Optional<User> summaryAccount(SimpleMailMessage message) {
        String[] recipients = message.getTo();
        if (outbox == null || links == null || recipients == null || recipients.length == 0) return java.util.Optional.empty();
        return links.account(recipients[0]).filter(User::isAlertEmailDigest);
    }

    /**
     * Queues a new signal's email and, for {@code channelKind}, its copy for the account's channels. The channel copy
     * is taken first, from the English text, before the email is localized. Returns whether an email was queued.
     */
    private boolean queueInitial(SimpleMailMessage message, AlertEvent event, boolean email, AlertKind channelKind,
                                 TradeSignal direction) {
        if (channelKind != null && event != null && event.getId() != null) {
            eventToChannels(message, event, channelKind, direction, "initial-alert:" + event.getId(), true);
        }
        if (!email) return false;
        queueInitial(message, event);
        return true;
    }

    private void queueInitial(SimpleMailMessage message, AlertEvent event) {
        var summary = event == null || event.getId() == null ? java.util.Optional.<User>empty() : summaryAccount(message);
        localize(message, signalPath(event), summary.isEmpty());
        if (outbox == null) send(message);
        else if (summary.isPresent()) outbox.hold(message, summary.get().getId(), event.getId(), null,
                "initial-alert:" + event.getId(), "INITIAL");
        else if (!queueForSamePoint(message, event, "initial-alert:" + event.getId(), "INITIAL"))
            outbox.enqueue(message, event == null ? null : event.getId(), java.time.Duration.ofDays(7));
    }

    /** How long a check's new signal email waits at most for the check to combine or release it. */
    static final java.time.Duration SAME_POINT_HOLD = java.time.Duration.ofMinutes(5);

    /**
     * Opens a stock check's email batch: until it closes, new signal emails wait in the queue, then signals that end
     * at the same point go out as one email (see SamePointSignals). Null without the durable queue, whose emails go
     * out at once.
     */
    public SamePointEmailBatch openSamePointBatch() {
        return outbox == null && (channels == null || !channels.enabled()) ? null : SamePointEmailBatch.open(this::sendSamePoint);
    }

    /** Queues a signal email held in the open batch; false when no batch is open. */
    private boolean queueForSamePoint(SimpleMailMessage message, AlertEvent event, String key, String receipt) {
        SamePointEmailBatch batch = SamePointEmailBatch.current();
        if (batch == null || event == null || event.getId() == null || event.getAlertRule() == null) return false;
        outbox.enqueueHeld(message, event.getId(), java.time.Duration.ofDays(7), key, receipt, SAME_POINT_HOLD);
        batch.hold(event, key);
        return true;
    }

    /**
     * A closed batch's emails: one email for each point with several new signals, highest score first; the others
     * go out on their own. A failure leaves the held emails to go out on their own once the hold has passed.
     */
    void sendSamePoint(List<SamePointEmailBatch.Held> held) {
        try {
            sendSamePointEmails(held);
        } finally {
            releaseChannels(held);
        }
    }

    /** The check finished: its held channel messages may go, grouped by the point they share. */
    private void releaseChannels(List<SamePointEmailBatch.Held> held) {
        if (channels == null) return;
        java.util.Map<Long, List<String>> byUser = new java.util.LinkedHashMap<>();
        for (SamePointEmailBatch.Held note : held) {
            AlertRule rule = note.event().getAlertRule();
            if (rule == null || rule.getUser() == null || rule.getUser().getId() == null) continue;
            byUser.computeIfAbsent(rule.getUser().getId(), ignored -> new ArrayList<>()).add(note.deduplicationKey());
        }
        byUser.forEach((user, keys) -> {
            try {
                channels.release(keys, user);
            } catch (RuntimeException failure) {
                log.warn("Held channel messages left to their hold: user={} reason={}", user, failure.toString());
            }
        });
    }

    private void sendSamePointEmails(List<SamePointEmailBatch.Held> held) {
        if (outbox == null) return;
        java.util.Map<Object, List<SamePointEmailBatch.Held>> points = new java.util.LinkedHashMap<>();
        for (SamePointEmailBatch.Held note : held) {
            AlertEvent event = note.event();
            boolean identified = event.getAlertRule().getUser() != null && event.getAlertRule().getUser().getId() != null
                    && event.getAlertRule().getStockAsset() != null && event.getAlertRule().getStockAsset().getId() != null
                    && event.patternEnd() != null;
            points.computeIfAbsent(identified ? SamePointSignals.Point.of(event) : note, ignored -> new ArrayList<>()).add(note);
        }
        for (List<SamePointEmailBatch.Held> point : points.values()) {
            try {
                if (point.size() == 1) {
                    outbox.release(List.of(point.getFirst().deduplicationKey()));
                    continue;
                }
                List<SamePointEmailBatch.Held> ordered = point.stream()
                        .sorted(java.util.Comparator.comparing((SamePointEmailBatch.Held note) -> note.event().getConfidenceScore(),
                                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
                                .thenComparing(note -> note.event().getId()))
                        .toList();
                AlertEvent lead = ordered.getFirst().event();
                outbox.combineHeld(ordered.stream().map(SamePointEmailBatch.Held::deduplicationKey).toList(),
                        payloads -> samePointMessage(lead, payloads));
            } catch (RuntimeException failure) {
                log.warn("Same-point signal emails left to their hold: events={} reason={}",
                        point.stream().map(note -> note.event().getId()).toList(), failure.toString());
            }
        }
    }

    /**
     * One email for signals that end at the same point: what they share, their subjects, then each email in full,
     * and the email settings links once at the end instead of after each.
     */
    SimpleMailMessage samePointMessage(AlertEvent lead, List<EmailOutboxService.Payload> payloads) {
        EmailOutboxService.Payload first = payloads.getFirst();
        Locale locale = languages == null || first.to() == null || first.to().length == 0
                ? Locale.ENGLISH : languages.localeForEmail(first.to()[0]);
        AlertRule rule = lead.getAlertRule();
        List<String> settings = new ArrayList<>();
        if (links != null && first.to() != null && first.to().length > 0) {
            settings.add("Manage alert emails: " + links.baseUrl() + NotificationEmailLinks.MANAGE_PATH);
            links.account(first.to()[0]).ifPresent(account ->
                    settings.add("Stop all alert emails: " + links.unsubscribeUrl(account.getId())));
        }
        List<String> localizedSettings = settings.stream()
                .map(line -> org.example.stockwatch247.i18n.ServerMessages.translateLines(line, locale)).toList();
        List<EmailOutboxService.Payload> bodies = payloads.stream().map(payload -> new EmailOutboxService.Payload(
                payload.from(), payload.to(), payload.subject(), payload.text().lines()
                        .filter(line -> !localizedSettings.contains(line.stripTrailing()))
                        .collect(java.util.stream.Collectors.joining("\n")))).toList();
        String symbol = rule.getStockAsset().getTickerSymbol();
        String introduction = translateLine("These " + payloads.size() + " signals on " + stockLabel(rule.getStockAsset())
                + " end at the same point (" + SignalPeriodFormatter.format(lead.patternEnd(), rule.getInterval(), signalTimeZone)
                + ").", locale) + "\n" + translateLine("Each keeps its own plan, entry, stop and target below.", locale);
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(first.from());
        message.setTo(first.to());
        message.setSubject(translateLine("StockWatch: " + payloads.size() + " signals at the same point on " + symbol, locale));
        StringBuilder text = new StringBuilder(EmailOutboxService.combinedText(introduction, bodies));
        if (!localizedSettings.isEmpty()) text.append('\n').append(String.join("\n", localizedSettings)).append('\n');
        message.setText(text.toString());
        return message;
    }

    private static String translateLine(String text, Locale locale) {
        return org.example.stockwatch247.i18n.ServerMessages.translate(text, locale);
    }

    /** As {@link #queueInitial(SimpleMailMessage, AlertEvent, boolean, AlertKind, TradeSignal)}, for a follow-up. */
    private boolean queueFollowUp(SimpleMailMessage message, AlertEvent event, String transition, boolean email,
                                  AlertKind channelKind, TradeSignal direction) {
        if (channelKind != null && event != null && event.getId() != null) {
            eventToChannels(message, event, channelKind, direction, "follow-up:" + event.getId() + ":" + transition, false);
        }
        if (!email) return false;
        queueFollowUp(message, event, transition);
        return true;
    }

    private void queueFollowUp(SimpleMailMessage message, AlertEvent event, String transition) {
        var summary = summaryAccount(message);
        localize(message, signalPath(event), summary.isEmpty());
        if (outbox == null) send(message);
        else {
            if (event == null || event.getId() == null)
                throw new IllegalStateException("A persisted event is required for a technical follow-up.");
            String key = "follow-up:" + event.getId() + ":" + transition;
            if (summary.isPresent()) outbox.hold(message, summary.get().getId(), event.getId(), null, key, "FOLLOW_UP");
            else outbox.enqueue(message, event.getId(), java.time.Duration.ofDays(7), key, "FOLLOW_UP");
        }
    }

    /** Queues a lifecycle email and its channel copy, each when wanted; returns whether an email was queued. */
    private boolean queueLifecycle(SimpleMailMessage message, AlertEvent event) {
        AlertKind kind = outcomeKind(event.getLifecycleStatus());
        boolean channel = channelsWant(event.getAlertRule(), kind, event.getTradeSignal());
        return queueFollowUp(message, event, "lifecycle:" + event.getLifecycleStatus() + ":"
                + event.getResolutionCandleTimestamp(), isSignalLifecycleEmailEnabled(event), channel ? kind : null,
                event.getTradeSignal());
    }

    /** A lifecycle message is built when its email or one of the account's channels wants it. */
    private boolean lifecycleWanted(AlertEvent event) {
        return isSignalLifecycleEmailEnabled(event) || event != null && event.getAlertRule() != null
                && channelsWant(event.getAlertRule(), outcomeKind(event.getLifecycleStatus()), event.getTradeSignal());
    }

    // ------------------------------------------------------------------ alert channels

    @Autowired(required = false)
    private ChannelFanout channels;

    void setChannels(ChannelFanout channels) { this.channels = channels; }

    /** Whether insider and congressional alerts have anywhere to go: email, or the account's channels. */
    public boolean deliversActivityAlerts() {
        return emailEnabled || channels != null && channels.enabled();
    }

    static String channelDirection(TradeSignal direction) {
        return direction == TradeSignal.BUY ? "BUY" : direction == TradeSignal.SELL ? "SELL" : null;
    }

    static AlertKind signalKind(AlertPatternFamily family) {
        if (family == AlertPatternFamily.ELLIOTT_WAVE) return AlertKind.SIGNAL_ELLIOTT;
        if (family == AlertPatternFamily.HARMONIC_FORMATION) return AlertKind.SIGNAL_HARMONIC;
        return AlertKind.SIGNAL_CANDLESTICK;
    }

    /** The channel kind of a signal's follow-up, matching the email switches for its lifecycle status. */
    static AlertKind outcomeKind(SignalLifecycleStatus status) {
        if (status == null) return AlertKind.OUTCOME_EXPIRED;
        return switch (status) {
            case DETECTED, CONFIRMED -> AlertKind.OUTCOME_CONFIRMED;
            case INVALIDATED -> AlertKind.OUTCOME_INVALIDATED;
            case REJECTED, EXPIRED, POTENTIAL -> AlertKind.OUTCOME_EXPIRED;
        };
    }

    /**
     * True when an active channel of the rule's owner takes this kind of alert in this direction and the owner's
     * watchlists follow it. Unlike email, a list's email switch does not matter here.
     */
    private boolean channelsWant(AlertRule rule, AlertKind kind, TradeSignal direction) {
        if (channels == null || rule == null || rule.getUser() == null || rule.getUser().getId() == null) return false;
        if (!channels.wants(rule.getUser().getId(), kind, channelDirection(direction))) return false;
        return watchlistEmails == null || direction == null || rule.getStockAsset() == null || rule.getInterval() == null
                || watchlistEmails.follows(rule, direction);
    }

    private boolean channelsWant(Long userId, AlertKind kind, String symbol, String type, String interval) {
        if (channels == null || userId == null || !channels.wants(userId, kind, null)) return false;
        return watchlistEmails == null || symbol == null || watchlistEmails.follows(userId, symbol, type, interval, "ANY");
    }

    /** A signal's alert for the account's channels, from the email's English text, keyed like its email. */
    private void eventToChannels(SimpleMailMessage message, AlertEvent event, AlertKind kind, TradeSignal direction,
                                 String key, boolean newSignal) {
        if (channels == null) return;
        AlertRule rule = event.getAlertRule();
        String point = newSignal ? pointKey(event) : null;
        AlertNotice notice = new AlertNotice(rule.getUser().getId(), kind, channelDirection(direction),
                rule.getStockAsset().getTickerSymbol(), message.getSubject(), message.getText(), signalPath(event), key,
                AlertNotice.Source.ALERT_EVENT, event.getId(), point, eventFacts(event, rule, direction));
        SamePointEmailBatch batch = point == null ? null : SamePointEmailBatch.current();
        if (batch != null) {
            // Held while the check runs, so the signals that end at this point go out as one message.
            channels.publish(notice, SAME_POINT_HOLD);
            batch.hold(event, key);
        } else {
            channels.publish(notice);
        }
    }

    /** Signals of one account that end at the same point share this key (see SamePointSignals.Point). */
    static String pointKey(AlertEvent event) {
        AlertRule rule = event.getAlertRule();
        if (rule == null || rule.getUser() == null || rule.getUser().getId() == null || rule.getStockAsset() == null
                || rule.getStockAsset().getId() == null || event.patternEnd() == null) return null;
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(
                    SamePointSignals.Point.of(event).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "point:" + java.util.HexFormat.of().formatHex(digest, 0, 16);
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable.", unavailable);
        }
    }

    /** Structured values for push titles and webhook JSON; the names are stable English. */
    private java.util.Map<String, Object> eventFacts(AlertEvent event, AlertRule rule, TradeSignal direction) {
        java.util.Map<String, Object> facts = new java.util.LinkedHashMap<>();
        facts.put("family", familyLabel(rule.getPatternFamily()));
        if (event.getPattern() != null) facts.put("pattern", patternLabel(event.getPattern()));
        facts.put("interval", intervalLabel(rule.getInterval()));
        facts.put("direction", directionLabel(direction));
        if (event.getTradeEntryPrice() != null) facts.put("entry", event.getTradeEntryPrice());
        if (event.getStopLossPrice() != null) facts.put("stop", event.getStopLossPrice());
        if (event.getProfitTargetPrice() != null) facts.put("target", event.getProfitTargetPrice());
        if (event.getConfidenceScore() != null) facts.put("score", event.getConfidenceScore());
        if (event.getClosePrice() != null) facts.put("close", event.getClosePrice());
        if (event.getSignalCandleTimestamp() != null) facts.put("signalPeriod",
                SignalPeriodFormatter.format(event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone));
        if (event.getLifecycleStatus() != null) facts.put("status", event.getLifecycleStatus().name());
        return facts;
    }

    private void toChannels(long userId, AlertKind kind, String symbol, String subject, String body, String viewPath,
                            String key, AlertNotice.Source source, Long sourceId, java.util.Map<String, Object> facts) {
        if (channels == null) return;
        channels.publish(new AlertNotice(userId, kind, null, symbol, subject, body, viewPath, key, source, sourceId, null,
                facts));
    }

    public boolean usesDurableDelivery() { return outbox != null; }

    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final boolean emailEnabled;
    private final String fromAddress;
    private final ZoneId signalTimeZone;
    private final AnalysisPreferencesService preferencesService;
    private final CandleRepository candleRepository;

    @Autowired
    public AlertNotificationService(ObjectProvider<JavaMailSender> mailSenderProvider,
                                    @Value("${alerts.email.enabled:false}") boolean emailEnabled,
                                    @Value("${alerts.email.from:no-reply@stockwatch.local}") String fromAddress,
                                    @Value("${alerts.email.time-zone:${alerts.schedule.zone:Europe/Brussels}}") String signalTimeZone,
                                    AnalysisPreferencesService preferencesService,
                                    CandleRepository candleRepository) {
        this.mailSenderProvider = mailSenderProvider;
        this.emailEnabled = emailEnabled;
        this.fromAddress = fromAddress;
        this.signalTimeZone = ZoneId.of(signalTimeZone);
        this.preferencesService = preferencesService;
        this.candleRepository = candleRepository;
    }

    AlertNotificationService(ObjectProvider<JavaMailSender> mailSenderProvider,
                             boolean emailEnabled,
                             String fromAddress,
                             String signalTimeZone) {
        this(mailSenderProvider, emailEnabled, fromAddress, signalTimeZone, null, null);
    }

    AlertNotificationService(ObjectProvider<JavaMailSender> mailSenderProvider,
                             boolean emailEnabled,
                             String fromAddress,
                             String signalTimeZone,
                             CandleRepository candleRepository) {
        this(mailSenderProvider, emailEnabled, fromAddress, signalTimeZone, null, candleRepository);
    }

    @Autowired(required = false)
    private org.example.stockwatch247.i18n.Messages messages;

    private org.example.stockwatch247.i18n.Messages messages() {
        return messages != null ? messages : org.example.stockwatch247.i18n.Messages.standalone();
    }

    /** Account emails go out in the recipient's language: their saved choice, else the browser last seen. */
    private String text(User user, String key, Object... args) {
        return messages().get(org.example.stockwatch247.i18n.LanguagePreferenceService.localeFor(user), key, args);
    }

    public void sendVerificationEmail(User user, String verificationUrl) {
        if (!emailEnabled) {
            throw new IllegalStateException("Email delivery is not configured.");
        }
        SimpleMailMessage message = baseMessage(user, text(user, "email.verify.subject"));
        message.setText(text(user, "email.verify.body", verificationUrl));
        queueAccount(message, 86400);
    }

    public void sendPasswordSecurityCode(User user, String code, boolean reset) {
        requireEmailDelivery();
        SimpleMailMessage message = baseMessage(user,
                text(user, reset ? "email.passwordCode.subject.reset" : "email.passwordCode.subject.change"));
        message.setText(text(user, "email.passwordCode.body", code));
        queueAccount(message, 300);
    }

    /** Subject and body are the English texts; they are translated through the server-message catalog. */
    public void sendSecurityNotice(User user, String subject, String body) {
        requireEmailDelivery();
        java.util.Locale locale = org.example.stockwatch247.i18n.LanguagePreferenceService.localeFor(user);
        SimpleMailMessage message = baseMessage(user, org.example.stockwatch247.i18n.ServerMessages.translate(subject, locale));
        message.setText(org.example.stockwatch247.i18n.ServerMessages.translate(body, locale)
                + "\n\n" + text(user, "email.security.footer"));
        queueAccount(message, 86400);
    }

    public void sendExistingAccountSignupNotice(User user, String loginUrl) {
        requireEmailDelivery();
        SimpleMailMessage message = baseMessage(user, text(user, "email.existingSignup.subject"));
        message.setText(text(user, "email.existingSignup.body", loginUrl));
        queueAccount(message, 86400);
    }

    public void sendAccountDeletionNotice(User user, String cancellationUrl) {
        requireEmailDelivery();
        SimpleMailMessage message = baseMessage(user, text(user, "email.deletion.subject"));
        message.setText(text(user, "email.deletion.body", cancellationUrl));
        queueAccount(message, 86400);
    }

    public void sendAccountDeletedNotice(User user) {
        requireEmailDelivery();
        SimpleMailMessage message = baseMessage(user, text(user, "email.deleted.subject"));
        message.setText(text(user, "email.deleted.body"));
        queueAccount(message, 86400);
    }

    /**
     * An alert channel stopped on its own: Discord or the receiver removed it ({@code removed}), or it kept failing.
     * An account notice, so it is not held back by "Pause all alert emails".
     */
    public void sendChannelStoppedNotice(User user, String label, String channelType, boolean removed) {
        requireEmailDelivery();
        String type = text(user, "channel.type." + channelType);
        SimpleMailMessage message = baseMessage(user, text(user, "email.channelStopped.subject", type, label));
        message.setText(text(user, removed ? "email.channelStopped.removed" : "email.channelStopped.failing", type, label)
                + "\n\n" + text(user, "email.channelStopped.fix",
                (links == null ? "" : links.baseUrl()) + "/settings/alert-delivery"));
        queueAccount(message, 86400 * 3);
    }

    /** A channel now receives the account's alerts; sent so a link someone else completed does not go unnoticed. */
    public void sendChannelAddedNotice(User user, String label, String channelType) {
        requireEmailDelivery();
        String type = text(user, "channel.type." + channelType);
        SimpleMailMessage message = baseMessage(user, text(user, "email.channelAdded.subject", type));
        message.setText(text(user, "email.channelAdded.body", type, label,
                (links == null ? "" : links.baseUrl()) + "/settings/alert-delivery")
                + "\n\n" + text(user, "email.security.footer"));
        queueAccount(message, 86400);
    }

    private SimpleMailMessage baseMessage(User user, String subject) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(user.getEmail());
        message.setSubject(subject);
        return message;
    }

    private void requireEmailDelivery() {
        if (!emailEnabled) {
            throw new IllegalStateException("Email delivery is not configured.");
        }
    }

    public boolean sendSignalEmail(AlertRule rule, DetectedSignal signal) {
        return sendSignalEmail(rule, signal, null);
    }

    // Readable values for alert emails, as the pages show them; the translation tables carry their Polish forms.
    static String patternLabel(CandlePattern pattern) {
        return pattern == null ? "Unknown pattern" : pattern.label();
    }

    static String familyLabel(AlertPatternFamily family) {
        return switch (family == null ? AlertPatternFamily.CANDLESTICK : family) {
            case CANDLESTICK -> "Candlestick";
            case ELLIOTT_WAVE -> "Elliott Wave";
            case HARMONIC_FORMATION -> "Harmonic Formation";
        };
    }

    static String directionLabel(TradeSignal direction) {
        if (direction == null) return "Hold";
        return switch (direction) {
            case BUY -> "Buy";
            case SELL -> "Sell/Short";
            default -> "Hold";
        };
    }

    static String intervalLabel(org.example.stockwatch247.model.enums.TimeInterval interval) {
        if (interval == null) return "";
        String text = interval.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    /** "AAPL (Apple Inc.)", or the ticker alone while no provider has named the company. */
    static String stockLabel(org.example.stockwatch247.model.StockAsset asset) {
        return org.example.stockwatch247.model.StockAsset.hasRealName(asset)
                ? asset.getTickerSymbol() + " (" + asset.getCompanyName() + ")" : asset.getTickerSymbol();
    }

    public boolean sendSignalEmail(AlertRule rule, DetectedSignal signal, AlertEvent lifecycleEvent) {
        if (rule.getPatternFamily() == AlertPatternFamily.HARMONIC_FORMATION) {
            return sendHarmonicSignalEmail(rule, signal, lifecycleEvent);
        }
        boolean requiresNextCandleConfirmation = rule.getPatternFamily() == AlertPatternFamily.CANDLESTICK
                && CandlestickSignalLifecyclePolicy.requiresNextCandleConfirmation(signal.pattern());
        boolean endOfWaveC = rule.getPatternFamily() == AlertPatternFamily.ELLIOTT_WAVE
                && isElliottCorrection(signal.pattern());
        boolean endOfWaveV = rule.getPatternFamily() == AlertPatternFamily.ELLIOTT_WAVE
                && isElliottWaveVEnd(signal.pattern());
        String subject = endOfWaveC
                ? "StockWatch Elliott wave C completed: " + directionLabel(signal.tradeSignal())
                    + " on " + rule.getStockAsset().getTickerSymbol()
                : endOfWaveV
                ? "StockWatch Elliott wave V completed: " + directionLabel(signal.tradeSignal())
                    + " on " + rule.getStockAsset().getTickerSymbol()
                : requiresNextCandleConfirmation
                ? "StockWatch potential " + signal.tradeSignal().name().toLowerCase()
                    + " pattern awaiting detection gate: " + patternLabel(signal.pattern())
                    + " on " + rule.getStockAsset().getTickerSymbol()
                : "StockWatch pattern detected: " + patternLabel(signal.pattern())
                    + " on " + rule.getStockAsset().getTickerSymbol();
        String eventDescription = endOfWaveC
                ? "End of Elliott correction (wave C)"
                : endOfWaveV
                ? "End of Elliott impulse (wave V)"
                : requiresNextCandleConfirmation
                ? "Potential one-candle reversal; awaiting the mandatory next-candle detection gate"
                : lifecycleEvent != null && lifecycleEvent.isLifecycleTracked()
                ? "Validated candlestick pattern; close-based lifecycle tracking started"
                : "Validated candlestick pattern";
        String researchHorizonSection = CandlestickHorizonGuidance
                .forSignal(rule.getPatternFamily(), rule.getInterval())
                .map(guidance -> """

                        Research horizon: %s
                        Horizon context: %s
                        Horizon note: %s""".formatted(
                        guidance.label(),
                        guidance.summary(),
                        guidance.disclaimer()
                ))
                .orElse("");
        String lifecycleSection = detectedLifecycleSection(rule, signal, lifecycleEvent);
        String scoreVersion = signal.pattern() != null && signal.pattern().name().startsWith("ELLIOTT_")
                ? ElliottWaveDetectionService.SETUP_SCORE_VERSION
                : CandlePatternDetectionService.SETUP_SCORE_VERSION;
        String scoreNote = scoreVersion != null && scoreVersion.startsWith("CANDLE_V")
                ? "experimental technical confluence; V4 has not demonstrated stable out-of-sample "
                        + "predictive ordering and is not a probability of profit"
                : "technical confluence, not a probability of profit";
        String scoreBreakdown = SignalScoreBreakdown.formatEmail(signal.reasons(), signal.tradeSignal());
        String body = """
                %s technical pattern was detected for %s.

                Pattern family: %s
                Pattern: %s
                Signal event: %s
                Direction classification: %s
                Setup strength: %s
                Heuristic setup score: %d/100
                Score model: %s
                Score note: %s.

                Score breakdown
                %s

                Interval: %s%s%s
                Signal candle period: %s
                Close price: %.2f
                """.formatted(
                requiresNextCandleConfirmation ? "A potential" : "A",
                stockLabel(rule.getStockAsset()),
                familyLabel(rule.getPatternFamily()),
                patternLabel(signal.pattern()),
                eventDescription,
                requiresNextCandleConfirmation
                        ? "POTENTIAL " + signal.tradeSignal() + " — AWAITING DETECTION GATE"
                        : directionLabel(signal.tradeSignal()),
                setupStrengthLabel(signal.strength()),
                signal.setupScore(),
                scoreVersion,
                scoreNote,
                scoreBreakdown,
                intervalLabel(rule.getInterval()),
                researchHorizonSection,
                lifecycleSection,
                SignalPeriodFormatter.format(signal.candleTimestamp(), rule.getInterval(), signalTimeZone),
                signal.closePrice()
        );

        boolean email = isSignalEmailEnabled(rule, signal);
        AlertKind channelKind = signalKind(rule.getPatternFamily());
        boolean channel = channelsWant(rule, channelKind, signal.tradeSignal());
        if (!email && !channel) {
            log.debug("[EMAIL DISABLED] Signal email suppressed for "
                    + rule.getStockAsset().getTickerSymbol() + ".");
            return false;
        }

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject(subject);
        message.setText(body);
        return queueInitial(message, lifecycleEvent, email, channel ? channelKind : null, signal.tradeSignal());
    }

    public boolean sendDevelopingElliottEmail(
            AlertRule rule,
            DetectedSignal signal,
            AlertEvent event,
            boolean invalidated) {
        return sendDevelopingElliottEmail(rule, signal, event, invalidated, false);
    }

    public boolean sendDevelopingElliottEmail(AlertRule rule, DetectedSignal signal, AlertEvent event, boolean invalidated, boolean initial) {
        if (rule == null || signal == null || event == null || event.getElliottSignalStage() == null) {
            throw new IllegalArgumentException("A developing Elliott stage is required for email delivery.");
        }
        String symbol = rule.getStockAsset().getTickerSymbol();
        String stage = switch (event.getElliottSignalStage()) {
            case WAVE_II_END -> "Wave II ending";
            case WAVE_III_END -> "Wave III ending";
            case WAVE_IV_END -> "Wave IV ending";
            case WAVE_V_END -> "Wave V ending";
            case CORRECTION_END -> "ABC correction ending";
        };
        String subject = invalidated
                ? "StockWatch Elliott count invalidated: " + symbol
                : "StockWatch Elliott cycle updated: " + stage + " on " + symbol;
        String body = invalidated
                ? """
                        A developing Elliott count was invalidated for %s.

                        Interval: %s
                        Last validated stage: %s
                        Resolution price: %.4f
                        Reason: %s

                        This count is closed. StockWatch will continue searching for a new valid origin and alternate count.
                        """.formatted(
                        symbol, intervalLabel(rule.getInterval()), stage, signal.closePrice(),
                        event.getLifecycleResolutionReason() == null
                                ? "A hard Elliott structure boundary was crossed."
                                : event.getLifecycleResolutionReason())
                : """
                        A developing Elliott cycle was updated for %s.

                        Interval: %s
                        Current stage: %s
                        Expected next move: %s
                        Stage confirmation period: %s
                        Confirmation close: %.4f
                        Correction structure: %s
                        Forecast: %s
                        %s
                        Structure confidence: %d/100

                        Evidence
                        %s

                        The stop and target are rule-based projections, not guarantees or financial advice.
                        """.formatted(
                        symbol,
                        intervalLabel(rule.getInterval()),
                        stage,
                        directionLabel(signal.tradeSignal()),
                        SignalPeriodFormatter.format(
                                signal.candleTimestamp(), rule.getInterval(), signalTimeZone),
                        signal.closePrice(),
                        event.getElliottCorrectionType() == null
                                ? "No completed parent correction yet" : event.getElliottCorrectionType(),
                        event.getElliottForecastLabel(),
                        elliottPossibleTradeSection(event),
                        signal.setupScore(),
                        SignalScoreBreakdown.formatEmail(signal.reasons(), signal.tradeSignal()));
        boolean email = isDevelopingElliottEmailEnabled(rule);
        AlertKind channelKind = invalidated ? AlertKind.OUTCOME_INVALIDATED : AlertKind.SIGNAL_ELLIOTT;
        boolean channel = channelsWant(rule, channelKind, signal.tradeSignal());
        if (!email && !channel) {
            log.debug("[EMAIL DISABLED] Developing Elliott email suppressed for " + symbol + ".");
            return false;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject(subject);
        message.setText(body);
        String key = initial ? "initial-alert:" + event.getId() : "elliott-stage:" + event.getId() + ":" + event.getElliottSignalStage() + ":" + signal.candleTimestamp() + ":" + invalidated;
        String receipt = initial ? "INITIAL" : "FOLLOW_UP";
        if (channel && event.getId() != null) eventToChannels(message, event, channelKind, signal.tradeSignal(), key, !invalidated);
        if (!email) return false;
        localize(message, signalPath(event));
        if (outbox == null) send(message);
        // A count reaching a new wave is a new signal at its point; an invalidation is not.
        else if (invalidated || !queueForSamePoint(message, event, key, receipt))
            outbox.enqueue(message, event.getId(), java.time.Duration.ofDays(7), key, receipt);
        return true;
    }

    private String elliottPossibleTradeSection(AlertEvent event) {
        if (event.getTradeQualification() != null) return qualifiedTradeSection(event);
        if (event.getStopLossPrice() == null || event.getProfitTargetPrice() == null) {
            return event.getTradeQualification() == null ? "Possible-trade plan: unavailable for this retained count." : event.getTradeQualification();
        }
        if (event.getTradeEntryPrice() == null || event.getElliottTargetZoneLow() == null
                || event.getElliottTargetZoneHigh() == null
                || event.getElliottRequiredRewardRiskRatio() == null) {
            return """
                    Possible-trade entry: %.4f
                    Stop loss: %.4f
                    Projected price target: %.4f
                    """.formatted(event.getTradeEntryPrice(), event.getStopLossPrice(),
                    event.getProfitTargetPrice());
        }
        return """
                Possible-trade entry: %.4f
                Structural stop: %.4f
                Buffered stop loss: %.4f
                Fibonacci target zone: %.4f to %.4f
                Conservative target trigger: %.4f
                Target basis: %s
                Risk/reward: 1:%.2f (required 1:%.0f)
                Trade-plan status: %s
                """.formatted(
                event.getTradeEntryPrice(), event.getStructuralStopPrice(), event.getStopLossPrice(),
                event.getElliottTargetZoneLow(), event.getElliottTargetZoneHigh(),
                event.getProfitTargetPrice(), event.getElliottTargetBasis(),
                event.getRewardRiskRatio(), event.getElliottRequiredRewardRiskRatio(),
                event.isElliottTradeActionable()
                        ? "ACTIONABLE POSSIBLE TRADE" : "PROJECTION ONLY");
    }

    public boolean sendElliottTradePlanOutcomeEmail(ElliottStageTradePlan plan) {
        if (plan == null || plan.getAlertEvent() == null
                || plan.getAlertEvent().getAlertRule() == null || plan.getStatus() == null) {
            throw new IllegalArgumentException("A resolved Elliott trade plan is required.");
        }
        AlertRule rule = plan.getAlertEvent().getAlertRule();
        String symbol = rule.getStockAsset().getTickerSymbol();
        String outcome = switch (plan.getStatus()) {
            case TARGET_REACHED -> "TARGET REACHED";
            case STOPPED -> "STOP REACHED";
            case STRUCTURE_INVALIDATED -> "ELLIOTT COUNT INVALIDATED";
            case TIME_STOPPED -> "TIME STOPPED";
            case STAGE_COMPLETED -> "STAGE COMPLETED";
            case REVISED -> "PLAN REVISED";
            case ACTIVE -> "ACTIVE";
            case PROJECTION_ONLY -> "PROJECTION ONLY";
            case NOT_FILLED -> "NOT FILLED";
        };
        String body = """
                An Elliott possible-trade plan was resolved for %s.

                Interval: %s
                Elliott stage: %s
                Expected move: %s
                Outcome: %s
                Entry: %.4f
                Structural stop: %.4f
                Buffered stop loss: %.4f
                Fibonacci target zone: %.4f to %.4f
                Conservative target trigger: %.4f
                Target basis: %s
                Risk/reward: 1:%.2f (required 1:%.0f)
                Resolution period: %s
                %s: %.4f
                Reason: %s

                A structural invalidation closes the Elliott count itself. A buffered-stop outcome closes only this possible-trade plan unless a hard Elliott rule was also broken. This is a rule-based projection, not financial advice.
                """.formatted(
                symbol,
                intervalLabel(rule.getInterval()),
                plan.getStage(),
                plan.getExpectedMove(),
                outcome,
                plan.getEntryPrice(),
                plan.getStructuralStopPrice(),
                plan.getStopLossPrice(),
                plan.getTargetZoneLow(),
                plan.getTargetZoneHigh(),
                plan.getTargetTriggerPrice(),
                plan.getTargetBasis(),
                plan.getActualRewardRiskRatio(),
                plan.getRequiredRewardRiskRatio(),
                plan.getResolutionTimestamp() == null ? "Unavailable" : SignalPeriodFormatter.format(
                        plan.getResolutionTimestamp(), rule.getInterval(), signalTimeZone),
                plan.getResolutionFillPrice() == null ? "Resolution close" : "Modeled exit before costs",
                plan.getResolutionFillPrice() != null ? plan.getResolutionFillPrice() : plan.getResolutionClosePrice() == null ? plan.getEntryPrice() : plan.getResolutionClosePrice(),
                plan.getResolutionReason() == null ? outcome : plan.getResolutionReason());
        SignalLifecycleStatus preferenceStatus = plan.getStatus()
                == org.example.stockwatch247.model.enums.ElliottTradePlanStatus.TARGET_REACHED
                ? SignalLifecycleStatus.CONFIRMED : SignalLifecycleStatus.INVALIDATED;
        boolean email = emailEnabled && allowsWatchlistEmail(rule, plan.getExpectedMove()) && (preferencesService == null
                || preferencesService.allowsLifecycleEmail(
                rule.getUser(), preferenceStatus, rule.getInterval(), plan.getExpectedMove()));
        AlertKind channelKind = outcomeKind(preferenceStatus);
        boolean channel = channelsWant(rule, channelKind, plan.getExpectedMove());
        if (!email && !channel) {
            log.debug("[EMAIL DISABLED] Elliott trade outcome email suppressed for " + symbol + ".");
            return false;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject("StockWatch Elliott trade plan: " + outcome + " on " + symbol);
        message.setText(body);
        return queueFollowUp(message, plan.getAlertEvent(), "elliott-plan:" + plan.getId() + ":"
                + plan.getStatus() + ":" + plan.getResolutionTimestamp(), email, channel ? channelKind : null,
                plan.getExpectedMove());
    }

    private boolean isDevelopingElliottEmailEnabled(AlertRule rule) {
        return emailEnabled && allowsWatchlistEmail(rule,rule.getTradeSignal()) && (preferencesService == null || preferencesService.allowsNewSignalEmail(
                rule.getUser(), AlertPatternFamily.ELLIOTT_WAVE,
                rule.getInterval(), rule.getTradeSignal()));
    }

    private boolean sendHarmonicSignalEmail(
            AlertRule rule,
            DetectedSignal signal,
            AlertEvent event) {
        if (event == null || event.getHarmonicEndpointTimestamp() == null
                || event.getHarmonicPointsSnapshot() == null) {
            throw new IllegalArgumentException("A harmonic geometry snapshot is required for email delivery.");
        }
        String symbol = rule.getStockAsset().getTickerSymbol();
        String patternLabel = signal.pattern().name()
                .replace("HARMONIC_", "")
                .replace('_', ' ');
        String endpointLabel = "D";
        String body = """
                A confirmed harmonic formation was detected for %s.

                Ticker: %s
                Pattern family: Harmonic Formation
                Formation: %s
                Direction: %s
                Interval: %s
                Completion point: %s
                Completion period: %s
                Completion price: %.4f
                Confirmation / signal period: %s
                Confirmation candle close: %.4f
                %s
                Setup score: %d/100
                Score model: %s
                Score meaning: hard structural rules passed; the base geometry score reflects tolerated soft Fibonacci/proportion deviations, then cross-pattern confluence from the preceding eight candles can add or subtract 10 points per other pattern family.

                Formation points
                %s

                Measured ratios
                %s

                Score evidence
                %s

                This alert describes a completed geometric setup. The score is not a probability of profit,
                price target, or recommendation.
                """.formatted(
                symbol,
                symbol,
                patternLabel,
                directionLabel(signal.tradeSignal()),
                intervalLabel(rule.getInterval()),
                endpointLabel,
                SignalPeriodFormatter.format(
                        event.getHarmonicEndpointTimestamp(), rule.getInterval(), signalTimeZone),
                event.getHarmonicEndpointPrice(),
                SignalPeriodFormatter.format(signal.candleTimestamp(), rule.getInterval(), signalTimeZone),
                signal.closePrice(),
                harmonicStopSection(event),
                signal.setupScore(),
                HarmonicPatternDetectionService.RULE_VERSION,
                formatHarmonicPoints(event.getHarmonicPointsSnapshot(), rule),
                formatHarmonicMeasurements(event.getHarmonicMeasurementsSnapshot()),
                SignalScoreBreakdown.formatEmail(signal.reasons(), signal.tradeSignal())
        );

        boolean email = isSignalEmailEnabled(rule, signal);
        boolean channel = channelsWant(rule, AlertKind.SIGNAL_HARMONIC, signal.tradeSignal());
        if (!email && !channel) {
            log.debug("[EMAIL DISABLED] Harmonic signal email suppressed for " + symbol + ".");
            return false;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject("StockWatch harmonic " + patternLabel.toLowerCase()
                + ": " + directionLabel(signal.tradeSignal()) + " on " + symbol);
        message.setText(body);
        return queueInitial(message, event, email, channel ? AlertKind.SIGNAL_HARMONIC : null, signal.tradeSignal());
    }

    private String qualifiedTradeSection(AlertEvent event) {
        return "Trade qualification: " + event.getTradeQualification()
                + "\n" + entryLine(event)
                + "\nStructural boundary: " + event.getStructuralStopPrice()
                + "\nProtective stop trigger: " + event.getStopLossPrice()
                + "\nPrimary target: " + event.getProfitTargetPrice()
                + "\nSecondary scenario: " + (event.getSecondaryTargetPrice() == null ? "None" : event.getSecondaryTargetPrice())
                + "\nStop distance: " + event.getTradeRiskPercent() + "% / " + event.getTradeRiskAtr() + " ATR"
                + "\nTrade horizon: " + event.getTradeHorizonCandles() + " candles"
                + "\nProtective exits use candle ranges and opening gaps; ambiguous bars assume stop-first. Reference plans are not executed orders.\n";
    }

    /** Next-open plans name their fill; older plans entered at the reference close. */
    private String entryLine(AlertEvent event) {
        if (event.awaitingFill()) {
            return "Entry: the next candle's open (reference close " + event.getTradeEntryPrice()
                    + "; stop, target and reward/risk are re-checked at the actual open)";
        }
        if ("FILLED".equals(event.getTradeFillStatus()) && event.getTradeEntryTimestamp() != null
                && event.getAlertRule() != null) {
            return "Entry: " + event.getTradeEntryPrice() + " at the open of "
                    + SignalPeriodFormatter.format(event.getTradeEntryTimestamp(), event.getAlertRule().getInterval(), signalTimeZone);
        }
        return "Reference entry: " + event.getTradeEntryPrice();
    }

    private String harmonicStopSection(AlertEvent event) {
        if (event.getTradeQualification() != null) return qualifiedTradeSection(event);
        if (event == null || !event.hasHarmonicStopPlan()) {
            return "Structural stop plan: unavailable for this saved geometry.";
        }
        return """
                Stop plan version: %s
                Executable entry: %.4f (confirmation-candle close)
                PRZ completion price: %.4f
                Exact structural invalidation: %.4f
                Invalidation basis: %s
                Formula: %s
                Equity liquidity buffer: %.2f%% / %.4f
                Buffered executable stop: %.4f
                Entry-to-stop distance: %.2f%%
                Stop status: %s
                """.formatted(
                event.getTradePlanVersion(), event.getTradeEntryPrice(),
                event.getHarmonicEndpointPrice(), event.getStructuralStopPrice(),
                event.getHarmonicStopBasis(), event.getHarmonicStopFormula(),
                event.getHarmonicStopBufferPercent(), event.getHarmonicStopBufferAmount(),
                event.getStopLossPrice(), event.getHarmonicStopDistancePercent(),
                event.getHarmonicStopStatus());
    }

    public boolean sendHarmonicStopOutcomeEmail(AlertEvent event, Candle breachedCandle) {
        if (event == null || !event.hasHarmonicStopPlan() || event.getAlertRule() == null
                || breachedCandle == null || breachedCandle.getTimestamp() == null) {
            throw new IllegalArgumentException("A resolved harmonic stop plan is required.");
        }
        AlertRule rule = event.getAlertRule();
        String symbol = rule.getStockAsset().getTickerSymbol();
        String patternLabel = event.getPattern().name()
                .replace("HARMONIC_", "").replace('_', ' ');
        String body = """
                A harmonic trade outcome was recorded for %s.

                Ticker: %s
                Formation: %s
                Direction: %s
                Interval: %s
                Entry: %.4f
                PRZ completion price: %.4f
                Structural invalidation: %.4f
                Invalidation basis: %s
                Buffer: %.2f%% / %.4f
                Executable stop: %.4f
                Resolution period: %s
                Resolution candle high: %.4f
                Resolution candle low: %.4f
                Resolution candle close: %.4f
                Reason: %s

                Harmonic detection and the original saved geometry were not recalculated. This is a rule-based stop outcome, not financial advice.
                """.formatted(
                symbol, symbol, patternLabel, directionLabel(event.getTradeSignal()), intervalLabel(rule.getInterval()),
                event.getTradeEntryPrice(), event.getHarmonicEndpointPrice(),
                event.getStructuralStopPrice(), event.getHarmonicStopBasis(),
                event.getHarmonicStopBufferPercent(), event.getHarmonicStopBufferAmount(),
                event.getStopLossPrice(), SignalPeriodFormatter.format(
                        breachedCandle.getTimestamp(), rule.getInterval(), signalTimeZone),
                breachedCandle.getHighPrice(), breachedCandle.getLowPrice(),
                breachedCandle.getClosePrice(), event.getHarmonicStopResolutionReason());
        SignalLifecycleStatus outcomeStatus = "TARGET_REACHED".equals(event.getHarmonicStopStatus())
                ? SignalLifecycleStatus.CONFIRMED : SignalLifecycleStatus.INVALIDATED;
        boolean email = emailEnabled && allowsWatchlistEmail(rule,event.getTradeSignal()) && (preferencesService == null
                || preferencesService.allowsLifecycleEmail(
                rule.getUser(), outcomeStatus, rule.getInterval(), event.getTradeSignal()));
        AlertKind channelKind = outcomeKind(outcomeStatus);
        boolean channel = channelsWant(rule, channelKind, event.getTradeSignal());
        if (!email && !channel) {
            log.debug("[EMAIL DISABLED] Harmonic stop outcome email suppressed for " + symbol + ".");
            return false;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject("StockWatch harmonic " + ("HARMONIC_STOP_V1".equals(event.getTradePlanVersion()) ? "stop breached" : event.getHarmonicStopStatus().toLowerCase().replace('_', ' ')) + ": "
                + patternLabel.toLowerCase() + " on " + symbol);
        message.setText(body);
        return queueFollowUp(message, event, "harmonic-outcome:" + event.getHarmonicStopStatus()
                + ":" + event.getHarmonicStopResolutionTimestamp(), email, channel ? channelKind : null,
                event.getTradeSignal());
    }

    private String formatHarmonicPoints(String snapshot, AlertRule rule) {
        if (snapshot == null || snapshot.isBlank()) return "- Unavailable";
        StringBuilder formatted = new StringBuilder();
        for (String line : snapshot.lines().toList()) {
            String[] fields = line.split("\\|", -1);
            if (fields.length != 4) continue;
            try {
                long timestamp = Long.parseLong(fields[1]);
                double price = Double.parseDouble(fields[2]);
                if (!formatted.isEmpty()) formatted.append('\n');
                formatted.append("- ").append(fields[0]).append(": ")
                        .append(String.format(java.util.Locale.ROOT, "%.4f", price))
                        .append(" on ")
                        .append(SignalPeriodFormatter.format(
                                timestamp, rule.getInterval(), signalTimeZone))
                        .append(" (").append(fields[3]).append(')');
            } catch (NumberFormatException ignored) {
                // A malformed optional snapshot line must not suppress the alert.
            }
        }
        return formatted.isEmpty() ? "- Unavailable" : formatted.toString();
    }

    private String formatHarmonicMeasurements(String snapshot) {
        if (snapshot == null || snapshot.isBlank()) return "- Unavailable";
        StringBuilder formatted = new StringBuilder();
        for (String line : snapshot.lines().toList()) {
            String[] fields = line.split("\\|", -1);
            if (fields.length != 2) continue;
            try {
                double ratio = Double.parseDouble(fields[1]);
                if (!formatted.isEmpty()) formatted.append('\n');
                formatted.append("- ").append(fields[0].replace('_', '/'))
                        .append(": ")
                        .append(String.format(java.util.Locale.ROOT, "%.4f", ratio));
            } catch (NumberFormatException ignored) {
                // Keep the rest of the persisted measurement snapshot readable.
            }
        }
        return formatted.isEmpty() ? "- Unavailable" : formatted.toString();
    }

    private String detectedLifecycleSection(
            AlertRule rule,
            DetectedSignal signal,
            AlertEvent lifecycleEvent) {
        if (lifecycleEvent == null || !lifecycleEvent.isLifecycleTracked()) {
            return "";
        }
        String confirmationDirection = signal.tradeSignal()
                == org.example.stockwatch247.model.enums.TradeSignal.BUY ? "above" : "below";
        if (rule.getPatternFamily() == AlertPatternFamily.ELLIOTT_WAVE) {
            String structuralRule = lifecycleEvent.getInvalidationPrice() == null
                    ? "the hard Elliott structure rules; ordinary Wave V/C extensions revise the endpoint"
                    : String.format(java.util.Locale.ROOT, "the hard Elliott structure boundary at %.4f",
                            lifecycleEvent.getInvalidationPrice());
            String percentageRules = percentageLifecycleRules(lifecycleEvent);
            return """

                    Lifecycle status: DETECTED
                    Confirmation rule: a subsequent completed candle must close %s %.4f
                    Latest Wave V/C endpoint: %.4f
                    Invalidation rule: %s
                    %s
                    Observation window: %d completed %s candles after the latest endpoint revision
                    Lifecycle note: endpoint revisions redraw the same cycle without another detection email. One CONFIRMED, INVALIDATED, or EXPIRED follow-up will be sent.
                    """.formatted(
                    confirmationDirection,
                    lifecycleEvent.getConfirmationTriggerPrice(),
                    lifecycleEvent.getElliottEndpointPrice(),
                    structuralRule,
                    percentageRules,
                    lifecycleEvent.getConfirmationWindowCandles(),
                    rule.getInterval().name().toLowerCase()
            );
        }
        if (rule.getPatternFamily() != AlertPatternFamily.CANDLESTICK) {
            return "";
        }
        if (lifecycleEvent.getTradeQualification() != null) return qualifiedTradeSection(lifecycleEvent);
        if (!lifecycleEvent.hasCandlestickRiskRewardPlan()) {
            return """

                    Candlestick trade status: CURRENT PLAN UNAVAILABLE
                    This stored record predates the close-based candlestick trade-plan model. Retired confirmation-boundary statuses are not presented as current trade outcomes.
                    """;
        }
        if (CandlestickSignalLifecyclePolicy.requiresNextCandleConfirmation(signal.pattern())) {
            String failureStatus = "If that next candle does not close " + confirmationDirection
                    + " the candidate candle close with a confirming "
                    + (signal.tradeSignal() == TradeSignal.BUY ? "green" : "red")
                    + " body, this candidate is REJECTED and never becomes a signal.";
            return """

                    Status: POTENTIAL %s — NO TRADE OPEN
                    Meaning: this is a candidate, not a detected trade.
                    Mandatory detection gate: the immediately following completed candle must have a %s body and close %s the candidate candle close at %.4f
                    %s
                    Planned stop loss: %.4f
                    Planned risk-to-reward: 1:%.0f
                    If accepted: the trade enters at the open of the candle after the confirming candle, the target is calculated from that entry and stop, and the trade closes after %d candles at the latest.
                    Close rule: only completed-candle closes count; wick touches do not open or close a trade.
                    """.formatted(
                    signal.tradeSignal(),
                    signal.tradeSignal() == TradeSignal.BUY ? "green" : "red",
                    confirmationDirection,
                    lifecycleEvent.getConfirmationTriggerPrice(),
                    failureStatus,
                    lifecycleEvent.getStopLossPrice(),
                    lifecycleEvent.getRewardRiskRatio(),
                    TradeRiskPolicy.profile(lifecycleEvent.getAlertRule() == null
                            || lifecycleEvent.getAlertRule().getInterval() == null
                            ? org.example.stockwatch247.model.enums.TimeInterval.DAILY
                            : lifecycleEvent.getAlertRule().getInterval()).candleHorizon());
        }
        if (lifecycleEvent.getTradeEntryPrice() != null
                && lifecycleEvent.getProfitTargetPrice() != null) {
            return """

                    Status: DETECTED — TRADE OPEN
                    Meaning: the candlestick trade is active until its target, stop, or candle 8 close.
                    Trade entry: %.4f
                    Stop loss: %.4f
                    Price to sell / profit target: %.4f
                    Risk-to-reward: 1:%.0f
                    %s
                    Time stop: candle 8 after detection (the signal candle is candle 0)
                    Exit rule: completed-candle closes only; intraperiod wick touches do not close the trade.
                    Lifecycle note: CONFIRMED means the target closed successfully, INVALIDATED means the stop closed the trade, and EXPIRED means candle 8 closed the trade.
                    """.formatted(
                    lifecycleEvent.getTradeEntryPrice(),
                    lifecycleEvent.getStopLossPrice(),
                    lifecycleEvent.getProfitTargetPrice(),
                    lifecycleEvent.getRewardRiskRatio(),
                    atrCircuitBreakerDescription(lifecycleEvent));
        }
        return """

                Candlestick trade status: CURRENT PLAN INCOMPLETE
                The current risk/reward plan is missing its entry or target, so no retired boundary-based status description is substituted.
                """;
    }

    private String percentageLifecycleRules(AlertEvent event) {
        String measurementAnchor = CandlestickSignalLifecyclePolicy
                .requiresNextCandleConfirmation(event.getPattern())
                && event.getDetectionCandleTimestamp() != null
                ? "detection close"
                : "signal close";
        String confirmation = event.getLifecycleConfirmationPercent() == null
                ? "No additional percentage confirmation move."
                : "Confirmation also requires a %.2f%% favorable move from the %s."
                        .formatted(event.getLifecycleConfirmationPercent(), measurementAnchor);
        String invalidation = event.getLifecycleInvalidationPercent() == null
                ? "No additional percentage invalidation move."
                : "A %.2f%% adverse move from the %s also invalidates."
                        .formatted(event.getLifecycleInvalidationPercent(), measurementAnchor);
        return confirmation + "\n" + invalidation;
    }

    public boolean sendSignalLifecycleEmail(AlertEvent event) {
        if (event == null || !event.isLifecycleTracked()) {
            throw new IllegalArgumentException("A tracked signal event is required.");
        }
        SignalLifecycleStatus status = event.getLifecycleStatus();
        if (status == SignalLifecycleStatus.POTENTIAL) {
            throw new IllegalArgumentException("A terminal signal lifecycle status is required.");
        }

        AlertRule rule = event.getAlertRule();
        String symbol = rule.getStockAsset().getTickerSymbol();
        if (event.notFilled() && (rule.getPatternFamily() == null
                || rule.getPatternFamily() == AlertPatternFamily.CANDLESTICK)) {
            return sendNotFilledEmail(event, rule, symbol);
        }
        String statusLabel = status.name();
        boolean elliottSignal = rule.getPatternFamily() == AlertPatternFamily.ELLIOTT_WAVE;
        boolean immediateConfirmationRequired =
                CandlestickSignalLifecyclePolicy.requiresNextCandleConfirmation(event.getPattern());
        if (immediateConfirmationRequired
                && (status == SignalLifecycleStatus.DETECTED
                || status == SignalLifecycleStatus.REJECTED)) {
            return sendCandidateGateLifecycleEmail(event, status, rule, symbol);
        }
        boolean candlestickSignal = rule.getPatternFamily() == AlertPatternFamily.CANDLESTICK;
        if (candlestickSignal && status != SignalLifecycleStatus.DETECTED) {
            return sendCandlestickTradeLifecycleEmail(event, rule, symbol);
        }
        if (status == SignalLifecycleStatus.DETECTED) {
            throw new IllegalArgumentException("A terminal signal lifecycle status is required.");
        }
        String outcome = switch (status) {
            case CONFIRMED -> event.hasCandlestickRiskRewardPlan()
                    ? "The completed-candle close reached the profit target and the trade closed successfully."
                    : "The expected close-based follow-through occurred.";
            case REJECTED -> "The candidate failed its mandatory next-candle gate and never became a signal.";
            case INVALIDATED -> event.hasCandlestickRiskRewardPlan()
                    ? "A completed-candle close reached the configured stop loss."
                    : elliottSignal
                    ? "The stored Elliott structure stopped satisfying its hard wave rules before confirmation."
                    : "Price closed beyond the opposite lifecycle boundary before confirmation.";
            case EXPIRED -> event.hasCandlestickRiskRewardPlan()
                    ? "Neither target nor stop was reached, so the trade closed at candle 8's close."
                    : "The observation window ended without confirmation or invalidation.";
            case POTENTIAL, DETECTED -> throw new IllegalStateException("A terminal outcome is required.");
        };
        String lifecycleType = elliottSignal ? "Elliott Wave" : "Candlestick";
        String rangeLabel = elliottSignal ? "Wave structure range" : "Pattern range";
        String expectedDirection = event.getTradeSignal()
                == org.example.stockwatch247.model.enums.TradeSignal.BUY ? "above" : "below";
        String invalidationDirection = event.getTradeSignal()
                == org.example.stockwatch247.model.enums.TradeSignal.BUY ? "below" : "above";
        String invalidationLine = event.hasCandlestickRiskRewardPlan()
                ? String.format(java.util.Locale.ROOT, "Stop loss: completed-candle close at %.4f", event.getStopLossPrice())
                : elliottSignal
                ? event.getInvalidationPrice() == null
                ? "Invalidation rule: hard Elliott structure rules (no fixed price boundary)"
                : String.format(java.util.Locale.ROOT, "Structural invalidation boundary: %.4f", event.getInvalidationPrice())
                : String.format(java.util.Locale.ROOT, "Invalidation boundary: close %s %.4f",
                        invalidationDirection, event.getInvalidationPrice());
        String directionClassification = immediateConfirmationRequired
                ? switch (status) {
                    case CONFIRMED -> "CONFIRMED " + event.getTradeSignal();
                    case INVALIDATED -> "INVALIDATED " + event.getTradeSignal();
                    case EXPIRED -> "EXPIRED " + event.getTradeSignal();
                    case POTENTIAL, DETECTED, REJECTED ->
                            throw new IllegalStateException("A terminal detected-signal outcome is required.");
                }
                : event.getTradeSignal().name();
        String confirmationLine = event.hasCandlestickRiskRewardPlan()
                ? String.format(java.util.Locale.ROOT, "Successful trade target: completed-candle close at %.4f",
                        event.getProfitTargetPrice())
                : immediateConfirmationRequired
                ? String.format(java.util.Locale.ROOT, "Outcome confirmation trigger: close %s %.4f",
                        expectedDirection, event.getConfirmationTriggerPrice())
                : String.format(java.util.Locale.ROOT, "Confirmation trigger: close %s %.4f",
                        expectedDirection, event.getConfirmationTriggerPrice());
        String measurementLine = immediateConfirmationRequired
                ? String.format(java.util.Locale.ROOT, "Result measurement start: detection candle close on %s at %.4f",
                        SignalPeriodFormatter.format(
                                event.getDetectionCandleTimestamp(), rule.getInterval(), signalTimeZone),
                        event.getDetectionClosePrice())
                : "Result measurement start: original signal candle close";
        String resolutionReason = event.getLifecycleResolutionReason() == null
                ? ""
                : "\nResolution reason: " + event.getLifecycleResolutionReason();
        String tradePlanLine = event.getTradeQualification() != null ? qualifiedTradeSection(event) : event.hasCandlestickRiskRewardPlan()
                ? "Trade plan: entry %.4f | stop %.4f | target %.4f | risk-to-reward 1:%.0f"
                        .formatted(event.getTradeEntryPrice(), event.getStopLossPrice(),
                                event.getProfitTargetPrice(), event.getRewardRiskRatio())
                        + "\n" + atrCircuitBreakerDescription(event)
                : percentageLifecycleRules(event);
        String body = """
                %s lifecycle update for %s.

                Status: %s
                Outcome: %s
                Pattern: %s
                Direction classification: %s
                Interval: %s
                Original signal period: %s
                %s: %.4f to %.4f
                %s
                %s
                %s
                Observation window: %d completed %s candles
                Resolution candle: %s
                Resolution candle number: %d
                Resolution close: %.4f
                %s%s

                This lifecycle update describes the observed price action after a detected setup.
                It is informational and is not a recommendation, price target, or guarantee.
                """.formatted(
                lifecycleType,
                symbol,
                statusLabel,
                outcome,
                patternLabel(event.getPattern()),
                directionClassification,
                intervalLabel(rule.getInterval()),
                SignalPeriodFormatter.format(
                        event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone),
                rangeLabel,
                event.getPatternLow(),
                event.getPatternHigh(),
                confirmationLine,
                invalidationLine,
                tradePlanLine,
                event.getConfirmationWindowCandles(),
                rule.getInterval().name().toLowerCase(),
                SignalPeriodFormatter.format(
                        event.getResolutionCandleTimestamp(), rule.getInterval(), signalTimeZone),
                event.getResolutionCandleOffset(),
                event.getResolutionClosePrice(),
                measurementLine,
                resolutionReason
        );

        if (!lifecycleWanted(event)) {
            log.debug("[EMAIL DISABLED] " + statusLabel
                    + " lifecycle email suppressed for " + symbol + ".");
            return false;
        }

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject("StockWatch pattern " + statusLabel.toLowerCase()
                + ": " + patternLabel(event.getPattern()) + " on " + symbol);
        message.setText(body);
        return queueLifecycle(message, event);
    }

    private boolean sendCandlestickTradeLifecycleEmail(AlertEvent event,
                                                       AlertRule rule,
                                                       String symbol) {
        SignalLifecycleStatus status = event.getLifecycleStatus();
        if (status != SignalLifecycleStatus.CONFIRMED
                && status != SignalLifecycleStatus.INVALIDATED
                && status != SignalLifecycleStatus.EXPIRED) {
            throw new IllegalArgumentException("A terminal candlestick trade status is required.");
        }
        if (!completeCandlestickTradePlan(event)) {
            return sendLegacyCandlestickLifecycleNotice(event, rule, symbol);
        }

        if (event.getTradeQualification() != null) {
            if (!lifecycleWanted(event)) return false;
            double exit = event.getTradeResolutionPrice() == null ? event.getResolutionClosePrice() : event.getTradeResolutionPrice();
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(fromAddress);
            message.setTo(rule.getUser().getEmail());
            message.setSubject("StockWatch candlestick trade " + status.name().toLowerCase() + ": " + symbol);
            message.setText(qualifiedTradeSection(event) + "\nTrade outcome: " + status
                    + "\nModeled exit before costs: " + exit
                    + "\nDirectional return before costs: " + directionalReturnPercent(event.getTradeSignal(), event.getTradeEntryPrice(), exit)
                    + "%\n" + event.getLifecycleResolutionReason());
            return queueLifecycle(message, event);
        }

        double targetReturn = directionalReturnPercent(
                event.getTradeSignal(), event.getTradeEntryPrice(), event.getProfitTargetPrice());
        double exitReturn = directionalReturnPercent(
                event.getTradeSignal(), event.getTradeEntryPrice(), event.getResolutionClosePrice());
        Double favorableMove = status == SignalLifecycleStatus.CONFIRMED
                ? targetReturn
                : mostFavorableCompletedCloseMove(event, rule);
        String favorableLine = favorableMove == null
                ? "Most favorable completed-close move: unavailable because the completed trade path is not cached."
                : String.format(java.util.Locale.ROOT, "Most favorable completed-close move: %+.2f%%", favorableMove);
        String statusMeaning = switch (status) {
            case CONFIRMED -> "CONFIRMED means the profit target closed successfully and the trade ended at its planned R:R target.";
            case INVALIDATED -> "INVALIDATED means a completed candle closed at or beyond the configured stop loss and ended the trade.";
            case EXPIRED -> "EXPIRED means neither target nor stop closed first, so candle 8's completed close ended the trade.";
            default -> throw new IllegalStateException("Unexpected candlestick trade status: " + status);
        };
        String resultReturnLine = status == SignalLifecycleStatus.CONFIRMED
                ? "Trade result return: %+.2f%% (fixed at the exact entry-to-target return, even if the resolution close overshot the target)"
                        .formatted(targetReturn)
                : String.format(java.util.Locale.ROOT, "Entry-to-exit return: %+.2f%%", exitReturn);
        long entryTimestamp = event.getDetectionCandleTimestamp() == null
                ? event.getSignalCandleTimestamp()
                : event.getDetectionCandleTimestamp();
        String body = """
                Candlestick trade update for %s.

                Status: %s
                Status meaning: %s
                Pattern: %s
                Direction: %s
                Interval: %s
                Original signal period: %s

                Close-based trade plan
                Entry / candle 0: %.4f on %s
                Stop loss: %.4f
                Price to sell / profit target: %.4f
                Risk-to-reward: 1:%.0f
                %s
                Time stop: candle %d close
                Decision rule: completed-candle closes only; intraperiod wick touches do not close the trade.

                Trade resolution
                Resolution candle: %s
                Resolution candle number: %d
                Resolution close: %.4f
                %s
                Target return: %+.2f%%
                %s

                CONFIRMED = target reached successfully. INVALIDATED = stop loss hit. EXPIRED = candle 8 time stop.
                This is informational and excludes fees, slippage, taxes, dividends, and position sizing.
                """.formatted(
                symbol,
                status,
                statusMeaning,
                patternLabel(event.getPattern()),
                directionLabel(event.getTradeSignal()),
                intervalLabel(rule.getInterval()),
                SignalPeriodFormatter.format(
                        event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone),
                event.getTradeEntryPrice(),
                SignalPeriodFormatter.format(entryTimestamp, rule.getInterval(), signalTimeZone),
                event.getStopLossPrice(),
                event.getProfitTargetPrice(),
                event.getRewardRiskRatio(),
                atrCircuitBreakerDescription(event),
                CandlestickSignalLifecyclePolicy.TIME_STOP_CANDLES,
                SignalPeriodFormatter.format(
                        event.getResolutionCandleTimestamp(), rule.getInterval(), signalTimeZone),
                event.getResolutionCandleOffset(),
                event.getResolutionClosePrice(),
                resultReturnLine,
                targetReturn,
                favorableLine);

        if (!lifecycleWanted(event)) {
            log.debug("[EMAIL DISABLED] " + status
                    + " candlestick trade email suppressed for " + symbol + ".");
            return false;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject("StockWatch candlestick trade " + status.name().toLowerCase(Locale.ROOT)
                + ": " + patternLabel(event.getPattern()) + " on " + symbol);
        message.setText(body);
        return queueLifecycle(message, event);
    }

    private String atrCircuitBreakerDescription(AlertEvent event) {
        if (event == null || !Boolean.TRUE.equals(event.getAtrCircuitBreakerApplied())) {
            return "ATR circuit breaker: not activated";
        }
        String atrSource = event.getAtrCircuitBreakerValue() == null
                ? "ATR was unavailable, so the percentage cap supplied the risk distance"
                : String.format(java.util.Locale.ROOT, "frozen ATR(%d) %.4f × %.2f",
                        event.getAtrCircuitBreakerPeriod(),
                        event.getAtrCircuitBreakerValue(),
                        event.getAtrCircuitBreakerMultiplier());
        return "ATR circuit breaker: ACTIVE | structural invalidation %.4f | original configured stop %.4f | %s | activation limit %.2f%%"
                .formatted(
                        event.getStructuralStopPrice(),
                        event.getPreCircuitBreakerStopPrice(),
                        atrSource,
                        event.getAtrCircuitBreakerThresholdPercent());
    }

    private boolean completeCandlestickTradePlan(AlertEvent event) {
        return event.hasCandlestickRiskRewardPlan()
                && event.getTradeEntryPrice() != null
                && event.getProfitTargetPrice() != null
                && event.getResolutionCandleTimestamp() != null
                && event.getResolutionCandleOffset() != null
                && event.getResolutionClosePrice() != null;
    }

    private Double mostFavorableCompletedCloseMove(AlertEvent event, AlertRule rule) {
        if (candleRepository == null || event.getResolutionCandleTimestamp() == null) return null;
        long entryTimestamp = event.getDetectionCandleTimestamp() == null
                ? event.getSignalCandleTimestamp()
                : event.getDetectionCandleTimestamp();
        List<Candle> tradeCandles = candleRepository
                .findBySymbolAndTimeIntervalAndTimestampGreaterThanAndTimestampLessThanOrderByTimestampAsc(
                        rule.getStockAsset().getTickerSymbol(),
                        apiInterval(rule),
                        entryTimestamp,
                        event.getResolutionCandleTimestamp() + 1,
                        PageRequest.of(0, CandlestickSignalLifecyclePolicy.TIME_STOP_CANDLES))
                .stream()
                .filter(candle -> candle.getClosePrice() != null
                        && Double.isFinite(candle.getClosePrice()))
                .toList();
        if (tradeCandles.isEmpty()) return 0.0;
        double favorableClose = event.getTradeSignal() == TradeSignal.BUY
                ? tradeCandles.stream().mapToDouble(Candle::getClosePrice).max()
                        .orElse(event.getTradeEntryPrice())
                : tradeCandles.stream().mapToDouble(Candle::getClosePrice).min()
                        .orElse(event.getTradeEntryPrice());
        return Math.max(0.0, directionalReturnPercent(
                event.getTradeSignal(), event.getTradeEntryPrice(), favorableClose));
    }

    private double directionalReturnPercent(TradeSignal direction, double entry, double exit) {
        double marketReturn = entry == 0.0 ? 0.0 : ((exit - entry) / entry) * 100.0;
        return direction == TradeSignal.SELL ? -marketReturn : marketReturn;
    }

    private String apiInterval(AlertRule rule) {
        return switch (rule.getInterval()) {
            case FIFTEEN_MINUTE -> "15min";
            case ONE_HOUR -> "1h";
            case FOUR_HOUR -> "4h";
            case DAILY -> "1d";
            case WEEKLY -> "1wk";
            case MONTHLY -> "1mo";
            case YEARLY -> "1y";
            case ALL_TIME -> "1mo";
        };
    }

    private boolean sendLegacyCandlestickLifecycleNotice(AlertEvent event,
                                                          AlertRule rule,
                                                          String symbol) {
        if (!lifecycleWanted(event)) return false;
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject("StockWatch candlestick record update unavailable: "
                + patternLabel(event.getPattern()) + " on " + symbol);
        message.setText("""
                A stored candlestick record changed for %s, but it predates the current close-based candlestick trade plan.

                Current trade status: UNAVAILABLE
                Pattern: %s
                Direction: %s
                Interval: %s
                Original signal period: %s

                The retired confirmation-boundary result is not being relabeled as CONFIRMED, INVALIDATED, or EXPIRED.
                Those current statuses require a stored entry, configured stop loss, interval R:R target, and candle 8 time stop.
                """.formatted(
                symbol,
                patternLabel(event.getPattern()),
                directionLabel(event.getTradeSignal()),
                intervalLabel(rule.getInterval()),
                SignalPeriodFormatter.format(
                        event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone)));
        return queueLifecycle(message, event);
    }

    private boolean sendNotFilledEmail(AlertEvent event, AlertRule rule, String symbol) {
        if (!lifecycleWanted(event)) return false;
        String body = """
                No trade was opened for %s.

                Status: NOT FILLED
                Pattern: %s
                Direction: %s
                Signal period: %s
                Entry candle: %s
                Planned stop loss: %s
                Planned target: %s
                Reason: %s

                Trades enter at the open of the candle after the signal. This one opened beyond its stop or target, so there is no entry and no trade result.
                """.formatted(
                symbol, patternLabel(event.getPattern()), directionLabel(event.getTradeSignal()),
                SignalPeriodFormatter.format(event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone),
                event.getTradeEntryTimestamp() == null ? "unavailable"
                        : SignalPeriodFormatter.format(event.getTradeEntryTimestamp(), rule.getInterval(), signalTimeZone),
                event.getStopLossPrice(), event.getProfitTargetPrice(), event.getLifecycleResolutionReason());
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject("StockWatch trade not filled: " + patternLabel(event.getPattern()) + " on " + symbol);
        message.setText(body);
        return queueLifecycle(message, event);
    }

    private boolean sendCandidateGateLifecycleEmail(AlertEvent event,
                                                    SignalLifecycleStatus status,
                                                    AlertRule rule,
                                                    String symbol) {
        boolean detected = status == SignalLifecycleStatus.DETECTED;
        long gateTimestamp = detected
                ? event.getDetectionCandleTimestamp()
                : event.getResolutionCandleTimestamp();
        double gateClose = detected
                ? event.getDetectionClosePrice()
                : event.getResolutionClosePrice();
        String gatePeriod = SignalPeriodFormatter.format(
                gateTimestamp, rule.getInterval(), signalTimeZone);
        String body;
        if (!event.hasCandlestickRiskRewardPlan()) {
            body = """
                    Candlestick candidate update for %s.

                    Current trade status: UNAVAILABLE
                    Pattern: %s
                    Direction: %s
                    Candidate period: %s

                    This stored candidate predates the close-based candlestick trade-plan model. Retired confirmation-boundary results are not substituted for the current close-based trade statuses.
                    """.formatted(
                    symbol,
                    patternLabel(event.getPattern()),
                    directionLabel(event.getTradeSignal()),
                    SignalPeriodFormatter.format(
                            event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone));
        } else if (detected && event.getTradeEntryPrice() != null
                && event.getProfitTargetPrice() != null && event.getTradeQualification() != null) {
            body = """
                    One-candle candidate accepted for %s.

                    Status: DETECTED
                    Status meaning: the mandatory gate passed; the trade enters at the next candle's open.
                    Pattern: %s
                    Direction: %s
                    Candidate period: %s
                    Detection candle: %s
                    Detection close: %.4f

                    %s
                    """.formatted(
                    symbol,
                    patternLabel(event.getPattern()),
                    directionLabel(event.getTradeSignal()),
                    SignalPeriodFormatter.format(
                            event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone),
                    gatePeriod,
                    gateClose,
                    qualifiedTradeSection(event));
        } else if (detected && event.getTradeEntryPrice() != null
                && event.getProfitTargetPrice() != null) {
            body = """
                     One-candle candidate accepted for %s.

                    Status: DETECTED — TRADE OPEN
                    Status meaning: the mandatory gate passed and this candle's close is entry / candle 0.
                    Pattern: %s
                    Direction: %s
                    Candidate period: %s
                    Detection candle: %s
                    Detection close: %.4f

                     The mandatory next-candle gate passed. This is now a real signal.
                     Trade entry: %.4f
                     Stop loss: %.4f
                    Price to sell / profit target: %.4f
                     Risk-to-reward: 1:%.0f
                     %s
                     Time stop: candle 8 after detection (this detection candle is candle 0)
                    Exit rule: completed-candle closes only; wick touches do not close the trade.

                     CONFIRMED means the target closed successfully, INVALIDATED means the stop was hit, and EXPIRED means candle 8 closed the trade.
                    """.formatted(
                        symbol,
                        patternLabel(event.getPattern()),
                        directionLabel(event.getTradeSignal()),
                        SignalPeriodFormatter.format(
                                event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone),
                        gatePeriod,
                        gateClose,
                        event.getTradeEntryPrice(),
                         event.getStopLossPrice(),
                         event.getProfitTargetPrice(),
                        event.getRewardRiskRatio(),
                        atrCircuitBreakerDescription(event));
        } else if (detected) {
            body = """
                    One-candle candidate accepted for %s, but its current trade plan is incomplete.

                    Current trade status: UNAVAILABLE
                    Pattern: %s
                    Direction: %s
                    Detection candle: %s

                    No retired confirmation-boundary status is substituted.
                    """.formatted(symbol, patternLabel(event.getPattern()), directionLabel(event.getTradeSignal()), gatePeriod);
        } else {
            body = """
                     One-candle candidate rejected for %s.

                    Status: REJECTED — NO TRADE OPENED
                    Status meaning: the mandatory next-candle gate failed, so this candidate never became a detected trade.
                     Pattern candidate: %s
                    Potential direction: %s
                    Candidate period: %s
                    Gate candle: %s
                    Gate close: %.4f

                     The immediately following candle did not provide the required %s-body close %s the candidate close at %.4f.
                    Planned stop: %.4f
                    Planned risk-to-reward if accepted: 1:%.0f
                    No entry, profit target, time-stop trade, or trade return exists because the trade never opened.
                    """.formatted(
                        symbol,
                        patternLabel(event.getPattern()),
                        directionLabel(event.getTradeSignal()),
                        SignalPeriodFormatter.format(
                                event.getSignalCandleTimestamp(), rule.getInterval(), signalTimeZone),
                        gatePeriod,
                        gateClose,
                         event.getTradeSignal() == TradeSignal.BUY ? "green" : "red",
                         event.getTradeSignal() == TradeSignal.BUY ? "above" : "below",
                        event.getClosePrice(),
                        event.getStopLossPrice(),
                        event.getRewardRiskRatio());
        }

        if (!lifecycleWanted(event)) {
            log.debug("[EMAIL DISABLED] " + status
                    + " candidate-gate email suppressed for " + symbol + ".");
            return false;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(rule.getUser().getEmail());
        message.setSubject("StockWatch " + (detected ? "signal detected" : "candidate rejected")
                + ": " + patternLabel(event.getPattern()) + " on " + symbol);
        message.setText(body);
        return queueLifecycle(message, event);
    }

    public void sendCongressionalTradeEmail(ClaimedDelivery delivery) {
        String transactionLabel;
        try {
            transactionLabel = CongressionalTradeType.valueOf(delivery.transactionType()).getLabel();
        } catch (IllegalArgumentException exception) {
            transactionLabel = delivery.transactionType();
        }
        String subject = "StockWatch congressional "
                + transactionLabel.toLowerCase()
                + " disclosed: "
                + delivery.ticker();
        String sourceLine = delivery.sourceUrl() == null || delivery.sourceUrl().isBlank()
                ? "Official filing link: unavailable"
                : "Official filing: " + delivery.sourceUrl();
        String assetLine = delivery.assetName() == null || delivery.assetName().isBlank()
                ? ""
                : "\nReported asset: " + delivery.assetName();
        String body = """
                A new congressional transaction disclosure was observed for %s.

                Member: %s
                Chamber: %s
                Activity: %s
                Reported value: %s
                Transaction date: %s
                Disclosure date: %s%s
                %s

                This alert is based on the public disclosure date, not the day the trade occurred.
                Congressional disclosures may be filed up to 45 days after a transaction.
                Data is provided for informational and research purposes only and is not financial advice.
                """.formatted(
                delivery.ticker(),
                delivery.memberName(),
                delivery.chamber(),
                transactionLabel,
                delivery.amountRange(),
                delivery.transactionDate(),
                delivery.disclosureDate(),
                assetLine,
                sourceLine);

        if (channelsWant(delivery.userId(), AlertKind.CONGRESS, delivery.ticker(), "CONGRESS", "DAILY")) {
            java.util.Map<String, Object> facts = new java.util.LinkedHashMap<>();
            facts.put("actor", delivery.memberName());
            facts.put("activity", transactionLabel);
            toChannels(delivery.userId(), AlertKind.CONGRESS, delivery.ticker(), subject, body,
                    "/activity-signals/congressional/" + delivery.deliveryId(), "congress:" + delivery.deliveryId(),
                    AlertNotice.Source.CONGRESS_DELIVERY, delivery.deliveryId(), facts);
        }
        if (!emailEnabled || watchlistEmails!=null && !watchlistEmails.allows(delivery.userId(),delivery.ticker(),"CONGRESS","DAILY","ANY") || preferencesService != null
                && !preferencesService.allowsCongressionalEmail(delivery.userId())
                || notificationEmailsPaused(delivery.recipientEmail())) {
            log.debug("[EMAIL DISABLED] Congressional activity email suppressed for "
                    + delivery.ticker() + ".");
            return;
        }

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(delivery.recipientEmail());
        message.setSubject(subject);
        message.setText(body);
        localize(message, "/activity-signals/congressional/" + delivery.deliveryId());
        sendNotification(message);
    }

    public void sendInsiderTradeEmail(InsiderTradeDelivery delivery) {
        if (delivery == null || delivery.getTrade() == null
                || delivery.getSubscription() == null) {
            throw new IllegalArgumentException("An insider trade delivery is required.");
        }
        InsiderTrade trade = delivery.getTrade();
        String symbol = trade.getTickerSymbol();
        String activity = trade.getTransactionType().getLabel();
        String role = trade.getOwnerRole() == null || trade.getOwnerRole().isBlank()
                ? "Role not reported"
                : trade.getOwnerRole();
        String price = trade.getTransactionPrice() == null
                ? "Not reported"
                : trade.getTransactionPrice().stripTrailingZeros().toPlainString();
        String shares = trade.getShares() == null
                ? "Not reported"
                : trade.getShares().stripTrailingZeros().toPlainString();
        String source = trade.getSourceUrl() == null || trade.getSourceUrl().isBlank()
                ? "SEC filing link: unavailable"
                : "SEC filing: " + trade.getSourceUrl();
        String body = """
                A new corporate insider transaction filing was observed for %s.

                Insider: %s
                Role: %s
                Activity: %s
                Shares: %s
                Filed transaction price: %s
                Effective date: %s (SEC filing-date fallback)
                Filing date: %s
                %s

                StockWatch tracks filed open-market purchases and sales only.
                Data provided by API Ninjas. Each free-tier check merges the 10 latest
                rows into the stored archive and may miss larger bursts between checks.
                Any displayed return runs from the first completed close after the filing became
                public to the latest completed daily close and is not a realized portfolio return.
                Informational and research use only; not financial advice.
                """.formatted(
                symbol,
                trade.getInsiderName(),
                role,
                activity,
                shares,
                price,
                trade.getTransactionDate(),
                trade.getFilingDate(),
                source);

        String subject = "StockWatch insider " + activity.toLowerCase() + " filed: " + symbol;
        Long owner = delivery.getSubscription().getUser().getId();
        if (delivery.getId() != null && channelsWant(owner, AlertKind.INSIDER, symbol, "INSIDER", "DAILY")) {
            java.util.Map<String, Object> facts = new java.util.LinkedHashMap<>();
            facts.put("actor", trade.getInsiderName());
            facts.put("activity", activity);
            toChannels(owner, AlertKind.INSIDER, symbol, subject, body, "/activity-signals/insider/" + delivery.getId(),
                    "insider:" + delivery.getId(), AlertNotice.Source.INSIDER_DELIVERY, delivery.getId(), facts);
        }
        if (!emailEnabled || watchlistEmails!=null && !watchlistEmails.allows(delivery.getSubscription().getUser().getId(),symbol,"INSIDER","DAILY","ANY") || preferencesService != null
                && !preferencesService.allowsInsiderEmail(delivery.getSubscription().getUser())
                || delivery.getSubscription().getUser().isNotificationEmailsPaused()) {
            log.debug("[EMAIL DISABLED] Insider activity email suppressed for "
                    + symbol + ".");
            return;
        }

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(fromAddress);
        message.setTo(delivery.getSubscription().getUser().getEmail());
        message.setSubject(subject);
        message.setText(body);
        localize(message, delivery.getId() == null ? null : "/activity-signals/insider/" + delivery.getId());
        sendNotification(message);
    }

    public boolean isEmailDeliveryEnabled() {
        return emailEnabled;
    }

    public boolean sendTechnicalOutlookChangeEmail(User user, String symbol,
            org.example.stockwatch247.model.enums.TimeInterval interval, String subject, String body) {
        return sendTechnicalOutlookChangeEmail(user, symbol, interval, subject, body, null);
    }

    public boolean sendTechnicalOutlookChangeEmail(User user, String symbol,
            org.example.stockwatch247.model.enums.TimeInterval interval, String subject, String body, Long notificationId) {
        if (notificationId != null && channelsWant(user.getId(), AlertKind.OUTLOOK, symbol, "OUTLOOK", interval.name())) {
            toChannels(user.getId(), AlertKind.OUTLOOK, symbol, subject, body, "/technical-outlook/changes/" + notificationId,
                    "outlook:" + notificationId, AlertNotice.Source.OUTLOOK, notificationId,
                    java.util.Map.of("interval", intervalLabel(interval)));
        }
        if(watchlistEmails!=null && !watchlistEmails.allows(user.getId(),symbol,"OUTLOOK",interval.name(),"ANY")) return false;
        return sendOutlookEmail(user, interval, subject, body, notificationId);
    }

    public boolean sendTechnicalOutlookChangeEmail(User user,
                                                   org.example.stockwatch247.model.enums.TimeInterval interval,
                                                   String subject,
                                                 String body) {
        return sendOutlookEmail(user, interval, subject, body, null);
    }

    private boolean sendOutlookEmail(User user, org.example.stockwatch247.model.enums.TimeInterval interval,
                                    String subject, String body, Long notificationId) {
        if (!emailEnabled || preferencesService != null
                && !preferencesService.allowsTechnicalOutlookEmail(user, interval)) {
            log.debug("[EMAIL DISABLED] Technical outlook change email suppressed for "
                    + user.getEmail() + " " + interval + ".");
            return false;
        }
        SimpleMailMessage message = baseMessage(user, subject);
        message.setText(body);
        boolean summary = notificationId != null && summaryAccount(message).isPresent();
        localize(message, null, !summary);
        if (summary) {
            outbox.hold(message, user.getId(), null, notificationId, "outlook:" + notificationId, "INITIAL");
        } else if (outbox != null && notificationId != null) {
            outbox.enqueueOutlook(message, notificationId, java.time.Duration.ofDays(7));
        } else {
            send(message);
        }
        return true;
    }

    /**
     * A chart alert (drawing or indicator) triggered. It follows the user's email setting for the interval,
     * like outlook changes, and goes through the outbox so a failed send is retried.
     */
    public boolean sendChartAlertEmail(User user, org.example.stockwatch247.model.enums.TimeInterval interval,
                                       String subject, String body, long eventId) {
        return sendChartAlertEmail(user, interval, subject, body, eventId, null);
    }

    /** As above; {@code symbol} gives the channels' copy a link to the chart. Returns whether an email was queued. */
    public boolean sendChartAlertEmail(User user, org.example.stockwatch247.model.enums.TimeInterval interval,
                                       String subject, String body, long eventId, String symbol) {
        if (channels != null && user.getId() != null && channels.wants(user.getId(), AlertKind.CHART, null)) {
            toChannels(user.getId(), AlertKind.CHART, symbol, subject, body, symbol == null ? null : "/stock/" + symbol,
                    "chart-alert:" + eventId, AlertNotice.Source.CHART_ALERT_EVENT, eventId,
                    java.util.Map.of("interval", intervalLabel(interval)));
        }
        if (!emailEnabled || preferencesService != null && !preferencesService.allowsChartAlertEmail(user, interval)) {
            return false;
        }
        SimpleMailMessage message = baseMessage(user, subject);
        message.setText(body);
        localize(message);
        if (outbox != null) {
            outbox.enqueue(message, null, java.time.Duration.ofDays(7), "chart-alert:" + eventId, "INITIAL");
        } else {
            send(message);
        }
        return true;
    }

    /**
     * A custom alert triggered for one or more stocks in one check. The caller has already checked the
     * alert's own email switch and the account's choices. Its {@code custom-alert:} key marks it as an alert
     * email, so the outbox drops it if the account paused emails and adds the one-click unsubscribe headers.
     */
    public boolean sendCustomAlertEmail(User user, String subject, String body, String viewPath, String deduplicationKey) {
        if (!emailEnabled) return false;
        SimpleMailMessage message = baseMessage(user, subject);
        message.setText(body);
        localize(message, viewPath);
        if (outbox != null) {
            outbox.enqueue(message, null, java.time.Duration.ofDays(7), deduplicationKey, "INITIAL");
        } else {
            send(message);
        }
        return true;
    }

    /** Whether a custom alert of this account has a channel to go to (its own switch is checked by the caller). */
    public boolean customAlertChannelsWanted(User user) {
        return channels != null && user != null && user.getId() != null && channels.wants(user.getId(), AlertKind.CUSTOM, null);
    }

    /** A custom alert's triggers for the account's channels, keyed like their email; true when a channel took them. */
    public boolean sendCustomAlertToChannels(User user, String subject, String body, String viewPath, String deduplicationKey,
                                             long lastEventId) {
        return sendCustomAlertToChannels(user, subject, body, viewPath, deduplicationKey, lastEventId, null, java.util.Map.of());
    }

    /**
     * As above, with the side of the alert's trade plan as the direction (BUY or SELL; null without one), so a channel
     * that takes buys only skips short plans, and the plan's levels as facts for webhooks.
     */
    public boolean sendCustomAlertToChannels(User user, String subject, String body, String viewPath, String deduplicationKey,
                                             long lastEventId, String direction, java.util.Map<String, Object> facts) {
        if (!customAlertChannelsWanted(user)) return false;
        return channels.publish(new AlertNotice(user.getId(), AlertKind.CUSTOM, direction, null, subject, body, viewPath,
                deduplicationKey, AlertNotice.Source.CUSTOM_ALERT_EVENT, lastEventId, null, facts)) > 0;
    }

    public boolean isSignalEmailEnabled(AlertRule rule, DetectedSignal signal) {
        return emailEnabled && allowsWatchlistEmail(rule,signal.tradeSignal()) && (preferencesService == null || preferencesService.allowsNewSignalEmail(
                rule.getUser(), rule.getPatternFamily(), rule.getInterval(), signal.tradeSignal()));
    }

    public boolean isSignalLifecycleEmailEnabled(AlertEvent event) {
        if (!emailEnabled || event == null || event.getAlertRule() == null) return false;
        AlertRule rule = event.getAlertRule();
        return allowsWatchlistEmail(rule,event.getTradeSignal()) && (preferencesService == null || preferencesService.allowsLifecycleEmail(
                rule.getUser(), event.getLifecycleStatus(), rule.getInterval(), event.getTradeSignal()));
    }

    private String setupStrengthLabel(SignalStength strength) {
        return switch (strength) {
            case HIGH_CONFIDENCE -> "High confluence";
            case MEDIUM_CONFIDENCE -> "Moderate confluence";
            case LOW_CONFIDENCE -> "Low confluence";
            case WEAK_IGNORE -> "Minimal confluence";
        };
    }

    private boolean isElliottCorrection(CandlePattern pattern) {
        return pattern != null
                && pattern.name().startsWith("ELLIOTT_")
                && pattern.name().endsWith("CORRECTION");
    }

    private boolean isElliottWaveVEnd(CandlePattern pattern) {
        return pattern != null
                && pattern.name().startsWith("ELLIOTT_")
                && pattern.name().endsWith("WAVE_V_END");
    }

    /** A notification sent straight to SMTP (not through the outbox) carries the one-click unsubscribe headers too. */
    private void sendNotification(SimpleMailMessage message) {
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        String[] recipients = message.getTo();
        var account = links == null || recipients == null || recipients.length == 0
                ? java.util.Optional.<User>empty() : links.account(recipients[0]);
        if (mailSender == null || account.isEmpty()) {
            send(message);
            return;
        }
        try {
            var mime = mailSender.createMimeMessage();
            var helper = new org.springframework.mail.javamail.MimeMessageHelper(mime, "UTF-8");
            helper.setFrom(message.getFrom());
            helper.setTo(recipients);
            helper.setSubject(message.getSubject());
            helper.setText(message.getText());
            mime.setHeader("List-Unsubscribe", "<" + links.unsubscribeUrl(account.get().getId()) + ">");
            mime.setHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
            mailSender.send(mime);
        } catch (MailException | jakarta.mail.MessagingException e) {
            throw new IllegalStateException("Email could not be sent.", e);
        }
    }

    private void send(SimpleMailMessage message) {
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        if (mailSender == null) {
            throw new IllegalStateException("Email delivery is not configured.");
        }
        try {
            mailSender.send(message);
        } catch (MailException e) {
            throw new IllegalStateException("Email could not be sent.", e);
        }
    }
}
