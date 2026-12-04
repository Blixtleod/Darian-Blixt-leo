/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
#if NET
using System.Net.Sockets;
#endif
using System.Text;
using System.Text.RegularExpressions;

namespace Microsoft.Copilot.Test.E2E;

#pragma warning disable MCPSDK001 // The LLM inference surface is intentionally experimental.

/// <summary>
/// A <see cref="CopilotRequestHandler"/> subclass for e2e tests that records every
/// intercepted request (url + threaded session id) and fully replaces the
/// upstream call with a fabricated, well-formed response for every model-layer
/// endpoint, so an agent turn completes entirely off-network — no upstream
/// server and no CAPI proxy acting as the inference endpoint.
/// </summary>
/// <remarks>
/// <para>
/// This exercises the public extension surface end to end: a consumer subclasses
/// <see cref="CopilotRequestHandler"/> and overrides <see cref="SendRequestAsync"/> to
/// short-circuit the upstream HTTP call with any <see cref="HttpResponseMessage"/>
/// it likes. The base class streams that response back to the runtime.
/// </para>
/// <para>
/// All response bodies are emitted as raw JSON string literals rather than via
/// <c>JsonSerializer</c>: the test project disables reflection-based STJ on
/// net10.0 (<c>JsonSerializerIsReflectionEnabledByDefault=false</c>), so
/// serializing anonymous types would throw at runtime.
/// </para>
/// </remarks>
internal sealed class RecordingRequestHandler : CopilotRequestHandler
{
    internal const string SyntheticText = "OK from the synthetic stream.";

    /// <summary>Response header echoing the <c>traceparent</c> the upstream received.</summary>
    internal const string ReceivedTraceparentHeader = "X-Received-Traceparent";

    /// <summary>Response header echoing the <c>tracestate</c> the upstream received.</summary>
    internal const string ReceivedTracestateHeader = "X-Received-Tracestate";

    private static readonly Regex WantsStreamRegex = new("\"stream\"\\s*:\\s*true", RegexOptions.Compiled);

    private readonly ConcurrentQueue<InterceptedRequest> _records = new();
    private readonly bool _sendThroughBase;
    private readonly Uri? _upstream;

    /// <summary>Creates a handler that fabricates responses in place of the upstream call.</summary>
    public RecordingRequestHandler()
    {
    }

    /// <summary>
    /// Creates a handler that, when <paramref name="sendThroughBase"/> is set, sends each request
    /// through <c>base.SendRequestAsync</c> to an in-process upstream that fabricates the responses.
    /// </summary>
    public RecordingRequestHandler(bool sendThroughBase)
        : base(sendThroughBase ? new HttpClient(new SyntheticUpstream()) : null)
    {
        _sendThroughBase = sendThroughBase;
    }

    /// <summary>
    /// Creates a handler that sends each request through <c>base.SendRequestAsync</c> using
    /// <paramref name="httpClient"/>, redirected to the same path on <paramref name="upstream"/>.
    /// </summary>
    public RecordingRequestHandler(HttpClient httpClient, Uri upstream)
        : base(httpClient)
    {
        _sendThroughBase = true;
        _upstream = upstream;
    }

    public IReadOnlyCollection<InterceptedRequest> Records => _records;

    public IReadOnlyList<InterceptedRequest> InferenceRequests =>
        [.. _records.Where(r => IsInferenceUrl(r.Url))];

