package com.dtp.accountservice.controller;

import com.dtp.accountservice.service.ReservationService;
import com.dtp.accountservice.service.ReservationService.Action;
import com.dtp.accountservice.service.ReservationService.Command;
import com.dtp.accountservice.service.ReservationService.Receipt;
import com.dtp.accountservice.service.ReservationService.Refund;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
public class ReservationController {
    private final ReservationService reservations;

    public ReservationController(ReservationService reservations) {
        this.reservations = reservations;
    }

    @PostMapping(value = "/internal/v1/reservations/{reference}/RELEASE", headers = "X-Accepted-Order=true")
    public Refund releaseAccepted(@PathVariable UUID reference, @Valid @RequestBody Command command) {
        return reservations.releaseAccepted(reference, command);
    }

    @PostMapping("/internal/v1/reservations/{reference}/{action}")
    public Receipt apply(@PathVariable UUID reference, @PathVariable Action action,
                         @Valid @RequestBody Command command) {
        return reservations.apply(reference, action, command);
    }
}
