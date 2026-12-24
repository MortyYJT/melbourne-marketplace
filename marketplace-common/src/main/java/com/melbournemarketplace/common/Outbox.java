package com.melbournemarketplace.common;

import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface Outbox {
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,next_attempt_at)
            VALUES (#{event},#{listing},'LISTING',#{readVersion},'ListingChanged',
                    jsonb_build_object('listingId',#{listing},'contentVersion',#{contentVersion},
                        'readVersion',#{readVersion},'expiryGeneration',#{generation},'reason','CONTENT_EDITED'),
                    #{correlationId},'PENDING',clock_timestamp())
            """)
    void listingChanged(UUID event, UUID listing, long contentVersion, long readVersion, long generation,
                        String correlationId);
}
