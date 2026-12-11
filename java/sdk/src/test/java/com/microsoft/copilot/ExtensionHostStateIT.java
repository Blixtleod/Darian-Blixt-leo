/* Copyright (c) Microsoft Corporation. All rights reserved. */
package com.microsoft.copilot;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.microsoft.copilot.rpc.CopilotClientMode;
import com.microsoft.copilot.rpc.CopilotClientOptions;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.PermissionHandler;
import com.microsoft.copilot.rpc.RuntimeConnection;
import com.microsoft.copilot.rpc.SessionExtensionOptions;
import com.microsoft.copilot.rpc.SessionPermissionOptions;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@AllowCopilotExperimental
@Timeout(120)
class ExtensionHostStateIT {
    @Test
    void skipsDisposedDuplicateObserverDuringRealRuntimeDelivery() throws Exception {
        var entered = new CompletableFuture<String>();
        var release = new CompletableFuture<Void>();
        var delivered = new CompletableFuture<String>();
        var observed = new CopyOnWriteArrayList<String>();
        // Later notifications are separate dispatcher passes, outside this assertion.
        var delivery = new AtomicInteger();
        var expectedSessionId = UUID.randomUUID().toString();
        try (var ctx = E2ETestContext.create();
                var client = ctx.createClient(new CopilotClientOptions().setMode(CopilotClientMode.CODING_AGENT)
                        .setRuntime(RuntimeConnection.forInProcess()))) {
            ctx.initializeProxy();
            Function<String, CompletionStage<?>> duplicate = sessionId -> {
                if (delivery.get() == 1) {
                    observed.add(sessionId);
                }
                return CompletableFuture.completedFuture(null);
            };
            try (var first = client.onExtensionHostStateChangedAsync(sessionId -> {
                if (delivery.incrementAndGet() == 1) {
                    entered.complete(sessionId);
                    return release.thenCompose(ignored -> client.ping(sessionId));
                }
                return CompletableFuture.completedFuture(null);
            });
                    var retired = client.onExtensionHostStateChangedAsync(duplicate);
                    var retained = client.onExtensionHostStateChangedAsync(duplicate);
                    var sentinel = client.onExtensionHostStateChanged(sessionId -> {
                        if (delivery.get() == 1) {
                            delivered.complete(sessionId);
                        }
                    })) {
                try {
                    client.setExtensionHostStateNotificationsEnabled(false).get();
                    client.setExtensionHostStateNotificationsEnabled(true).get();
                    var creating = client.createSession(new CreateSessionOptions().setSessionId(expectedSessionId)
                            .setWorkingDirectory(ctx.getWorkDir().toString()).setEnableConfigDiscovery(false)
                            .setExtensions(new SessionExtensionOptions().setEnabled(false)).setPermissions(
                                    new SessionPermissionOptions().setOnRequest(PermissionHandler.APPROVE_ALL)));
                    try {
                        assertEquals(expectedSessionId, entered.get());
                        retired.close();
                        retired.close();
                        release.complete(null);
                        assertEquals(expectedSessionId, delivered.get());
                        assertEquals(List.of(expectedSessionId), List.copyOf(observed));
                    } finally {
                        release.complete(null);
                        try (var session = creating.get()) {
                            assertEquals(expectedSessionId, session.getSessionId());
                            System.out.println("Extension state changed: " + session.getSessionId());
                        }
                    }
                    client.setExtensionHostStateNotificationsEnabled(false).get();
                } finally {
                    release.complete(null);
                }
            }
        }
    }
}
