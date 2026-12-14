# WebForge · AI 网页生成平台

用自然语言描述一个网站，边看预览边修改。WebForge 可以生成单页 HTML、多文件静态站点或 Vue 3 工程。需要长时间构建的 Vue 项目可以交给后台处理，关闭页面后再回来查看进度。

[本地启动](#本地启动) · [Vue 后台任务](#vue-后台任务) · [开发验证](#开发验证) · [架构详解](docs/architecture.md) · [部署与安全](docs/deployment.md) · [参与贡献](CONTRIBUTING.md)

![WebForge 对话与预览界面，左侧修改城市漫步活动列表，右侧展示日期和报名状态](docs/images/webforge-preview.png)

*对话页实拍。截图使用本地示例对话和静态活动页，展示两轮修改后的界面布局。*

## 从一句需求开始

> 做一个城市漫步活动页。用深绿和米白配色，展示本月路线、活动日期和报名入口。

注册并登录后，把需求贴到首页。创建应用时，路由模型会选择生成类型。进入对话页后，可以继续输入「把近期活动改成按日期排列的列表，标出能报名的场次」，再在右侧查看结果。

| 使用方式 | 适用场景 | 页面能力 |
| --- | --- | --- |
| 默认流式生成 | HTML、多文件静态站点、Vue 项目 | 对话修改、实时输出、预览、源码下载和可视化编辑。部署入口需要另配静态服务 |
| Vue 后台任务（可选） | 由应用所有者操作的 Vue 项目 | 排队生成、断线续读、刷新恢复、失败构建重试、按版本预览 |

想先了解实现，可以直接运行[开发验证](#开发验证)，无需模型密钥和外部数据库。

## 架构与实现

后端使用 Java 21、Spring Boot 3.5.4 和 Spring MVC，前端使用 Vue 3、TypeScript、Vite 和 Ant Design Vue。LangChain4j 负责模型调用和文件工具，MySQL 保存业务数据，Redis 保存会话和近期输出。下图展示启用后台任务后的 Vue 生成过程。生成和构建协调器均在同一个 Spring Boot 应用中运行。

```mermaid
flowchart LR
    UI["Vue 对话页"] -->|提交需求| API["Spring MVC"]
    API -->|短事务写入任务| DB[("MySQL")]
    DB -->|扫描待投递任务| Pub["消息发布器"]
    Pub -->|RocketMQ| Gen["生成协调器"]
    Gen <-->|工具调用| AI["模型与文件工具"]
    Gen -->|登记构建任务| DB
    Gen -->|冻结源码| Source["源码版本"]
    Gen -->|追加输出| Cache[("Redis")]
    Cache -->|快照与增量| API
    API -->|SSE| UI
    Pub -->|RocketMQ| Build["构建协调器"]
    Source -->|复制到独立目录| Build
    Build -->|运行 Vite| Files["版本产物"]
    Build -->|提交 READY| DB
    UI -->|请求预览| Preview["预览接口"]
    Preview -->|检查所有权与状态| DB
    Preview -->|读取已发布版本| Files
```

| 遇到的问题 | 处理方式 | 阅读源码 |
| --- | --- | --- |
| 提交后网络超时，用户又点了一次 | 同一应用按请求 ID 和内容摘要查重。新任务与构建重试共用事务内的容量检查 | [任务服务](src/main/java/com/gyk/webforge/service/impl/VueGenerationTaskServiceImpl.java) |
| 任务已入库，进程却在发送 MQ 消息前退出 | 发布器预约投递时间，窗口到期后可补发。消费者按阶段、尝试号和截止时间更新状态 | [消息发布器](src/main/java/com/gyk/webforge/mq/VueTaskMessagePublisher.java) · [条件更新 SQL](src/main/resources/mapper/VueGenerationTaskMapper.xml) |
| 生成中断网或刷新 | Redis 保留近期输出，SSE 通过 `Last-Event-ID` 补读。超出保留窗口时返回快照，最终记录从 MySQL 恢复 | [输出服务](src/main/java/com/gyk/webforge/service/RedisVueTaskEventService.java) · [前端恢复测试](web-forge-frontend/scripts/test-vue-task-recovery.mjs) |
| 新版本构建失败 | 每次尝试使用独立目录，可复用冻结源码重试。预览仍能读取上一个成功版本 | [构建协调器](src/main/java/com/gyk/webforge/core/coordinator/VueBuildCoordinator.java) · [预览接口](src/main/java/com/gyk/webforge/controller/VueTaskPreviewController.java) |

进一步了解 [任务状态机](docs/architecture.md#vue-后台任务链路)、[故障恢复与监控](docs/vue-task-reliability.md)、[幂等重放压测](benchmarks/vue/admission/README.md)和 [LangChain4j 覆盖补丁](docs/adr/0003-langchain4j-overrides.md)。

## 本地启动

> [!IMPORTANT]
> 当前适合本机开发和可信用户演示。Vue 构建会在宿主机执行生成项目的 npm 脚本，预览页面与主站的隔离仍需加强。创建应用和生成网页会向配置的模型服务发送内容，可能产生费用。[公网部署前的检查项](docs/deployment.md#公网上线门槛)

### 1. 准备环境

| 依赖 | 配置 |
| --- | --- |
| JDK 21 | `JAVA_HOME` 指向 JDK 21，仓库自带 Maven Wrapper |
| Node.js 与 npm | 推荐使用 CI 同款 Node 24.22.3。支持范围见 [package.json](web-forge-frontend/package.json) |
| MySQL 与 Redis | 集成 CI 使用 MySQL 8.4。示例配置连接本机 3306 和 6379 端口，Redis 使用库 1 和库 0 |
| OpenAI 兼容模型服务 | 配置端点、密钥和可用模型名。生成 Vue 项目需要流式工具调用支持 |
| 腾讯云 COS | 后端启动时初始化 COS 客户端。旧式发布的封面截图还需 Chrome 和兼容驱动 |

### 2. 初始化数据库与配置

从仓库根目录执行。以下 SQL 用于**全新开发库**，会创建 `web_forge` 及用户、应用、聊天记录三张表。已有库请先查看[迁移说明](docs/deployment.md#数据库迁移)。

```powershell
node scripts/check-toolchain.mjs
cmd.exe /d /c "mysql --default-character-set=utf8mb4 -u root -p < sql/create_table.sql"
if (-not (Test-Path config/application-local.yml)) {
  Copy-Item config/application-local.example.yml config/application-local.yml
}
```

Linux 或 macOS 使用以下命令。

```sh
node scripts/check-toolchain.mjs
mysql --default-character-set=utf8mb4 -u root -p < sql/create_table.sql
cp -n config/application-local.example.yml config/application-local.yml
```

按[配置示例](config/application-local.example.yml)在启动后端的环境中设置以下变量。

| 服务 | 环境变量 |
| --- | --- |
| MySQL | `WEBFORGE_DB_URL`、`WEBFORGE_DB_USER`、`WEBFORGE_DB_PASSWORD` |
| Redis | `WEBFORGE_REDIS_HOST`、`WEBFORGE_REDIS_PORT`、`WEBFORGE_REDIS_PASSWORD` |
| 模型 | `WEBFORGE_MODEL_BASE_URL`、`WEBFORGE_MODEL_API_KEY`、`WEBFORGE_MODEL_NAME` |
| COS | `WEBFORGE_COS_HOST`、`WEBFORGE_COS_REGION`、`WEBFORGE_COS_BUCKET`、`WEBFORGE_COS_SECRET_ID`、`WEBFORGE_COS_SECRET_KEY` |

示例模型名为 `deepseek-flash`，默认 `reasoning-effort` 为 `none`。可以通过 `WEBFORGE_ROUTING_MODEL_NAME` 和 `WEBFORGE_VUE_MODEL_NAME` 分别指定路由和 Vue 生成模型。服务端密钥只放在后端环境中，`VITE_*` 变量会随前端构建公开。

### 3. 启动后端

```powershell
$env:SERVER_ADDRESS = '127.0.0.1'
.\mvnw.cmd -s .mvn/settings-ci.xml spring-boot:run
```

Linux 或 macOS 使用 `SERVER_ADDRESS=127.0.0.1 sh ./mvnw -s .mvn/settings-ci.xml spring-boot:run`。打开[健康检查](http://127.0.0.1:8123/api/actuator/health)，确认应用、数据库和 Redis 均为 `UP`。

### 4. 启动前端

在另一个终端从仓库根目录执行。

```sh
cd web-forge-frontend
npm ci
npm run dev
```

打开 Vite 输出的地址，通常为 [http://localhost:5173](http://localhost:5173)。开发环境将 `/api` 代理到后端的 8123 端口。注册登录后即可创建应用。[前端配置](web-forge-frontend/README.md)

## Vue 后台任务

后台任务默认关闭。要体验跨页面恢复和按版本预览，请在基础服务可用后完成以下配置。

1. **初始化任务表**。在新建的 `web_forge` 库中依次执行 [001 任务表](sql/001_create_vue_generation_task.sql)、[003 准入和调度](sql/003_vue_task_dispatch.sql)、[004 构建恢复](sql/004_vue_build_recovery.sql)。002 仅用于特定旧库升级。
2. **准备 RocketMQ**。按[本地启动指南](docker/rocketmq/README.md#本地启动)启动 NameServer 和 Broker，创建 `WebForgeVueGeneration`、`WebForgeVueBuild` 两个主题。仓库内的 Compose 只负责 RocketMQ。
3. **同时开启前后端开关**。使用示例配置时，在后端终端设置 `$env:WEBFORGE_VUE_MQ_ENABLED = 'true'`，同时开启消息队列和超时扫描。在前端终端设置 `$env:VITE_VUE_TASK_ENABLED = 'true'`。分别重启两个服务。
4. **验证恢复**。以应用所有者身份打开一个 Vue 项目，提交修改后刷新聊天页。页面应恢复任务进度，构建成功后显示新预览。断开 SSE 只停止观察，后台任务会继续执行。

单机默认使用 `tmp/vue_tasks`。多机接手构建需要共享制品卷，具体条件见[跨节点部署](docs/deployment.md#制品与多节点)。

## 开发验证

默认测试使用模型替身或回环服务。首次下载 Maven 和 npm 依赖需要网络。以下命令在 PowerShell 中运行，Linux 或 macOS 将 `.\mvnw.cmd` 替换为 `sh ./mvnw`。

```powershell
node scripts/check-toolchain.mjs
node --test scripts/verification-scripts.test.mjs
node scripts/check-repository.mjs
.\mvnw.cmd -s .mvn/settings-ci.xml "-Dwebforge.build.directory=target/engineering-validation" -B clean verify
node scripts/check-test-reports.mjs --reports-dir target/engineering-validation/surefire-reports
cd web-forge-frontend
npm ci
npm run test:vue-task
npm run lint:check
npm run build
```

[默认 CI](.github/workflows/ci.yml)还会检查 JAR 是否排除了本地配置。[手动集成工作流](.github/workflows/integration.yml)使用真实 MySQL、Redis 和 npm，可选 RocketMQ 故障演练。模型输出质量单独评估。[测试策略](docs/testing.md) · [AI Evals](docs/ai-evaluation.md)

## 参与贡献与项目来源

提交问题或 PR 前请阅读[贡献指南](CONTRIBUTING.md)和[开发规范](docs/conventions.md)。涉及用户数据、凭据和权限的问题，请按[安全报告说明](SECURITY.md)私下反馈。

WebForge 基于[程序员鱼皮](https://github.com/liyupi)的 AI 零代码应用生成教程继续开发。仓库中的 Vue 后台任务、输出恢复、构建版本管理与验证方法可从[架构文档](docs/architecture.md)开始阅读。

项目级许可证尚未确定。教程代码、前端素材及框架补丁的来源和许可范围见[第三方说明](THIRD_PARTY_NOTICES.md)。
