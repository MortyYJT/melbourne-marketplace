package com.melbournemarketplace.user;

import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Test-classpath endpoint: never included in the shipped service JAR. */
@Profile("compat")
@RestController
class CompatibilityController {
    @GetMapping("/api/v1/users/compat")
    Map<String, String> compatibility() {
        return Map.of("service", "marketplace-user", "probe", "nacos-lb");
    }
}