    protected override async Task<HttpResponseMessage> SendRequestAsync(HttpRequestMessage request, CopilotRequestContext ctx)
    {
        var url = request.RequestUri!.ToString();
        var bodyText = await ReadBodyAsync(request, ctx.CancellationToken).ConfigureAwait(false);
        var activity = Activity.Current;
        var forwardedTraceparent = GetHeader(request.Headers, "traceparent");

        HttpResponseMessage response;
        string? receivedTraceparent = null;
        string? receivedTracestate = null;
        if (_sendThroughBase)
        {
            if (_upstream is not null)
            {
                request.RequestUri = new Uri(_upstream, request.RequestUri!.PathAndQuery);
            }

            response = await base.SendRequestAsync(request, ctx).ConfigureAwait(false);
            receivedTraceparent = GetHeader(response.Headers, ReceivedTraceparentHeader);
            receivedTracestate = GetHeader(response.Headers, ReceivedTracestateHeader);
        }
        else
        {
            response = BuildResponse(url, bodyText);
        }

        _records.Enqueue(new InterceptedRequest(
            url,
            ctx.SessionId,
            ctx.AgentId,
            ctx.ParentAgentId,
            ctx.InteractionType,
            activity?.TraceId.ToHexString(),
            activity?.ParentSpanId.ToHexString(),
            ctx.Headers.TryGetValue("traceparent", out var contextTraceparent) ? string.Join(",", contextTraceparent) : null,
            ctx.Headers.TryGetValue("tracestate", out var contextTracestate) ? string.Join(",", contextTracestate) : null,
            forwardedTraceparent,
            receivedTraceparent,
            receivedTracestate,
            bodyText));

        return response;
    }

    private static string? GetHeader(HttpHeaders headers, string name) =>
        headers.TryGetValues(name, out var values) ? string.Join(",", values) : null;

    private static async Task<string> ReadBodyAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
        request.Content is null
            ? string.Empty
#if NET
            : await request.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
#else
            : await request.Content.ReadAsStringAsync().ConfigureAwait(false);
#endif

    private static HttpResponseMessage BuildResponse(string url, string bodyText) =>
        IsInferenceUrl(url)
            ? BuildInferenceResponse(url, bodyText)
            : BuildNonInferenceResponse(url);

    /// <summary>
    /// Builds an upstream's response to a request, echoing the trace context the upstream received
    /// in <see cref="ReceivedTraceparentHeader"/> and <see cref="ReceivedTracestateHeader"/>.
    /// </summary>
    internal static HttpResponseMessage BuildUpstreamResponse(string url, string bodyText, string? traceparent, string? tracestate)
    {
        var response = BuildResponse(url, bodyText);
        if (traceparent is not null)
        {
            response.Headers.TryAddWithoutValidation(ReceivedTraceparentHeader, traceparent);
        }

        if (tracestate is not null)
        {
            response.Headers.TryAddWithoutValidation(ReceivedTracestateHeader, tracestate);
        }

        return response;
    }

    private sealed class SyntheticUpstream : HttpMessageHandler
    {
        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            BuildUpstreamResponse(
                request.RequestUri!.ToString(),
                await ReadBodyAsync(request, cancellationToken).ConfigureAwait(false),
                GetHeader(request.Headers, "traceparent"),
                GetHeader(request.Headers, "tracestate"));
    }

    internal static bool IsInferenceUrl(string url)
    {
        var u = url.ToLowerInvariant();
        return u.EndsWith("/chat/completions", StringComparison.Ordinal)
            || u.EndsWith("/responses", StringComparison.Ordinal)
            || u.EndsWith("/v1/messages", StringComparison.Ordinal)
            || u.EndsWith("/messages", StringComparison.Ordinal);
    }

    /// <summary>
    /// Synthesizes a well-formed inference response so the agent turn completes.
    /// The runtime selects <c>/responses</c> for both the CAPI and BYOK sessions
    /// here; <c>/chat/completions</c> is handled too for robustness.
    /// </summary>
    private static HttpResponseMessage BuildInferenceResponse(string url, string bodyText)
    {
        var wantsStream = WantsStreamRegex.IsMatch(bodyText);
        var u = url.ToLowerInvariant();

        if (u.Contains("/responses", StringComparison.Ordinal))
        {
            return wantsStream
                ? Sse(string.Concat(ResponsesStreamEvents))
                : Json(BufferedResponseJson);
        }

        if (u.Contains("/chat/completions", StringComparison.Ordinal) && wantsStream)
        {
            return Sse(string.Concat(ChatCompletionStreamEvents));
        }

        if (u.EndsWith("/messages", StringComparison.Ordinal))
        {
            return wantsStream
                ? Sse(string.Concat(AnthropicStreamEvents))
                : Json(BufferedAnthropicMessageJson);
        }

        // /chat/completions non-streaming (and any other inference url) — buffered JSON.
        return Json(BufferedChatCompletionJson);
    }

