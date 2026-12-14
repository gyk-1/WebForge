package com.gyk.webforge.service;

import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.model.vo.vuetask.VueTaskProgressVO;

import java.util.Optional;

/** Vue 生成任务的提交、领取和结果回写。 */
public interface VueGenerationTaskService {

    /**
     * 提交一条 Vue 生成任务。同一请求 ID 和内容重发时返回原任务。
     *
     * @param request 服务端校验身份并准备的提交参数
     * @return 入队成功或已受理的任务 ID
     */
    long submit(VueGenerationTaskSubmitRequest request);

    /**
     * 按 ID 领取仍在排队且未过期的任务。调用方拿到凭证后才可以开始生成。
     *
     * @param taskId 待领取的任务 ID
     * @param timeoutSeconds 本次生成允许执行的秒数
     * @return 已提交的执行凭证。任务不存在、已过期或已被领取时为空
     */
    Optional<VueGenerationTaskClaim> claimGeneration(long taskId, int timeoutSeconds);

    /**
     * 记录有源码变更的生成结果，将任务推进到构建队列。
     *
     * @param taskId 任务 ID
     * @param attemptNo 领取生成时获得的尝试号
     * @param sourceRef 已冻结的源码引用
     * @param buildQueueTimeoutSeconds 等待领取构建的秒数
     * @return 是否接受回写。返回 false 时，调用方结束本次处理
     */
    boolean completeGeneration(long taskId, long attemptNo, String sourceRef, int buildQueueTimeoutSeconds);

    /**
     * 记录本轮没有源码变更，结束任务并释放应用占用。
     *
     * @param taskId 任务 ID
     * @param attemptNo 领取生成时获得的尝试号
     * @return 是否接受回写。返回 false 时，调用方结束本次处理
     */
    boolean completeGenerationWithoutChanges(long taskId, long attemptNo);

    /**
     * 记录生成错误，结束任务并释放应用占用。
     *
     * @param taskId 任务 ID
     * @param attemptNo 领取生成时获得的尝试号
     * @param errorCode 生成失败的错误码
     * @param errorSummary 可供页面展示的失败摘要
     * @return 是否接受回写。返回 false 时，调用方结束本次处理
     */
    boolean failGeneration(long taskId, long attemptNo, String errorCode, String errorSummary);

    /**
     * 按 ID 领取仍在构建队列且未过期的任务，领取成功后才可以执行构建。
     *
     * @param taskId 待领取的任务 ID
     * @param timeoutSeconds 本次构建允许执行的秒数
     * @return 已提交的构建凭证，任务不存在、已过期或状态不符时为空
     */
    Optional<VueBuildTaskClaim> claimBuild(long taskId, int timeoutSeconds);

    /**
     * 保存已就绪的预览产物引用，将当前构建尝试标记为成功。
     *
     * @param taskId 任务 ID
     * @param attemptNo 领取构建时获得的尝试号
     * @param distRef 已保存并校验的预览产物引用
     * @return 是否接受回写，返回 false 时调用方结束本次处理
     */
    boolean completeBuild(long taskId, long attemptNo, String distRef);

    /**
     * 保存构建错误并释放应用占用，保留冻结源码以供后续重试。
     *
     * @param taskId 任务 ID
     * @param attemptNo 领取构建时获得的尝试号
     * @param errorCode 构建失败的错误码
     * @param errorSummary 可供页面展示的失败摘要
     * @return 是否接受回写，返回 false 时调用方结束本次处理
     */
    boolean failBuild(long taskId, long attemptNo, String errorCode, String errorSummary);

    /**
     * 将应用最新的构建失败任务重新入队，沿用该任务的冻结源码。
     *
     * @param taskId 要重试构建的任务 ID
     * @param userId 服务端从登录会话取得的用户 ID
     * @return 本次重新入队时为 true，任务已排队或正在构建时为 false
     */
    boolean retryBuild(long taskId, long userId);

    /**
     * 处理一批过期任务。共享源码构建在恢复预算内重新排队，其余过期任务进入失败状态。
     *
     * @param batchSize 本次最多处理的任务数，必须大于零
     * @return 实际重新排队或进入失败状态的任务数
     */
    int expireTasks(int batchSize);

    /**
     * 查询指定任务的进度及应用最近成功的版本，校验当前用户对应用的所有权。
     *
     * @param taskId 要查询的任务 ID
     * @param userId 服务端从登录会话取得的用户 ID
     * @return 指定任务的进度，任务或应用不存在时抛出业务异常
     */
    VueTaskProgressVO getTask(long taskId, long userId);

    /**
     * 查询应用最新任务的进度及最近成功的版本，用于刷新页面后恢复。
     *
     * @param appId 应用 ID
     * @param userId 服务端从登录会话取得的用户 ID
     * @return 最新任务的进度，应用存在且属于当前用户但尚无任务时为空
     */
    Optional<VueTaskProgressVO> getLatestTask(long appId, long userId);
}
