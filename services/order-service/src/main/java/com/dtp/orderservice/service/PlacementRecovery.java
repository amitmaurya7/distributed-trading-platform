package com.dtp.orderservice.service;

import com.dtp.orderservice.client.PlacementClient.Action;
import com.dtp.orderservice.service.Placement.State;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
public class PlacementRecovery {
    private static final Logger log = LoggerFactory.getLogger(PlacementRecovery.class);
    private final PlacementStore store;
    private final OrderService service;

    public PlacementRecovery(PlacementStore store, OrderService service) {
        this.store = store;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${placement.recovery-delay-ms}", initialDelayString = "${placement.recovery-delay-ms}")
    public void recover() {
        for (Placement placement : store.claimDue()) {
            try {
                service.advance(placement, placement.state() == State.RELEASING ? Action.RELEASE : Action.RESOLVE);
            } catch (RuntimeException failure) {
                log.warn("Order placement {} awaiting recovery ({})", placement.reference(), failure.getClass().getName());
                io.micrometer.core.instrument.Metrics.counter("dtp.recovery", "outcome", "placement_failure").increment();
            }
        }
    }
}
