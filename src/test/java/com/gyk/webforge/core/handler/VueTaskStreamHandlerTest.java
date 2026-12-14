package com.gyk.webforge.core.handler;

import cn.hutool.json.JSONUtil;
import com.gyk.webforge.constant.AppConstant;
import com.gyk.webforge.core.builder.VueProjectBuilder;
import com.gyk.webforge.model.dto.vuetask.VueTaskStreamResult;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.model.enums.ChatHistoryMessageTypeEnum;
import com.gyk.webforge.service.ChatHistoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证任务流只解析消息和返回摘要，旧入口仍单独完成入库与构建。 */
class VueTaskStreamHandlerTest {

    private final List<VueTaskStreamResult> summaries = new ArrayList<>();
    private final User user = User.builder().id(7L).build();
    private VueProjectBuilder builder;
    private ChatHistoryService history;
    private JsonMessageStreamHandler handler;
    private StreamHandlerExecutor executor;

    /** 注入真实处理器和执行器，只模拟旧入口的数据库及构建依赖。 */
    @BeforeEach
    void setUp() {
        builder = mock(VueProjectBuilder.class);
        history = mock(ChatHistoryService.class);
        handler = new JsonMessageStreamHandler();
        ReflectionTestUtils.setField(handler, "vueProjectBuilder", builder);
        executor = new StreamHandlerExecutor();
        ReflectionTestUtils.setField(executor, "jsonMessageStreamHandler", handler);
    }

    /** 正文用于实时展示，完成摘要只存路径及长度，新任务不触发旧入口副作用。 */
    @Test
    void taskEntryDisplaysWriteButOnlyReturnsCompactSummary() {
        String body = "<template>个人作品集正文</template>";
        List<String> display = executor.doExecuteForTask(Flux.just(text("开始生成"),
                tool("write-1", "writeFile", Map.of("relativeFilePath", "src/App.vue", "content", body),
                        "文件写入成功: src/App.vue"), text("生成结束")), summaries::add).collectList().block();
        assertNotNull(display);
        assertTrue(String.join("", display).contains(body));
        assertEquals(1, summaries.size());
        VueTaskStreamResult result = summaries.getFirst();
        assertTrue(result.aiResponse().contains("src/App.vue"));
        assertTrue(result.aiResponse().contains("开始生成"));
        assertFalse(result.aiResponse().contains(body));
        assertTrue(result.successfulMutationSeen());
        assertFalse(result.fakeToolNarration());
        verifyNoInteractions(builder, history);
    }

    /** 覆盖写入、局部修改和删除都按后端真实成功结果识别。 */
    @Test
    void recognizesSuccessfulOverwriteModificationAndDeletion() {
        List<String> events = List.of(
                tool("overwrite", "writeFile", Map.of("relativeFilePath", "App.vue", "content", "新正文"), "已覆盖已存在文件: App.vue"),
                tool("modify", "modifyFile", Map.of("relativeFilePath", "App.vue", "oldContent", "旧片段", "newContent", "新片段"), "文件修改成功: App.vue"),
                tool("delete", "deleteFile", Map.of("relativeFilePath", "old.vue"), "文件删除成功: old.vue"));
        for (String event : events) {
            String display = String.join("", handler.handleEvents(Flux.just(event), summaries::add).collectList().block());
            assertFalse(display.isBlank());
            assertTrue(summaries.getLast().successfulMutationSeen());
            assertFalse(summaries.getLast().aiResponse().contains("旧片段"));
            assertFalse(summaries.getLast().aiResponse().contains("新片段"));
        }
    }

