package org.example.stockwatch247.controller;

import org.example.stockwatch247.i18n.ServerMessages;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.CurrentAccount;
import org.example.stockwatch247.service.screener.SavedScreenService;
import org.example.stockwatch247.service.screener.ScreenActionsService;
import org.example.stockwatch247.service.screener.ScreenRefusedException;
import org.example.stockwatch247.service.screener.ScreenRules;
import org.example.stockwatch247.service.screener.ScreenRunService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The market screener's JSON API (docs/market-screener-plan.md §5): start a screen over one of your watchlists, poll
 * it, page its matches and the stocks it could not check, re-sort it, cancel it, list recent ones. A run of another
 * account answers 404, as a missing one does, and everything answers 404 while {@code screener.enabled} is off.
 */
@RestController
@RequestMapping("/api/screens")
public class ScreenApiController {
    private final ScreenRunService runs;
    private final ScreenActionsService actions;
    private final SavedScreenService saved;
    private final UserRepository users;

    public ScreenApiController(ScreenRunService runs, ScreenActionsService actions, SavedScreenService saved, UserRepository users) {
        this.runs = runs;
        this.actions = actions;
        this.saved = saved;
        this.users = users;
    }

    public record SortRequest(String sort) { }

    public record ListRequest(String name) { }

    public record RenameRequest(String name) { }

    public record PinRequest(boolean pinned) { }

    @GetMapping("/catalog")
    public ScreenRunService.CatalogView catalog(Principal principal) {
        return runs.catalog(user(principal));
    }

    /** 200 with the first page when a current result set answers it; 202 while it is queued or computing. */
    @PostMapping(value = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ScreenRunService.RunView> start(@RequestBody ScreenRunService.StartRequest request, Principal principal) {
        User user = user(principal);
        ScreenRunService.RunView view = runs.start(user, request);
        return ResponseEntity.status(view.finished() ? HttpStatus.OK : HttpStatus.ACCEPTED).body(view);
    }

    @GetMapping("/runs")
    public Map<String, List<ScreenRunService.RecentRun>> recent(Principal principal) {
        return Map.of("runs", runs.recent(user(principal)));
    }

    @GetMapping("/runs/{id}")
    public ScreenRunService.RunView get(@PathVariable String id, @RequestParam(defaultValue = "0") int page, Principal principal) {
        User user = user(principal);
        return runs.get(user, runId(id), page);
    }

    @GetMapping("/runs/{id}/not-checked")
    public ScreenRunService.NotCheckedPage notChecked(@PathVariable String id, @RequestParam(defaultValue = "0") int page,
                                                      Principal principal) {
        User user = user(principal);
        return runs.notChecked(user, runId(id), page);
    }

    @PostMapping(value = "/runs/{id}/sort", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ScreenRunService.RunView sort(@PathVariable String id, @RequestBody SortRequest request, Principal principal) {
        User user = user(principal);
        return runs.resort(user, runId(id), request == null ? null : request.sort());
    }

    @PostMapping("/runs/{id}/cancel")
    public ScreenRunService.RunView cancel(@PathVariable String id, Principal principal) {
        User user = user(principal);
        return runs.cancel(user, runId(id));
    }

    /** Room for an alert on the run's listed matches or on the whole list it screened (plan §8). */
    @GetMapping("/runs/{id}/alert-room")
    public ScreenActionsService.AlertRoom alertRoom(@PathVariable String id, Principal principal) {
        User user = user(principal);
        return actions.alertRoom(user, runId(id));
    }

    /** A new watchlist of the run's listed matches. */
    @PostMapping(value = "/runs/{id}/watchlist", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ScreenActionsService.CreatedList> createList(@PathVariable String id, @RequestBody ListRequest request,
                                                                       Principal principal) {
        User user = user(principal);
        return ResponseEntity.status(HttpStatus.CREATED).body(actions.createList(user, runId(id), request == null ? null : request.name()));
    }

    // ------------------------------------------------------------------ saved screens (PR D)

    @GetMapping("/saved")
    public Map<String, Object> saved(Principal principal) {
        return Map.of("screens", saved.list(user(principal)), "max", SavedScreenService.MAX_PER_ACCOUNT);
    }

    @GetMapping("/saved/{id}")
    public SavedScreenService.SavedScreen savedScreen(@PathVariable long id, Principal principal) {
        User user = user(principal);
        return saved.get(user, id);
    }

    @PostMapping(value = "/saved", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SavedScreenService.SavedScreen> save(@RequestBody SavedScreenService.SaveRequest request, Principal principal) {
        User user = user(principal);
        return ResponseEntity.status(HttpStatus.CREATED).body(saved.create(user, request));
    }

    @PutMapping(value = "/saved/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public SavedScreenService.SavedScreen rename(@PathVariable long id, @RequestBody RenameRequest request, Principal principal) {
        User user = user(principal);
        return saved.rename(user, id, request == null ? null : request.name());
    }

    @PutMapping(value = "/saved/{id}/pinned", consumes = MediaType.APPLICATION_JSON_VALUE)
    public SavedScreenService.SavedScreen pin(@PathVariable long id, @RequestBody PinRequest request, Principal principal) {
        User user = user(principal);
        return saved.pin(user, id, request != null && request.pinned());
    }

    @DeleteMapping("/saved/{id}")
    public ResponseEntity<Void> deleteSaved(@PathVariable long id, Principal principal) {
        User user = user(principal);
        saved.delete(user, id);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ScreenRules.UnsupportedConditionsException.class)
    public ResponseEntity<Map<String, Object>> unsupported(ScreenRules.UnsupportedConditionsException exception) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ServerMessages.translate(exception.getMessage()));
        body.put("unsupported", exception.conditionIds());
        return ResponseEntity.badRequest().body(body);
    }

    @ExceptionHandler(ScreenRefusedException.class)
    public ResponseEntity<Map<String, Object>> refused(ScreenRefusedException exception) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ServerMessages.translate(exception.getMessage()));
        body.putAll(exception.extra());
        return ResponseEntity.status(exception.status()).body(body);
    }

    /** Checked before anything else, so a request learns nothing while the screener is off. */
    private User user(Principal principal) {
        if (!runs.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        User user = principal == null ? null : CurrentAccount.find(users, principal.getName()).orElse(null);
        if (user == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return user;
    }

    private static UUID runId(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
