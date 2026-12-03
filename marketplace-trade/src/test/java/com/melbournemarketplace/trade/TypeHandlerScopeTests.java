package com.melbournemarketplace.trade;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.trade.mybatis.UuidTypeHandler;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.testcontainers.DockerClientFactory;

/**
 * The MyBatis type-handlers-package scan initializes every class it finds, so it must stay narrow:
 * a base-package scan once ran the static initializers of test classes (including the opt-in
 * experiment harnesses) and started their containers inside ordinary test JVMs.
 */
@SpringBootTest
class TypeHandlerScopeTests extends TradeInfrastructureTest {
    @Autowired SqlSessionFactory factory;

    @Test
    void theNarrowScanStillRegistersTheUuidHandler() {
        var registry = factory.getConfiguration().getTypeHandlerRegistry();
        assertThat(registry.getTypeHandler(UUID.class)).isInstanceOf(UuidTypeHandler.class);
    }

    @Test
    void bootingADefaultContextStartsNoExperimentContainers() {
        // Only this JVM's containers (Testcontainers session label), so a concurrent experiment or a
        // stale container from a killed run cannot fail an unrelated verify. The guard also only
        // sees leaks from classes initialised by the time this context boots (what the scan does),
        // not containers a test starts later in the same JVM.
        var experiments = DockerClientFactory.instance().client().listContainersCmd()
                .withLabelFilter(List.of("marketplace.experiment",
                        DockerClientFactory.TESTCONTAINERS_SESSION_ID_LABEL + "=" + DockerClientFactory.SESSION_ID))
                .exec();
        assertThat(experiments).as("containers of this JVM labelled marketplace.experiment").isEmpty();
    }
}
