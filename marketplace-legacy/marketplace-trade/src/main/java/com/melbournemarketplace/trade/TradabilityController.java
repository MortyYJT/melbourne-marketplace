package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.melbournemarketplace.common.Problems;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/v1/tradable-listings")
class TradabilityController {
    private final TradabilityService service;
    TradabilityController(TradabilityService service) { this.service = service; }
    @ModelAttribute void noStore(HttpServletResponse response) { response.setHeader("Cache-Control", "no-store"); }
    @GetMapping("/{id}") TradabilityState get(@PathVariable UUID id) { return service.get(id); }
    @PutMapping("/{id}")
    ResponseEntity<?> command(@PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
                             @Valid @RequestBody EligibilityCommand input) throws JsonProcessingException {
        var result = service.command(id, key, input);
        if (result.code() == null) return ResponseEntity.ok(result.state());
        var problem = Problems.create(result.code(), "Eligibility command rejected.", "/internal/v1/tradable-listings/" + id);
        if (result.state() != null) problem.setProperty("currentState", result.state());
        return ResponseEntity.status(result.status()).body(problem);
    }
}
