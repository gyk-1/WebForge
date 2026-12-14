# Vue 任务的 RocketMQ 接入

提交接口写入 MySQL，RocketMQ 通知生成消费者，生成完成再通知构建消费者。聊天页通过 SSE 读取实时输出，构建成功后通过任务预览接口读取产物。

## 本地启动

在仓库根目录执行，需要 Docker Desktop 已启动。端口只绑定本机，配置用于本地开发。Java 客户端为 5.5.1；本地 Broker 使用固定摘要的 Apache 5.3.3 镜像，本轮集成测试验证这两个版本组合。

```powershell
docker compose -p web-forge-mq -f docker/rocketmq/compose.yml up -d
docker compose -p web-forge-mq -f docker/rocketmq/compose.yml exec -T broker sh mqadmin clusterList -n namesrv:9876
```

等待第二条命令能显示 `WebForgeLocal` 与 `127.0.0.1:10911` 后，创建两个主题。若尚未启动完成，稍后重新执行查询。

```powershell
docker compose -p web-forge-mq -f docker/rocketmq/compose.yml exec -T broker sh mqadmin updateTopic -n namesrv:9876 -b 127.0.0.1:10911 -t WebForgeVueGeneration -r 4 -w 4
docker compose -p web-forge-mq -f docker/rocketmq/compose.yml exec -T broker sh mqadmin updateTopic -n namesrv:9876 -b 127.0.0.1:10911 -t WebForgeVueBuild -r 4 -w 4
```

镜像使用 UID 3000 运行，初始化容器只给本 Compose 的三个命名卷设置权限。Broker 关闭自动创建主题，使用同步刷盘；单 Broker 仍不能提供主从高可用。`brokerIP1=127.0.0.1` 适用于宿主机运行 Java 服务。

新库依次执行 `sql/001_create_vue_generation_task.sql`、`sql/003_vue_task_dispatch.sql` 和 `sql/004_vue_build_recovery.sql`。已有任务库只补尚未执行的迁移。随后在 `application-local.yml` 合并以下配置。

```yaml
web-forge:
  vue-task:
    mq:
      enabled: true
      name-server: 127.0.0.1:9876
    timeout-sweep:
      enabled: true
```

两个开关默认均为 `false`。MQ 关闭时不创建客户端、补发定时任务或本轮新任务接口。MQ 开启但超时收尾关闭时，启动直接报错，避免遗留任务一直占用应用名额。使用 Java 21 启动原有后端，并沿用自己的可用模型配置及登录会话。

联调时在 `web-forge-frontend` 目录执行下面的命令，为应用所有者的 Vue 聊天页开启后台任务模式。

```powershell
$env:VITE_VUE_TASK_ENABLED = 'true'
npm run dev
```

浏览器关闭后，后台继续执行。重新打开页面时，先取进行中任务的输出快照。短暂断线时，浏览器携带上次事件序号，连接到共享同一 Redis 的任意实例即可补读。生成结束后，页面从已落库的聊天历史恢复完整回复。默认 `web-forge.vue-task.event-store=redis`。单实例调试可以显式设为 `memory`。

从进程内模式切换时，旧节点已经生成的临时片段仍保存在原进程。若演示要求在途任务也能完整回放，可先等这些生成任务结束，再统一切换写入和读取节点。已提交的聊天仍按原方式读取。

## 接口与消息

全局前缀为 `/api`，所有接口要求登录，用户 ID 从会话取得。

| 接口 | 用途 |
| --- | --- |
| `POST /api/vue-tasks` | 提交任务，返回字符串 taskId。 |
| `GET /api/vue-tasks/{taskId}` | 查询状态、错误与最近成功版本 ID。 |
| `GET /api/vue-tasks/{taskId}/events` | SSE 补读已保留的输出并接收后续片段，短断线通过事件 ID 补读。 |
| `GET /api/vue-tasks/latest?appId=42` | 查询应用最新任务；没有任务时 data 为空。 |
| `POST /api/vue-tasks/{taskId}/retry-build` | 将最新失败构建重新入队；已在构建排队或执行时返回 false。 |
| `GET /api/vue-tasks/{taskId}/preview/` | 打开已发布的预览及相对资源。 |