    /// <summary>
    /// Serves the non-inference model-layer GETs/POSTs the runtime issues
    /// (catalog, model session, policy). These flow through the same callback
    /// but carry no session id (they happen outside an agent turn). Shared with
    /// the cancel/error e2e handlers so the turn can reach the inference step.
    /// </summary>
    internal static HttpResponseMessage BuildNonInferenceResponse(string url)
    {
        var u = url.ToLowerInvariant();
        if (u.EndsWith("/meta", StringComparison.Ordinal))
        {
            return Json(MetaCatalogJson);
        }

        if (u.EndsWith("/models", StringComparison.Ordinal))
        {
            return Json(ModelCatalogJson);
        }

        if (u.Contains("/models/session", StringComparison.Ordinal))
        {
            return Json("{}");
        }

        if (u.Contains("/policy", StringComparison.Ordinal))
        {
            return Json("{\"state\":\"enabled\"}");
        }

        return Json("{}");
    }

    internal static HttpResponseMessage Json(string body) => new(HttpStatusCode.OK)
    {
        Content = new StringContent(body, Encoding.UTF8, "application/json"),
    };

    private static HttpResponseMessage Sse(string body) => new(HttpStatusCode.OK)
    {
        Content = new StringContent(body, Encoding.UTF8, "text/event-stream"),
    };

    private static readonly string[] ResponsesStreamEvents =
    [
        "event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"resp_stub_1\",\"object\":\"response\",\"status\":\"in_progress\",\"output\":[]}}\n\n",
        "event: response.output_item.added\ndata: {\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[]}}\n\n",
        "event: response.content_part.added\ndata: {\"type\":\"response.content_part.added\",\"output_index\":0,\"content_index\":0,\"part\":{\"type\":\"output_text\",\"text\":\"\"}}\n\n",
        "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"" + SyntheticText + "\"}\n\n",
        "event: response.output_text.done\ndata: {\"type\":\"response.output_text.done\",\"output_index\":0,\"content_index\":0,\"text\":\"" + SyntheticText + "\"}\n\n",
        "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_stub_1\",\"object\":\"response\",\"status\":\"completed\",\"output\":[{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"" + SyntheticText + "\"}]}],\"usage\":{\"input_tokens\":5,\"output_tokens\":7,\"total_tokens\":12}}}\n\n",
    ];

    private static readonly string[] ChatCompletionStreamEvents =
    [
        "data: {\"id\":\"chatcmpl-stub-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"claude-sonnet-5\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":null}]}\n\n",
        "data: {\"id\":\"chatcmpl-stub-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"claude-sonnet-5\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + SyntheticText + "\"},\"finish_reason\":null}]}\n\n",
        "data: {\"id\":\"chatcmpl-stub-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"claude-sonnet-5\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":7,\"total_tokens\":12}}\n\n",
        "data: [DONE]\n\n",
    ];

