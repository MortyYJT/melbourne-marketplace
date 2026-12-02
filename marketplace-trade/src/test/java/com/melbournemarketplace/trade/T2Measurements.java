package com.melbournemarketplace.trade;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;

final class T2Measurements implements AutoCloseable {
    record Receipt(UUID id,Instant occurred) {}
    final JdbcTemplate trade,listing;
    final List<UUID> ids;
    final ScheduledExecutorService sampler=Executors.newSingleThreadScheduledExecutor();
    volatile long peakUnprocessed,peakOutbox;
    volatile Throwable samplingFailure;
    T2Measurements(JdbcTemplate trade,JdbcTemplate listing,List<UUID> ids) {
        this.trade=trade;this.listing=listing;this.ids=ids;
        sampler.scheduleWithFixedDelay(()->{try{sample();}catch(RuntimeException failure){samplingFailure=failure;}},0,100,TimeUnit.MILLISECONDS);
    }
    String scope() {return ids.stream().map(id->"'"+id+"'::uuid").collect(java.util.stream.Collectors.joining(","));}
    List<Receipt> events() {
        return trade.query("SELECT event_id,occurred_at FROM outbox WHERE event_type='ListingTradabilityChanged' AND aggregate_id IN ("+scope()+")",
                (row,n)->new Receipt(row.getObject(1,UUID.class),row.getTimestamp(2).toInstant()));
    }
    Map<UUID,Instant> committed() {
        var result=new HashMap<UUID,Instant>();
        listing.query("SELECT event_id,pg_xact_commit_timestamp(xmin) FROM inbox",row->{result.put(row.getObject(1,UUID.class),row.getTimestamp(2).toInstant());});
        return result;
    }
    long unprocessed() {var received=committed();return events().stream().filter(e->!received.containsKey(e.id())).count();}
    long unsent() {return trade.queryForObject("SELECT count(*) FROM outbox WHERE status<>'SENT' AND (aggregate_id IN ("+scope()+") OR aggregate_id IN (SELECT id FROM trades WHERE listing_id IN ("+scope()+")))",Long.class);}
    synchronized void sample() {peakUnprocessed=Math.max(peakUnprocessed,unprocessed());peakOutbox=Math.max(peakOutbox,unsent());}
    List<Double> latencies() {
        var received=committed();return events().stream().map(e->Duration.between(e.occurred(),received.get(e.id())).toNanos()/1_000_000d).sorted().toList();
    }
    static double percentile(List<Double> sorted,double fraction) {return sorted.get(Math.max(0,(int)Math.ceil(sorted.size()*fraction)-1));}
    long duplicateEffects() {
        return listing.queryForObject("SELECT COALESCE(sum(c-1),0)::bigint FROM (SELECT count(*) c FROM t2_projection_audit WHERE listing_id IN ("+scope()+") GROUP BY listing_id,version HAVING count(*)>1) x",Long.class);
    }
    long deliveries(UUID id) {return listing.queryForObject("SELECT count(*) FROM t2_deliveries WHERE event_id=?",Long.class,id);}
    @Override public void close() throws Exception {sampler.shutdownNow();sampler.awaitTermination(5,TimeUnit.SECONDS);if(samplingFailure!=null)throw new IllegalStateException("Measurement sampler failed",samplingFailure);}
}
