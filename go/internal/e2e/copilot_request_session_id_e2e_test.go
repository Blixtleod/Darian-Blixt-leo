/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package e2e

import (
	"io"
	"net/http"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"testing"

	copilot "github.com/microsoft/copilot-sdk/go/v2"
	"github.com/microsoft/copilot-sdk/go/v2/internal/e2e/testharness"
)

type interceptedRequest struct {
	url             string
	sessionID       string
	agentID         string
	parentAgentID   string
	interactionType string
	traceparent     string
	tracestate      string
	body            string
}

// recordingTransport intercepts every model-layer request, records its URL and
// session ID (extracted from the CopilotRequestContext attached to the
// http.Request), and synthesizes a well-formed response so turns complete.
type recordingTransport struct {
	mu      sync.Mutex
	records []interceptedRequest
}

func (rt *recordingTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	rctx := copilot.RequestContextFrom(req)
	sessionID := ""
	agentID := ""
	parentAgentID := ""
	interactionType := ""
	traceparent := ""
	tracestate := ""
	if rctx != nil {
		sessionID = rctx.SessionID
		agentID = rctx.AgentID
		parentAgentID = rctx.ParentAgentID
		interactionType = rctx.InteractionType
		traceparent = rctx.Traceparent
		tracestate = rctx.Tracestate
	}
	bodyBytes := []byte(nil)
	if req.Body != nil {
		bodyBytes, _ = io.ReadAll(req.Body)
	}
	bodyText := string(bodyBytes)

	rt.mu.Lock()
	rt.records = append(rt.records, interceptedRequest{
		url:             req.URL.String(),
		sessionID:       sessionID,
		agentID:         agentID,
		parentAgentID:   parentAgentID,
		interactionType: interactionType,
		traceparent:     traceparent,
		tracestate:      tracestate,
		body:            bodyText,
	})
	rt.mu.Unlock()

	if isInferenceURL(req.URL.String()) {
		return buildInferenceResponse(req.URL.String(), bodyText), nil
	}
	return buildNonInferenceResponse(req.URL.String()), nil
}

func (rt *recordingTransport) inferenceRecords() []interceptedRequest {
	rt.mu.Lock()
	defer rt.mu.Unlock()
	var out []interceptedRequest
	for _, r := range rt.records {
		if isInferenceURL(r.url) {
			out = append(out, r)
		}
	}
	return out
}

func assertAgentMetadata(t *testing.T, r interceptedRequest) {
	t.Helper()
	if r.agentID == "" {
		t.Fatal("inference request must carry an agent id")
	}
	if r.interactionType == "" {
		t.Fatal("inference request must carry an interaction type")
	}
}

func TestCopilotRequestSessionID(t *testing.T) {
	t.Parallel()
	testharness.SkipIfInProcess(t, "an LLM inference provider is process-global in-process")
	ctx := testharness.NewTestContext(t)
	transport := &recordingTransport{}
	handler := &copilot.CopilotRequestHandler{Transport: transport}
	client := newCopilotRequestClient(ctx, handler)
	t.Cleanup(func() { client.ForceStop() })

	if err := client.Start(t.Context()); err != nil {
		t.Fatalf("Failed to start client: %v", err)
	}

	var capiSessionID string

	t.Run("threads session id into a CAPI session", func(t *testing.T) {
		session, err := client.CreateSession(t.Context(), &copilot.CreateSessionOptions{Permissions: copilot.SessionPermissionOptions{OnRequest: copilot.PermissionHandler.ApproveAll}})
		if err != nil {
			t.Fatalf("Failed to create session: %v", err)
		}
		capiSessionID = session.SessionID

		result, err := session.SendAndWait(testDeadlineContext(t), copilot.MessageOptions{Prompt: "Say OK."})
		if err != nil {
			t.Fatalf("send_and_wait failed: %v", err)
		}
		_ = session.Disconnect()

		inference := transport.inferenceRecords()
		if len(inference) == 0 {
			t.Fatal("Expected at least one intercepted inference request")
		}
		for _, r := range inference {
			if r.sessionID != capiSessionID {
				t.Fatalf("CAPI inference request must carry session id %q, got %q", capiSessionID, r.sessionID)
			}
			assertAgentMetadata(t, r)
		}

		// Validate the final assistant response arrived (guards against truncated captures)
		if !strings.Contains(assistantText(result), "OK from the synthetic") {
			t.Fatalf("Expected synthetic content in assistant reply, got %q", assistantText(result))
		}
	})

	t.Run("threads session id into a BYOK session", func(t *testing.T) {
		before := len(transport.inferenceRecords())
		session, err := client.CreateSession(t.Context(), &copilot.CreateSessionOptions{GitHub: copilot.SessionGitHubOptions{Capi: &copilot.CapiSessionOptions{Enabled: copilot.Bool(false)}}, Permissions: copilot.SessionPermissionOptions{OnRequest: copilot.PermissionHandler.ApproveAll}, Model: "claude-sonnet-5", Inference: byokInference(&copilot.ProviderConfig{
			Type:      "openai",
			WireAPI:   "responses",
			BaseURL:   "https://byok.invalid/v1",
			APIKey:    "byok-secret",
			ModelID:   "claude-sonnet-5",
			WireModel: "claude-sonnet-5",
		}, copilot.SessionInferenceOptions{}),
		})
		if err != nil {
			t.Fatalf("Failed to create BYOK session: %v", err)
		}
		byokSessionID := session.SessionID

		result, err := session.SendAndWait(testDeadlineContext(t), copilot.MessageOptions{Prompt: "Say OK."})
		if err != nil {
			t.Fatalf("send_and_wait failed: %v", err)
		}
		_ = session.Disconnect()

		inference := transport.inferenceRecords()
		if len(inference) <= before {
			t.Fatal("Expected at least one intercepted BYOK inference request")
		}
		for _, r := range inference[before:] {
			if r.sessionID != byokSessionID {
				t.Fatalf("BYOK inference request must carry session id %q, got %q", byokSessionID, r.sessionID)
			}
			assertAgentMetadata(t, r)
		}

		if byokSessionID == capiSessionID {
			t.Fatal("Expected per-session ids to differ between turns")
		}

		// Validate the final assistant response arrived (guards against truncated captures)
		if !strings.Contains(assistantText(result), "OK from the synthetic") {
			t.Fatalf("Expected synthetic content in assistant reply, got %q", assistantText(result))
		}
	})
}

