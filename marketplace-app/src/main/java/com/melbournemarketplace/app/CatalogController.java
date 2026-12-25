package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.listing.Catalog;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
final class CatalogController {
    static final String CATEGORIES = "/api/v1/categories";
    static final String SUBURBS = "/api/v1/suburbs";
    private static final String VERSION = "X-Dictionary-Version";
    private final Catalog catalog;

    CatalogController(Catalog catalog) {
        this.catalog = catalog;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Category(UUID id, UUID parentId, String nameZh, String nameEn) {}

    @GetMapping(CATEGORIES)
    ResponseEntity<List<Category>> categories() {
        var items = catalog.categories().stream()
                .map(c -> new Category(c.id(), c.parentId(), c.nameZh(), c.nameEn())).toList();
        return ResponseEntity.ok().header(VERSION, Catalog.CATEGORY_VERSION).body(items);
    }

    @GetMapping(SUBURBS)
    ResponseEntity<List<Catalog.Suburb>> suburbs(HttpServletRequest request) {
        var values = request.getParameterValues("q");
        String query = "";
        if (values != null) {
            query = values[0].replaceAll("(?U)^\\s+|\\s+$", "");
            if (values.length != 1 || query.isEmpty() || query.indexOf(0) >= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
        }
        return ResponseEntity.ok().header(VERSION, Catalog.SUBURB_VERSION)
                .body(catalog.suburbs(Catalog.SUBURB_VERSION, query));
    }
}
