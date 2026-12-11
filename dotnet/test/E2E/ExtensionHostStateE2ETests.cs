/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

#if NET
using Microsoft.Copilot.Test.Harness;
using Xunit;
using Xunit.Abstractions;

namespace Microsoft.Copilot.Test.E2E;

public sealed class ExtensionHostStateE2ETests(E2ETestFixture fixture, ITestOutputHelper output)
    : E2ETestBase(fixture, "extension_host_state", output, replayOnly: true)
{
    private readonly ITestOutputHelper _output = output;

    [Fact]
    public async Task Retired_Observer_Does_Not_Block_Real_Notifications_After_Restart()
    {
        // Use the harness's 120-second completion bound once for the whole scenario.
        using var watchdog = new CancellationTokenSource(TimeSpan.FromSeconds(120));
        await using var owner = Ctx.CreateClient(new CopilotClientOptions
        {
            Mode = CopilotClientMode.CodingAgent,
            Runtime = RuntimeConnection.ForInProcess()
        });
        var oldId = Guid.NewGuid().ToString();
        var firstId = Guid.NewGuid().ToString();
        var secondId = Guid.NewGuid().ToString();
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var release = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var returned = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        using var retired = owner.OnExtensionHostStateChanged(async id =>
        {
            if (id != oldId) return;
            entered.TrySetResult();
            await release.Task;
            returned.TrySetResult();
        });
        try
        {
            await owner.StartAsync(watchdog.Token);
            await owner.SetExtensionHostStateNotificationsEnabledAsync(true, watchdog.Token);
            await using var oldSession = await Ctx.CreateSessionAsync(owner, new CreateSessionOptions
            {
                SessionId = oldId,
                EnableConfigDiscovery = false,
                Extensions = new() { Enabled = false },
                Permissions = new() { OnRequest = PermissionHandler.ApproveAll }
            });
            await entered.Task.WaitAsync(watchdog.Token);
            await owner.StopAsync();
            await owner.StartAsync(watchdog.Token);
            retired.Dispose();
            retired.Dispose();

            var trace = new List<string>();
            var seen = new HashSet<string>();
            var traceLock = new object();
            var failures = 0;
            var firstDelivered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var secondDelivered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            using var failing = owner.OnExtensionHostStateChanged(async id =>
            {
                if (id != firstId && id != secondId) return;
                Interlocked.Increment(ref failures);
                await Task.Yield();
                throw new InvalidOperationException("expected observer failure");
            });
            using var first = owner.OnExtensionHostStateChanged(async id =>
            {
                if (id != firstId && id != secondId) return;
                await owner.PingAsync(id, watchdog.Token);
                lock (traceLock)
                {
                    if (seen.Add(id + ":first")) trace.Add(id + ":first");
                }
            });
            using var second = owner.OnExtensionHostStateChanged(id =>
            {
                if (id != firstId && id != secondId) return;
                lock (traceLock)
                {
                    if (!seen.Add(id + ":second")) return;
                    trace.Add(id + ":second");
                    (id == firstId ? firstDelivered : secondDelivered).TrySetResult();
                }
            });
            var pong = await owner.PingAsync("restarted observer connection", watchdog.Token);
            Assert.Equal("pong: restarted observer connection", pong.Message);
            await owner.SetExtensionHostStateNotificationsEnabledAsync(true, watchdog.Token);
            await using var firstSession = await Ctx.CreateSessionAsync(owner, new CreateSessionOptions
            {
                SessionId = firstId,
                EnableConfigDiscovery = false,
                Extensions = new() { Enabled = false },
                Permissions = new() { OnRequest = PermissionHandler.ApproveAll }
            });
            await using var secondSession = await Ctx.CreateSessionAsync(owner, new CreateSessionOptions
            {
                SessionId = secondId,
                EnableConfigDiscovery = false,
                Extensions = new() { Enabled = false },
                Permissions = new() { OnRequest = PermissionHandler.ApproveAll }
            });
            await firstDelivered.Task.WaitAsync(watchdog.Token);
            await secondDelivered.Task.WaitAsync(watchdog.Token);
            lock (traceLock)
            {
                Assert.Equal([firstId + ":first", firstId + ":second", secondId + ":first", secondId + ":second"], trace);
            }
            Assert.True(Volatile.Read(ref failures) >= 2, "Both real notifications must pass the failing observer.");
            Assert.False(returned.Task.IsCompleted, "The retired observer must still wait when the new connection delivers.");
            release.TrySetResult();
            await returned.Task.WaitAsync(watchdog.Token);
            await owner.SetExtensionHostStateNotificationsEnabledAsync(false, watchdog.Token);
        }
        finally
        {
            retired.Dispose();
            release.TrySetResult();
            if (entered.Task.IsCompleted) await returned.Task;
        }
    }

    [Fact]
    public async Task Disposed_Duplicate_Is_Skipped_During_Real_Extension_State_Delivery()
    {
        using var watchdog = new CancellationTokenSource(TimeSpan.FromSeconds(60));
        await using var owner = Ctx.CreateClient(new CopilotClientOptions
        {
            Mode = CopilotClientMode.CodingAgent,
            Runtime = RuntimeConnection.ForInProcess()
        });
        await owner.StartAsync(watchdog.Token);
        var sessionId = Guid.NewGuid().ToString();
        var entered = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        var release = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var delivered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var observed = new List<string>();
        using var blocker = owner.OnExtensionHostStateChanged(id =>
        {
            if (id != sessionId) return;
            entered.TrySetResult(id);
            release.Task.GetAwaiter().GetResult();
        });
        Action<string> refresh = id =>
        {
            if (id == sessionId) observed.Add(id);
        };
        using var retired = owner.OnExtensionHostStateChanged(refresh);
        using var retained = owner.OnExtensionHostStateChanged(refresh);
        using var sentinel = owner.OnExtensionHostStateChanged(id =>
        {
            if (id == sessionId) delivered.TrySetResult();
        });
        try
        {
            await owner.SetExtensionHostStateNotificationsEnabledAsync(true, watchdog.Token);
            await using var session = await Ctx.CreateSessionAsync(owner, new CreateSessionOptions
            {
                SessionId = sessionId,
                EnableConfigDiscovery = false,
                Extensions = new() { Enabled = false },
                Permissions = new() { OnRequest = PermissionHandler.ApproveAll }
            });
            Assert.Equal(sessionId, await entered.Task.WaitAsync(watchdog.Token));
            retired.Dispose();
            retired.Dispose();
            release.TrySetResult();
            await delivered.Task.WaitAsync(watchdog.Token);
            Assert.Equal([sessionId], observed);
            var state = await session.Rpc.Extensions.ListAsync(watchdog.Token);
            Assert.Empty(state.Extensions);
            _output.WriteLine($"Changed session: {session.SessionId}");
            _output.WriteLine($"Extensions after opt-out: {state.Extensions.Count}");
            await owner.SetExtensionHostStateNotificationsEnabledAsync(false, watchdog.Token);
        }
        finally
        {
            release.TrySetResult();
        }
    }
}
#endif
