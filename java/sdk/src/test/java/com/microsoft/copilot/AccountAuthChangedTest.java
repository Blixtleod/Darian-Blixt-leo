/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.microsoft.copilot.generated.rpc.AccountLoginParams;
import com.microsoft.copilot.rpc.ClientGitHubOptions;
import com.microsoft.copilot.rpc.CopilotClientMode;
import com.microsoft.copilot.rpc.CopilotClientOptions;
import com.microsoft.copilot.rpc.RuntimeConnection;

/**
 * Verifies that {@link CopilotClient#onAuthChanged} reports this connection's
 * credential-free account state on login and logout.
 */
@Tag("e2e")
@Timeout(120)
public class AccountAuthChangedTest {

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
    void shouldNotifyCredentialFreeAuthStateOnLoginAndLogout() throws Exception {
        String token = "github_pat_java_auth_changed_" + UUID.randomUUID().toString().replace("-", "");
        String login = "java-auth-changed-" + UUID.randomUUID();
        ctx.initializeProxy();
        ctx.setCopilotUserByToken(token, login, "individual_pro", ctx.getProxyUrl(),
                "https://sdk-hydro-collector.example.com", "tracking-" + login);

        String home = Files.createTempDirectory(ctx.getWorkDir(), "auth-changed-home-").toString();
        Map<String, String> env = new HashMap<>(ctx.getEnvironment());
        env.put("COPILOT_DEBUG_GITHUB_API_URL", ctx.getProxyUrl());
        env.put("COPILOT_HOME", home);
        env.put("GH_CONFIG_DIR", home);
        env.put("XDG_CONFIG_HOME", home);
        env.put("XDG_STATE_HOME", home);
        env.put("GH_TOKEN", "");
        env.put("GITHUB_TOKEN", "");
        env.put("COPILOT_SDK_AUTH_TOKEN", "");
        env.put("COPILOT_DISABLE_KEYTAR", "1");
        CopilotClientOptions options = new CopilotClientOptions().setMode(CopilotClientMode.CODING_AGENT)
                .setRuntime(RuntimeConnection.forSpawnedStdio(ctx.getCliPath())
                        .setWorkingDirectory(ctx.getWorkDir().toString()).setEnvironment(env))
                .setGitHub(new ClientGitHubOptions().setUseLoggedInUser(false));

        try (CopilotClient client = new CopilotClient(options)) {
            var events = new LinkedBlockingQueue<AuthChange>();
            client.onAuthChanged(events::add);
            var removed = new AtomicInteger();
            client.onAuthChanged(event -> removed.incrementAndGet()).close();

            client.start().get();
            assertNull(client.getRpc().account.getCurrentAuth().get().authInfo());
            // The signed-out first load is reported so consumers can finish startup.
            AuthChange startup = events.take();
            assertNull(startup.authInfo());
            assertNull(startup.selectionId());

            client.getRpc().account.login(AccountLoginParams.builder().host("https://github.com").token(token).build())
                    .get();
            AuthChange signedIn = events.take();
            assertNotNull(signedIn.authInfo());
            assertEquals(login, signedIn.authInfo().get("login"));
            assertNotNull(signedIn.selectionId());

            client.getRpc().account.logoutCurrent().get();
            AuthChange signedOut = events.take();
            assertNull(signedOut.authInfo());
            assertNull(signedOut.selectionId());

            assertTrue(events.isEmpty());
            assertEquals(0, removed.get());
        }
    }
}
