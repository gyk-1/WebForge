package com.gyk.webforge.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gyk.webforge.monitor.AiModelMonitorListener;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.openai.spring.AutoConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Actual configuration factories and SDK/JDK transport; only the provider is a loopback fixture. */
@Timeout(15)
class ModelHttpClientConfigTest {
    private enum Mode { SUCCESS, UNAUTHORIZED, SERVER_ERROR, MALFORMED_JSON, TRUNCATED_SSE }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<Throwable> fixtureFailures = new CopyOnWriteArrayList<>();
    private final Set<java.net.http.HttpClient> delegates = Collections.newSetFromMap(new IdentityHashMap<>());
    private volatile Mode mode = Mode.SUCCESS;
    private HttpServer server;
    private ExecutorService executor;
    private AnnotationConfigApplicationContext context;
    private AiModelMonitorListener monitor;

    @BeforeEach
    void startLoopbackAndOnlyTheThreeConfigurations() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", this::respond);
        server.start();

        Map<String, Object> properties = new LinkedHashMap<>();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        String[] prefixes = {"streaming-chat-model", "reasoning-streaming-chat-model", "routing-chat-model"};
        String[] models = {"fixture-stream", "fixture-reason", "fixture-route"};
        int[] tokens = {111, 222, 33};
        for (int i = 0; i < prefixes.length; i++) {
            String prefix = "langchain4j.open-ai." + prefixes[i];
            properties.put(prefix + ".base-url", base);
            properties.put(prefix + ".api-key", "fixture-only");
            properties.put(prefix + ".model-name", models[i]);
            properties.put(prefix + ".max-tokens", tokens[i]);
            properties.put(prefix + ".temperature", .25);
            properties.put(prefix + ".log-requests", false);
            properties.put(prefix + ".log-responses", false);
        }
        context = new AnnotationConfigApplicationContext();
        context.setEnvironment(new MockEnvironment());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("loopback-only", properties));
        monitor = mock(AiModelMonitorListener.class);
        context.getBeanFactory().registerSingleton("aiModelMonitorListener", monitor);
        context.register(Wiring.class);
        context.refresh();
    }

    @AfterEach
    void closeOnlyFixtureOwnedResources() throws Exception {
        if (server != null) server.stop(0);
        for (var delegate : delegates) {
            delegate.shutdownNow();
            assertTrue(delegate.awaitTermination(Duration.ofSeconds(3)), "fixture HTTP client did not terminate");
        }
        if (executor != null) {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS));
        }
        if (context != null) context.close();
        assertTrue(fixtureFailures.isEmpty(), () -> "Unexpected loopback request/failure: " + fixtureFailures);
    }

    @Test
    void prototypeFactoriesUseActualJdkTransportAndKeepListenerWiring() {
        for (String name : List.of("streamingChatModelPrototype", "reasoningStreamingChatModelPrototype", "routingChatModelPrototype")) {
            Object first = model(name);
            Object second = model(name);
            assertNotSame(first, second, name);
            if (first instanceof StreamingChatModel streaming) assertEquals(List.of(monitor), streaming.listeners());
            if (first instanceof ChatModel routing) assertTrue(routing.listeners().isEmpty());
        }
        assertTrue(requests.isEmpty(), "building models must not call the provider");
    }

    @ParameterizedTest
    @ValueSource(strings = {"streamingChatModelPrototype", "reasoningStreamingChatModelPrototype"})
    void streamingModelsSendBoundParametersAndCompleteThroughHttp(String bean) throws Exception {
        StreamResult result = stream(bean);
        assertNull(result.error());
        assertEquals("hello", result.response().aiMessage().text());
        assertEquals(List.of("hel", "lo"), result.partial());
        assertEquals(1, result.completed());
        assertEquals(0, result.errors());
        assertRequest(bean, true);
        verify(monitor).onRequest(any(ChatModelRequestContext.class));
        verify(monitor).onResponse(any(ChatModelResponseContext.class));
        verify(monitor, never()).onError(any());
    }

    @ParameterizedTest
    @CsvSource({"streamingChatModelPrototype,401", "streamingChatModelPrototype,500",
            "reasoningStreamingChatModelPrototype,401", "reasoningStreamingChatModelPrototype,500"})
    void streamingHttpFailuresReachErrorWithoutSuccessfulCompletion(String bean, int status) throws Exception {
        mode = status == 401 ? Mode.UNAUTHORIZED : Mode.SERVER_ERROR;
        StreamResult result = stream(bean);
        assertNotNull(result.error());
        assertTrue(result.error().getMessage().contains("fixture-denied"));
        assertNull(result.response());
        assertEquals(0, result.completed());
        assertEquals(1, result.errors());
        assertEquals(1, requests.size(), "streaming transport must not silently replay a failed generation");
        verify(monitor).onRequest(any(ChatModelRequestContext.class));
        verify(monitor).onError(any(ChatModelErrorContext.class));
        verify(monitor, never()).onResponse(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"streamingChatModelPrototype", "reasoningStreamingChatModelPrototype"})
    void incompleteHttpBodyReportsErrorEvenAfterPartialText(String bean) throws Exception {
        mode = Mode.TRUNCATED_SSE;
        StreamResult result = stream(bean);
        assertEquals(List.of("hel"), result.partial());
        assertNotNull(result.error());
        assertEquals(0, result.completed());
        assertEquals(1, result.errors());
        assertEquals(1, requests.size());
        verify(monitor).onError(any(ChatModelErrorContext.class));
        verify(monitor, never()).onResponse(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"streamingChatModelPrototype", "reasoningStreamingChatModelPrototype"})
    void aFailedRequestDoesNotPoisonTheSameModelNextRequest(String bean) throws Exception {
        StreamingChatModel sameModel = (StreamingChatModel) model(bean);
        mode = Mode.UNAUTHORIZED;
        assertNotNull(stream(sameModel).error());
        mode = Mode.SUCCESS;
        StreamResult next = stream(sameModel);
        assertNull(next.error());
        assertEquals("hello", next.response().aiMessage().text());
        assertEquals(1, next.completed());
        assertEquals(0, next.errors());
        assertEquals(2, requests.size());
        verify(monitor, times(2)).onRequest(any(ChatModelRequestContext.class));
        verify(monitor).onError(any(ChatModelErrorContext.class));
        verify(monitor).onResponse(any(ChatModelResponseContext.class));
    }

    @Test
    void synchronousRoutingUsesHttpAndItsOwnParameters() {
        assertEquals("route-ok", ((ChatModel) model("routingChatModelPrototype")).chat("probe"));
        assertRequest("routingChatModelPrototype", false);
        verifyNoInteractions(monitor); // The existing routing factory has no monitor listener.
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredDefaultsUseFlashWithoutThinkingAcrossAllEntrypoints(boolean localExample) throws Exception {
        var defaults = localExample ? new FileSystemResource("config/application-local.example.yml")
                : new ClassPathResource("application.yml");
        var environment = new MockEnvironment();
        for (String prefix : List.of("chat-model", "routing-chat-model", "streaming-chat-model",
                "reasoning-streaming-chat-model")) {
            String property = "langchain4j.open-ai." + prefix;
            environment.withProperty(property + ".base-url", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .withProperty(property + ".api-key", "fixture-only")
                    .withProperty(property + ".log-requests", "false")
                    .withProperty(property + ".log-responses", "false");
        }
        new YamlPropertySourceLoader().load("model-defaults", defaults)
                .forEach(environment.getPropertySources()::addLast);

        context.close();
        context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        context.getBeanFactory().registerSingleton("aiModelMonitorListener", monitor);
        context.register(Wiring.class, AutoConfig.class);
        context.refresh();

        assertEquals("route-ok", context.getBean("openAiChatModel", ChatModel.class).chat("probe"));
        assertEquals("route-ok", ((ChatModel) model("routingChatModelPrototype")).chat("probe"));
        assertNull(stream("streamingChatModelPrototype").error());
        assertNull(stream("reasoningStreamingChatModelPrototype").error());

        assertEquals(4, requests.size());
        assertEquals(List.of(8192, 512, 8192, 8192),
                requests.stream().map(request -> request.path("max_tokens").asInt()).toList());
        assertEquals(List.of(false, false, true, true),
                requests.stream().map(request -> request.path("stream").asBoolean()).toList());
        for (JsonNode request : requests) {
            assertEquals("deepseek-flash", request.path("model").asText());
            assertEquals("none", request.path("reasoning_effort").asText());
        }
    }

    @Test
    void synchronousAuthenticationFailureIsNotRetried() {
        mode = Mode.UNAUTHORIZED;
        var error = assertThrows(RuntimeException.class,
                () -> ((ChatModel) model("routingChatModelPrototype")).chat("probe"));
        assertTrue(error.getMessage().contains("fixture-denied"));
        assertEquals(1, requests.size());
    }

    @Test
    void synchronousServerFailureHasTheLockedSdkBoundedRetryCount() {
        mode = Mode.SERVER_ERROR;
        assertThrows(RuntimeException.class, () -> ((ChatModel) model("routingChatModelPrototype")).chat("probe"));
        assertEquals(3, requests.size(), "SDK 1.1.0 defaults to two retries plus the first attempt");
    }

    @Test
    void malformedSynchronousPayloadDoesNotBecomeAValidAnswer() {
        mode = Mode.MALFORMED_JSON;
        assertThrows(RuntimeException.class, () -> ((ChatModel) model("routingChatModelPrototype")).chat("probe"));
        assertFalse(requests.isEmpty());
        assertTrue(requests.size() <= 3);
    }

    private Object model(String name) {
        Object model = context.getBean(name);
        Object openAiClient = ReflectionTestUtils.getField(model, "client");
        var transport = assertInstanceOf(JdkHttpClient.class, ReflectionTestUtils.getField(openAiClient, "httpClient"));
        var delegate = assertInstanceOf(java.net.http.HttpClient.class, ReflectionTestUtils.getField(transport, "delegate"));
        delegates.add(delegate);
        assertEquals(Duration.ofSeconds(15), delegate.connectTimeout().orElseThrow());
        assertEquals(Duration.ofSeconds(60), ReflectionTestUtils.getField(transport, "readTimeout"));
        return model;
    }

    private record StreamResult(ChatResponse response, Throwable error, List<String> partial, int completed, int errors) {}

    private StreamResult stream(String bean) throws Exception {
        return stream((StreamingChatModel) model(bean));
    }

    private StreamResult stream(StreamingChatModel model) throws Exception {
        var finished = new CompletableFuture<ChatResponse>();
        var partial = new CopyOnWriteArrayList<String>();
        var completed = new AtomicInteger();
        var errors = new AtomicInteger();
        model.chat("probe", new StreamingChatResponseHandler() {
            @Override public void onPartialResponse(String text) { partial.add(text); }
            @Override public void onCompleteResponse(ChatResponse response) {
                completed.incrementAndGet();
                finished.complete(response);
            }
            @Override public void onError(Throwable error) {
                errors.incrementAndGet();
                finished.completeExceptionally(error);
            }
        });
        try {
            return new StreamResult(finished.get(8, TimeUnit.SECONDS), null, List.copyOf(partial), completed.get(), errors.get());
        } catch (java.util.concurrent.ExecutionException failed) {
            return new StreamResult(null, failed.getCause(), List.copyOf(partial), completed.get(), errors.get());
        }
    }

    private void assertRequest(String bean, boolean streaming) {
        assertEquals(1, requests.size());
        JsonNode sent = requests.getFirst();
        String expected = bean.startsWith("reasoning") ? "fixture-reason" : (streaming ? "fixture-stream" : "fixture-route");
        assertEquals(expected, sent.path("model").asText());
        assertEquals(streaming, sent.path("stream").asBoolean());
        assertEquals(bean.startsWith("reasoning") ? 222 : (streaming ? 111 : 33), sent.path("max_tokens").asInt());
        assertEquals(.25, sent.path("temperature").asDouble());
        assertEquals("probe", sent.path("messages").get(0).path("content").asText());
    }

    private void respond(HttpExchange exchange) {
        try {
            assertEquals("/v1/chat/completions", exchange.getRequestURI().getPath());
            assertEquals("POST", exchange.getRequestMethod());
            assertEquals("Bearer fixture-only", exchange.getRequestHeaders().getFirst("Authorization"));
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            requests.add(request);
            if (mode == Mode.UNAUTHORIZED || mode == Mode.SERVER_ERROR) {
                send(exchange, mode == Mode.UNAUTHORIZED ? 401 : 500, "application/json",
                        "{\"error\":{\"message\":\"fixture-denied\",\"type\":\"fixture\"}}");
            } else if (mode == Mode.MALFORMED_JSON) {
                send(exchange, 200, "application/json", "{not-json");
            } else if (request.path("stream").asBoolean()) {
                String first = frame(request.path("model").asText(), "hel", null);
                if (mode == Mode.TRUNCATED_SSE) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    byte[] body = first.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length + 100L);
                    exchange.getResponseBody().write(body);
                    exchange.getResponseBody().flush();
                } else {
                    send(exchange, 200, "text/event-stream", first + frame(request.path("model").asText(), "lo", null)
                            + frame(request.path("model").asText(), null, "stop") + "data: [DONE]\n\n");
                }
            } else {
                send(exchange, 200, "application/json", JSON.writeValueAsString(Map.of(
                        "id", "fixture", "object", "chat.completion", "created", 1,
                        "model", request.path("model").asText(), "choices", List.of(Map.of(
                                "index", 0, "message", Map.of("role", "assistant", "content", "route-ok"),
                                "finish_reason", "stop")))));
            }
        } catch (Throwable error) {
            fixtureFailures.add(error);
        } finally {
            exchange.close(); // TRUNCATED_SSE intentionally closes before Content-Length is satisfied.
        }
    }

    private static void send(HttpExchange exchange, int status, String type, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String frame(String model, String text, String finish) throws IOException {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", text == null ? Map.of() : Map.of("role", "assistant", "content", text));
        choice.put("finish_reason", finish);
        return "data: " + JSON.writeValueAsString(Map.of("id", "fixture", "object", "chat.completion.chunk",
                "created", 1, "model", model, "choices", List.of(choice))) + "\n\n";
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties
    @Import({StreamingChatModelConfig.class, ReasoningStreamingChatModelConfig.class, RoutingAiModelConfig.class})
    static class Wiring {}
}