提交示例：

```json
{"appId":"42","requestId":"portfolio-001","prompt":"生成个人作品集","baseTaskId":null}
```

`requestId` 由客户端生成，网络重试沿用原值。同一 requestId 和相同内容返回原任务；同一 requestId 修改内容会被拒绝。提交和构建重试分别使用现有用户限流，每用户每分钟最多 5 次。

两个主题分别承载生成和构建通知，消息体都只有任务 ID：

```json
{"taskId":"13"}
```

Spring 管理原生生产者和两个消费者组的生命周期。消费者在 MQ 消费线程同步调用协调器，完成后才确认消息。每批消费一条消息。数据库通过条件更新决定执行资格，已领取的阶段会忽略重复通知。消费超时比对应任务的执行期限至少长一分钟。

单实例默认使用 8 个生成槽位和 4 个构建槽位，分别通过 `WEBFORGE_VUE_GENERATION_CONCURRENCY` 和 `WEBFORGE_VUE_BUILD_CONCURRENCY` 覆盖。Hikari 最大连接数为 32，最小空闲连接目标为 10，分别通过 `WEBFORGE_DB_POOL_MAX_SIZE` 和 `WEBFORGE_DB_POOL_MIN_IDLE` 覆盖。连接池由后端数据库操作共用，按部署环境的 MySQL 连接预算设置。配置在后端启动时加载。

## 失败后怎样恢复

1. 提交事务先完成，再尝试发送一次消息，发送预算默认 1 秒。任务已经入库后，即使发送失败，接口仍返回 taskId。
2. 每隔 5 秒按阶段查询可投递任务，每阶段默认最多 32 条，通过 ID 游标推进。HTTP 快速投递、消费者交接与定时补发共用数据库条件更新。拿到窗口后才发送，同阶段默认 15 秒后可再次尝试。任务进入构建队列或重新入队时清空窗口。
3. 生成已提交 `BUILD_QUEUED` 后若构建通知失败，生成消息请求重投。重投时跳过已完成的 AI，根据现有状态补发构建通知；构建排队扫描也能补上这一步。
4. 生成/编译业务失败由协调器写入失败状态后正常确认；数据库或通知异常返回 `RECONSUME_LATER`，默认最多重投 3 次，超过后进入 MQ 死信流程。排队任务仍可由数据库补发。
5. 构建执行超时后，如果任务持有本任务的共享源码版本且恢复次数未耗尽，扫描器会将其重新排队，由新节点领取并递增尝试号。默认每个任务自动接手一次。其余阶段超时和恢复耗尽的构建会进入失败状态。

沿用任务表的 `QUEUED` / `BUILD_QUEUED` 作为待通知依据，没有增加消息表。通知允许重复，状态以 MySQL 为准。默认期限：生成排队 120 秒、生成执行 300 秒、构建排队 120 秒、构建执行 480 秒。补发与超时收尾共用两个调度线程，网络发送不会独占唯一调度线程。

共享同一 MySQL 主库的实例共同执行准入和投递控制，所有实例应使用相同的 `max-outstanding` 配置。生成工作进程和所有 SSE 读取节点应连接同一 Redis 数据库，并统一使用 Redis 模式。多机器运行时，将 `WEBFORGE_VUE_ARTIFACT_ROOT` 指向各实例均可访问且支持原子重命名的共享卷路径，例如 `/mnt/webforge-artifacts`。先在所有节点挂载同一份文件，再开启此配置。生成与构建服务需要写权限，预览服务可以使用只读挂载。每台机器使用自己的 `web-forge.vue-task.workspace-root`。留空则沿用本机存储。验证步骤见[任务调度说明](../../docs/vue-task-reliability.md)。

## 用原生 JVM 验证消息恢复

