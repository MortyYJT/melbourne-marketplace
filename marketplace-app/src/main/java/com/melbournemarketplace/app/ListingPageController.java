package com.melbournemarketplace.app;

import com.melbournemarketplace.app.ListingCursors.Scope;
import com.melbournemarketplace.app.ListingPages.Page;
import com.melbournemarketplace.listing.Favorites;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ListingPageController {
    private static final String SAVED = "/api/v1/favorites";
    private static final Set<String> STATUSES = Set.of("DRAFT", "AVAILABLE", "RESERVED", "SOLD", "OFFLINE");
    private final ListingPages pages;
    private final Favorites favorites;

    ListingPageController(ListingPages pages, Favorites favorites) {
        this.pages = pages;
        this.favorites = favorites;
    }

    @GetMapping(ListingController.PATH + "/mine")
    Page mine(@AuthenticationPrincipal Jwt access, HttpServletRequest request, HttpServletResponse response) {
        return page(access, false, request, response);
    }

    @GetMapping(SAVED)
    Page favorites(@AuthenticationPrincipal Jwt access, HttpServletRequest request, HttpServletResponse response) {
        return page(access, true, request, response);
    }

    private Page page(Jwt access, boolean saved, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var parameters = request.getParameterMap();
        var allowed = saved ? Set.of("cursor", "limit") : Set.of("cursor", "limit", "status");
        if (!allowed.containsAll(parameters.keySet()) || parameters.values().stream().anyMatch(v -> v.length != 1)) {
            throw DraftRequest.malformed();
        }
        var status = request.getParameter("status");
        if (status != null && !STATUSES.contains(status)) throw DraftRequest.malformed();
        var size = request.getParameter("limit");
        if (size != null && !size.matches("[1-9][0-9]?|100")) throw DraftRequest.malformed();
        var scope = new Scope(UUID.fromString(access.getSubject()), saved, status);
        return pages.read(scope, size == null ? 20 : Integer.parseInt(size), request.getParameter("cursor"));
    }

    @PutMapping(SAVED + "/{listingId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void favorite(@AuthenticationPrincipal Jwt access, @PathVariable String listingId) {
        pages.save(UUID.fromString(access.getSubject()), DraftRequest.uuid(listingId));
    }

    @DeleteMapping(SAVED + "/{listingId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unfavorite(@AuthenticationPrincipal Jwt access, @PathVariable String listingId) {
        favorites.remove(UUID.fromString(access.getSubject()), DraftRequest.uuid(listingId));
    }
}
