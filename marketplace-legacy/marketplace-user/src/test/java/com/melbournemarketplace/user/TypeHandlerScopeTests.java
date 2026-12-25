package com.melbournemarketplace.user;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.user.mybatis.UuidTypeHandler;
import java.util.UUID;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** The type-handlers-package scan must stay narrow (see the Trade counterpart). */
@SpringBootTest
class TypeHandlerScopeTests extends UserInfrastructureTest {
    @Autowired SqlSessionFactory factory;

    @Test
    void theNarrowScanStillRegistersTheUuidHandler() {
        var registry = factory.getConfiguration().getTypeHandlerRegistry();
        assertThat(registry.getTypeHandler(UUID.class)).isInstanceOf(UuidTypeHandler.class);
    }
}
