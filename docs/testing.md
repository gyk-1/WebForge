# 测试策略与命令

## 默认门禁

使用 JDK 21、Maven Wrapper 和 Node `^22.22.2 || ^24.15.0 || >=26.0.0`。CI 固定 Node 24.22.3。
首次解析 Maven/npm 依赖需要网络，测试执行本身不依赖真实模型或未声明服务。
前端 .npmrc 启用 engine-strict；最低版本按锁定依赖的实际 engines 对齐，不仅检查 Vite。

```powershell
.\mvnw.cmd -s .mvn/settings-ci.xml -B clean verify
node --test scripts/verification-scripts.test.mjs
node scripts/check-repository.mjs
cd web-forge-frontend
npm ci
npm run test:vue-task
npm run lint:check
npm run build
```

Linux 将 Maven 命令换成 `sh ./mvnw`。若本机 Maven 用户目录异常，可显式传入
`-Dmaven.repo.local=<已有可写缓存路径>`；不要把个人路径写进仓库。
公共 settings 仅用于消除个人镜像/凭据差异，不禁用依赖校验。

`test:vue-task` 解析并执行实际聊天页的 script setup 和任务 API，替换网络、EventSource 和计时依赖，验证输出恢复、有限重试和失败源码版本传递。不启动浏览器或模型；浏览器渲染与真实重连仍需单独验证。

## 分类

| 类别 | 标识 | 默认执行 | 说明 |
| --- | --- | --- | --- |
| 确定性测试 | 无外部标签 | 是 | Mockito、内存模型、任务上下文、文件、流处理及控制器 |
| 外部集成 | `external-service` | 否 | MySQL、Redis、RocketMQ 或 npm 进程；仍使用模型替身 |
| 手工测试 | `manual` | 否 | 完整个人环境、浏览器或真实供应商 |
| 付费模型 | `manual` 并保留 `@Disabled` | 否 | 不能靠选择标签意外开启付费调用 |

名字含 IntegrationTest 不决定依赖：VueTaskGenerationIntegrationTest 和
VueTaskExecutionContextIntegrationTest 是离线组合测试，必须包含在默认门禁中。
Surefire 默认排除 `external-service | manual`；`vue-task-reliability` 只排除 manual，
不再通过 compiler testIncludes 隐藏其他测试源码。所有当前测试源码始终编译。
`spring.profiles.active=test` 是默认测试系统属性，防止继承主配置中的 local；手工测试需显式覆盖。

## Windows 集成验证

在 PATH 准备 JDK 21、MySQL 服务端/客户端、Redis 可执行文件及 Node/npm。
先在前端运行 `npm ci`，然后：

```powershell
pwsh -File verification/vue-task/verify.ps1
pwsh -File verification/vue-task/verify.ps1 -WithRocketMq
```

脚本创建随机端口和临时库，结束清理。第二条可能下载并校验 Apache RocketMQ 5.3.3；
也可传 `-RocketMqHome` 使用预先准备的发行版。Broker 故障测试使用自己启动的进程，
不允许停止用户已有服务。省略 Broker 参数会跳过 Broker 用例，报告必须保留此事实。
脚本统一使用 Maven Wrapper，默认在 target/vue-task-verification 中 clean/verify 并核对报告；
可用 -BuildDirectory 指定 target 下其他子目录，拒绝清理整个 target 或仓库外路径。
依赖缺失立即失败，不能静默把 Redis、npm 或进程生命周期用例跳过。

## 显式环境与 CI 集成

集成工作流提供一次性 MySQL 8.4 数据库，准备 redis-server、Node/npm 和锁定前端依赖，
调用现有环境条件控制的测试。执行前用 `node scripts/check-integration-env.mjs` 检查前置条件。
MySQL URL 必须是回环地址、显式端口和 `web_forge_vue_task_test_` 加十六进制后缀。

```powershell
# 环境必须由操作者准备；下面只是命令，不会创建数据库。
node scripts/check-integration-env.mjs
.\mvnw.cmd -s .mvn/settings-ci.xml -B -Pvue-task-reliability -Dgroups=external-service clean verify
node scripts/check-test-reports.mjs --require-external
```

环境变量：`VUE_TASK_TEST_MYSQL_URL/USER/PASSWORD`、`VUE_TASK_TEST_REDIS_SERVER`、
`VUE_BUILD_TEST_MODULES`、`VUE_BUILD_PROCESS_TESTS=true`。
真实 Broker 演练在手工工作流中选择 `with_rocketmq`，下载经 SHA-512 校验的发行版并设置 `VUE_MQ_TEST_HOME`。
未开启 Broker 时仅允许 VueTaskMqIntegrationTest 跳过，不能把其他未运行集成测试写成通过。
手工准备 Broker 环境还需设置十二位随机十六进制 VUE_MQ_TEST_SUFFIX，避免组名冲突。
Broker 临时数据卷要求至少 10% 可用空间；不足时可选择仓库 target 下独立临时目录，
在当前会话设置 TMP/TEMP，并通过 MavenArgs 传入 "-Djava.io.tmpdir=<同一目录>"。
不要停止其他进程、删除个人数据或放宽 Broker 磁盘保护来使测试通过。

## 测试数据与安全

- 用 @TempDir 或脚本独占目录，数据库使用独占 schema；禁止清理个人开发库和固定业务目录。
- 默认测试不启动 Spring 全应用；完整启动冒烟测试需要 `WEBFORGE_MANUAL_SMOKE=true` 和 manual 标签选择。
- 截图手工测试访问回环测试页面，不再默认访问公网。浏览器/驱动安装不属于默认门禁。
- 不加载真实模型密钥；回环模型应拒绝意外调用的路径，并记录调用次数。
- 后台任务的消息投递验证使用 RocketMQ。前端恢复测试由 `npm run test:vue-task` 执行。

## 报告与质量门禁

默认 Maven/CI 报告在 `target/surefire-reports/`；Windows 脚本报告在其独立 BuildDirectory 的 surefire-reports 中。执行 clean 避免旧报告混入；报告检查脚本验证必需套件、失败和跳过。
默认套件至少包含工具循环、压缩记忆、生成上下文、工作区与控制器测试。
`ModelHttpClientConfigTest` 通过真实配置工厂、SDK 和 JDK HTTP 客户端访问回环替身，验证普通/推理流式模型、路由模型、HTTP 错误、截断和后续请求隔离；不会调用真实供应商。
默认 CI 另执行 `verification/model-clients/verify-local-config-package.ps1`，在全新 target 子目录用实际 POM 打包纯合成资源，验证根目录及 config/ 的 application-local.yml 都不进入普通/可执行 JAR。夹具明确跳过其不存在的测试，只验证打包；不要把这一结果当作软件测试通过。
当前不设置任意全仓覆盖率阈值；先保证关键行为与回归可验证。新增行为要覆盖失败及并发路径。
仓库检查仅扫描当前受版本管理/未忽略的新文本快照，不能证明 Git 历史不存在泄露。
AI Evals 与供应商验证见 [ai-evaluation.md](ai-evaluation.md)。
