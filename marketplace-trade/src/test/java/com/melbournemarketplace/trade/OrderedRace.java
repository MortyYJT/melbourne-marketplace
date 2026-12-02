package com.melbournemarketplace.trade;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.awaitility.Awaitility.await;

final class OrderedRace {
    static <A,B> List<Object> run(JdbcTemplate db,UUID listing,boolean firstWins,Callable<A> first,Callable<B> second) throws Exception {
        try(var workers=Executors.newFixedThreadPool(2);var connection=db.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try(var lock=connection.prepareStatement("SELECT listing_id FROM tradable_listings WHERE listing_id=? FOR UPDATE")) {
                lock.setObject(1,listing);lock.executeQuery().close();
            }
            Future<A> a;Future<B> b;
            if(firstWins) {a=workers.submit(first);queued(db,1);b=workers.submit(second);}
            else {b=workers.submit(second);queued(db,1);a=workers.submit(first);}
            queued(db,2);
            connection.commit();
            return List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS));
        }
    }
    static void queued(JdbcTemplate db,int count) {
        await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofMillis(750)).until(()->
                db.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%tradable_listings%'",Integer.class)>=count);
    }
}
