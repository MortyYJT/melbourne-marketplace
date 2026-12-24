package com.melbournemarketplace.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IdsTests {
    @Test
    void idsAreUniqueVersionSevenWithCurrentTimestamp() {
        var ids = new HashSet<UUID>();
        long before = System.currentTimeMillis();
        for (int i = 0; i < 1000; i++) {
            var id = Ids.newId();
            assertThat(id.version()).isEqualTo(7);
            assertThat(id.variant()).isEqualTo(2);
            assertThat(id.getMostSignificantBits() >>> 16).isBetween(before, System.currentTimeMillis());
            ids.add(id);
        }
        assertThat(ids).hasSize(1000);
    }
}
