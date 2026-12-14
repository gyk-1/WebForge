# WebForge 开发约定

WebForge 是 Java 21 / Spring Boot 3.5.4 的单模块后端和独立 Vue 前端。先读
[架构](docs/architecture.md)、[开发规范](docs/conventions.md)、[测试策略](docs/testing.md)。
涉及模型、工具或生成物时，再读 [AI Evals](docs/ai-evaluation.md) 和 [安全边界](docs/security.md)。

## 工作方式

- 先检查 `git status --short --branch`、当前差异及相关源码。用户已有暂存、未提交内容不得覆盖、丢弃或混入提交。
- 架构以当前分支的实际调用链为准。实验原型、历史计划和其他分支不代表生产能力。
- 有行为变化的需求先写 `specs/<编号>-<主题>/`，明确验收、风险及不做的内容；小修复可合并文档。
- 修复缺陷先复现并写有意义的失败测试，再做最小实现。记录 Red / Green 证据；事后补测试不得声称为 TDD。
- 每批修改后运行对应检查，并审阅最终 diff。报告真实执行、失败及跳过情况；不以历史成绩代替当前结果。
- 按用户授权推进可逆工作；提交、推送、部署和付费调用遵循用户已给出的范围，不自行扩展。

## 本地门禁

使用 JDK 21。Maven Wrapper 固定分发版，公共 settings 不读取个人镜像或凭据。

```powershell
node scripts/check-toolchain.mjs
.\mvnw.cmd -s .mvn/settings-ci.xml "-Dwebforge.build.directory=target/engineering-validation" -B clean verify
node scripts/check-test-reports.mjs --reports-dir target/engineering-validation/surefire-reports
node --test scripts/verification-scripts.test.mjs
node scripts/check-repository.mjs
cd web-forge-frontend
npm ci
npm run lint:check
npm run build
```

本地默认使用独立输出目录，保护 target 中已有实验数据；CI 全新检出使用默认 target。
Linux 使用 `sh ./mvnw`。依赖首次安装需要网络；默认测试执行不需要模型密钥、MySQL、Redis、MQ、COS 或浏览器。
外部服务验证见 `docs/testing.md`，不要为获得绿色结果静默跳过要求执行的集成用例。

## 必须保持的边界

- Controller 做输入和身份处理；Service 明确所有权；模型输出和 Prompt 不是权限依据。
- Vue 后台任务以 MySQL 状态为真相。状态更新须校验阶段、尝试号和截止时间；旧回调不得覆盖新尝试。
- 模型、MQ、npm 和文件复制不得放入长数据库事务。保持生成收尾状态与聊天记录的一致性。
- 断开 SSE 只停止观察，不等于取消执行。不得在未证明执行停止时释放仍可能产生副作用的所有权。
- 工具操作须绑定有效任务上下文并检查目录边界；冻结源码不可重新编辑。
- 模型调用须考虑超时、重试、循环、累计预算和异常收尾。Prompt 限制不能代替程序限制。
- 默认测试只能使用模型 Mock / Stub 或回环模型服务。禁止在默认 CI 中调用真实付费模型。
- 软件测试验证确定行为；AI Evals 衡量输出质量，二者分别报告，不以单次模型成功作为门禁。
- 不读取、输出或提交真实密钥与 `application-local.yml`；配置示例只能用占位符。不要在测试中加载个人 local 配置。
- `src/main/java/dev/langchain4j/` 是框架同名覆盖补丁；改动或升级必须核对 ADR-0003 和对应契约测试。
- 不批量格式化无关文件、不生成无用抽象、不为了流程拆微服务或新增基础服务。

## 当前事实

默认应用链路和 Vue 后台任务链路并存。取消协议、累计费用硬预算、生成代码执行隔离尚未完成。
上线条件见[部署指南](docs/deployment.md)。
