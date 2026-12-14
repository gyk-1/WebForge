package com.gyk.webforge.ai;

import com.gyk.webforge.ai.model.HtmlCodeResult;
import com.gyk.webforge.ai.model.MultiFileCodeResult;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 这两条用例每次运行都会真实调用大模型并产生费用，默认不参与 mvn test 全量跑，
 * 需要时手工单独执行。
 */
@Disabled("真实调用大模型计费，只能手工执行")
@org.junit.jupiter.api.Tag("manual")
@SpringBootTest
class AiCodeGeneratorServiceTest {

    @Resource
    private AiCodeGeneratorService aiCodeGeneratorService;

    @Test
    void generateHtmlCode() {
        HtmlCodeResult result = aiCodeGeneratorService.generateHtmlCode("做个程序员鱼皮的博客，不超过 20 行");
        Assertions.assertNotNull(result);
    }

    @Test
    void generateMultiFileCode() {
        MultiFileCodeResult result = aiCodeGeneratorService.generateMultiFileCode("做个程序员鱼皮的留言板");
        Assertions.assertNotNull(result);
    }
}