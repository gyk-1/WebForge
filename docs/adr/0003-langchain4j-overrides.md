# ADR-0003：维护 LangChain4j 同名覆盖补丁

日期：2026-11-26。状态：记录当前实现，本批维持。

## 背景与决定

项目源码包含八个 dev.langchain4j 同包同名类，覆盖依赖版本中的实现：

- internal/ToolExecutionRequestBuilder
- model/chat/StreamingChatModel
- model/chat/response/StreamingChatResponseHandler
- model/openai/OpenAiStreamingChatModel
- model/openai/OpenAiStreamingResponseBuilder
- service/AiServiceStreamingResponseHandler
- service/AiServiceTokenStream
- service/TokenStream

它们用于工具流事件、监控上下文和工具循环/当前请求保护。核心依赖固定 1.1.0，
部分集成组件为 1.1.0-beta7；不能把这些类当成普通业务类或未经核对升级 SDK。

## 维护要求

升级时逐类对比相应版本原实现、核对二进制签名、异常/guardrail/工具分发语义和类加载来源。
验证工具流片段、调用配对、重复读取、当前目标保留、未知工具、失败和上下文隔离。
现有测试覆盖只是其中一部分，不能宣称已覆盖全部上游行为。
优先评估官方扩展点或受维护的补丁模块，但本批不做框架重写。

## 代价

项目承担上游更新和兼容责任；常规依赖扫描不足以识别这些覆盖类的行为变化。
默认门禁必须包含 AiServiceToolLoopGuardTest、CompressingChatMemoryTest、
VueTaskExecutionContextIntegrationTest 和 VueTaskGenerationIntegrationTest。

## 2026-11-29 的传输契约补充

SDK 1.1.0 的 SSE 解析器会在 IOException 时调用 onError 后正常返回，JDK 传输随后仍调用 onClose。现有 OpenAiStreamingChatModel 覆盖类按每次请求记录传输失败，避免错误之后又报告成功完成；同一模型后续请求不受污染。真实回环契约由 ModelHttpClientConfigTest 验证，默认报告门禁要求其执行。它不构成任意回调并发、主动取消、流式停顿超时或完整上游行为的保证。见[回环契约测试](../../src/test/java/com/gyk/webforge/config/ModelHttpClientConfigTest.java)和[上游许可](../licenses/langchain4j-LICENSE.txt)。
