/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;
import com.microsoft.copilot.rpc.CapiSessionOptions;
import com.microsoft.copilot.rpc.SessionGitHubOptions;

import org.junit.jupiter.api.Tag;

import static com.microsoft.copilot.CopilotRequestTestSupport.SYNTHETIC_TEXT;
import static com.microsoft.copilot.CopilotRequestTestSupport.assistantText;
import static com.microsoft.copilot.CopilotRequestTestSupport.newLlmClient;
import static com.microsoft.copilot.CopilotRequestTestSupport.setupCapiAuth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.copilot.CopilotRequestTestSupport.InterceptedRequest;
import com.microsoft.copilot.CopilotRequestTestSupport.RecordingRequestHandler;
import com.microsoft.copilot.generated.AssistantMessageEvent;
import com.microsoft.copilot.rpc.ClientModelOptions;
import com.microsoft.copilot.rpc.ClientObservabilityOptions;
import com.microsoft.copilot.rpc.CopilotClientMode;
import com.microsoft.copilot.rpc.CopilotClientOptions;
import com.microsoft.copilot.rpc.MessageOptions;
import com.microsoft.copilot.rpc.PermissionHandler;
import com.microsoft.copilot.rpc.ProviderConfig;
import com.microsoft.copilot.rpc.RuntimeConnection;
import com.microsoft.copilot.rpc.TelemetryConfig;

/**
 * Verifies that the triggering session id is threaded into every inference
 * request context, for both CAPI and BYOK sessions, and that per-session ids
 * differ, and that inference request contexts carry the exported chat span's
 * trace context.
 */
@Tag("e2e")
public class CopilotRequestSessionIdE2ETest {

    private static E2ETestContext ctx;

    @BeforeAll
    static void setup() throws Exception {
        ctx = E2ETestContext.create();
    }

    @AfterAll
    static void teardown() throws Exception {
        if (ctx != null) {
            ctx.close();
        }
    }

    @Test
    void threadsSessionIdForCapiAndByok() throws Exception {
        setupCapiAuth(ctx);
        RecordingRequestHandler handler = new RecordingRequestHandler(SYNTHETIC_TEXT);

        try (CopilotClient client = newLlmClient(ctx, handler)) {
            // CAPI session.
            CopilotSession capiSession = client.createSession(ctx.newSessionConfig().setPermissions(
                    ctx.newSessionConfig().getPermissions().setOnRequest(PermissionHandler.APPROVE_ALL))).get();
            String capiSessionId = capiSession.getSessionId();

            AssistantMessageEvent capiResult = capiSession.sendAndWait(new MessageOptions().setPrompt("Say OK."))
                    .get(60, TimeUnit.SECONDS);
            capiSession.close();

            List<InterceptedRequest> capiInference = handler.inferenceRequests();
            assertFalse(capiInference.isEmpty(), "Expected at least one intercepted inference request");
            for (InterceptedRequest r : capiInference) {
                assertEquals(capiSessionId, r.sessionId(), "CAPI inference request must carry the session id");
                assertAgentMetadata(r);
            }
            assertTrue(assistantText(capiResult).contains("OK from the synthetic"),
                    "Expected synthetic content in CAPI assistant reply, got " + assistantText(capiResult));

            // BYOK session.
            int before = handler.inferenceRequests().size();
            ProviderConfig provider = new ProviderConfig().setType("openai").setWireApi("responses")
                    .setBaseUrl("https://byok.invalid/v1").setApiKey("byok-secret").setModelId("claude-sonnet-5")
                    .setWireModel("claude-sonnet-5");
            CopilotSession byokSession = client
                    .createSession(ctx.newSessionConfig().setModel("claude-sonnet-5")
                            .setPermissions(
                                    ctx.newSessionConfig().getPermissions().setOnRequest(PermissionHandler.APPROVE_ALL))
                            .setInference(ByokTestOptions.inference(ctx.newSessionConfig().getInference(), provider))
                            .setGitHub(new SessionGitHubOptions().setCapi(new CapiSessionOptions().setEnabled(false))))
                    .get();
            String byokSessionId = byokSession.getSessionId();

            AssistantMessageEvent byokResult = byokSession.sendAndWait(new MessageOptions().setPrompt("Say OK."))
                    .get(60, TimeUnit.SECONDS);
            byokSession.close();

            List<InterceptedRequest> byokInference = handler.inferenceRequests();
            assertTrue(byokInference.size() > before, "Expected at least one intercepted BYOK inference request");
            for (InterceptedRequest r : byokInference.subList(before, byokInference.size())) {
                assertEquals(byokSessionId, r.sessionId(), "BYOK inference request must carry the session id");
                assertAgentMetadata(r);
            }
            assertNotEquals(capiSessionId, byokSessionId, "Expected per-session ids to differ between turns");
            assertTrue(assistantText(byokResult).contains("OK from the synthetic"),
                    "Expected synthetic content in BYOK assistant reply, got " + assistantText(byokResult));
        }
    }

