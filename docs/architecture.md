# WebForge 当前架构

WebForge 提供默认的流式生成和可选的 Vue 后台任务。两条路径共用用户、应用和聊天记录，任务调度与预览方式各有不同。

## 组成与依赖

后端是 Java 21、Spring Boot 3.5.4、Spring MVC 单 Maven 模块。`Flux` 和 SSE 是输出形态，
不代表全链路 WebFlux。前端独立使用 Vue、TypeScript、Vite 和 Ant Design Vue。

| 目录 | 职责 |
| --- | --- |
| `controller/`、`service/impl/` | HTTP、权限、应用、用户、聊天及任务业务 |
| `ai/` | AIService 工厂、执行会话、记忆、文件工具、输入护栏 |
| `core/` | 生成门面、流处理、解析、保存、生成/构建协调器 |
| `mapper/`、`resources/mapper/` | MyBatis-Flex、任务条件更新与锁协议 |
| `mq/`、`schedule/` | RocketMQ 通知、消费、补发及超时扫描 |
| `monitor/`、`ratelimit/` | Micrometer 指标、Redisson 限流 |
| `src/main/java/dev/langchain4j/` | 八个框架同包同名覆盖类，见 ADR-0003 |
| `benchmarks/vue/admission/` | Vue 任务重复提交的对照压测与报告 |

MySQL 保存用户、应用、聊天和 Vue 任务；Redis 保存会话、缓存、旧聊天记忆及 Vue 输出片段；
Caffeine 缓存 AIService 和旧构建状态。Vue 后台任务通过 RocketMQ 驱动。
截图使用 Selenium 并上传 COS。共享源码/产物使用可选共享文件系统，并非 COS 制品仓库。
未实现 RAG、向量检索或多 Agent 编排；Redis embedding 自动配置被应用排除。

## 原有生成链路

`AppController.chatToGenCode → AppServiceImpl → AiCodeGeneratorFacade → AIService`。

- 创建应用时由路由模型选择 HTML、MULTI_FILE 或 VUE_PROJECT，并保存类型。
- HTML / MULTI_FILE：模型文本流收集后正则解析，保存到 `tmp/code_output/<类型>_<appId>`。
- 旧 Vue：按应用使用文件工具，结束后由流处理器决定是否异步构建原目录。
- 旧构建状态在 VueProjectBuilder 的单 JVM Caffeine 中；旧部署仍可同步调用 npm。
- 旧下载、部署和静态预览按应用目录工作，不读取新任务的版本制品。
- 解析/保存异常目前有只记录日志的分支，不能以 SSE 完成推断落盘成功。

## Vue 后台任务链路

`VueTaskController → VueGenerationTaskService → MQ → VueGenerationCoordinator →
VueBuildCoordinator → READY → VueTaskPreviewController`。

```mermaid
flowchart TD
    Q["QUEUED"] --> G["GENERATING"]
    Q -->|排队超时| GF["GEN_FAILED"]
    G -->|失败或超时| GF
    G -->|无源码变化| N["NO_CHANGE"]
    G -->|冻结源码| BQ["BUILD_QUEUED"]
    BQ --> B["BUILDING"]
    BQ -->|排队超时| BF["BUILD_FAILED"]
    B -->|成功| R["READY"]
    B -->|失败或恢复预算耗尽| BF
    B -->|超时且满足恢复条件| BQ
    BF -->|手动重试构建| BQ
```

1. 短事务先锁应用、检查所有者，再锁全局准入行；重复 requestId 核对摘要后返回原任务。
2. 同应用只允许一个活跃任务；全局默认 128 个。唯一键为 `(app_id, request_id)`。
3. 数据库任务行保存排队意图；发布器条件预约 `next_dispatch_at`，然后在事务外发消息。
4. 消费者条件领取，递增 attemptNo 并设截止时间；消费者线程等待协调器完成再确认消息。
5. 生成工作区按应用、任务、尝试隔离。完成后比较源码摘要，必要时冻结；状态和聊天共同提交。
6. 构建从冻结源码复制到新目录，执行 npm，检查有效凭证，原子发布 dist 后提交 READY。
7. 预览验证当前用户所有权，只读取 READY 引用。历史成功版本可在后续失败时继续预览。

结果回写校验阶段、attemptNo、截止时间。数据库幂等不等于供应商调用或脚本副作用 exactly-once。
构建执行超时只有持本任务共享源码、且未耗尽恢复预算时才自动重排，默认一次；生成不会自动跨节点重放模型调用。

## 模型、记忆及输出

- LangChain4j 核心 1.1.0，部分集成依赖 1.1.0-beta7；不在本批升级。
- 四份 Prompt 位于 `src/main/resources/prompt/`，由 `@SystemMessage` 加载。
- AIService 按 appId 和类型缓存。新 Vue 会话带 taskId、attemptNo、invocationId、目录和 deadline。
- 历史按 baseTaskId 祖先链恢复，最大 128 层、历史资料约 65,536 字符；本轮目标单独保留。
- Vue 后台任务在 512 KiB 的会话消息序列化大小上限内保留完整的工具调用和结果，超过上限明确结束生成。旧 Vue 入口仍保留最近两轮工具正文。
- 五类工具为 writeFile/readFile/modifyFile/deleteFile/readDir。当前结果用中文文本识别，有契约漂移缺口。
- 工具循环最多 40 轮，并检测无变化期间重复读取。轮数限制不等于工具总次数、累计 Token 或金额预算。
- 自带流式模型实现默认连接 15 秒、读取 60 秒；配置工厂未暴露统一超时参数。Vue 生成默认 300 秒、构建默认 480 秒。
- 超时关闭会话可拒绝后续工具；没有底层 HTTP 取消句柄，不能宣称已终止供应商计费。

Redis 实时输出默认最多 2,048 批、128 KiB UTF-8 文本，TTL 30 分钟，最多八个租约连接。
按 Last-Event-ID 续读，窗口缺失时回快照；最终聊天和任务状态以 MySQL 为准。
SSE 断开不取消后台任务。没有用户取消接口或取消状态。

## 启用与部署条件

| 项目 | 当前条件 |
| --- | --- |
| 普通后端 | MySQL、Redis、模型配置、COS 配置；按实际使用准备 Chrome |
| Vue 任务 API | `web-forge.vue-task.mq.enabled=true` 且 `timeout-sweep.enabled=true` |
| 前端任务页面 | `VITE_VUE_TASK_ENABLED=true`，应用为 Vue 且当前用户为所有者 |
| 单机任务 | 本地 `tmp/vue_tasks`，不能声称具备跨机源码恢复 |
| 跨机任务 | 所有节点共享 MySQL、Redis、MQ，且挂载相同制品根目录 |
| 数据库 | 基础表后执行 SQL 001、003、004；002 仅按旧 LEGACY 升级条件处理 |

公共配置默认关闭 MQ 和超时扫描。Redis 的 Spring 客户端库号与 LangChain4j 旧记忆库号并不一致。
当前公开部署地址仍依赖外部静态服务配置，仓库没有完整生产部署自动化。
安全限制及待办见 [security.md](security.md)，测试入口见 [testing.md](testing.md)。
