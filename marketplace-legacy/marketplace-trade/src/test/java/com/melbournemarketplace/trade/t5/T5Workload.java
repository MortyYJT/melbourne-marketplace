package com.melbournemarketplace.trade.t5;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.common.Ids;
import java.io.*;
import java.net.http.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

final class T5Workload {
    record Work(String kind, boolean targeted, double dueMs, UUID listing, int buyer, int seller,
                String buyerToken, UUID key, UUID acceptKey, UUID payKey, UUID cancelKey) {}
    record Result(Work work, double dispatchMs, double endMs, int status, boolean valid) {}
    final T5Environment env;
    final List<UUID> readIds = new ArrayList<>();
    final List<Work> all = new ArrayList<>();
    final Random random = new Random(503);
    final int rate;
    final int warmSeconds, seconds;
    final String fault;
    final double[] zipf = new double[63];
    T5Workload(T5Environment env, int rate, int warm, int seconds, String fault) {
        this.env = env; this.rate = rate; this.warmSeconds = warm; this.seconds = seconds; this.fault = fault;
        double total = 0;
        for (int i = 0; i < zipf.length; i++) {total += 1 / Math.pow(i + 1, 1.1); zipf[i] = total;}
        for (int i = 0; i < zipf.length; i++) zipf[i] /= total;
    }
    void seed(boolean ioOnly) throws Exception {
        env.clear();
        for (int i = 0; i < 5000; i++) readIds.add(Ids.newId());
        int total = rate * (warmSeconds + seconds);
        for (int i = 0; i < total; i++) {
            String kind = ioOnly ? "publish" : switch (i % 10) {case 0, 1, 2 -> "browse"; case 3, 4, 5, 6 -> "detail"; case 7 -> "offer"; case 8 -> "trade"; default -> "publish";};
            all.add(work(kind, false, i * 1000.0 / rate - warmSeconds * 1000));
        }
        if (fault.equals("hot")) {
            for (int i = 0; i < 120 * 8; i++) all.add(work("hot-detail", true, 4000 + i * 1000.0 / 120));
            for (int i = 0; i < 12 * 8; i++) all.add(work("hot-offer", true, 4000 + i * 1000.0 / 12));
        }
        // 20 extra publishes/s keeps total gateway writes under its 50/s local cap.
        if (fault.equals("slow-trade") || fault.equals("trade-timeout")) for (int i = 0; i < 20 * 8; i++) all.add(work("publish", true, 4000 + i * 1000.0 / 20));
        // storm:<publishes per s>:<Trade delay ms>: a publish storm during the 8 s fault while Trade is slow.
        if (fault.startsWith("storm:")) {
            int storm = Integer.parseInt(fault.split(":")[1]);
            for (int i = 0; i < storm * 8; i++) all.add(work("publish", true, 4000 + i * 1000.0 / storm));
        }
        all.sort(Comparator.comparingDouble(Work::dueMs));
        try (var listing = env.connection("listing_db"); var trade = env.connection("trade_db")) {
            listing.setAutoCommit(false); trade.setAutoCommit(false);
            try (var l = listing.prepareStatement("INSERT INTO listings(id,seller_id,title,description,category,condition,price_cents,image_refs,suburb,status,content_version,tradability_version,archived,created_at,updated_at) VALUES(?,?,'T5 desk',?,'furniture','GOOD',1200,ARRAY['demo/desk.jpg'],'Carlton',?,1,?,false,clock_timestamp(),clock_timestamp())");
                 var t = trade.prepareStatement("INSERT INTO tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())")) {
                for (UUID id : readIds) add(l, t, id, env.catalogueOwner, false);
                for (var work : all) if (Set.of("offer", "trade", "publish").contains(work.kind()))
                    add(l, t, work.listing(), env.users[work.seller()], work.kind().equals("publish"));
                l.executeBatch(); t.executeBatch();
            }
            listing.commit(); trade.commit();
            // ANALYZE is transactional: commit it, or the planner keeps pre-seed statistics.
            try (var statement = listing.createStatement()) {statement.execute("ANALYZE listings");}
            listing.commit();
        }
    }
    void add(PreparedStatement l, PreparedStatement t, UUID id, UUID seller, boolean draft) throws SQLException {
        l.setObject(1, id); l.setObject(2, seller); l.setString(3, "Used desk. ".repeat(40));
        l.setString(4, draft ? "DRAFT" : "AVAILABLE"); l.setInt(5, draft ? 0 : 1); l.addBatch();
        if (!draft) {t.setObject(1, id); t.setObject(2, seller); t.addBatch();}
    }
    Work work(String kind, boolean targeted, double due) throws Exception {
        int buyer = random.nextInt(64), seller = (buyer + 1) % 64;
        UUID listing;
        if (kind.startsWith("hot-")) listing = readIds.getFirst();
        else if (kind.equals("detail")) {
            double value = random.nextDouble(); int rank = 0;
            while (value > zipf[rank]) rank++;
            listing = readIds.get(rank + 1);
        } else listing = Ids.newId();
        String token = kind.equals("hot-offer") ? env.token(Ids.newId()) : env.tokens[buyer];
        return new Work(kind, targeted, due, listing, buyer, seller, token, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    }
    Result execute(Work work, long start, int entryPort) {
        double dispatched = (System.nanoTime() - start) / 1e6;
        int status = 0; boolean valid = false;
        try {
            HttpResponse<String> response;
            switch (work.kind()) {
                case "browse" -> {
                    response = call(entryPort, "/api/v1/listings?size=10", work.buyer(), work.buyerToken(), work.key(), null);
                    status = response.statusCode(); var json = T5Environment.JSON.readTree(response.body());
                    valid = status == 200 && json.path("items").isArray() && json.path("items").size() == 10
                            && json.path("items").findValuesAsText("status").stream().allMatch("AVAILABLE"::equals);
                }
                case "detail", "hot-detail" -> {
                    response = call(entryPort, "/api/v1/listings/" + work.listing(), work.buyer(), work.buyerToken(), work.key(), null);
                    status = response.statusCode(); var json = T5Environment.JSON.readTree(response.body());
                    valid = status == 200 && json.path("id").asText().equals(work.listing().toString())
                            && json.path("status").asText().equals("AVAILABLE") && !json.has("address");
                }
                case "publish" -> {
                    response = publish(work, entryPort); status = response.statusCode();
                    var json = T5Environment.JSON.readTree(response.body());
                    valid = status == 200 && json.path("status").asText().equals("ELIGIBLE") && json.path("version").asInt() == 1;
                }
                case "offer", "hot-offer" -> {
                    response = submit(work, entryPort); status = response.statusCode(); var json = T5Environment.JSON.readTree(response.body());
                    valid = status == 201 && json.path("status").asText().equals("OPEN") && json.path("amountCents").asLong() == 1200;
                }
                case "trade" -> {
                    response = submit(work, entryPort); status = response.statusCode();
                    if (status != 201) break;
                    String offer = T5Environment.JSON.readTree(response.body()).path("id").asText();
                    response = call(entryPort, "/api/v1/offers/" + offer + "/accept", work.seller(), env.tokens[work.seller()], work.acceptKey(), "{}");
                    status = response.statusCode(); if (status != 201) break;
                    String trade = T5Environment.JSON.readTree(response.body()).path("id").asText();
                    response = call(entryPort, "/api/v1/trades/" + trade + "/payment-simulation", work.buyer(), work.buyerToken(), work.payKey(), "{}");
                    status = response.statusCode(); if (status != 200) break;
                    response = call(entryPort, "/api/v1/trades/" + trade + "/cancel", work.buyer(), work.buyerToken(), work.cancelKey(), "{}");
                    status = response.statusCode(); var json = T5Environment.JSON.readTree(response.body());
                    valid = status == 200 && json.path("status").asText().equals("CANCELLED")
                            && json.path("refundSimulation").path("amountCents").asLong() == 1200;
                }
                default -> throw new IllegalArgumentException(work.kind());
            }
        } catch (Exception exception) {
            if (!(exception instanceof java.io.IOException || exception instanceof InterruptedException))
                throw new IllegalStateException("Bad local response for " + work.kind(), exception);
        }
        return new Result(work, dispatched, (System.nanoTime() - start) / 1e6, status, valid);
    }
    HttpResponse<String> call(int port, String path, int user, String token, UUID key, String body) throws Exception {
        return env.call(port, path, user, token, key, body);
    }
    HttpResponse<String> publish(Work work, int port) throws Exception {
        return call(port, "/api/v1/listings/" + work.listing() + "/publish", work.seller(), env.tokens[work.seller()], work.key(), "{\"expectedContentVersion\":1}");
    }
    HttpResponse<String> submit(Work work, int port) throws Exception {
        return call(port, "/api/v1/listings/" + work.listing() + "/offers", work.buyer(), work.buyerToken(), work.key(), "{\"amountCents\":1200}");
    }
    static void until(long due) {
        for (long remaining; (remaining = due - System.nanoTime()) > 0;) LockSupport.parkNanos(remaining);
    }
    List<Result> run(List<Work> jobs, long start, int entry) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = new ArrayList<Future<Result>>();
            for (var work : jobs) {
                until(start + (long)(work.dueMs() * 1e6));
                pending.add(executor.submit(() -> execute(work, start, entry)));
            }
            var results = new ArrayList<Result>();
            for (var future : pending) results.add(future.get(30, TimeUnit.SECONDS));
            return results;
        }
    }
}