    @Test
    void reportsChatSpanTraceparentToHandler() throws Exception {
        setupCapiAuth(ctx);
        RecordingRequestHandler handler = new RecordingRequestHandler(SYNTHETIC_TEXT);
        Path telemetryPath = ctx.getWorkDir().resolve("request-handler-trace.jsonl");
        CopilotClientOptions options = new CopilotClientOptions().setMode(CopilotClientMode.CODING_AGENT)
                .setRuntime(RuntimeConnection.forSpawnedStdio(ctx.getCliPath()))
                .setModels(new ClientModelOptions().setRequestHandler(handler))
                .setObservability(new ClientObservabilityOptions()
                        .setTelemetry(new TelemetryConfig().setFilePath(telemetryPath.toString())
                                .setExporterType("file").setSourceName("java-request-handler-trace-e2e")));

        try (CopilotClient client = ctx.createClient(options)) {
            CopilotSession session = client.createSession(ctx.newSessionConfig().setPermissions(
                    ctx.newSessionConfig().getPermissions().setOnRequest(PermissionHandler.APPROVE_ALL))).get();
            AssistantMessageEvent result;
            try {
                result = session.sendAndWait(new MessageOptions().setPrompt("Say OK.")).get(60, TimeUnit.SECONDS);
            } finally {
                session.close();
            }
            assertTrue(assistantText(result).contains("OK from the synthetic"),
                    "Expected synthetic content in assistant reply, got " + assistantText(result));
            // Stopping the client flushes the file exporter.
            client.stop().get(30, TimeUnit.SECONDS);
        }

        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> chatSpans = new ArrayList<>();
        for (String line : Files.readAllLines(telemetryPath)) {
            if (!line.isBlank()) {
                JsonNode entry = mapper.readTree(line);
                if ("span".equals(entry.path("type").asText())
                        && "chat".equals(entry.path("attributes").path("gen_ai.operation.name").asText())) {
                    chatSpans.add(entry);
                }
            }
        }

        List<InterceptedRequest> inference = handler.inferenceRequests();
        assertFalse(inference.isEmpty(), "Expected at least one intercepted inference request");
        Pattern traceparentPattern = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}");
        for (InterceptedRequest r : inference) {
            Matcher match = traceparentPattern.matcher(r.traceparent() != null ? r.traceparent() : "");
            assertTrue(match.matches(), "Unexpected traceparent " + r.traceparent());
            String traceId = match.group(1);
            String spanId = match.group(2);
            assertTrue(
                    chatSpans.stream()
                            .anyMatch(span -> traceId.equals(span.path("traceId").asText())
                                    && spanId.equals(span.path("spanId").asText())),
                    "No exported chat span matches traceparent " + r.traceparent());
        }
    }

    private static void assertAgentMetadata(InterceptedRequest request) {
        assertNotNull(request.agentId(), "Inference request must carry an agent id");
        assertFalse(request.agentId().isEmpty(), "Inference request must carry an agent id");
        assertNotNull(request.agentInvocationId(), "Inference request must carry an invocation id");
        assertFalse(request.agentInvocationId().isEmpty(), "Inference request must carry an invocation id");
        assertNotEquals(request.agentId(), request.agentInvocationId(), "Invocation and agent ids must differ");
        assertNotNull(request.interactionType(), "Inference request must carry an interaction type");
        assertFalse(request.interactionType().isEmpty(), "Inference request must carry an interaction type");
    }
}
