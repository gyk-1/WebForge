package com.gyk.webforge.controller;

import com.gyk.webforge.config.JsonConfig;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.GlobalExceptionHandler;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.model.vo.vuetask.VueTaskProgressVO;
import com.gyk.webforge.mq.VueTaskMessagePublisher;
import com.gyk.webforge.service.UserService;
import com.gyk.webforge.service.VueGenerationTaskService;
import com.gyk.webforge.service.VueTaskEventService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class VueTaskControllerTest {
    private UserService users;
    private VueGenerationTaskService tasks;
    private VueTaskMessagePublisher publisher;
    private VueTaskEventService events;
    private MockMvc mvc;

    /** 使用项目 JSON 配置，保证大整数任务 ID 返回字符串。 */
    @BeforeEach
    void setUp() {
        users = mock(UserService.class);
        tasks = mock(VueGenerationTaskService.class);
        publisher = mock(VueTaskMessagePublisher.class);
        events = mock(VueTaskEventService.class);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(7L).build());
        var json = new JsonConfig().jacksonObjectMapper(Jackson2ObjectMapperBuilder.json());
        mvc = MockMvcBuilders.standaloneSetup(new VueTaskController(users, tasks, publisher, events))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json)).build();
    }

    /** 使用登录用户身份，不能通过请求中的 userId 覆盖；发送失败也返回已提交 ID。 */
    @Test
    void submissionUsesAuthenticatedUserAndReturnsAcceptedIdWhenSendFails() throws Exception {
        when(tasks.submit(any())).thenReturn(9007199254740993L);
        when(publisher.tryPublishQueuedTask(anyLong())).thenReturn(false);
        mvc.perform(post("/vue-tasks").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appId\":\"42\",\"requestId\":\"req-1\",\"prompt\":\"作品集\",\"userId\":99}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").value("9007199254740993"));
        var order = inOrder(tasks, publisher);
        order.verify(tasks).submit(new VueGenerationTaskSubmitRequest(42, 7, "req-1", "作品集", null));
        order.verify(publisher).tryPublishQueuedTask(9007199254740993L);
    }

    /** 受理失败不发送消息，项目统一业务错误结构保持不变。 */
    @Test
    void failedAdmissionDoesNotPublishMessage() throws Exception {
        when(tasks.submit(any())).thenThrow(new BusinessException(ErrorCode.NO_AUTH_ERROR));
        mvc.perform(post("/vue-tasks").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appId\":42,\"requestId\":\"req-1\",\"prompt\":\"作品集\"}"))
                .andExpect(jsonPath("$.code").value(ErrorCode.NO_AUTH_ERROR.getCode()));
        verifyNoInteractions(publisher);
    }

    /** 最新任务路径不会被解释为 taskId，尚无任务时返回空数据。 */
    @Test
    void latestQueryHandlesEmptyApplicationHistory() throws Exception {
        when(tasks.getLatestTask(42, 7)).thenReturn(Optional.empty());
        mvc.perform(get("/vue-tasks/latest").param("appId", "42"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        verify(tasks).getLatestTask(42, 7);
        verify(tasks, never()).getTask(anyLong(), anyLong());
    }

    /** 查询使用登录身份交给任务服务核验归属，不允许从参数选择其他用户。 */
    @Test
    void taskQueryUsesCurrentUser() throws Exception {
        mvc.perform(get("/vue-tasks/13")).andExpect(status().isOk());
        verify(tasks).getTask(13, 7);
    }

    /** 登录用户经任务归属校验后按上次收到的序号订阅，HTTP 响应保留 SSE 事件名和 ID。 */
    @Test
    void subscriptionForwardsLastEventIdAndEmitsSse() throws Exception {
        when(tasks.getTask(13, 7)).thenReturn(new VueTaskProgressVO(13L, 42L, "作品集",
                VueGenerationTaskStatus.GENERATING, 1L, null, null, null, null, null, null));
        when(events.subscribe(13, 2)).thenReturn(Flux.just(new VueTaskEventService.Event("chunk", 3, "新片段", false)));
        var response = mvc.perform(get("/vue-tasks/13/events").accept(MediaType.TEXT_EVENT_STREAM)
                        .header("Last-Event-ID", "2"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(response)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("event:chunk")))
                .andExpect(content().string(containsString("id:3")));
        verifyNoInteractions(publisher);
    }

    /** 其他应用的任务输出不能订阅，已结束的生成直接告知页面读取聊天历史。 */
    @Test
    void onlyOwnedActiveGenerationSubscribesToOutput() throws Exception {
        when(tasks.getTask(13, 7)).thenThrow(new BusinessException(ErrorCode.NO_AUTH_ERROR));
        mvc.perform(get("/vue-tasks/13/events").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("event: business-error")));
        when(tasks.getTask(14, 7)).thenReturn(new VueTaskProgressVO(14L, 42L, "作品集",
                VueGenerationTaskStatus.BUILDING, 2L, null, null, null, null, null, null));
        var response = mvc.perform(get("/vue-tasks/14/events").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(response)).andExpect(content().string(containsString("event:done")));
        verifyNoInteractions(events, publisher);
    }

    /** 重试提交事务结束后再发通知，重复点击处理中的任务仍可补发当前阶段通知。 */
    @Test
    void retryDispatchesOnlyAfterServiceReturns() throws Exception {
        when(tasks.retryBuild(13, 7)).thenReturn(false);
        mvc.perform(post("/vue-tasks/13/retry-build"))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data").value(false));
        var order = inOrder(tasks, publisher);
        order.verify(tasks).retryBuild(13, 7);
        order.verify(publisher).tryPublishQueuedTask(13);
    }

    /** 未登录时不进入任务服务，也不发送消息。 */
    @Test
    void anonymousRequestCannotSubmitOrQuery() throws Exception {
        when(users.getLoginUser(any())).thenThrow(new BusinessException(ErrorCode.NOT_LOGIN_ERROR));
        mvc.perform(get("/vue-tasks/13")).andExpect(jsonPath("$.code").value(ErrorCode.NOT_LOGIN_ERROR.getCode()));
        verifyNoInteractions(tasks, publisher);
    }
}
