package com.gyk.webforge.controller;

import com.gyk.webforge.common.BaseResponse;
import com.gyk.webforge.common.ResultUtils;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.model.dto.vuetask.VueTaskSubmitRequest;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.model.vo.vuetask.VueTaskProgressVO;
import com.gyk.webforge.mq.VueTaskMessagePublisher;
import com.gyk.webforge.ratelimit.annotation.RateLimit;
import com.gyk.webforge.ratelimit.enums.RateLimitType;
import com.gyk.webforge.service.UserService;
import com.gyk.webforge.service.VueGenerationTaskService;
import com.gyk.webforge.service.VueTaskEventService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.Map;

/** MQ 开启后开放任务接口，HTTP 请求只做受理、查询或重新入队。 */
@RestController
@RequestMapping("/vue-tasks")
@ConditionalOnProperty(prefix = "web-forge.vue-task.mq", name = "enabled", havingValue = "true")
public class VueTaskController {
    private final UserService userService;
    private final VueGenerationTaskService taskService;
    private final VueTaskMessagePublisher publisher;
    private final VueTaskEventService taskEvents;

    /** 注入现有登录和任务服务，消息发送作为数据库提交后的快速通知。 */
    public VueTaskController(UserService userService, VueGenerationTaskService taskService,
                               VueTaskMessagePublisher publisher, VueTaskEventService taskEvents) {
        this.userService = userService;
        this.taskService = taskService;
        this.publisher = publisher;
        this.taskEvents = taskEvents;
    }

    /** 校验身份后提交，任务已提交但 MQ 不可用时仍返回 taskId，交由后台补发。 */
    @PostMapping
    @RateLimit(key = "vue-task-submit", limitType = RateLimitType.USER, rate = 5, rateInterval = 60,
            message = "Vue 任务提交过于频繁，请稍后再试")
    public BaseResponse<Long> submit(@RequestBody VueTaskSubmitRequest body, HttpServletRequest request) {
        User user = userService.getLoginUser(request);
        long id = taskService.submit(new VueGenerationTaskSubmitRequest(body.appId(), user.getId(),
                body.requestId(), body.prompt(), body.baseTaskId()));
        publisher.tryPublishQueuedTask(id);
        return ResultUtils.success(id);
    }

    /** 查询指定任务，任务服务核验当前用户对应用的归属。 */
    @GetMapping("/{taskId}")
    public BaseResponse<VueTaskProgressVO> get(@PathVariable long taskId, HttpServletRequest request) {
        User user = userService.getLoginUser(request);
        return ResultUtils.success(taskService.getTask(taskId, user.getId()));
    }

    /** 尚无任务时返回空 data，便于页面区分未开始生成和查询失败。 */
    @GetMapping("/latest")
    public BaseResponse<VueTaskProgressVO> latest(@RequestParam long appId, HttpServletRequest request) {
        User user = userService.getLoginUser(request);
        return ResultUtils.success(taskService.getLatestTask(appId, user.getId()).orElse(null));
    }

    /** 校验任务归属后补发已有输出并订阅增量，结束的任务由页面读取聊天历史。 */
    @GetMapping(value = "/{taskId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> events(@PathVariable long taskId,
                                                @RequestHeader(value = "Last-Event-ID", defaultValue = "0") long lastSequence,
                                                HttpServletRequest request, HttpServletResponse response) {
        User user = userService.getLoginUser(request);
        var status = taskService.getTask(taskId, user.getId()).status();
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        if (status != VueGenerationTaskStatus.QUEUED && status != VueGenerationTaskStatus.GENERATING) {
            return Flux.just(ServerSentEvent.builder(Map.<String, Object>of()).event("done").build());
        }
        return taskEvents.subscribe(taskId, lastSequence).map(event -> {
            if ("done".equals(event.type())) {
                return ServerSentEvent.builder(Map.<String, Object>of()).event("done").build();
            }
            Map<String, Object> data = Map.of("text", event.text(), "truncated", event.truncated());
            return ServerSentEvent.builder(data).event(event.type()).id(Long.toString(event.sequence())).build();
        });
    }

    /** 将最新失败构建重新入队，重复点击处理中的任务不会创建新的业务尝试。 */
    @PostMapping("/{taskId}/retry-build")
    @RateLimit(key = "vue-task-retry", limitType = RateLimitType.USER, rate = 5, rateInterval = 60,
            message = "构建重试过于频繁，请稍后再试")
    public BaseResponse<Boolean> retryBuild(@PathVariable long taskId, HttpServletRequest request) {
        User user = userService.getLoginUser(request);
        boolean accepted = taskService.retryBuild(taskId, user.getId());
        publisher.tryPublishQueuedTask(taskId);
        return ResultUtils.success(accepted);
    }
}
