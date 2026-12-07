/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

// AUTO-GENERATED FILE - DO NOT EDIT
// Generated from: api.schema.json

package com.microsoft.copilot.generated.rpc;

import com.microsoft.copilot.CopilotExperimental;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import javax.annotation.processing.Generated;

/**
 * API methods for the {@code accounts} namespace.
 *
 * @since 1.0.0
 */
@javax.annotation.processing.Generated("copilot-sdk-codegen")
public final class SessionAccountsApi {

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = RpcMapper.INSTANCE;

    private final RpcCaller caller;
    private final String sessionId;

    /** API methods for the {@code accounts.login} sub-namespace. */
    public final SessionAccountsLoginApi login;

    /** @param caller the RPC transport function */
    SessionAccountsApi(RpcCaller caller, String sessionId) {
        this.caller = caller;
        this.sessionId = sessionId;
        this.login = new SessionAccountsLoginApi(caller, sessionId);
    }

    /**
     * Reads the session's already-selected account, or null when none is resolved. Does not discover or apply credentials.
     *
     * @return a future that completes with the {@code Account} value,
     *     or {@code null} when the result is absent. Callers must handle the
     *     {@code null} completion value.
     *
     * @apiNote This method is experimental and may change in a future version.
     * @since 1.0.0
     */
    @CopilotExperimental
    public CompletableFuture<Account> getActive() {
        return caller.invoke("session.accounts.getActive", java.util.Map.of("sessionId", this.sessionId), Account.class);
    }

    /**
     * Gets validation errors from the most recent authentication attempt, not errors for a specific account.
     *
     * @apiNote This method is experimental and may change in a future version.
     * @since 1.0.0
     */
    @CopilotExperimental
    public CompletableFuture<List<AuthValidationError>> lastErrors() {
        return caller.invoke("session.accounts.lastErrors", java.util.Map.of("sessionId", this.sessionId), RpcMapper.INSTANCE.getTypeFactory().constructCollectionType(List.class, AuthValidationError.class));
    }

    /**
     * Switches to an available account by accountId. The runtime selects its credentials.
     * <p>
     * Note: the {@code sessionId} field in the params record is overridden
     * by the session-scoped wrapper; any value provided is ignored.
     *
     * @apiNote This method is experimental and may change in a future version.
     * @since 1.0.0
     */
    @CopilotExperimental
    public CompletableFuture<Void> setActive(SessionAccountsSetActiveParams params) {
        com.fasterxml.jackson.databind.node.ObjectNode _p = MAPPER.valueToTree(params);
        _p.put("sessionId", this.sessionId);
        return caller.invoke("session.accounts.setActive", _p, Void.class);
    }

    /**
     * Logs out the session's active account without selecting a fallback. Removes runtime-owned credentials without deleting externally owned credentials. To remove another saved account, use account.logout.
     *
     * @apiNote This method is experimental and may change in a future version.
     * @since 1.0.0
     */
    @CopilotExperimental
    public CompletableFuture<Boolean> logout() {
        return caller.invoke("session.accounts.logout", java.util.Map.of("sessionId", this.sessionId), Boolean.class);
    }

    /**
     * Installs and persists a GitHub authentication token for the given host and login. This credential shape is specific to GitHub, not a general token setter for every authentication provider.
     * <p>
     * Note: the {@code sessionId} field in the params record is overridden
     * by the session-scoped wrapper; any value provided is ignored.
     *
     * @apiNote This method is experimental and may change in a future version.
     * @since 1.0.0
     */
    @CopilotExperimental
    public CompletableFuture<Void> setCredentials(SessionAccountsSetCredentialsParams params) {
        com.fasterxml.jackson.databind.node.ObjectNode _p = MAPPER.valueToTree(params);
        _p.put("sessionId", this.sessionId);
        return caller.invoke("session.accounts.setCredentials", _p, Void.class);
    }

}