在 Windows 的 PATH 中准备 JDK 21、MySQL 服务端及客户端、`redis-server`、Node 和 npm。Maven 使用仓库的 Wrapper。先在 `web-forge-frontend` 执行 `npm ci`，再回到仓库根目录运行完整集成套件。 [测试前置条件](../../docs/testing.md#windows-集成验证)

```powershell
pwsh -File verification/vue-task/verify.ps1 -WithRocketMq
```

脚本优先使用 `target/tooling/rocketmq-5.3.3/rocketmq-all-5.3.3-bin-release.zip`，缺少本地包时从 Apache 归档下载。两条路径都核对固定的 SHA-512 后才解压。如果已有自己校验过的 5.3.3 解压目录，可以用 `-RocketMqHome <目录>` 直接运行。[Apache 发行下载](https://rocketmq.apache.org/download/) · [5.3.3 校验文件](https://archive.apache.org/dist/rocketmq/5.3.3/rocketmq-all-5.3.3-bin-release.zip.sha512)

测试为本次运行选择端口、创建独立主题，并在临时目录启动 NameServer 和单个 Broker。若日志出现 `CODE: 14` 且指明 `disk is full`，可在运行脚本的 PowerShell 进程中把 `$env:TEMP` 和 `$env:TMP` 指向空间充足的目录，再运行同一命令。测试 Java 进程仅允许回环网络连接，故障演练通过本次创建的进程句柄停止 Broker，再使用原数据目录拉起。测试结束后关闭客户端并回收子进程。正常运行的 Docker 项目可继续使用自己的端口和存储。

Surefire 为 `VueTaskMqIntegrationTest` 单列结果，集成脚本会核对完整套件的报告。日志中的 `MQ_DRILL` 记录故障到观测到 READY 的耗时和业务调用次数，`BUILD_RECOVERY` 记录构建进程退出后两个尝试号和恢复次数。

## Compose 验证与停止

`VueTaskMqIntegrationTest` 使用真实 MySQL、RocketMQ 和 npm 验证 HTTP 到预览、重复消息、Broker 实际重投、构建通知丢失、Broker 停止恢复、构建重试、补发 SQL 和子进程退出后的接手。测试使用固定模型输出、测试登录身份，并在故障窗口注入进程退出和消息重试。真实 Vue/Vite 构建由构建集成测试覆盖。

集成测试默认跳过，需显式提供本地临时库 `VUE_TASK_TEST_MYSQL_URL`（库名必须为 `web_forge_vue_task_test_<十六进制>`）、`VUE_TASK_TEST_MYSQL_USER`、`VUE_TASK_TEST_MYSQL_PASSWORD`，及以下参数：

| 环境变量 | 值 |
| --- | --- |
| `VUE_MQ_TEST_NAMESERVER` | `127.0.0.1:9876` |
| `VUE_MQ_TEST_SUFFIX` | 本次生成的 12 位小写十六进制后缀 |
| `VUE_MQ_TEST_PROJECT` | 固定 `web-forge-vue-mq-test` |
| `VUE_MQ_TEST_COMPOSE_FILE` | 本仓库 `docker/rocketmq/compose.yml` 的绝对路径 |

用单独 Compose 项目 `web-forge-vue-mq-test` 启动 Broker，提前创建 `VueItGeneration_<后缀>` 和 `VueItBuild_<后缀>` 主题。测试会停止并重新启动该明确命名项目的 Broker，不要让开发服务共用它。开发与测试项目使用相同宿主机端口，运行测试前先停止开发项目。

设置上述环境变量后，使用下列命令单独验证 Compose 模式的 Broker 用例。

```powershell
.\mvnw.cmd -s .mvn/settings-ci.xml "-Dwebforge.build.directory=target/vue-task-compose-test" -B -Pvue-task-reliability "-Dtest=VueTaskMqIntegrationTest" test
```

测试结束后 Spring 客户端会关闭。由测试库创建者清理测试库，并仅对本次测试专用的 Compose 项目执行 `down --volumes` 清理测试卷。

普通开发停止时执行以下命令，命名卷中的消息和日志会保留：

```powershell
docker compose -p web-forge-mq -f docker/rocketmq/compose.yml down
```

参考：[Apache Docker 启动说明](https://rocketmq.apache.org/docs/quickStart/02quickstartWithDocker/)、[Push 消费确认方式](https://rocketmq.apache.org/docs/4.x/consumer/02push/)。
