# 第三方代码与素材

## 教程来源

WebForge 基于[程序员鱼皮](https://github.com/liyupi)的 AI 零代码应用生成教程继续开发。项目保留了基于对话生成网页的基础流程，并在仓库中提供 Vue 后台任务、版本预览与故障恢复的实现和测试。教程配套源码的再分发范围仍需按原始授权核对。

## LangChain4j

[LangChain4j 1.1.0](https://github.com/langchain4j/langchain4j/tree/1.1.0) 采用 [Apache License 2.0](docs/licenses/langchain4j-LICENSE.txt)。随附文本来自[对应版本的 LICENSE](https://github.com/langchain4j/langchain4j/blob/1.1.0/LICENSE)。

WebForge 在 [`src/main/java/dev/langchain4j/`](src/main/java/dev/langchain4j/) 中维护以下同包同名的本地版本。它们与 Maven 依赖共同使用。修改涉及流式工具事件、监控上下文、当前请求保留、工具循环保护和传输失败处理，维护和测试要求见 [ADR-0003](docs/adr/0003-langchain4j-overrides.md)。

| 模块 | 本地文件 |
| --- | --- |
| 工具参数 | `internal/ToolExecutionRequestBuilder.java` |
| 流式接口 | `model/chat/StreamingChatModel.java`、`model/chat/response/StreamingChatResponseHandler.java` |
| OpenAI 流式响应 | `model/openai/OpenAiStreamingChatModel.java`、`model/openai/OpenAiStreamingResponseBuilder.java` |
| AI Service | `service/AiServiceStreamingResponseHandler.java`、`service/AiServiceTokenStream.java`、`service/TokenStream.java` |

## 其他依赖与前端素材

- 后端依赖及版本见 [pom.xml](pom.xml)。前端直接依赖见 [package.json](web-forge-frontend/package.json)，解析后的版本见 [package-lock.json](web-forge-frontend/package-lock.json)。各依赖沿用其自身的许可条款。
- 前端使用 [Logo](web-forge-frontend/src/assets/logo.png)、[助手头像](web-forge-frontend/src/assets/aiAvatar.png)和[站点图标](web-forge-frontend/public/favicon.ico)。这些文件的原始来源及再分发授权仍待确认。
- README 中的对话截图来自本项目的 Vue 前端，使用虚构账号、示例对话和本地静态页面。

以上信息按组件列出。WebForge 整体的许可条款尚待确定。
