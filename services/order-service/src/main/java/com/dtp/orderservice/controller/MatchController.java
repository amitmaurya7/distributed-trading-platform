package com.dtp.orderservice.controller;

import com.dtp.orderservice.service.MatchBook;
import com.dtp.orderservice.service.MatchBook.Claim;
import com.dtp.orderservice.service.MatchBook.Pair;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/internal/v1/matching")
public class MatchController {
    private final MatchBook book;

    public MatchController(MatchBook book) {
        this.book = book;
    }

    @GetMapping("/next")
    public ResponseEntity<Pair> next() {
        return book.next().map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/pairs/{buy}/{sell}")
    public Claim claim(@PathVariable long buy, @PathVariable long sell) {
        return book.claim(buy, sell);
    }

    @GetMapping("/claims/{id}")
    public Claim read(@PathVariable UUID id) {
        return book.read(id);
    }

    @PostMapping("/recover")
    public ResponseEntity<Claim> recover() {
        return book.recover().map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/claims/{id}/confirm")
    public void confirm(@PathVariable UUID id) {
        book.confirm(id);
    }
}
