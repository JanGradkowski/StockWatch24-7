package org.example.stockwatch247.controller;

import org.example.stockwatch247.config.ChartFeatures;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.CurrentAccount;
import org.example.stockwatch247.service.ChartShareService;
import org.example.stockwatch247.service.UsListings;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The owner's shared-chart links (plan §4.3): create one, list them without tokens, change the title, note or expiry,
 * turn one or all off. Another account's link answers 404, as a missing one does. Everything answers 404 while
 * {@code charts.sharing.enabled} is off; creation has its own rate-limit bucket in {@code RateLimitFilter}.
 */
@RestController
@RequestMapping("/api/chart-shares")
public class ChartShareController {
    private final ChartFeatures features;
    private final ChartShareService shares;
    private final UserRepository users;
    private final UsListings listings;

    public ChartShareController(ChartFeatures features, ChartShareService shares, UserRepository users, UsListings listings) {
        this.features = features;
        this.shares = shares;
        this.users = users;
        this.listings = listings;
    }

    /** Whether the stock page may offer "Share link…" for this symbol: US-listed stocks and ETFs only (plan §5). */
    @GetMapping("/eligibility")
    public Map<String, Boolean> eligibility(@RequestParam String symbol, Principal principal) {
        owner(principal);
        return Map.of("eligible", listings.isUsListed(symbol));
    }

    @PostMapping
    public ResponseEntity<ChartShareService.Created> create(@RequestBody ChartShareService.CreateRequest request,
                                                            Principal principal) {
        long owner = owner(principal);
        return ResponseEntity.status(HttpStatus.CREATED).body(shares.create(owner, request));
    }

    @GetMapping
    public Map<String, List<ChartShareService.Listed>> list(Principal principal) {
        return Map.of("shares", shares.list(owner(principal)));
    }

    @PatchMapping("/{id}")
    public ChartShareService.Listed update(@PathVariable String id, @RequestBody ChartShareService.UpdateRequest request,
                                           Principal principal) {
        long owner = owner(principal);
        try {
            return shares.update(owner, shareId(id), request);
        } catch (ChartShareService.NotFoundException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revoke(@PathVariable String id, Principal principal) {
        long owner = owner(principal);
        try {
            shares.revoke(owner, shareId(id));
        } catch (ChartShareService.NotFoundException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/revoke-all")
    public Map<String, Integer> revokeAll(Principal principal) {
        return Map.of("revoked", shares.revokeAll(owner(principal)));
    }

    /** Checked before anything else, so a request learns nothing while sharing is off. */
    private long owner(Principal principal) {
        if (!features.sharing()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        User user = principal == null ? null : CurrentAccount.find(users, principal.getName()).orElse(null);
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return user.getId();
    }

    private static UUID shareId(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
