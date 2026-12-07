/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.Copilot;
using Microsoft.Copilot.Rpc;
using Microsoft.Extensions.Logging;
using Xunit;

namespace Microsoft.Copilot.Test.Unit;

public class CanvasTests
{
    private static JsonSerializerOptions GetSerializerOptions()
    {
        var prop = typeof(CopilotClient).GetProperty(
            "SerializerOptionsForMessageFormatter",
            BindingFlags.NonPublic | BindingFlags.Static);
        var options = (JsonSerializerOptions?)prop?.GetValue(null);
        Assert.NotNull(options);
        return options!;
    }

    private static CopilotSession CreateSession()
    {
        var options = GetSerializerOptions();
        var rpcType = typeof(CopilotClient).Assembly.GetType("Microsoft.Copilot.JsonRpc");
        Assert.NotNull(rpcType);

        var inputStream = new MemoryStream();
        var outputStream = new MemoryStream();
        object? rpc;
        try
        {
            rpc = Activator.CreateInstance(
                rpcType!,
                BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic,
                binder: null,
                args: [inputStream, outputStream, options, null],
                culture: null);
            Assert.NotNull(rpc);
        }
        catch
        {
            inputStream.Dispose();
            outputStream.Dispose();
            throw;
        }

        var logger = new TestLogger();
        var ctor = typeof(CopilotSession).GetConstructor(
            BindingFlags.Instance | BindingFlags.NonPublic,
            binder: null,
            types: [typeof(string), rpcType!, typeof(ILogger), typeof(CopilotClient), typeof(string)],
            modifiers: null);
        Assert.NotNull(ctor);
        try
        {
            return (CopilotSession)ctor!.Invoke(["session-1", rpc, logger, new CopilotClient(new CopilotClientOptions { Mode = CopilotClientMode.CodingAgent }), null]);
        }
        catch
        {
            inputStream.Dispose();
            outputStream.Dispose();
            throw;
        }
    }

    private sealed class TestLogger : ILogger
    {
        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;

        public bool IsEnabled(LogLevel logLevel) => false;

        public void Log<TState>(
            LogLevel logLevel,
            EventId eventId,
            TState state,
            Exception? exception,
            Func<TState, Exception?, string> formatter)
        {
        }
    }

    private static void DispatchEvent(CopilotSession session, SessionEvent evt)
    {
        var method = typeof(CopilotSession).GetMethod(
            "DispatchEvent",
            BindingFlags.Instance | BindingFlags.NonPublic);
        Assert.NotNull(method);
        method!.Invoke(session, [evt]);
    }

