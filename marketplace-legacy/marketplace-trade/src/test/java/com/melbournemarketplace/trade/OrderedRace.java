package com.melbournemarketplace.trade;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.awaitility.Awaitility.await;

final class OrderedRace {
    static <A,B> List<Object> run(JdbcTemplate db,UUID listing,boolean firstWins,Callable<A> first,Callable<B> second) throws Exception {
        return run(db,listing,firstWins,Duration.ofSeconds(5),first,second);
    }
    static <A,B> List<Object> run(JdbcTemplate db,UUID listing,boolean firstWins,Duration wait,Callable<A> first,Callable<B> second) throws Exception {
        try(var workers=Executors.newFixedThreadPool(2);var connection=db.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try(var lock=connection.prepareStatement("SELECT listing_id FROM tradable_listings WHERE listing_id=? FOR UPDATE")) {
                lock.setObject(1,listing);lock.executeQuery().close();
            }
            Future<A> a;Future<B> b;
            if(firstWins) {a=workers.submit(first);queued(db,1,wait);b=workers.submit(second);}
            else {b=workers.submit(second);queued(db,1,wait);a=workers.submit(first);}
            queued(db,2,wait);
            connection.commit();
            return List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS));
        }
    }
    static void queued(JdbcTemplate db,int count) {
        queued(db,count,Duration.ofSeconds(5));
    }
    static void queued(JdbcTemplate db,int count,Duration wait) {
        await().pollInterval(Duration.ofMillis(10)).atMost(wait).until(()->
                db.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%tradable_listings%'",Integer.class)>=count);
    }
}
