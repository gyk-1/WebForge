# 部署指南与上线评估

## 当前能部署到哪里

| 目标 | 结论 | 条件 |
| --- | --- | --- |
| 本机开发、可信用户演示 | 可以部署 | Java 服务和 Vue 前端独立启动，按需配置 RocketMQ。使用隔离的开发环境和专用测试凭据 |
| 受控内网单机试用 | 有条件部署 | 限定用户和网络入口，落实下面的运行配置，并在目标环境验证登录、生成、预览和恢复。生成和构建仍由可信操作者发起 |
| 公网多用户服务 | 暂不建议上线 | 生成脚本目前在后端所在环境执行，聊天和预览仍有浏览器信任边界缺口。上线前完成 [公网门槛](#公网上线门槛) |
| 开源仓库发布 | 待维护者确认 | 核对来源授权并选择项目许可证，审查公开分支与提交历史，启用私密报告及远端 CI |

当前实现支持打包和手动部署。仓库的 Compose 仅覆盖本地 RocketMQ，GitHub Actions 用于检查和测试。应用镜像、完整运行编排、环境配置和发布回滚流程需要在目标环境补齐。 [项目架构](architecture.md) · [CI](../.github/workflows/ci.yml) · [集成工作流](../.github/workflows/integration.yml)

## 单机部署准备

1. 准备 Java 21、兼容版本的 Node/npm、MySQL、Redis、模型配置及 COS 配置。启用 Vue 后台任务时准备 RocketMQ、两个主题，以及后端进程到 NameServer 和 Broker 广播地址的网络。旧式封面截图还需要 Chrome 和驱动。 [依赖与变量](../README.md#本地启动) · [RocketMQ 配置](../docker/rocketmq/README.md)
2. 执行[数据库迁移](#数据库迁移)。使用专门的运行账号连接 MySQL，迁移由有 DDL 权限的账号执行。模型和 COS 使用环境专用凭据，关闭模型请求及响应正文日志。
3. 打包后端与前端。下面是在仓库根目录执行的 PowerShell 示例，构建产物分别位于 `target/engineering-validation/web-forge-0.0.1-SNAPSHOT.jar` 和 `web-forge-frontend/dist/`。命令构建的是启用 Vue 后台任务的前端，也要同步启用后端的 MQ 和超时扫描。

   ```powershell
   .\mvnw.cmd -s .mvn/settings-ci.xml "-Dwebforge.build.directory=target/engineering-validation" -B clean verify
   node scripts/check-test-reports.mjs --reports-dir target/engineering-validation/surefire-reports
   cd web-forge-frontend
   npm ci
   $env:VITE_API_BASE_URL = '/api'
   $env:VITE_VUE_TASK_ENABLED = 'true'
   npm run build
   ```

4. 将 JAR 放到运行目录，从该目录以专用低权限账号运行 `java -jar web-forge-0.0.1-SNAPSHOT.jar`。可从运行目录的 `config/application-local.yml` 加载外部配置，使用 [示例](../config/application-local.example.yml) 引用环境变量。Java 进程的 PATH 需要能找到 Node/npm。单机默认使用运行目录下的 `tmp/vue_tasks`，发布或服务重启时要保留其内容。旧链路使用 `tmp/code_output`、`tmp/code_deploy`。
5. 用静态服务器托管前端 `dist/`，前端路由回退到 `index.html`。反向代理将 `/api` 原样转给后端，保留会话 Cookie 和 SSE 重连头。对 SSE 关闭代理缓冲，按实测流持续时间和心跳配置超时。内网入口使用 HTTPS，并限制 API 文档、健康详情和 Prometheus 指标的访问范围。此布局方便联调。用于公网前还需要完成生成页面的独立来源隔离。
6. 用[验收清单](#目标环境验收)验证完整链路，再开放给试用用户。设置备份、磁盘空间告警、进程重启策略和发布前的排空流程。

### 数据库迁移

- **新库**。先执行 [基础建表](../sql/create_table.sql)，再在 `web_forge` 中依次执行 [001](../sql/001_create_vue_generation_task.sql)、[003](../sql/003_vue_task_dispatch.sql)、[004](../sql/004_vue_build_recovery.sql)。例如在仓库根目录的 PowerShell 中运行 `cmd.exe /d /c "mysql --default-character-set=utf8mb4 -u root -p web_forge < sql/001_create_vue_generation_task.sql"`。在 Bash 中直接运行双引号内的命令。后续两个文件同法执行，每次先确认上一条命令成功。
- **已有库**。先备份并确认当前 schema，记录已应用的脚本和顺序。只补缺少的迁移。存在旧 `LEGACY` 源码起点时，先使用 [002](../sql/002_remove_vue_task_legacy.sql) 内的查询检查数据，再制定处置和回滚方案。仍有不符合新约束的数据时，约束迁移会被 MySQL 拒绝。
- **发布记录**。SQL 由运维手动应用，部分 ALTER 重复执行会失败。发布记录应包含 Git SHA、执行顺序、原始备份和恢复步骤。在独立环境演练后再应用到目标库。

### 制品与多节点

全局任务状态由 MySQL 保存。跨机器运行 Vue 后台任务需要所有节点使用同一 MySQL、Redis 和 RocketMQ，使用一致的全局准入配置，并将 `WEBFORGE_VUE_ARTIFACT_ROOT` 指向同一份支持原子重命名的共享卷。各节点的临时工作区保持本地独立。以生成、构建和预览所需的最小权限挂载，共同验证节点交接、并发重试和卷恢复。只配置共享数据库时，制品仍留在原节点。旧生成和发布链路应单独规划存储与路由。 [制品及故障恢复](vue-task-reliability.md)

### 旧式发布

如果需要旧链路的「部署应用」按钮，还要为 `tmp/code_deploy` 提供独立静态站点。后端返回的地址目前由 `AppConstant.CODE_DEPLOY_HOST` 决定，默认是 `http://localhost`。在对外部署前需将其改为可配置的发布域名，并使前端 `VITE_DEPLOY_DOMAIN` 与之一致。封面截图服务也须能访问该发布地址。Vue 后台任务界面当前提供按所有者授权的版本预览。

## 公网上线门槛

| 优先级 | 当前缺口 | 上线验收 |
| --- | --- | --- |
| P0 · 构建执行 | Vue 构建将生成项目交给宿主机的 npm 执行。现有的任务目录、超时和进程树清理只管理工作区与生命周期 | 将所有可触发生成代码构建的入口接入隔离执行环境。使用独立低权限身份，隔离文件与环境变量，限制网络和 CPU、内存、磁盘、进程数。验证脚本无法访问应用服务凭据或内部服务，超时后能回收执行环境 |
| P0 · 聊天与预览 | Markdown 允许原始 HTML；当前 iframe 无 `sandbox`，开发代理下预览与主站同源 | 清洗或禁用聊天原始 HTML，将生成页面放到独立来源并限制 iframe 权限。预览授权及可视化编辑使用明确的跨来源交互。验证生成内容无法访问主页面、主站凭据或其他账号的制品 |
| P0 · 公开 API | CORS 允许任意来源模式并携带 Cookie；旧静态预览与新任务预览的授权语义不同 | 收紧 CORS，明确 Cookie、CSRF 与公开分享规则，逐一验证旧、新入口的登录和多账号隔离，关闭不需要公开的管理及诊断端点 |
| P0 · 账号安全 | 管理员创建用户时使用固定初始密码，管理员用户详情返回包含密码哈希的实体 | 使用一次性设置密码流程，用户详情仅返回必要字段，并对登录、注册和公开生成入口落实防滥用策略 |
| P1 · 任务与成本 | 生成、构建及旧式发布入口并存；缺少用户取消、上游请求取消和累计 Token/费用硬预算 | 统一准入、所有权及版本规则；限制每用户和全局资源与费用，定义预算耗尽和取消的收尾，验证迟到结果与实际执行停止 |
| P1 · 交付与运维 | 手动 SQL、手动部署、外部存储与备份，以及缺少目标环境恢复演练 | 固化可追溯版本与环境清单，记录迁移及回滚步骤；验证数据库和制品恢复，监控积压、失败、MQ 补发、磁盘、依赖健康和模型消耗 |
| P1 · 日志与截图 | 公共配置的部分模型正文日志默认开启；截图使用共享 WebDriver | 默认关闭正文日志并脱敏，限制截图访问目标，隔离浏览器身份和资源，并验证并发与清理 |

发布前在前端目录运行 `npm audit` 和 `npm audit --omit=dev`，分别审查构建工具和运行依赖。也要检查后端依赖、构建镜像和目标主机。

详细边界和已知缺口见 [安全设计](security.md)。

## 目标环境验收

- 以最终代理和 TLS 配置验证登录、会话 Cookie、SPA 路由刷新、健康检查及指标访问限制。
- 在专用测试环境用两组账号验证应用和任务隔离。走一次生成、断线补读、刷新恢复、构建、预览和二次修改；构建失败后验证上一可用版本及重试。
- 在隔离环境演练 Broker 停止与恢复、应用重启、源码卷交接，并确认任务状态、日志和告警可定位。发布前按目标负载核对并发和费用并记录实际结果。
- 将数据库、版本制品、配置恢复到独立环境，确认历史预览可用。面向真实模型的演示另行确认供应商配置、数据范围与预算。

默认软件测试、带依赖的集成测试、真实部署验收和 AI Evals 各有测试入口。 [测试策略](testing.md) · [AI Evals](ai-evaluation.md)

## 开源发布前

- 核对教程来源、框架覆盖类及前端素材的许可，确定项目 `LICENSE`，并按需要补充版权和第三方声明。
- 确定公开分支及发布内容，审查拟发布的代码、实验材料与 Git 历史，核对个人信息和凭据。当前仓库检查只扫描文本快照，历史需要另行审查。
- 配置公开仓库的 Issues、私密漏洞报告和必需 CI 检查，验证全新检出可按 README 启动。 [贡献指南](../CONTRIBUTING.md) · [安全报告](../SECURITY.md)
