package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Problems;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/listings")
class ListingController {
    private final ListingService listings;
    ListingController(ListingService listings) { this.listings = listings; }

    @ModelAttribute
    void noStore(HttpServletResponse response) { response.setHeader("Cache-Control", "no-store"); }

    @PostMapping
    ResponseEntity<Listing> create(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") UUID key,
                                   @Valid @RequestBody ListingInput input) throws JsonProcessingException {
        var listing = listings.create(UUID.fromString(jwt.getSubject()), key, input);
        return ResponseEntity.created(URI.create("/api/v1/listings/" + listing.id())).body(listing);
    }

    @GetMapping("/{id}")
    Listing get(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        return listings.get(id, jwt == null ? null : UUID.fromString(jwt.getSubject()));
    }

    @GetMapping
    ListingService.Page browse(@Valid @ModelAttribute ListingQuery query) {
        return listings.browse(query, false, null);
    }

    @GetMapping("/mine")
    ListingService.Page mine(@Valid @ModelAttribute ListingQuery query, @AuthenticationPrincipal Jwt jwt) {
        return listings.browse(query, true, UUID.fromString(jwt.getSubject()));
    }

    @PatchMapping("/{id}")
    Listing patch(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ListingPatch patch) {
        return listings.patch(id, UUID.fromString(jwt.getSubject()), patch);
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> archive(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt,
                                @RequestParam @Min(1) @Max(ListingInput.MAX_NUMBER) long expectedContentVersion) {
        listings.archive(id, UUID.fromString(jwt.getSubject()), expectedContentVersion);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ListingConflict.class)
    ProblemDetail conflict(ListingConflict exception, HttpServletRequest request) {
        var problem = Problems.create(ErrorCode.CONFLICT, exception.getMessage(), request.getRequestURI());
        problem.setProperty("code", exception.code().name());
        return problem;
    }
}
