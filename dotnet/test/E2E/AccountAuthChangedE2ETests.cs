/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

using System.Reflection;
using System.Threading.Channels;
using Microsoft.Copilot.Rpc;
using Microsoft.Copilot.Test.Harness;
using Xunit;
using Xunit.Abstractions;

namespace Microsoft.Copilot.Test.E2E;

#pragma warning disable MCPSDK001

[Trait(E2ETestTraits.Backend, E2ETestTraits.CapiOnly)]
public class AccountAuthChangedE2ETests(E2ETestFixture fixture, ITestOutputHelper output) : E2ETestBase(fixture, "account-auth-changed", output)
{
    [Fact]
    public async Task ShouldNotifyCredentialFreeAuthStateOnLoginAndLogout()
    {
        var token = $"github_pat_dotnet_auth_changed_{Guid.NewGuid():N}";
        var login = $"dotnet-auth-changed-{Guid.NewGuid():N}";
        await Ctx.SetCopilotUserByTokenAsync(token, new CopilotUserConfig(
            Login: login,
            CopilotPlan: "individual_pro",
            Endpoints: new CopilotUserEndpoints(Api: Ctx.ProxyUrl, Telemetry: "https://sdk-hydro-collector.example.com"),
            AnalyticsTrackingId: $"tracking-{login}"));

        var home = Path.Join(Ctx.WorkDir, $"auth-changed-home-{Guid.NewGuid():N}");
        Directory.CreateDirectory(home);
        var env = new Dictionary<string, string>(Ctx.GetEnvironment())
        {
            ["COPILOT_DEBUG_GITHUB_API_URL"] = Ctx.ProxyUrl,
            ["COPILOT_HOME"] = home,
            ["GH_CONFIG_DIR"] = home,
            ["XDG_CONFIG_HOME"] = home,
            ["XDG_STATE_HOME"] = home,
            ["COPILOT_SDK_AUTH_TOKEN"] = "",
            ["GH_TOKEN"] = "",
            ["GITHUB_TOKEN"] = "",
            ["COPILOT_DISABLE_KEYTAR"] = "1",
        };
        var client = Ctx.CreateClient(options: new CopilotClientOptions
        {
            Mode = CopilotClientMode.CodingAgent,
            Runtime = RuntimeConnection.ForSpawnedStdio(),
            GitHub = new ClientGitHubOptions { UseLoggedInUser = false },
        }, autoInjectGitHubToken: false, environment: env);

        var events = Channel.CreateUnbounded<(AuthIdentity? AuthInfo, string? SelectionId)>();
        using var subscription = OnAuthChanged(client, change => events.Writer.TryWrite(change));
        var removed = 0;
        OnAuthChanged(client, _ => removed++).Dispose();

        await client.StartAsync();
        Assert.Null((await client.Rpc.Account.GetCurrentAuthAsync()).AuthInfo);
        // The signed-out first load is reported so consumers can finish startup.
        Assert.Equal((null, null), await events.Reader.ReadAsync());

        await client.Rpc.Account.LoginAsync("https://github.com", token);
        var signedIn = await events.Reader.ReadAsync();
        Assert.Equal(login, signedIn.AuthInfo?.Login);
        Assert.False(string.IsNullOrEmpty(signedIn.SelectionId));

        await client.Rpc.Account.LogoutCurrentAsync();
        Assert.Equal((null, null), await events.Reader.ReadAsync());

        Assert.False(events.Reader.TryRead(out _));
        Assert.Equal(0, removed);
    }

    // OnAuthChanged and its notification type are internal SDK plumbing.
    private static IDisposable OnAuthChanged(CopilotClient client, Action<(AuthIdentity?, string?)> observer)
    {
        var notificationType = typeof(CopilotClient).GetNestedType("AccountAuthChangedNotification", BindingFlags.NonPublic)!;
        var handler = typeof(AccountAuthChangedE2ETests)
            .GetMethod(nameof(CreateHandler), BindingFlags.Static | BindingFlags.NonPublic)!
            .MakeGenericMethod(notificationType)
            .Invoke(null, [observer]);
        return (IDisposable)typeof(CopilotClient)
            .GetMethod("OnAuthChanged", BindingFlags.Instance | BindingFlags.NonPublic)!
            .Invoke(client, [handler])!;
    }

    private static Func<T, Task> CreateHandler<T>(Action<(AuthIdentity?, string?)> observer) => notification =>
    {
        observer((
            (AuthIdentity?)typeof(T).GetProperty("AuthInfo")!.GetValue(notification),
            (string?)typeof(T).GetProperty("SelectionId")!.GetValue(notification)));
        return Task.CompletedTask;
    };
}
