package com.dtp.orderservice;

import com.dtp.orderservice.client.PlacementClient;
import com.dtp.orderservice.client.ShareClient;
import com.dtp.orderservice.dto.response.OrderResponse;
import com.dtp.orderservice.enums.OrderStatus;
import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.service.CancellationService;
import com.dtp.orderservice.service.CancellationStore;
import com.dtp.orderservice.service.CancellationStore.Release;
import com.dtp.orderservice.service.CancellationStore.Target;
import com.dtp.orderservice.service.OrderService;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CancellationServiceTest {
    private final CancellationStore store = mock();
    private final PlacementClient client = mock();
    private final ShareClient shares = mock();
    private final OrderService orders = mock();
    private final CancellationService service = new CancellationService(store, client, shares, orders);
    private final Target target = new Target(1, 7);
    private final Release release = new Release(UUID.randomUUID(), 7, 3, BigDecimal.TEN);

    @Test
    void databaseUnavailableBeforeIntentCannotRelease() {
        when(store.begin(target)).thenThrow(new DataAccessResourceFailureException("offline"));
        assertThatThrownBy(() -> service.cancel(7, 1)).isInstanceOf(DataAccessResourceFailureException.class);
        verifyNoInteractions(client, shares, orders);
    }

    @Test
    void unconfirmedReceiptCannotFinalizeOrPause() {
        when(store.begin(target)).thenReturn(Optional.of(release));
        doThrow(PlacementException.uncertain()).when(client).releaseAccepted(release);
        assertThatThrownBy(() -> service.cancel(7, 1)).isInstanceOfSatisfying(PlacementException.class,
                ex -> org.assertj.core.api.Assertions.assertThat(ex.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verify(store, never()).finish(any());
        verify(store, never()).pause(any());
    }

    @Test
    void neverReturnAnIntermediateStatusAsSuccess() {
        when(store.begin(target)).thenReturn(Optional.of(release));
        OrderResponse response = mock();
        when(response.status()).thenReturn(OrderStatus.CANCELLING);
        when(orders.get(7, 1)).thenReturn(response);
        assertThatThrownBy(() -> service.cancel(7, 1)).isInstanceOf(PlacementException.class);
        var sequence = inOrder(store, client, orders);
        sequence.verify(store).begin(target);
        sequence.verify(client).releaseAccepted(release);
        sequence.verify(store).finish(target);
        verifyNoInteractions(shares);
        sequence.verify(orders).get(7, 1);
    }
}