// TestCopilotRequestTraceContext asserts the request handler receives the W3C
// trace context of the chat span the runtime exports for the inference call.
func TestCopilotRequestTraceContext(t *testing.T) {
	t.Parallel()
	testharness.SkipIfInProcess(t, "an LLM inference provider is process-global in-process")
	ctx := testharness.NewTestContext(t)
	telemetryPath := filepath.Join(ctx.WorkDir, "request-handler-trace.jsonl")
	transport := &recordingTransport{}
	client := ctx.NewClient(func(o *copilot.ClientOptions) {
		o.Models.RequestHandler = &copilot.CopilotRequestHandler{Transport: transport}
		o.Observability.Telemetry = &copilot.TelemetryConfig{
			FilePath:     telemetryPath,
			ExporterType: "file",
			SourceName:   "go-request-handler-trace-e2e",
		}
	})
	t.Cleanup(func() { client.ForceStop() })

	session, err := client.CreateSession(t.Context(), &copilot.CreateSessionOptions{Permissions: copilot.SessionPermissionOptions{OnRequest: copilot.PermissionHandler.ApproveAll}})
	if err != nil {
		t.Fatalf("Failed to create session: %v", err)
	}
	result, err := session.SendAndWait(testDeadlineContext(t), copilot.MessageOptions{Prompt: "Say OK."})
	if err != nil {
		t.Fatalf("send_and_wait failed: %v", err)
	}
	_ = session.Disconnect()
	if !strings.Contains(assistantText(result), "OK from the synthetic") {
		t.Fatalf("Expected synthetic content in assistant reply, got %q", assistantText(result))
	}

	// Stopping the client flushes the file exporter.
	if err := client.Stop(); err != nil {
		t.Logf("Stop returned: %v", err)
	}
	entries, err := readTelemetryEntries(t, telemetryPath)
	if err != nil {
		t.Fatalf("readTelemetryEntries failed: %v", err)
	}
	var spans []map[string]any
	for _, e := range entries {
		if telemetryType(e) == "span" {
			spans = append(spans, e)
		}
	}
	chatSpans := spansWithOperation(spans, "chat")

	inference := transport.inferenceRecords()
	if len(inference) == 0 {
		t.Fatal("Expected at least one intercepted inference request")
	}
	traceparentPattern := regexp.MustCompile(`^00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}$`)
	for _, r := range inference {
		parts := traceparentPattern.FindStringSubmatch(r.traceparent)
		if parts == nil {
			t.Fatalf("Unexpected traceparent %q", r.traceparent)
		}
		found := false
		for _, span := range chatSpans {
			if stringProp(span, "traceId") == parts[1] && stringProp(span, "spanId") == parts[2] {
				found = true
				break
			}
		}
		if !found {
			t.Fatalf("No exported chat span matches traceparent %q", r.traceparent)
		}
	}
}
