/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import com.microsoft.copilot.rpc.CopilotClientMode;
import com.microsoft.copilot.rpc.ClientModelOptions;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSession;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.copilot.rpc.CopilotClientOptions;
import com.microsoft.copilot.rpc.RuntimeConnection;

@CaptureExpectedExceptions
@Timeout(CopilotRequestHandlerProtocolTest.DEADLINE_SECONDS)
class CopilotRequestHandlerProtocolTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final int DEADLINE_SECONDS = 5;

    @ParameterizedTest
    @ValueSource(strings = {"http", "websocket-open", "websocket-message", "websocket-handshake"})
    void callbackFailureFinalizesResponse(String callback) throws Exception {
        BlockingQueue<String> closed = new LinkedBlockingQueue<>();
        var handler = new CopilotRequestHandler() {
            @Override
            protected HttpResponse<InputStream> sendRequest(HttpRequest request, CopilotRequestContext ctx) {
                throw new AssertionError("callback failed");
            }

            @Override
            protected CopilotWebSocketHandler openWebSocket(CopilotRequestContext ctx) {
                if (callback.equals("websocket-open")) {
                    throw new AssertionError("callback failed");
                }
                if (callback.equals("websocket-handshake")) {
                    return new CopilotWebSocketForwarder(ctx.withUrl("invalid://upstream.test"));
                }
                return new CopilotWebSocketHandler(ctx) {
                    @Override
                    public void sendRequestMessage(CopilotWebSocketMessage message) {
                        throw new AssertionError("callback failed");
                    }

                    @Override
                    public void close() {
                        try {
                            super.close();
                        } finally {
                            closed.add(ctx.requestId());
                        }
                    }
                };
            }
        };
        ProtocolPeer.run(handler, peer -> {
            for (String requestId : List.of("first-failure", "next-failure")) {
                boolean websocket = !callback.equals("http");
                peer.startRequest(requestId, null, websocket);
                if (!websocket) {
                    peer.sendChunk(requestId, "", null, true);
                }
                JsonNode head = peer.nextMethod();
                assertEquals("llmInference.httpResponseStart", head.path("method").asText());
                assertEquals(callback.equals("websocket-message") ? 101 : 502,
                        head.path("params").path("status").asInt());
                peer.ack(head);
                if (callback.equals("websocket-message")) {
                    peer.sendChunk(requestId, "message", null, true);
                }
                JsonNode error = peer.nextMethod();
                assertEquals("llmInference.httpResponseChunk", error.path("method").asText());
                assertEquals(requestId, error.path("params").path("requestId").asText());
                assertTrue(error.path("params").path("end").asBoolean(), error.toString());
                String expectedError = switch (callback) {
                    case "websocket-message" -> "java.lang.AssertionError: callback failed";
                    case "websocket-handshake" -> "invalid URI scheme: invalid";
                    default -> "callback failed";
                };
                assertEquals(expectedError, error.path("params").path("error").path("message").asText());
                peer.ackTerminalAndAwaitProducer(error);
                if (callback.equals("websocket-message")) {
                    assertEquals(requestId, closed.poll(DEADLINE_SECONDS, TimeUnit.SECONDS));
                }
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"response-exception", "response-assertion", "request-exception", "request-assertion"})
    void forwardingCallbackFailureFinalizesResponseAndClosesUpstream(String callback) throws Exception {
        BlockingQueue<String> closed = new LinkedBlockingQueue<>();
        try (var upstream = new FakeUpstreamServer("unused", "upstream response")) {
            var handler = new CopilotRequestHandler() {
                @Override
                protected CopilotWebSocketHandler openWebSocket(CopilotRequestContext ctx) {
                    return new CopilotWebSocketForwarder(ctx.withUrl(upstream.wsUrl())) {
                        @Override
                        public void sendRequestMessage(CopilotWebSocketMessage message) throws Exception {
                            if (callback.startsWith("request")) {
                                failCallback();
                            }
                            super.sendRequestMessage(message);
                        }

                        @Override
                        public void sendResponseMessage(CopilotWebSocketMessage message) throws Exception {
                            failCallback();
                        }

                        private void failCallback() throws Exception {
                            if (callback.endsWith("assertion")) {
                                throw new AssertionError("forwarding callback failed");
                            }
                            throw new Exception("forwarding callback failed");
                        }

                        @Override
                        public void close() {
                            try {
                                super.close();
                            } finally {
                                closed.add(ctx.requestId());
                            }
                        }
                    };
                }
            };
            ProtocolPeer.run(handler, peer -> {
                peer.startRequest("forwarding-failure", null, true);
                JsonNode head = peer.nextMethod();
                assertEquals(101, head.path("params").path("status").asInt());
                peer.ack(head);
                peer.sendChunk("forwarding-failure", "request", null, false);
                JsonNode error = peer.nextMethod();
                assertEquals("llmInference.httpResponseChunk", error.path("method").asText());
                assertTrue(error.path("params").path("end").asBoolean(), error.toString());
                String expectedError = switch (callback) {
                    case "request-assertion" -> "java.lang.AssertionError: forwarding callback failed";
                    case "response-exception" -> "java.lang.Exception: forwarding callback failed";
                    default -> "forwarding callback failed";
                };
                assertEquals(expectedError, error.path("params").path("error").path("message").asText());
                peer.ackTerminalAndAwaitProducer(error);
                assertEquals("forwarding-failure", closed.poll(DEADLINE_SECONDS, TimeUnit.SECONDS));
                upstream.awaitWebSocketClose(DEADLINE_SECONDS, TimeUnit.SECONDS);
            });
        }
    }

    @org.junit.jupiter.api.Test
    void framesAfterRequestFinishedAreIgnored() throws Exception {
        var handler = new MetadataHandler(false);
        ProtocolPeer.run(handler, peer -> {
            peer.startRequest("finished", null, false);
            peer.sendChunk("finished", "request-body", null, true);
            peer.ack(peer.nextMethod());
            JsonNode end = peer.nextMethod();
            assertTrue(end.path("params").path("end").asBoolean());
            peer.ackTerminalAndAwaitProducer(end);

            Map<?, ?> pending = peer.pendingRequests();
            assertTrue(pending.isEmpty(), "finished request left entries: " + pending.keySet());

            // Frames the runtime can still send, such as its cancel of a response it
            // rejected over the size limit after the handler ended it.
            ObjectNode cancel = MAPPER.createObjectNode().put("requestId", "finished").put("data", "")
                    .put("cancel", true).put("end", true);
            peer.expectSuccessfulResponse(peer.request("llmInference.httpRequestChunk", cancel));
            peer.expectSuccessfulResponse(peer.sendChunk("finished", "late", null, false));
            assertTrue(pending.isEmpty(), "late frames left entries: " + pending.keySet());
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"logical-invocation", ""})
    void httpStartPreservesInvocationIdentityAcrossPhysicalRetries(String invocationId) throws Exception {
        var handler = new MetadataHandler(false);
        ProtocolPeer.run(handler, peer -> {
            for (String requestId : List.of("physical-first", "physical-retry")) {
                peer.startRequest(requestId, invocationId, false);
                peer.sendChunk(requestId, "request-body", null, true);
                JsonNode head = peer.nextMethod();
                assertEquals(200, head.path("params").path("status").asInt());
                assertEquals("present", head.path("params").path("headers").path("x-response").get(0).asText());
                peer.ack(head);
                JsonNode end = peer.nextMethod();
                assertTrue(end.path("params").path("end").asBoolean());
                assertFalse(end.path("params").has("error"), end.toString());
                peer.ackTerminalAndAwaitProducer(end);
                CopilotRequestContext ctx = handler.contexts.poll(DEADLINE_SECONDS, TimeUnit.SECONDS);
                assertNotNull(ctx);
                assertEquals(invocationId, ctx.agentInvocationId());
                assertEquals(invocationId, ctx.withUrl("http://rewritten.test").agentInvocationId());
                assertEquals(invocationId, ctx.withHeaders(Map.of()).agentInvocationId());
                assertSame(ctx.cancellation(), ctx.withUrl("http://rewritten.test").cancellation());
                assertEquals(requestId, ctx.requestId());
                assertEquals("session", ctx.sessionId());
                assertEquals("trajectory", ctx.agentId());
                assertEquals("parent", ctx.parentAgentId());
                assertEquals("conversation-agent", ctx.interactionType());
                assertEquals(List.of("one", "two"), ctx.headers().get("x-multiple"));
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void websocketRetainsQueuedAndLiveInvocationIdentityAndLegacyHooks(boolean legacy) throws Exception {
        var handler = new MetadataHandler(legacy);
        ProtocolPeer.run(handler, peer -> {
            peer.sendChunk("reused-socket", "queued", "queued-invocation", false);
            peer.startRequest("reused-socket", "opening-invocation", true);
            JsonNode head = peer.nextMethod();
            assertEquals(101, head.path("params").path("status").asInt());
            assertFalse(head.path("params").has("headers"), head.toString());
            peer.ack(head);
            CopilotRequestContext connection = handler.contexts.poll(DEADLINE_SECONDS, TimeUnit.SECONDS);
            assertNotNull(connection);
            assertEquals("opening-invocation", connection.agentInvocationId());
            assertEquals("opening-invocation", connection.withHeaders(Map.of()).agentInvocationId());
            assertMessage(handler, connection, "queued", "queued-invocation", legacy, false);

            for (String id : new String[]{"later-invocation", "later-invocation", null, ""}) {
                boolean binary = "later-invocation".equals(id);
                peer.sendChunk("reused-socket", "message", id, false, binary);
                assertMessage(handler, connection, "message", id, legacy, binary);
            }
            assertEquals("opening-invocation", connection.agentInvocationId());
            peer.sendChunk("reused-socket", "", null, true);
            JsonNode end = peer.nextMethod();
            assertTrue(end.path("params").path("end").asBoolean());
            assertFalse(end.path("params").has("error"), end.toString());
            peer.ackTerminalAndAwaitProducer(end);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shutdownAwaitsTerminalProducerBeforeClosingTransport(boolean errorTerminal) throws Exception {
        try (var controls = new ProducerTasks(); var peer = new ProtocolPeer(new MetadataHandler(false))) {
            var terminalResult = new CompletableFuture<Void>();
            peer.producers.register("held-terminal");
            peer.producers.execute(() -> {
                peer.producers.bind("held-terminal");
                try {
                    var params = com.microsoft.copilot.generated.rpc.LlmInferenceHttpResponseChunkParams.builder()
                            .requestId("held-terminal").data("").end(true);
                    if (errorTerminal) {
                        params.error(com.microsoft.copilot.generated.rpc.LlmInferenceHttpResponseChunkError.builder()
                                .message("controlled callback failure").build());
                    }
                    peer.client.getRpc().llmInference.httpResponseChunk(params.build()).join();
                    terminalResult.complete(null);
                } catch (RuntimeException | Error failure) {
                    terminalResult.completeExceptionally(failure);
                    throw failure;
                }
            });
            JsonNode terminal = peer.nextMethod();
            assertEquals("held-terminal", terminal.path("params").path("requestId").asText());
            assertEquals(errorTerminal, terminal.path("params").has("error"), terminal.toString());
            if (errorTerminal) {
                assertEquals("controlled callback failure",
                        terminal.path("params").path("error").path("message").asText());
            }
            peer.registerTerminal(terminal);
            var transportClosed = CompletableFuture.supplyAsync(() -> {
                try {
                    assertEquals(-1, peer.socket.getInputStream().read(), "Unread protocol data before closure");
                } catch (SocketException failure) {
                    if (!peer.socket.isClosed()) {
                        throw new UncheckedIOException(failure);
                    }
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
                return "transport closed";
            }, controls);
            var shutdown = CompletableFuture.runAsync(() -> {
                try {
                    peer.close();
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            }, controls);
            try (AutoCloseable acknowledge = () -> peer.ack(terminal)) {
                peer.draining.get();
            }
            terminalResult.get();
            shutdown.get();
            assertEquals("transport closed", transportClosed.get());
            assertTrue(peer.producers.workers.isTerminated(), "Shutdown left producer workers running");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bodyFailureCancelsAndJoinsAdmittedWork(boolean terminalReceived) throws Exception {
        var original = new AssertionError("controlled body failure");
        var observed = new AtomicReference<ProtocolPeer>();
        var actual = assertThrows(AssertionError.class, () -> ProtocolPeer.run(new MetadataHandler(false), peer -> {
            observed.set(peer);
            peer.startRequest("failed-body", null, false);
            if (terminalReceived) {
                peer.sendChunk("failed-body", "request-body", null, true);
                peer.ack(peer.nextMethod());
                JsonNode terminal = peer.nextMethod();
                assertEquals("llmInference.httpResponseChunk", terminal.path("method").asText());
                assertTrue(terminal.path("params").path("end").asBoolean());
            }
            throw original;
        }));
        assertSame(original, actual, "Cleanup replaced the body failure");
        assertEquals(0, actual.getSuppressed().length, "Cleanup itself failed");
        ProtocolPeer peer = observed.get();
        assertTrue(peer.socket.isClosed(), "Failed scenario left its peer open");
        assertTrue(peer.producers.workers.isTerminated(), "Failed scenario left admitted work running");
        peer.producers.awaitAll();
    }

    private static void assertMessage(MetadataHandler handler, CopilotRequestContext connection, String text, String id,
            boolean legacy, boolean binary) throws Exception {
        ReceivedMessage received = handler.messages.poll(DEADLINE_SECONDS, TimeUnit.SECONDS);
        assertNotNull(received);
        assertEquals(text, received.message().text());
        assertEquals(binary, received.message().binary());
        if (legacy) {
            assertNull(received.context());
        } else {
            CopilotRequestContext ctx = received.context();
            assertNotNull(ctx);
            assertNotSame(connection, ctx);
            assertEquals(id, ctx.agentInvocationId());
            assertEquals(connection.requestId(), ctx.requestId());
            assertEquals(connection.sessionId(), ctx.sessionId());
            assertEquals(connection.agentId(), ctx.agentId());
            assertSame(connection.cancellation(), ctx.cancellation());
        }
    }

    private record ReceivedMessage(CopilotWebSocketMessage message, CopilotRequestContext context) {
    }

    private static final class MetadataHandler extends CopilotRequestHandler {
        private final boolean legacy;
        private final BlockingQueue<CopilotRequestContext> contexts = new LinkedBlockingQueue<>();
        private final BlockingQueue<ReceivedMessage> messages = new LinkedBlockingQueue<>();

        MetadataHandler(boolean legacy) {
            this.legacy = legacy;
        }

        @Override
        protected HttpResponse<InputStream> sendRequest(HttpRequest request, CopilotRequestContext ctx) {
            contexts.add(ctx);
            assertEquals(List.of("one", "two"), request.headers().allValues("x-multiple"));
            assertEquals(12, request.bodyPublisher().orElseThrow().contentLength());
            return new EmptyResponse(new ByteArrayInputStream(new byte[0]), request);
        }

        @Override
        protected CopilotWebSocketHandler openWebSocket(CopilotRequestContext ctx) {
            contexts.add(ctx);
            return legacy ? new LegacySocket(ctx, messages) : new ContextSocket(ctx, messages);
        }
    }

    private static class LegacySocket extends CopilotWebSocketHandler {
        protected final BlockingQueue<ReceivedMessage> messages;

        LegacySocket(CopilotRequestContext ctx, BlockingQueue<ReceivedMessage> messages) {
            super(ctx);
            this.messages = messages;
        }

        @Override
        public void sendRequestMessage(CopilotWebSocketMessage message) {
            messages.add(new ReceivedMessage(message, null));
        }
    }

    private static final class ContextSocket extends LegacySocket {
        ContextSocket(CopilotRequestContext ctx, BlockingQueue<ReceivedMessage> messages) {
            super(ctx, messages);
        }

        @Override
        public void sendRequestMessage(CopilotWebSocketMessage message, CopilotRequestContext ctx) {
            messages.add(new ReceivedMessage(message, ctx));
        }
    }

    @FunctionalInterface
    private interface Scenario {
        void run(ProtocolPeer peer) throws Exception;
    }

    @FunctionalInterface
    private interface Cleanup {
        void run() throws Exception;
    }

    private static Throwable cleanUp(Throwable primary, Cleanup action) {
        try {
            action.run();
        } catch (Exception | Error failure) {
            if (primary == null) {
                return failure;
            }
            if (failure != primary) {
                primary.addSuppressed(failure);
            }
        }
        return primary;
    }

    private static void rethrow(Throwable failure) throws Exception {
        if (failure instanceof Exception exception) {
            throw exception;
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }

    private static final class ProducerTask {
        private final CompletableFuture<Void> exited = new CompletableFuture<>();
        private final AtomicReference<String> requestId = new AtomicReference<>();

        @Override
        public String toString() {
            return "request=" + requestId.get() + ", exited=" + exited.isDone();
        }
    }

    private static final class ProducerTasks implements Executor, AutoCloseable {
        private final ExecutorService workers = Executors.newCachedThreadPool();
        private final List<ProducerTask> accepted = new CopyOnWriteArrayList<>();
        private final Map<String, CompletableFuture<ProducerTask>> requests = new ConcurrentHashMap<>();
        private final ThreadLocal<ProducerTask> current = new ThreadLocal<>();

        @Override
        public void execute(Runnable command) {
            var task = new ProducerTask();
            accepted.add(task);
            try {
                workers.execute(() -> {
                    current.set(task);
                    try {
                        command.run();
                        task.exited.complete(null);
                    } catch (RuntimeException | Error failure) {
                        task.exited.completeExceptionally(failure);
                        throw failure;
                    } finally {
                        current.remove();
                    }
                });
            } catch (RuntimeException | Error failure) {
                task.exited.completeExceptionally(failure);
                throw failure;
            }
        }

        void register(String requestId) {
            assertNull(requests.putIfAbsent(requestId, new CompletableFuture<>()), "Duplicate request: " + requestId);
        }

        void bind(String requestId) {
            var request = requests.get(requestId);
            assertNotNull(request, "Unregistered producer: " + requestId);
            var task = current.get();
            assertNotNull(task, "Handler did not run on the owned executor: " + requestId);
            assertTrue(task.requestId.compareAndSet(null, requestId), "Task already bound: " + task);
            assertTrue(request.complete(task), "Duplicate producer: " + requestId);
        }

        void await(String requestId) throws Exception {
            try {
                requests.get(requestId).get().exited.get();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted awaiting producer " + requestId + ": " + accepted,
                        failure);
            }
        }

        void awaitAll() throws Exception {
            CompletableFuture.allOf(accepted.stream().map(task -> task.exited).toArray(CompletableFuture<?>[]::new))
                    .get();
        }

        @Override
        public void close() throws Exception {
            workers.shutdown();
            assertTrue(workers.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS),
                    "Producer executor did not terminate: " + requests.keySet());
            awaitAll();
        }
    }

    private static final class ProtocolPeer implements AutoCloseable {
        private final ProducerTasks producers = new ProducerTasks();
        private final CopilotClient client;
        private final Socket socket;
        private final ArrayDeque<JsonNode> methods = new ArrayDeque<>();
        private final Map<Integer, JsonNode> responses = new LinkedHashMap<>();
        private final Map<Long, JsonNode> unanswered = new ConcurrentHashMap<>();
        private final Map<String, JsonNode> terminals = new ConcurrentHashMap<>();
        private final Set<String> acknowledgedTerminals = ConcurrentHashMap.newKeySet();
        private final CompletableFuture<Void> draining = new CompletableFuture<>();
        private final AtomicBoolean closing = new AtomicBoolean();
        private boolean failed;
        private int nextId = 100000;

        static void run(CopilotRequestHandler handler, Scenario scenario) throws Exception {
            try (var peer = new ProtocolPeer(handler)) {
                try {
                    scenario.run(peer);
                } catch (Exception | Error failure) {
                    peer.failed = true;
                    throw failure;
                }
            }
        }

        ProtocolPeer(CopilotRequestHandler handler) throws Exception {
            CopilotClient opening = null;
            Socket accepted = null;
            try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                listener.setSoTimeout(DEADLINE_SECONDS * 1000);
                var observed = new CopilotRequestHandler() {
                    @Override
                    protected HttpResponse<InputStream> sendRequest(HttpRequest request, CopilotRequestContext ctx)
                            throws Exception {
                        producers.bind(ctx.requestId());
                        return handler.sendRequest(request, ctx);
                    }

                    @Override
                    protected CopilotWebSocketHandler openWebSocket(CopilotRequestContext ctx) throws Exception {
                        producers.bind(ctx.requestId());
                        return handler.openWebSocket(ctx);
                    }
                };
                opening = new CopilotClient(new CopilotClientOptions().setMode(CopilotClientMode.CODING_AGENT)
                        .setRuntime(RuntimeConnection.forTcp("127.0.0.1", listener.getLocalPort()))
                        .setExecutor(producers).setModels(new ClientModelOptions().setRequestHandler(observed)));
                client = opening;
                var starting = client.start();
                accepted = listener.accept();
                socket = accepted;
                socket.setSoTimeout(DEADLINE_SECONDS * 1000);
                JsonNode connect = nextMethod();
                assertEquals("connect", connect.path("method").asText());
                respond(connect, MAPPER.valueToTree(Map.of("ok", true, "protocolVersion", 4, "version", "test")));
                JsonNode provider = nextMethod();
                assertEquals("llmInference.setProvider", provider.path("method").asText());
                respond(provider, MAPPER.valueToTree(Map.of("success", true)));
                starting.get(DEADLINE_SECONDS, TimeUnit.SECONDS);
            } catch (Exception | Error failure) {
                if (opening != null) {
                    var partialClient = opening;
                    cleanUp(failure, partialClient::close);
                }
                if (accepted != null) {
                    var partialSocket = accepted;
                    cleanUp(failure, partialSocket::close);
                }
                cleanUp(failure, producers::close);
                throw failure;
            }
        }

        void startRequest(String requestId, String invocationId, boolean websocket) throws Exception {
            assertFalse(closing.get(), "Request after fixture shutdown: " + requestId);
            producers.register(requestId);
            ObjectNode params = MAPPER.createObjectNode().put("requestId", requestId)
                    .put("method", websocket ? "GET" : "POST").put("url", "http://unused.test")
                    .put("sessionId", "session").put("agentId", "trajectory").put("parentAgentId", "parent")
                    .put("interactionType", "conversation-agent").put("transport", websocket ? "websocket" : "http");
            params.set("headers", MAPPER.valueToTree(Map.of("x-multiple", List.of("one", "two"))));
            if (invocationId != null) {
                params.put("agentInvocationId", invocationId);
            }
            expectSuccessfulResponse(request("llmInference.httpRequestStart", params));
        }

        int sendChunk(String requestId, String data, String invocationId, boolean end) throws Exception {
            return sendChunk(requestId, data, invocationId, end, false);
        }

        int sendChunk(String requestId, String data, String invocationId, boolean end, boolean binary)
                throws Exception {
            if (binary) {
                data = Base64.getEncoder().encodeToString(data.getBytes(StandardCharsets.UTF_8));
            }
            ObjectNode params = MAPPER.createObjectNode().put("requestId", requestId).put("data", data).put("end", end);
            params.put("binary", binary);
            if (invocationId != null) {
                params.put("agentInvocationId", invocationId);
            }
            return request("llmInference.httpRequestChunk", params);
        }

        Map<?, ?> pendingRequests() throws Exception {
            var future = (java.util.concurrent.CompletableFuture<?>) field(client, "connectionFuture");
            Object connection = future.get(DEADLINE_SECONDS, TimeUnit.SECONDS);
            JsonRpcClient rpc = (JsonRpcClient) fieldOfType(connection, JsonRpcClient.class);
            var handlers = (Map<?, ?>) field(rpc, "notificationHandlers");
            Object lambda = handlers.get("llmInference.httpRequestChunk");
            Object adapter = fieldOfType(lambda, LlmInferenceAdapter.class);
            return (Map<?, ?>) field(adapter, "pending");
        }

        private static Object field(Object owner, String name) throws Exception {
            for (Class<?> c = owner.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    var f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(owner);
                } catch (NoSuchFieldException e) {
                    // keep looking in the superclass
                }
            }
            throw new NoSuchFieldException(name);
        }

        private static Object fieldOfType(Object owner, Class<?> type) throws Exception {
            for (var f : owner.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                Object value = f.get(owner);
                if (type.isInstance(value)) {
                    return value;
                }
            }
            throw new NoSuchFieldException(type.getName() + " in " + owner.getClass());
        }

        int request(String method, JsonNode params) throws Exception {
            int id = nextId++;
            ObjectNode frame = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
            frame.set("params", params);
            write(frame);
            return id;
        }

        void expectSuccessfulResponse(int id) throws Exception {
            while (!responses.containsKey(id)) {
                receive();
            }
            JsonNode frame = responses.remove(id);
            assertFalse(frame.has("error"), frame.toString());
            assertTrue(frame.has("result"), frame.toString());
        }

        JsonNode nextMethod() throws Exception {
            while (methods.isEmpty()) {
                receive();
            }
            return methods.remove();
        }

        private void receive() throws Exception {
            JsonNode frame = readFrame();
            if (frame.has("method")) {
                assertNull(unanswered.putIfAbsent(frame.path("id").asLong(), frame), "Duplicate SDK request: " + frame);
                methods.add(frame);
            } else {
                assertFalse(frame.has("error"), frame.toString());
                assertTrue(frame.has("result"), frame.toString());
                assertNull(responses.putIfAbsent(frame.path("id").asInt(), frame), "Duplicate SDK response: " + frame);
            }
        }

        private JsonNode readFrame() throws Exception {
            InputStream in = socket.getInputStream();
            var header = new ByteArrayOutputStream();
            while (!header.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
                int b = in.read();
                assertNotEquals(-1, b, "Unexpected protocol EOF");
                header.write(b);
            }
            String text = header.toString(StandardCharsets.US_ASCII);
            int length = Integer.parseInt(text.split("\r\n")[0].split(":")[1].trim());
            byte[] body = in.readNBytes(length);
            assertEquals(length, body.length);
            return MAPPER.readTree(body);
        }

        void ack(JsonNode frame) throws Exception {
            respond(frame, MAPPER.valueToTree(Map.of("accepted", true)));
        }

        void registerTerminal(JsonNode frame) {
            assertEquals("llmInference.httpResponseChunk", frame.path("method").asText());
            assertTrue(frame.path("params").path("end").asBoolean(), frame.toString());
            String requestId = frame.path("params").path("requestId").asText();
            assertTrue(producers.requests.containsKey(requestId), "Unknown terminal request: " + frame);
            assertSame(frame, unanswered.get(frame.path("id").asLong()), "Terminal was not received on this peer");
            assertNull(terminals.putIfAbsent(requestId, frame), "Duplicate terminal: " + frame);
        }

        void ackTerminalAndAwaitProducer(JsonNode frame) throws Exception {
            registerTerminal(frame);
            ack(frame);
            producers.await(frame.path("params").path("requestId").asText());
        }

        void respond(JsonNode frame, JsonNode result) throws Exception {
            assertSame(frame, unanswered.remove(frame.path("id").asLong()), "Reply to an unknown SDK request");
            ObjectNode reply = MAPPER.createObjectNode().put("jsonrpc", "2.0");
            reply.set("id", frame.get("id"));
            reply.set("result", result);
            write(reply);
            if ("llmInference.httpResponseChunk".equals(frame.path("method").asText())
                    && frame.path("params").path("end").asBoolean()) {
                acknowledgedTerminals.add(frame.path("params").path("requestId").asText());
            }
        }

        void write(JsonNode frame) throws Exception {
            byte[] body = MAPPER.writeValueAsBytes(frame);
            var out = socket.getOutputStream();
            out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        }

        @Override
        public void close() throws Exception {
            if (!closing.compareAndSet(false, true)) {
                return;
            }
            boolean interrupted = Thread.interrupted();
            Throwable failure = null;
            try {
                if (!failed) {
                    failure = cleanUp(failure, this::awaitProducers);
                } else {
                    failure = cleanUp(failure, this::cancelAndAcknowledge);
                }
                failure = cleanUp(failure, () -> client.forceStop().get());
                failure = cleanUp(failure, producers::awaitAll);
                failure = cleanUp(failure, client::close);
                failure = cleanUp(failure, socket::close);
                failure = cleanUp(failure, producers::close);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            rethrow(failure);
        }

        private void awaitProducers() throws Exception {
            assertEquals(producers.requests.keySet(), terminals.keySet(), "Requests missing verified terminal frames");
            draining.complete(null);
            for (String requestId : producers.requests.keySet()) {
                producers.await(requestId);
            }
            producers.awaitAll();
        }

        private void cancelAndAcknowledge() throws Exception {
            for (String requestId : producers.requests.keySet()) {
                if (!acknowledgedTerminals.contains(requestId)) {
                    ObjectNode cancel = MAPPER.createObjectNode().put("requestId", requestId).put("cancel", true)
                            .put("end", true);
                    request("llmInference.httpRequestChunk", cancel);
                }
            }
            while (!acknowledgedTerminals.containsAll(producers.requests.keySet())) {
                for (JsonNode frame : new ArrayList<>(unanswered.values())) {
                    String method = frame.path("method").asText();
                    assertTrue(
                            method.equals("llmInference.httpResponseStart")
                                    || method.equals("llmInference.httpResponseChunk"),
                            "Unexpected cleanup RPC: " + frame);
                    ack(frame);
                    methods.remove(frame);
                }
                if (!acknowledgedTerminals.containsAll(producers.requests.keySet())) {
                    receive();
                }
            }
            producers.awaitAll();
        }
    }

    private record EmptyResponse(InputStream body, HttpRequest request) implements HttpResponse<InputStream> {
        @Override
        public int statusCode() {
            return 200;
        }
        @Override
        public Optional<HttpResponse<InputStream>> previousResponse() {
            return Optional.empty();
        }
        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of("x-response", List.of("present")), (name, value) -> true);
        }
        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }
        @Override
        public URI uri() {
            return request.uri();
        }
        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