    // Anthropic Messages streaming (SSE) sequence. Emitted when the runtime issues a
    // streaming /messages request (stream: true); the buffered JSON below is only valid
    // for non-streaming requests, and returning it for a streaming request makes the
    // runtime's Anthropic client fail with "stream ended without producing a Message".
    private static readonly string[] AnthropicStreamEvents =
    [
        "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_stub_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-sonnet-5\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n",
        "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n",
        "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"" + SyntheticText + "\"}}\n\n",
        "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n",
        "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":7}}\n\n",
        "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n",
    ];

    private static readonly string BufferedResponseJson =
        "{\"id\":\"resp_stub_1\",\"object\":\"response\",\"status\":\"completed\",\"output\":[{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"" + SyntheticText + "\"}]}],\"usage\":{\"input_tokens\":5,\"output_tokens\":7,\"total_tokens\":12}}";

    private static readonly string BufferedChatCompletionJson =
        "{\"id\":\"chatcmpl-stub-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"claude-sonnet-5\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"" + SyntheticText + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":7,\"total_tokens\":12}}";

    private static readonly string BufferedAnthropicMessageJson =
        "{\"id\":\"msg_stub_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-sonnet-5\",\"content\":[{\"type\":\"text\",\"text\":\"" + SyntheticText + "\"}],\"stop_reason\":\"end_turn\",\"stop_sequence\":null,\"usage\":{\"input_tokens\":5,\"output_tokens\":7}}";

    private const string ModelCatalogJson =
        "{\"data\":[{\"id\":\"claude-sonnet-5\",\"name\":\"Claude Sonnet 5\",\"object\":\"model\",\"vendor\":\"Anthropic\",\"version\":\"1\",\"preview\":false,\"model_picker_enabled\":true,\"capabilities\":{\"type\":\"chat\",\"family\":\"claude-sonnet-5\",\"tokenizer\":\"o200k_base\",\"limits\":{\"max_context_window_tokens\":200000,\"max_output_tokens\":8192},\"supports\":{\"streaming\":true,\"tool_calls\":true,\"parallel_tool_calls\":true,\"vision\":true}}}]}";

    /// <summary>The Auto tier metadata CAPI returns alongside the catalog from <c>GET /meta</c>.</summary>
    internal const string AutoMetadataJson =
        "{\"default_tier\":\"balance\",\"tiers\":["
        + "{\"id\":\"efficiency\",\"display_name\":\"Efficiency\",\"description\":\"Faster, lower-cost models\",\"type\":\"auto\",\"status\":{\"enabled\":true}},"
        + "{\"id\":\"balance\",\"display_name\":\"Balance\",\"description\":\"A balance of speed and capability\",\"type\":\"auto\",\"status\":{\"enabled\":true}},"
        + "{\"id\":\"intelligence\",\"display_name\":\"Intelligence\",\"description\":\"The most capable models\",\"type\":\"auto\",\"status\":{\"enabled\":true}}"
        + "]}";

    /// <summary>Wraps a <c>/models</c> catalog body in the CAPI <c>GET /meta</c> shape.</summary>
    internal static string MetaJson(string modelCatalogJson) =>
        "{\"models\":" + modelCatalogJson + ",\"auto\":" + AutoMetadataJson + "}";

    private static readonly string MetaCatalogJson = MetaJson(ModelCatalogJson);
}

/// <summary>A single request the callback intercepted.</summary>
/// <param name="ActivityTraceId">Trace id of <see cref="Activity.Current"/> while the handler ran.</param>
/// <param name="ActivityParentSpanId">Parent span id of <see cref="Activity.Current"/> while the handler ran.</param>
/// <param name="ContextTraceparent">The <c>traceparent</c> in <see cref="CopilotRequestContext.Headers"/>.</param>
/// <param name="ContextTracestate">The <c>tracestate</c> in <see cref="CopilotRequestContext.Headers"/>.</param>
/// <param name="ForwardedTraceparent">The <c>traceparent</c> on the request passed to <c>SendRequestAsync</c>.</param>
/// <param name="ReceivedTraceparent">The <c>traceparent</c> the upstream received, when the handler sends through the base.</param>
/// <param name="ReceivedTracestate">The <c>tracestate</c> the upstream received, when the handler sends through the base.</param>
internal sealed record InterceptedRequest(
    string Url,
    string? SessionId,
    string? AgentId,
    string? ParentAgentId,
    string? InteractionType,
    string? ActivityTraceId,
    string? ActivityParentSpanId,
    string? ContextTraceparent,
    string? ContextTracestate,
    string? ForwardedTraceparent,
    string? ReceivedTraceparent,
    string? ReceivedTracestate,
    string Body);