    [Fact]
    public void SessionCanvasOpenedEvent_UpdatesOpenCanvasSnapshots()
    {
        var session = CreateSession();

        DispatchEvent(session, new SessionCanvasOpenedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasOpenedData { CanvasId = "", ExtensionId = "project:counter", InstanceId = "missing-canvas-id", } });
        DispatchEvent(session, new SessionCanvasOpenedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasOpenedData { CanvasId = "counter", ExtensionId = "project:counter", ExtensionName = "Counter Provider", InstanceId = "counter-1", Title = "Counter", Icon = "beaker", Status = "ready", Url = "https://example.test/counter", Input = JsonDocument.Parse("""{"seed":1}""").RootElement.Clone(), } });
        DispatchEvent(session, new SessionCanvasOpenedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasOpenedData { CanvasId = "logs", ExtensionId = "project:logs", InstanceId = "logs-1", Title = "Logs", } });

        Assert.Collection(
            session.OpenCanvases,
            canvas => Assert.Equal("counter-1", canvas.InstanceId),
            canvas => Assert.Equal("logs-1", canvas.InstanceId));

        DispatchEvent(session, new SessionCanvasOpenedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasOpenedData { CanvasId = "counter", ExtensionId = "project:counter", ExtensionName = "Counter Provider", InstanceId = "counter-1", Title = "Counter Updated", Icon = "beaker-filled", Status = "reconnected", Url = "https://example.test/counter-updated", Input = JsonDocument.Parse("""{"seed":2}""").RootElement.Clone(), } });

        Assert.Collection(
            session.OpenCanvases,
            canvas =>
            {
                Assert.Equal("counter-1", canvas.InstanceId);
                Assert.Equal("Counter Updated", canvas.Title);
                Assert.Equal("beaker-filled", canvas.Icon);
                Assert.Equal("reconnected", canvas.Status);
                Assert.Equal("https://example.test/counter-updated", canvas.Url);
                Assert.Equal(2, canvas.Input!.Value.GetProperty("seed").GetInt32());
            },
            canvas => Assert.Equal("logs-1", canvas.InstanceId));
    }

    [Fact]
    public void SessionCanvasClosedEvent_RemovesOpenCanvasSnapshots()
    {
        var session = CreateSession();

        DispatchEvent(session, new SessionCanvasOpenedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasOpenedData { CanvasId = "counter", ExtensionId = "project:counter", InstanceId = "counter-1", Title = "Counter", } });
        DispatchEvent(session, new SessionCanvasOpenedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasOpenedData { CanvasId = "logs", ExtensionId = "project:logs", InstanceId = "logs-1", Title = "Logs", } });

        Assert.Collection(
            session.OpenCanvases,
            canvas => Assert.Equal("counter-1", canvas.InstanceId),
            canvas => Assert.Equal("logs-1", canvas.InstanceId));

        // Closing one instance removes it; the other remains.
        DispatchEvent(session, new SessionCanvasClosedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasClosedData { CanvasId = "counter", ExtensionId = "project:counter", InstanceId = "counter-1", } });

        Assert.Collection(
            session.OpenCanvases,
            canvas => Assert.Equal("logs-1", canvas.InstanceId));

        // Closing an absent instance is a no-op (idempotent).
        DispatchEvent(session, new SessionCanvasClosedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasClosedData { CanvasId = "counter", ExtensionId = "project:counter", InstanceId = "counter-1", } });

        // A closed event with an empty instance id leaves the snapshot intact.
        DispatchEvent(session, new SessionCanvasClosedEvent
        { Id = Guid.NewGuid(), Timestamp = DateTimeOffset.UtcNow, Data = new SessionCanvasClosedData { CanvasId = "logs", ExtensionId = "project:logs", InstanceId = "", } });

        Assert.Collection(
            session.OpenCanvases,
            canvas => Assert.Equal("logs-1", canvas.InstanceId));
    }

    [Fact]
    public async Task CanvasHandlerBase_DefaultOnClose_Completes()
    {
        var handler = new TestHandler();
        await handler.OnCloseAsync(new CanvasCloseContext(new CanvasProviderCloseRequest(), CreateSession()), CancellationToken.None);
    }

    [Fact]
    public async Task CanvasHandlerBase_DefaultOnAction_ThrowsNoHandlerCanvasException()
    {
        var handler = new TestHandler();
        var ex = await Assert.ThrowsAsync<CanvasException>(
            () => handler.OnActionAsync(new CanvasActionContext(new CanvasProviderInvokeActionRequest(), CreateSession()), CancellationToken.None));
        Assert.Equal("canvas_action_no_handler", ex.Code);
    }

    [Fact]
    public void SessionConfig_Clone_CopiesCanvasFields()
    {
        var handler = new TestHandler();
        var declaration = new CanvasDeclaration { Id = "c1", DisplayName = "C", Description = "d" };
        var config = new CreateSessionOptions
        {
            Canvases = new SessionCanvasOptions
            {
                Definitions = new[]
        {
            declaration
        },
                RequestRenderer = true,
                Provider = new CanvasProviderIdentity
                {
                    Id = "app:builtin:window-1",
                    Name = "Built-in"
                },
                Handler = handler
            },
            Extensions = new SessionExtensionOptions
            {
                Enabled = true,
                Identity = new ExtensionInfo
                {
                    Source = "github-app",
                    Name = "demo"
                }
            }
        };

        var clone = config.Clone();

        Assert.NotNull(clone.Canvases.Definitions);
        Assert.Single(clone.Canvases.Definitions!);
        Assert.Equal("c1", clone.Canvases.Definitions![0].Id);
        Assert.True(clone.Canvases.RequestRenderer);
        Assert.True(clone.Extensions.Enabled);
        Assert.NotNull(clone.Extensions.Identity);
        Assert.Equal("github-app", clone.Extensions.Identity!.Source);
        Assert.NotNull(clone.Canvases.Provider);
        Assert.Equal("app:builtin:window-1", clone.Canvases.Provider!.Id);
        Assert.Same(handler, clone.Canvases.Handler);

        // Mutating the clone's list does not affect the original.
        clone.Canvases.Definitions!.Add(new CanvasDeclaration { Id = "c2", DisplayName = "C2", Description = "d2" });
        Assert.Single(config.Canvases.Definitions!);
    }

    [Fact]
    public void ResumeSessionConfig_Clone_CopiesCanvasFields()
    {
        var handler = new TestHandler();
        var config = new ResumeSessionOptions
        {
            Canvases = new ResumeSessionCanvasOptions
            {
                Definitions = new[]
        {
            new CanvasDeclaration
            {
                Id = "c1",
                DisplayName = "C",
                Description = "d"
            }
        },
                RequestRenderer = true,
                Provider = new CanvasProviderIdentity
                {
                    Id = "app:builtin:window-2"
                },
                Handler = handler
            },
            Extensions = new SessionExtensionOptions
            {
                Identity = new ExtensionInfo
                {
                    Source = "s",
                    Name = "n"
                }
            }
        };

        var clone = config.Clone();

        Assert.NotNull(clone.Canvases.Definitions);
        Assert.Single(clone.Canvases.Definitions!);
        Assert.True(clone.Canvases.RequestRenderer);
        Assert.NotNull(clone.Extensions.Identity);
        Assert.NotNull(clone.Canvases.Provider);
        Assert.Equal("app:builtin:window-2", clone.Canvases.Provider!.Id);
        Assert.Same(handler, clone.Canvases.Handler);
    }

    private sealed class TestHandler : CanvasHandlerBase
    {
        public override Task<CanvasProviderOpenResult> OnOpenAsync(CanvasOpenContext context, CancellationToken cancellationToken)
            => Task.FromResult(new CanvasProviderOpenResult { Url = "https://example.com" });
    }

    private static Rpc.ICanvasHandler InstallCanvasHandler(CopilotSession session, ICanvasHandler handler)
    {
        var setMethod = typeof(CopilotSession).GetMethod(
            "SetCanvasHandler",
            BindingFlags.Instance | BindingFlags.NonPublic);
        Assert.NotNull(setMethod);
        setMethod!.Invoke(session, [handler]);

        var apisProp = typeof(CopilotSession).GetProperty(
            "ClientSessionApis",
            BindingFlags.Instance | BindingFlags.NonPublic);
        Assert.NotNull(apisProp);
        var apis = apisProp!.GetValue(session);
        Assert.NotNull(apis);
        var canvasProp = apis!.GetType().GetProperty("Canvas");
        Assert.NotNull(canvasProp);
        var adapter = canvasProp!.GetValue(apis) as Rpc.ICanvasHandler;
        Assert.NotNull(adapter);
        return adapter!;
    }

    [Fact]
    public async Task CanvasHandler_CallbacksReceiveSessionAndWorkingDirectory()
    {
        var session = CreateSession();
        CanvasOpenContext? openCtx = null;
        CanvasActionContext? actionCtx = null;
        CanvasCloseContext? closeCtx = null;

        var handler = new SessionContextCanvasHandler(
            ctx => openCtx = ctx,
            ctx => actionCtx = ctx,
            ctx => closeCtx = ctx);
        var adapter = InstallCanvasHandler(session, handler);
        var wireSession = new CanvasSessionContext { WorkingDirectory = "/workspace/dotnet" };

        await adapter.OpenAsync(new CanvasProviderOpenRequest
        {
            SessionId = session.SessionId,
            ExtensionId = "project:ctx",
            CanvasId = "ctx",
            InstanceId = "ctx-1",
            Session = wireSession,
        });
        var invokeResult = await adapter.InvokeAsync(new CanvasProviderInvokeActionRequest
        {
            SessionId = session.SessionId,
            ExtensionId = "project:ctx",
            CanvasId = "ctx",
            InstanceId = "ctx-1",
            ActionName = "inspect",
            Session = wireSession,
        });
        await adapter.CloseAsync(new CanvasProviderCloseRequest
        {
            SessionId = session.SessionId,
            ExtensionId = "project:ctx",
            CanvasId = "ctx",
            InstanceId = "ctx-1",
            Session = wireSession,
        });

        Assert.NotNull(openCtx);
        Assert.Same(session, openCtx!.Session);
        Assert.Equal("/workspace/dotnet", openCtx.WorkingDirectory);

        Assert.NotNull(actionCtx);
        Assert.Same(session, actionCtx!.Session);
        Assert.Equal("/workspace/dotnet", actionCtx.WorkingDirectory);

        Assert.NotNull(closeCtx);
        Assert.Same(session, closeCtx!.Session);
        Assert.Equal("/workspace/dotnet", closeCtx.WorkingDirectory);

        var invokeElement = Assert.IsType<JsonElement>(invokeResult);
        Assert.Equal(session.SessionId, invokeElement.GetProperty("sessionId").GetString());
    }

    [Fact]
    public void CanvasContexts_ExposeEveryWireRequestPropertyExceptSession()
    {
        static void AssertCovers(Type contextType, Type wireType)
        {
            var wireProps = wireType
                .GetProperties(BindingFlags.Public | BindingFlags.Instance)
                .Select(p => p.Name)
                .Where(name => name != nameof(CanvasProviderOpenRequest.Session))
                .OrderBy(name => name, StringComparer.Ordinal)
                .ToArray();
            var ctxProps = contextType
                .GetProperties(BindingFlags.Public | BindingFlags.Instance)
                .Select(p => p.Name)
                .Where(name => name != nameof(CanvasOpenContext.Session) && name != nameof(CanvasOpenContext.WorkingDirectory))
                .OrderBy(name => name, StringComparer.Ordinal)
                .ToArray();
            Assert.Equal(wireProps, ctxProps);
        }

        AssertCovers(typeof(CanvasOpenContext), typeof(CanvasProviderOpenRequest));
        AssertCovers(typeof(CanvasCloseContext), typeof(CanvasProviderCloseRequest));
        AssertCovers(typeof(CanvasActionContext), typeof(CanvasProviderInvokeActionRequest));
    }

    private sealed class SessionContextCanvasHandler(
        Action<CanvasOpenContext> onOpen,
        Action<CanvasActionContext> onAction,
        Action<CanvasCloseContext> onClose) : CanvasHandlerBase
    {
        public override Task<CanvasProviderOpenResult> OnOpenAsync(CanvasOpenContext context, CancellationToken cancellationToken = default)
        {
            onOpen(context);
            return Task.FromResult(new CanvasProviderOpenResult { Url = "https://example.com/ctx" });
        }

        public override Task<object?> OnActionAsync(CanvasActionContext context, CancellationToken cancellationToken = default)
        {
            onAction(context);
            return Task.FromResult<object?>(new JsonObject { ["sessionId"] = context.Session.SessionId });
        }

        public override Task OnCloseAsync(CanvasCloseContext context, CancellationToken cancellationToken = default)
        {
            onClose(context);
            return Task.CompletedTask;
        }
    }
}
