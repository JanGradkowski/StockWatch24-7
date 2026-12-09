package org.example.stockwatch247.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.stockwatch247.config.ChartFeatures;
import org.example.stockwatch247.i18n.ServerMessages;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.CurrentAccount;
import org.example.stockwatch247.security.RequestRateLimiter;
import org.example.stockwatch247.service.ChartShareService;
import org.example.stockwatch247.service.ChartShareViews;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.time.Duration;
import java.util.Map;

/**
 * What a signed-in viewer of a shared chart reads (plan §4.4). The link's token comes only in the
 * {@code X-Share-Token} header (never a path or query parameter), and the viewer sends nothing else: each chart's
 * symbol, interval, settings and day come from the share. An unknown, expired or turned-off link, or one whose
 * owner asked to delete the account, gets one 404 body; more than 20 of those in 10 minutes from one account get
 * 429. Responses are not cached, indexed or sent as a referrer.
 */
@RestController
@RequestMapping("/api/shared-chart")
public class SharedChartController {
    public static final String TOKEN_HEADER = "X-Share-Token";
    static final String UNAVAILABLE = "This chart link isn't available. It may have expired or been turned off.";
    static final int MISSES = 20;
    static final Duration MISS_WINDOW = Duration.ofMinutes(10);

    private final ChartFeatures features;
    private final ChartShareService shares;
    private final ChartShareViews views;
    private final UserRepository users;
    private final RequestRateLimiter limiter;

    public SharedChartController(ChartFeatures features, ChartShareService shares, ChartShareViews views,
                                 UserRepository users, RequestRateLimiter limiter) {
        this.features = features;
        this.shares = shares;
        this.views = views;
        this.users = users;
        this.limiter = limiter;
    }

    @GetMapping
    public ResponseEntity<Object> view(HttpServletRequest request, HttpServletResponse response, Principal principal) {
        return withShare(request, response, principal, (share, viewer) -> {
            views.viewed(share.id(), viewer);
            return shares.view(share);
        });
    }

    @GetMapping("/candles")
    public ResponseEntity<Object> candles(@RequestParam(defaultValue = "0") int slot, HttpServletRequest request,
                                          HttpServletResponse response, Principal principal) {
        return withShare(request, response, principal, (share, viewer) -> shares.candles(share, slot));
    }

    @GetMapping("/indicators")
    public ResponseEntity<Object> indicators(@RequestParam(defaultValue = "0") int slot, HttpServletRequest request,
                                             HttpServletResponse response, Principal principal) {
        return withShare(request, response, principal, (share, viewer) -> shares.indicators(share, slot));
    }

    /** Copies the drawings and indicator settings into the viewer's account. */
    @PostMapping("/copy")
    public ResponseEntity<Object> copy(HttpServletRequest request, HttpServletResponse response, Principal principal) {
        return withShare(request, response, principal, (share, viewer) -> shares.copy(share, viewer));
    }

    private interface ShareAction {
        Object apply(ChartShareService.Shared share, long viewer);
    }

    private ResponseEntity<Object> withShare(HttpServletRequest request, HttpServletResponse response,
                                             Principal principal, ShareAction action) {
        if (!features.sharing()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        response.setHeader("X-Robots-Tag", "noindex, nofollow, noarchive");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        long viewer = viewer(principal);
        ChartShareService.Shared share = shares.find(request.getHeader(TOKEN_HEADER)).orElse(null);
        if (share == null) {
            if (!limiter.tryAcquire("shared-chart-miss:" + viewer, MISSES, MISS_WINDOW)) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, Long.toString(MISS_WINDOW.toSeconds()))
                        .body(Map.of("error", ServerMessages.translate("Too many attempts. Please wait before trying again.")));
            }
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", ServerMessages.translate(UNAVAILABLE)));
        }
        return ResponseEntity.ok(action.apply(share, viewer));
    }

    private long viewer(Principal principal) {
        User user = principal == null ? null : CurrentAccount.find(users, principal.getName()).orElse(null);
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return user.getId();
    }
}
