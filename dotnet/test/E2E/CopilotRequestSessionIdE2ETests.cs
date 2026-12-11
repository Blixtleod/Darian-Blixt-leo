/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

using System.Diagnostics;
using System.Net.Http;
using Microsoft.Copilot.Test.Harness;
using Xunit;
using Xunit.Abstractions;

namespace Microsoft.Copilot.Test.E2E;

#pragma warning disable MCPSDK001 // The LLM inference surface is intentionally experimental.

/// <summary>
/// Asserts the runtime threads its session id into the LLM inference callback
/// for BOTH a CAPI session and a BYOK session. The callback alone services
/// every model-layer request — no upstream server, no CAPI proxy acting as the
/// inference endpoint — so the only source of <c>req.SessionId</c> is the
/// runtime's own per-client threading.
/// </summary>
public class CopilotRequestSessionIdE2ETests(E2ETestFixture fixture, ITestOutputHelper output)
    : E2ETestBase(fixture, "llm_inference_session_id", output)
{
    private CopilotClient CreateClientWith(RecordingRequestHandler provider) =>
        Ctx.CreateClient(options: new CopilotClientOptions
        {
            Mode = CopilotClientMode.CodingAgent,
            Runtime = RuntimeConnection.ForSpawnedStdio(),
            Models = new ClientModelOptions { RequestHandler = provider }
        });

    [Fact]
    [Trait(E2ETestTraits.Backend, E2ETestTraits.CapiOnly)]
    public async Task Threads_The_Session_Id_Into_A_Capi_Session_Inference_Request()
    {
        var provider = new RecordingRequestHandler();
        await using var client = CreateClientWith(provider);
        await client.StartAsync();

        var session = await Ctx.CreateSessionAsync(client, new CreateSessionOptions
        { Permissions = new SessionPermissionOptions { OnRequest = PermissionHandler.ApproveAll } });
        var capiSessionId = session.SessionId;

        string content;
        try
        {
            var msg = await session.SendAndWaitAsync(new MessageOptions { Prompt = "Say OK." }, timeout: Timeout.InfiniteTimeSpan);
            content = msg?.Data.Content ?? string.Empty;
        }
        finally
        {
            await session.DisposeAsync();
        }

        var inference = provider.InferenceRequests;
        Assert.NotEmpty(inference);
        Assert.All(inference, r =>
        {
            Assert.Equal(capiSessionId, r.SessionId);
            AssertAgentMetadata(r);
        });

        // Validate the final assistant response arrived (guards against truncated captures)
        Assert.Contains("OK from the synthetic", content);
    }

    [Fact]
    [Trait(E2ETestTraits.Backend, E2ETestTraits.SelfConfiguredBackend)]
    public async Task Threads_The_Session_Id_Into_A_Byok_Session_Inference_Request()
    {
        var provider = new RecordingRequestHandler();
        await using var client = CreateClientWith(provider);
        await client.StartAsync();

        var session = await Ctx.CreateSessionAsync(client, new CreateSessionOptions
        {
            GitHub = new SessionGitHubOptions { Capi = new CapiSessionOptions { Enabled = false } },  // BYOK providers require an explicit model id.
            Model = "claude-sonnet-5",
            Permissions = new SessionPermissionOptions { OnRequest = PermissionHandler.ApproveAll },
            Inference = ByokTestOptions.Inference(new ProviderConfig { Type = "openai", WireApi = "responses", BaseUrl = "https://byok.invalid/v1", ApiKey = "byok-secret", ModelId = "claude-sonnet-5", WireModel = "claude-sonnet-5", }, new SessionInferenceOptions { })
        });
        var byokSessionId = session.SessionId;

        string content;
        try
        {
            var msg = await session.SendAndWaitAsync(new MessageOptions { Prompt = "Say OK." }, timeout: Timeout.InfiniteTimeSpan);
            content = msg?.Data.Content ?? string.Empty;
        }
        finally
        {
            await session.DisposeAsync();
        }

        var inference = provider.InferenceRequests;
        Assert.NotEmpty(inference);
        Assert.All(inference, r =>
        {
            Assert.Equal(byokSessionId, r.SessionId);
            AssertAgentMetadata(r);
        });

        // Validate the final assistant response arrived (guards against truncated captures)
        Assert.Contains("OK from the synthetic", content);
    }

    [Theory]
    [InlineData(false, false)]
    [InlineData(true, false)]
#if NET
    [InlineData(true, true)]
#endif
    [Trait(E2ETestTraits.Backend, E2ETestTraits.CapiOnly)]
    public async Task Runs_The_Handler_Under_The_Chat_Span_Trace_Context(bool wirePropagation, bool suppressHttpClientPropagation)
    {
        const string CallerTracestate = "caller=request-handler";
        var telemetryPath = Path.Combine(Ctx.WorkDir, $"request-handler-trace-{wirePropagation}-{suppressHttpClientPropagation}.jsonl");
#if NET
        // Send through a real SocketsHttpHandler to a loopback upstream, so the upstream sees
        // exactly what HttpClient's trace context propagation puts on the wire.
        await using var upstream = new LoopbackModelUpstream();
        var socketsHandler = new SocketsHttpHandler { UseProxy = false };
        if (suppressHttpClientPropagation)
        {
            socketsHandler.ActivityHeadersPropagator = DistributedContextPropagator.CreateNoOutputPropagator();
        }

        using var httpClient = new HttpClient(socketsHandler);
        var provider = new RecordingRequestHandler(httpClient, upstream.BaseUri);
#else
        var provider = new RecordingRequestHandler(sendThroughBase: true);
#endif
        await using var client = Ctx.CreateClient(options: new CopilotClientOptions
        {
            Mode = CopilotClientMode.CodingAgent,
            Runtime = RuntimeConnection.ForSpawnedStdio(),
            Models = new ClientModelOptions { RequestHandler = provider },
            Observability = new ClientObservabilityOptions
            {
                Telemetry = new TelemetryConfig
                {
                    FilePath = telemetryPath,
                    ExporterType = "file",
                    SourceName = "dotnet-request-handler-trace-e2e",
                }
            }
        });
        await client.StartAsync();

        var session = await Ctx.CreateSessionAsync(client, new CreateSessionOptions
        {
            Permissions = new SessionPermissionOptions { OnRequest = PermissionHandler.ApproveAll },
            Experiments = new SessionExperimentOptions
            {
                Flags = new Dictionary<string, bool> { ["one_copilot_activation_telemetry"] = wirePropagation },
            },
        });
        string content;
        try
        {
            // Sample the caller so the chat span is exported; its tracestate flows to the handler too.
            using var caller = new Activity("request-handler-trace-e2e").SetIdFormat(ActivityIdFormat.W3C);
            caller.ActivityTraceFlags |= ActivityTraceFlags.Recorded;
            caller.TraceStateString = CallerTracestate;
            caller.Start();
            var msg = await session.SendAndWaitAsync(new MessageOptions { Prompt = "Say OK." }, timeout: Timeout.InfiniteTimeSpan);
            content = msg?.Data.Content ?? string.Empty;
        }
        finally
        {
            await session.DisposeAsync();
        }
        Assert.Contains("OK from the synthetic", content);

        // Stopping the client flushes the file exporter.
        await client.StopAsync();
        var chatSpans = (await TelemetryExportE2ETests.ReadTelemetryEntriesAsync(telemetryPath))
            .Where(entry => TelemetryExportE2ETests.GetTypeName(entry) == "span"
                && TelemetryExportE2ETests.IsSpanWithOperation(entry, "chat"))
            .ToList();

        var inference = provider.InferenceRequests;
        Assert.NotEmpty(inference);
        Assert.All(inference, r =>
        {
            // The handler runs under an Activity parented to the chat span, so
            // HttpClient and other instrumentation continue the model call's trace.
            Assert.Contains(chatSpans, span =>
                TelemetryExportE2ETests.GetTraceId(span) == r.ActivityTraceId
                && TelemetryExportE2ETests.GetSpanId(span) == r.ActivityParentSpanId);

            if (wirePropagation)
            {
                // With wire propagation, the runtime adds the chat span's context to the headers,
                // and overrides see it on the request they're given.
                Assert.StartsWith($"00-{r.ActivityTraceId}-{r.ActivityParentSpanId}-", r.ContextTraceparent);
                Assert.Equal(CallerTracestate, r.ContextTracestate);
                Assert.Equal(r.ContextTraceparent, r.ForwardedTraceparent);
            }
            else
            {
                Assert.Null(r.ContextTraceparent);
                Assert.Null(r.ContextTracestate);
                Assert.Null(r.ForwardedTraceparent);
            }

#if NET
            // On .NET, the base send removes the runtime's headers, so the upstream sees only
            // what HttpClient's propagator adds: nothing when suppressed, otherwise a child of
            // the handler's activity (not the chat span) carrying the same tracestate.
            if (suppressHttpClientPropagation)
            {
                Assert.Null(r.ReceivedTraceparent);
                Assert.Null(r.ReceivedTracestate);
            }
            else
            {
                Assert.StartsWith($"00-{r.ActivityTraceId}-", r.ReceivedTraceparent);
                Assert.NotEqual(r.ActivityParentSpanId, r.ReceivedTraceparent!.Split('-')[2]);
                Assert.Equal(CallerTracestate, r.ReceivedTracestate);
            }
#else
            Assert.False(suppressHttpClientPropagation);
            Assert.Equal(r.ContextTraceparent, r.ReceivedTraceparent);
            Assert.Equal(r.ContextTracestate, r.ReceivedTracestate);
#endif
        });
    }

    private static void AssertAgentMetadata(InterceptedRequest request)
    {
        Assert.False(string.IsNullOrEmpty(request.AgentId));
        Assert.False(string.IsNullOrEmpty(request.InteractionType));
    }
}
