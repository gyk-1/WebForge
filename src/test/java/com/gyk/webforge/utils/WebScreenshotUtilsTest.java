package com.gyk.webforge.utils;

import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

@Slf4j
@org.junit.jupiter.api.Tag("manual")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "WEBFORGE_SCREENSHOT_URL", matches = "http://127\\.0\\.0\\.1:[0-9]+/.*")
public class WebScreenshotUtilsTest {

    @Test
    void saveWebPageScreenshot() {
        String testUrl = System.getenv("WEBFORGE_SCREENSHOT_URL");
        String webPageScreenshot = WebScreenshotUtils.saveWebPageScreenshot(testUrl);
        Assertions.assertNotNull(webPageScreenshot);
    }
}
