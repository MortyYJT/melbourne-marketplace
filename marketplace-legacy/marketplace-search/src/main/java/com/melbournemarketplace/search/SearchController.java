package com.melbournemarketplace.search;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
class SearchController {
    private final ElasticsearchSearch search;

    SearchController(ElasticsearchSearch search) {
        this.search = search;
    }

    @GetMapping("/api/v1/search/listings")
    ResponseEntity<SearchPage> search(@Valid @ModelAttribute SearchQuery query)
            throws java.io.IOException {
        return ResponseEntity.ok()
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .body(search.search(query));
    }
}
