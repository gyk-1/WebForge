package com.gyk.webforge;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@org.junit.jupiter.api.Tag("manual")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "WEBFORGE_MANUAL_SMOKE", matches = "true")
@SpringBootTest
class WebForgeApplicationTests {

    @Test
    void contextLoads() {
    }

}
