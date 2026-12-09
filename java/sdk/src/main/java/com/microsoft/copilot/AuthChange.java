/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import java.util.Map;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Internal {@code account.authChanged} payload. {@code authInfo} keeps every
 * credential-free wire field, and {@code selectionId} is the account's
 * {@code account.getAllUsers} selection ID. Both are {@code null} when no
 * account is signed in.
 */
record AuthChange(Map<String, Object> authInfo, String selectionId) {

    static AuthChange fromParams(JsonNode params) {
        JsonNode authInfo = params != null ? params.get("authInfo") : null;
        JsonNode selectionId = params != null ? params.get("selectionId") : null;
        return new AuthChange(authInfo == null || authInfo.isNull()
                ? null
                : JsonRpcClient.getObjectMapper().convertValue(authInfo, new TypeReference<Map<String, Object>>() {
                }), selectionId == null || selectionId.isNull() ? null : selectionId.asText());
    }
}