    /** 修改请求失败、删除无操作和未知工具都不能被当成成功修改。 */
    @Test
    void failedAndUnknownToolsDoNotClaimSuccessfulMutation() {
        for (String[] failure : List.of(
                new String[]{"writeFile", "写入被拒绝: 禁止 .."},
                new String[]{"modifyFile", "修改失败: 找不到旧内容"},
                new String[]{"deleteFile", "警告：文件不存在，无需删除"},
                new String[]{"unknownTool", "文件写入成功: 模拟返回"})) {
            List<String> display = handler.handleEvents(Flux.just(tool("id", failure[0],
                    Map.of("relativeFilePath", "App.vue", "content", "不应展示成已写入的内容"), failure[1])),
                    summaries::add).collectList().block();
            assertTrue(String.join("", display).contains("[工具未成功]"));
            assertFalse(String.join("", display).contains("不应展示成已写入的内容"));
            assertFalse(summaries.getLast().successfulMutationSeen());
            assertFalse(summaries.getLast().fakeToolNarration());
        }
    }

    /** 正常读取的文件正文和目录清单不上屏、不入聊天摘要，也不标记修改。 */
    @Test
    void readOnlyToolResultsStayOutOfDisplayAndHistory() {
        List<String> display = handler.handleEvents(Flux.just(
                tool("read", "readFile", Map.of("relativeFilePath", "App.vue"), "已读取 App.vue:\n完整源码"),
                tool("dir", "readDir", Map.of("relativeDirPath", "src"), "项目目录结构:\n组件清单"),
                text("我已经看过代码")), summaries::add).collectList().block();
        assertEquals(List.of("我已经看过代码"), display);
        assertEquals("我已经看过代码", summaries.getFirst().aiResponse());
        assertFalse(summaries.getFirst().successfulMutationSeen());
    }

    /** 读取失败的原因可以展示，但不应标记源码发生修改。 */
    @Test
    void failedReadIsVisibleWithoutMutationFlag() {
        String display = String.join("", handler.handleEvents(Flux.just(tool("read", "readFile",
                Map.of("relativeFilePath", "missing.vue"), "读取被拒绝: 文件不存在")), summaries::add).collectList().block());
        assertTrue(display.contains("文件不存在"));
        assertFalse(summaries.getFirst().successfulMutationSeen());
    }

    /** 兼容旧目录结果，避免修复新前缀时破坏已有事件。 */
    @Test
    void legacyDirectorySuccessRemainsSilentWithoutMutationFlag() {
        List<String> display = handler.handleEvents(Flux.just(tool("directory", "readDir",
                Map.of("relativeDirPath", "src"), "项目目录结构:\nsrc/App.vue\n")), summaries::add)
                .collectList().block();
        assertNotNull(display);
        assertTrue(display.isEmpty());
        assertEquals("", summaries.getFirst().aiResponse());
        assertFalse(summaries.getFirst().successfulMutationSeen());
    }

    /** 无成功操作却在 AI 原话中伪造工具叙事时，完成摘要和展示流都带校验说明。 */
    @Test
    void fakeNarrationAddsWarningEvenAfterFailedMutation() {
        List<String> display = handler.handleEvents(Flux.just(
                tool("write", "writeFile", Map.of("relativeFilePath", "App.vue", "content", "代码"), "写入被拒绝: 路径非法"),
                text("[工具调用] 修改完成 <result>成功</result>")), summaries::add).collectList().block();
        assertTrue(summaries.getFirst().fakeToolNarration());
        assertFalse(summaries.getFirst().successfulMutationSeen());
        assertTrue(summaries.getFirst().aiResponse().contains("[系统校验]"));
        assertTrue(display.getLast().contains("系统校验"));
    }

    /** 重复分片和重复执行结果都只展示一次，独立订阅不会继承上一订阅的去重状态。 */
    @Test
    void deduplicationAndCollectionAreScopedToEachSubscription() {
        String selection = JSONUtil.toJsonStr(Map.of("type", "tool_request", "id", "one", "name", "writeFile"));
        String execution = tool("one", "writeFile", Map.of("relativeFilePath", "App.vue", "content", "正文"), "文件写入成功: App.vue");
        Flux<String> stream = handler.handleEvents(Flux.just(selection, selection, execution, execution), summaries::add);
        List<String> first = stream.collectList().block();
        List<String> second = stream.collectList().block();
        assertEquals(2, first.size());
        assertEquals(first, second);
        assertEquals(2, summaries.size());
        assertEquals(summaries.getFirst(), summaries.getLast());
        assertEquals(1, summaries.getFirst().aiResponse().split("写入文件", -1).length - 1);
    }

