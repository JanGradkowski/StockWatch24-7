package org.example.stockwatch247.controller;

import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.screener.ScreenRunService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** With {@code screener.enabled} off, every screener path answers 404 before reading the account or the request. */
class ScreenApiControllerTest {
    @Test
    void everyPathAnswersNotFoundWhileTheScreenerIsOff() {
        ScreenRunService runs = mock(ScreenRunService.class);
        UserRepository users = mock(UserRepository.class);
        when(runs.enabled()).thenReturn(false);
        ScreenApiController controller = new ScreenApiController(runs, mock(org.example.stockwatch247.service.screener.ScreenActionsService.class),
                mock(org.example.stockwatch247.service.screener.SavedScreenService.class), users);
        Principal principal = () -> "someone@example.com";
        String id = UUID.randomUUID().toString();

        for (Runnable call : new Runnable[]{
                () -> controller.catalog(principal),
                () -> controller.start(new ScreenRunService.StartRequest(null, null, null, null, null, null), principal),
                () -> controller.recent(principal),
                () -> controller.get(id, 0, principal),
                () -> controller.notChecked(id, 0, principal),
                () -> controller.sort(id, new ScreenApiController.SortRequest("symbol,asc"), principal),
                () -> controller.cancel(id, principal),
                () -> controller.alertRoom(id, principal),
                () -> controller.createList(id, new ScreenApiController.ListRequest("Mine"), principal),
                () -> controller.saved(principal),
                () -> controller.savedScreen(1, principal),
                () -> controller.save(new org.example.stockwatch247.service.screener.SavedScreenService.SaveRequest(null, null, null, null, null), principal),
                () -> controller.rename(1, new ScreenApiController.RenameRequest("New"), principal),
                () -> controller.pin(1, new ScreenApiController.PinRequest(true), principal),
                () -> controller.deleteSaved(1, principal)}) {
            assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class,
                    refused -> org.assertj.core.api.Assertions.assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        }
        verifyNoInteractions(users);
    }

    @Test
    void thePageAnswersNotFoundWhileTheScreenerIsOff() {
        ScreenRunService runs = mock(ScreenRunService.class);
        when(runs.enabled()).thenReturn(false);
        ScreenerController page = new ScreenerController(runs);
        assertThatThrownBy(() -> page.page(null, null, null, null, new org.springframework.ui.ExtendedModelMap()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        refused -> org.assertj.core.api.Assertions.assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }
}
