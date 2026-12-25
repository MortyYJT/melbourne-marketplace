package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.app.ListingPages.Page;
import com.melbournemarketplace.search.PublicSearch.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class PublicListingController {
    static final String SEARCH = "/api/v1/search/listings";
    private static final Set<String> PARAMETERS = Set.of("cursor", "limit", "q", "category", "suburb",
            "radiusMeters", "minPriceCents", "maxPriceCents", "delivery", "sort");
    private static final Set<String> SORTS = Set.of("NEWEST", "RELEVANCE", "PRICE_ASC", "PRICE_DESC", "DISTANCE");
    private static final Set<String> DELIVERY = Set.of("PICKUP", "PUBLIC_MEETUP", "SELLER_DELIVERY");
    private final PublicListingPages pages;
    private final ObjectMapper json;

    PublicListingController(PublicListingPages pages, ObjectMapper json) {
        this.pages = pages;
        this.json = json;
    }

    @GetMapping({ListingController.PATH, SEARCH})
    Page browse(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        request.getParameterMap().forEach((key, values) -> {
            if (!PARAMETERS.contains(key) || (!key.equals("delivery") && values.length != 1)) {
                throw DraftRequest.malformed();
            }
        });
        var size = request.getParameter("limit");
        if (size != null && !size.matches("[1-9][0-9]?|100")) throw DraftRequest.malformed();
        var filter = filter(request);
        // Both aliases are public. Bind continuation to the route and typed filters, not the page size.
        var domain = "public-page-v1|" + request.getRequestURI() + "|" + json.valueToTree(filter);
        return pages.read(filter, domain, request.getParameter("cursor"), size == null ? 20 : Integer.parseInt(size));
    }

    private Filter filter(HttpServletRequest request) {
        var q = request.getParameter("q");
        if (q != null && (q.matches("(?U)\\s*") || q.indexOf(0) >= 0)) throw DraftRequest.malformed();
        var sort = request.getParameter("sort");
        if (sort == null) sort = q == null ? "NEWEST" : "RELEVANCE";
        if (!SORTS.contains(sort)) throw DraftRequest.malformed();
        var suburb = uuid(request.getParameter("suburb"));
        var radius = number(request.getParameter("radiusMeters"));
        if (suburb == null && (radius != null || sort.equals("DISTANCE"))) throw DraftRequest.malformed();
        var min = number(request.getParameter("minPriceCents"));
        var max = number(request.getParameter("maxPriceCents"));
        if (min != null && max != null && min > max) throw DraftRequest.malformed();
        var modes = request.getParameterValues("delivery");
        List<String> delivery = modes == null ? List.of() : Arrays.stream(modes).distinct().sorted().toList();
        if (!DELIVERY.containsAll(delivery)) throw DraftRequest.malformed();
        return new Filter(q, uuid(request.getParameter("category")), suburb, radius, min, max, delivery, sort);
    }

    private UUID uuid(String value) {
        return value == null ? null : DraftRequest.uuid(value);
    }

    private Long number(String value) {
        if (value == null) return null;
        if (!value.matches("[0-9]{1,16}")) throw DraftRequest.malformed();
        long parsed = Long.parseLong(value);
        if (parsed > 9_007_199_254_740_991L) throw DraftRequest.malformed();
        return parsed;
    }
}