#if NET
/// <summary>
/// A loopback HTTP/1.1 upstream that answers each request with
/// <see cref="RecordingRequestHandler.BuildUpstreamResponse"/>, so a real
/// <see cref="HttpClient"/> (and its trace context propagation) sits between the
/// handler and the upstream.
/// </summary>
internal sealed class LoopbackModelUpstream : IAsyncDisposable
{
    private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
    private readonly CancellationTokenSource _cts = new();
    private readonly Task _loop;
    private readonly List<Task> _connections = [];

    public Uri BaseUri { get; }

    public LoopbackModelUpstream()
    {
        _listener.Start();
        BaseUri = new Uri($"http://127.0.0.1:{((IPEndPoint)_listener.LocalEndpoint).Port}/");
        _loop = AcceptLoopAsync(_cts.Token);
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch (SocketException) when (ct.IsCancellationRequested)
            {
                break;
            }

            _connections.Add(HandleConnectionAsync(client, ct));
        }
    }

    private async Task HandleConnectionAsync(TcpClient client, CancellationToken ct)
    {
        using var connection = client;
        try
        {
            var stream = client.GetStream();
            var head = new StringBuilder();
            var next = new byte[1];
            while (head.Length < 4 ||
                head[head.Length - 4] != '\r' || head[head.Length - 3] != '\n' ||
                head[head.Length - 2] != '\r' || head[head.Length - 1] != '\n')
            {
                if (await stream.ReadAsync(next, ct).ConfigureAwait(false) == 0)
                {
                    throw new EndOfStreamException("Upstream request ended before its headers.");
                }

                head.Append((char)next[0]);
            }

            var lines = head.ToString().Split("\r\n", StringSplitOptions.RemoveEmptyEntries);
            var headers = lines.Skip(1).Select(line => line.Split(':', 2))
                .ToDictionary(parts => parts[0], parts => parts[1].Trim(), StringComparer.OrdinalIgnoreCase);
            if (headers.ContainsKey("Transfer-Encoding"))
            {
                throw new InvalidDataException("The upstream fixture requires a fixed-length request body.");
            }

            var body = new byte[headers.TryGetValue("Content-Length", out var length)
                ? int.Parse(length, System.Globalization.CultureInfo.InvariantCulture) : 0];
            await stream.ReadExactlyAsync(body, ct).ConfigureAwait(false);

            using var response = RecordingRequestHandler.BuildUpstreamResponse(
                new Uri(BaseUri, lines[0].Split(' ')[1]).ToString(),
                Encoding.UTF8.GetString(body),
                headers.GetValueOrDefault("traceparent"),
                headers.GetValueOrDefault("tracestate"));
            var content = await response.Content.ReadAsByteArrayAsync(ct).ConfigureAwait(false);
            var responseHead = new StringBuilder()
                .Append($"HTTP/1.1 {(int)response.StatusCode} {response.ReasonPhrase}\r\n")
                .Append($"Content-Type: {response.Content.Headers.ContentType}\r\n")
                .Append($"Content-Length: {content.Length}\r\n")
                .Append("Connection: close\r\n");
            foreach (var (name, values) in response.Headers)
            {
                responseHead.Append($"{name}: {string.Join(",", values)}\r\n");
            }

            responseHead.Append("\r\n");
            await stream.WriteAsync(Encoding.ASCII.GetBytes(responseHead.ToString()), ct).ConfigureAwait(false);
            await stream.WriteAsync(content, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
        }
    }

    public async ValueTask DisposeAsync()
    {
        _cts.Cancel();
        _listener.Stop();
        try
        {
            await _loop.ConfigureAwait(false);
            await Task.WhenAll(_connections).ConfigureAwait(false);
        }
        finally
        {
            _cts.Dispose();
        }
    }
}
#endif
