package com.melbournemarketplace.search;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
public class Centroids {
    public record Point(double lat, double lon) {}

    private final Map<String, Point> points = new HashMap<>();

    public Centroids() throws IOException {
        try (var reader =
                new BufferedReader(
                        new InputStreamReader(
                                new ClassPathResource("search/suburb-centroids-v1.csv")
                                        .getInputStream(),
                                StandardCharsets.UTF_8))) {
            reader.lines()
                    .skip(1)
                    .forEach(
                            line -> {
                                var p = line.split(",");
                                points.put(
                                        p[0].toLowerCase(Locale.ROOT),
                                        new Point(
                                                Double.parseDouble(p[1]),
                                                Double.parseDouble(p[2])));
                            });
        }
    }

    public Point find(String suburb) {
        return points.get(suburb.trim().toLowerCase(Locale.ROOT));
    }

    Point origin(SearchQuery query) {
        if (query.originSuburb() == null) return null;
        var point = find(query.originSuburb());
        if (point == null)
            throw new BusinessException(
                    ErrorCode.VALIDATION_FAILED,
                    "Unknown origin suburb in the pinned centroid set.");
        return point;
    }

    static Double distance(Point a, Point b) {
        if (a == null || b == null) return null;
        double lat = Math.toRadians(b.lat() - a.lat()), lon = Math.toRadians(b.lon() - a.lon());
        double h =
                Math.pow(Math.sin(lat / 2), 2)
                        + Math.cos(Math.toRadians(a.lat()))
                                * Math.cos(Math.toRadians(b.lat()))
                                * Math.pow(Math.sin(lon / 2), 2);
        return Math.round(6371.0087714 * 2 * Math.asin(Math.min(1, Math.sqrt(h))) * 10) / 10.0;
    }
}
