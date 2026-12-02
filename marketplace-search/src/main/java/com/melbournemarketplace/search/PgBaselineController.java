package com.melbournemarketplace.search;

import jakarta.validation.Valid;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("pg-baseline")
class PgBaselineController {
    private final PgBaseline baseline;

    PgBaselineController(PgBaseline baseline) {
        this.baseline = baseline;
    }

    @GetMapping("/experiments/v1/search/pg")
    ResponseEntity<SearchPage> search(@Valid @ModelAttribute SearchQuery query) {
        return ResponseEntity.ok()
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .body(baseline.search(query));
    }
}
