package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.listing.mybatis.ImageRefsTypeHandler;
import com.melbournemarketplace.listing.mybatis.UuidTypeHandler;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.testcontainers.DockerClientFactory;

/** See the Trade counterpart: the type-handlers-package scan must stay narrow. */
@SpringBootTest
class TypeHandlerScopeTests extends ListingInfrastructureTest {
    @Autowired SqlSessionFactory factory;

    @Test
    void theNarrowScanStillRegistersBothHandlers() {
        var registry = factory.getConfiguration().getTypeHandlerRegistry();
        assertThat(registry.getTypeHandler(UUID.class)).isInstanceOf(UuidTypeHandler.class);
        assertThat(registry.getTypeHandler(List.class, JdbcType.ARRAY)).isInstanceOf(ImageRefsTypeHandler.class);
    }

    @Test
    void bootingADefaultContextStartsNoExperimentContainers() {
        // Assumes no experiment (T3 etc.) is running on this Docker daemon while verify runs.
        var experiments = DockerClientFactory.instance().client().listContainersCmd()
                .withLabelFilter(List.of("marketplace.experiment")).exec();
        assertThat(experiments).as("containers labelled marketplace.experiment").isEmpty();
    }
}
