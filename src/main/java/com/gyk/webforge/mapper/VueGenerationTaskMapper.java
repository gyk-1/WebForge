package com.gyk.webforge.mapper;

import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueExpiredTask;
import com.gyk.webforge.model.entity.App;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface VueGenerationTaskMapper extends BaseMapper<VueGenerationTask> {

    /** 普通读取未删除应用的归属和类型，供进度查询校验权限。 */
    App selectAppById(@Param("appId") long appId);

    App lockAppById(@Param("appId") long appId);

    Integer lockAdmission();

    Long findConfirmedReplay(@Param("appId") long appId, @Param("userId") long userId,
                             @Param("requestId") String requestId, @Param("requestHash") String requestHash,
                             @Param("codeGenType") String codeGenType);

    VueGenerationTaskStatus selectDispatchStage(@Param("taskId") long taskId);

    int reserveDispatch(@Param("taskId") long taskId, @Param("status") VueGenerationTaskStatus status,
                        @Param("intervalSeconds") int intervalSeconds);

    LocalDateTime selectQueueDeadline(@Param("timeoutSeconds") int timeoutSeconds);

    int claimGeneration(@Param("taskId") long taskId, @Param("timeoutSeconds") int timeoutSeconds);

    int finishGeneration(@Param("taskId") long taskId, @Param("attemptNo") long attemptNo,
                         @Param("nextStatus") VueGenerationTaskStatus nextStatus, @Param("sourceRef") String sourceRef,
                         @Param("buildQueueTimeoutSeconds") Integer buildQueueTimeoutSeconds,
                         @Param("errorCode") String errorCode, @Param("errorSummary") String errorSummary);

    /** 领取未过期的待构建任务，只有影响一行时取得本次构建资格。 */
    int claimBuild(@Param("taskId") long taskId, @Param("timeoutSeconds") int timeoutSeconds);

    VueBuildTaskClaim selectLiveBuildClaim(@Param("taskId") long taskId);

    /** 接受当前未超时构建尝试的结果，冻结源码引用保持可用。 */
    int finishBuild(@Param("taskId") long taskId, @Param("attemptNo") long attemptNo,
                    @Param("nextStatus") VueGenerationTaskStatus nextStatus, @Param("distRef") String distRef,
                    @Param("errorCode") String errorCode, @Param("errorSummary") String errorSummary);

    /** 将同一次构建失败重新入队，下一次领取时再递增尝试号。 */
    int retryBuild(@Param("taskId") long taskId, @Param("attemptNo") long attemptNo,
                   @Param("timeoutSeconds") int timeoutSeconds);

    List<VueExpiredTask> selectExpiredTasks(@Param("batchSize") int batchSize);

    int requeueExpiredBuilds(@Param("tasks") List<VueExpiredTask> tasks, @Param("limit") int limit,
                            @Param("queueSeconds") int queueSeconds);

    int expireTasks(@Param("tasks") List<VueExpiredTask> tasks);

    /** 按阶段和 ID 游标分批读取未过期排队任务，仅用于补发 MQ，不直接执行任务。 */
    List<Long> selectQueuedTaskIds(@Param("status") VueGenerationTaskStatus status,
                                  @Param("afterId") long afterId, @Param("batchSize") int batchSize);
}