    /** 上游报错时不发正常完成摘要，错误由协调器从流上接收。 */
    @Test
    void upstreamErrorDoesNotPublishSuccessfulSummary() {
        IllegalStateException error = new IllegalStateException("模型中断");
        IllegalStateException actual = assertThrows(IllegalStateException.class, () -> handler.handleEvents(
                Flux.concat(Flux.just(text("正在生成")), Flux.error(error)), summaries::add).blockLast());
        assertSame(error, actual);
        assertTrue(summaries.isEmpty());
        verifyNoInteractions(builder, history);
    }

    /** 摘要接收方失败时向下游报错，不将失败的业务收尾伪装成完成。 */
    @Test
    void completionCallbackErrorPropagates() {
        assertThrows(IllegalStateException.class, () -> handler.handleEvents(Flux.just(text("完成")), result -> {
            throw new IllegalStateException("收尾失败");
        }).blockLast());
        verifyNoInteractions(builder, history);
    }

    /** 旧入口仍保存一次聊天，并且只对成功的修改启动原目录构建。 */
    @Test
    void legacyEntryPersistsAndBuildsOnce() {
        String event = tool("write", "writeFile", Map.of("relativeFilePath", "App.vue", "content", "独有正文"), "文件写入成功: App.vue");
        executor.doExecute(Flux.just(event, event), history, 42L, user,
                com.gyk.webforge.model.enums.CodeGenTypeEnum.VUE_PROJECT).blockLast();
        verify(history).addChatMessage(eq(42L), argThat(summary -> summary.contains("App.vue") && !summary.contains("独有正文")),
                eq(ChatHistoryMessageTypeEnum.AI.getValue()), eq(7L));
        verify(builder).buildProjectAsync(AppConstant.vueProjectDir(42L));
        verifyNoMoreInteractions(history, builder);
    }

    /** 旧入口中的失败工具和纯文本对话仍保存聊天，但不触发构建。 */
    @Test
    void legacyFailureAndTextOnlyConversationDoNotBuild() {
        handler.handle(Flux.just(tool("write", "writeFile", Map.of("relativeFilePath", "App.vue"),
                "写入被拒绝: 路径非法")), history, 42L, user).blockLast();
        handler.handle(Flux.just(text("这里只解释代码")), history, 42L, user).blockLast();
        verify(history, times(2)).addChatMessage(eq(42L), anyString(), eq("ai"), eq(7L));
        verifyNoInteractions(builder);
    }

    /** 旧入口继续保存错误消息，源流报错时不触发构建。 */
    @Test
    void legacyErrorIsPersistedAndPropagated() {
        assertThrows(IllegalStateException.class, () -> handler.handle(
                Flux.error(new IllegalStateException("模型中断")), history, 42L, user).blockLast());
        verify(history).addChatMessage(42L, "AI回复失败: 模型中断", "ai", 7L);
        verifyNoInteractions(builder);
    }

    /** 构造与生成门面相同的文本事件。 */
    private String text(String content) {
        return JSONUtil.toJsonStr(Map.of("type", "ai_response", "data", content));
    }

    /** 构造带真实结果字段的工具执行事件，使用 ID 测试去重。 */
    private String tool(String id, String name, Map<String, Object> arguments, String result) {
        return JSONUtil.toJsonStr(Map.of("type", "tool_executed", "id", id, "name", name,
                "arguments", JSONUtil.toJsonStr(arguments), "result", result));
    }
}
