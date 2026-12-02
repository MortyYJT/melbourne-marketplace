package com.melbournemarketplace.listing;

import com.melbournemarketplace.common.Ids;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class TradabilityInboxTests extends ListingInfrastructureTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired TradabilityInbox inbox;
    @Autowired ListingDetailCache cache;
    @Autowired ListingCacheStore store;
    @Autowired ListingMapper listings;
    @Autowired ObjectMapper json;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    @Test void deduplicatesGuardsVersionAndEvictsOnlyAfterCommit() {
        UUID id=Ids.newId(), seller=Ids.newId();
        jdbc.update("INSERT INTO listings VALUES (?,?,'Desk','Desk','furniture','GOOD',100,ARRAY['image'],'Carlton','AVAILABLE',1,1,false,clock_timestamp(),clock_timestamp())",id,seller);
        UUID event=Ids.newId();
        cache.get(id, null);
        assertThat(store.get(id)).isNotNull();
        var newer=new TradabilityEvent(event,"ListingTradabilityChanged",1,"TradableListing",id,seller,"RESERVED",Ids.newId(),3,Instant.now(),"test");
        inbox.accept(newer);
        assertThat(store.get(id)).isNull();
        inbox.accept(newer);
        inbox.accept(new TradabilityEvent(Ids.newId(),"ListingTradabilityChanged",1,"TradableListing",id,seller,"ELIGIBLE",null,2,Instant.now(),"test"));
        assertThat(jdbc.queryForObject("SELECT status FROM listings WHERE id=?",String.class,id)).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,event)).isEqualTo(1);
    }
    @Test void missingListingRollsBackInboxSoDeliveryCanRetry() {
        UUID event=Ids.newId();
        var snapshot=new TradabilityEvent(event,"ListingTradabilityChanged",1,"TradableListing",Ids.newId(),Ids.newId(),"ELIGIBLE",null,1,Instant.now(),"test");
        assertThatThrownBy(() -> inbox.accept(snapshot)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,event)).isZero();
    }

    @Test void rollbackDoesNotEvictCacheOrCommitInbox() {
        UUID id=Ids.newId(),seller=Ids.newId(),event=Ids.newId();
        jdbc.update("INSERT INTO listings VALUES (?,?,'Desk','Desk','furniture','GOOD',100,ARRAY['image'],'Carlton','AVAILABLE',1,1,false,clock_timestamp(),clock_timestamp())",id,seller);
        cache.get(id, null);
        var transaction=new org.springframework.transaction.support.TransactionTemplate(transactions);
        assertThatThrownBy(() -> transaction.execute(status -> {
            inbox.accept(new TradabilityEvent(event,"ListingTradabilityChanged",1,"TradableListing",id,seller,"SOLD",null,2,Instant.now(),"test"));
            assertThat(store.get(id)).isNotNull();
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(store.get(id)).isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE event_id=?",Integer.class,event)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM listings WHERE id=?",String.class,id)).isEqualTo("AVAILABLE");
    }
}
