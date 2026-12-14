package com.gyk.webforge.ai;

import com.gyk.webforge.ai.memory.VueTaskHistoryLoader;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.mapper.AppMapper;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.entity.App;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class VueTaskHistoryLoaderTest {

    private final Map<Long, VueGenerationTask> tasks = new HashMap<>();
    private App app;
    private VueTaskHistoryLoader loader;

    /** 用可控的版本链模拟需求来源，不连接数据库或模型。 */
    @BeforeEach
    void setUp() {
        AppMapper appMapper = mock(AppMapper.class);
        app = App.builder().id(42L).userId(7L).codeGenType("vue_project").initPrompt("个人作品集，禁止外部 CDN").build();
        when(appMapper.selectOneById(42L)).thenReturn(app);
        VueGenerationTaskMapper mapper = mock(VueGenerationTaskMapper.class);
        when(mapper.selectOneById(any())).thenAnswer(invocation -> tasks.get(invocation.getArgument(0)));
        loader = new VueTaskHistoryLoader(appMapper, mapper);
    }

    /** 仅加载所选版本祖先，保留早期要求，避免混入更新分支和失败任务。 */
    @Test
    void loadsSelectedAncestorsInOrderWithoutUnrelatedTasks() {
        task(10, "深色主题", null);
        task(11, "作品区两列", 10L).setStatus(VueGenerationTaskStatus.BUILD_FAILED);
        task(12, "其他分支电商站", 10L);
        task(13, "失败任务修改", 11L).setStatus(VueGenerationTaskStatus.GEN_FAILED);
        VueGenerationTask current = task(14, "本次改成三列", 11L);
        String history = loader.load(current).toString();
        assertTrue(history.contains("禁止外部 CDN"));
        assertTrue(history.indexOf("深色主题") < history.indexOf("作品区两列"));
        assertFalse(history.contains("其他分支电商站"));
        assertFalse(history.contains("失败任务修改"));
        assertFalse(history.contains("本次改成三列"), "本轮指令由 SDK 单独加入，历史不重复添加");
    }

    /** 从空目录开始时不继承其他任务的要求。 */
    @Test
    void emptyBaseOnlyLoadsApplicationRequirements() {
        task(10, "旧任务内容", null);
        String history = loader.load(task(11, "本次指令", null)).toString();
        assertTrue(history.contains("个人作品集"));
        assertTrue(history.contains("空项目"));
        assertFalse(history.contains("旧任务内容"));
    }

    /** 跨应用、失败或不存在的版本、循环链都明确拒绝，不退化成空白记忆继续执行。 */
    @Test
    void rejectsInvalidVersionChains() {
        VueGenerationTask current = task(14, "本次指令", 11L);
        assertThrows(BusinessException.class, () -> loader.load(current));
        VueGenerationTask base = task(11, "基准要求", null);
        base.setAppId(43L);
        assertThrows(BusinessException.class, () -> loader.load(current));
        base.setAppId(42L);
        base.setStatus(VueGenerationTaskStatus.GEN_FAILED);
        assertThrows(BusinessException.class, () -> loader.load(current));
        base.setStatus(VueGenerationTaskStatus.READY);
        base.setBaseKind(VueGenerationTaskBaseKind.TASK);
        base.setBaseTaskId(14L);
        assertThrows(BusinessException.class, () -> loader.load(current));
    }

    /** 历史过长或应用归属变化时明确失败，避免悄悄省略需求或泄漏其他用户内容。 */
    @Test
    void rejectsOversizedHistoryAndInvalidOwner() {
        VueGenerationTask base = task(10, "要求".repeat(40_000), null);
        VueGenerationTask current = task(11, "本次指令", 10L);
        assertTrue(assertThrows(BusinessException.class, () -> loader.load(current)).getMessage().contains("过长"));
        base.setPrompt("正常要求");
        app.setUserId(8L);
        assertThrows(BusinessException.class, () -> loader.load(current));
    }

    /** 任务链过长时停止读取，避免错误数据导致无界查询。 */
    @Test
    void boundsAncestorTraversal() {
        task(1, "最初需求", null);
        for (long id = 2; id <= 130; id++) {
            task(id, "修改 " + id, id - 1);
        }
        assertTrue(assertThrows(BusinessException.class, () -> loader.load(tasks.get(130L)))
                .getMessage().contains("过长"));
    }

    /** 创建可作为历史来源的冻结源码任务。 */
    private VueGenerationTask task(long id, String prompt, Long baseId) {
        VueGenerationTask task = VueGenerationTask.builder().id(id).appId(42L).userId(7L).prompt(prompt)
                .baseKind(baseId == null ? VueGenerationTaskBaseKind.EMPTY : VueGenerationTaskBaseKind.TASK)
                .baseTaskId(baseId).status(VueGenerationTaskStatus.READY).sourceRef("source/" + id).build();
        tasks.put(id, task);
        return task;
    }
}
