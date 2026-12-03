/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.copilot.generated.UserMessageDelivery;
import com.microsoft.copilot.generated.UserMessageEvent.UserMessageEventData;

class ClientTurnIdCompatibilityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void userMessageBuilderWithClientTurnIdPreservesIdentityAndOmitsUnsetFields() {
        var data = UserMessageEventData.builder().content("hi").messageId("message-1").clientTurnId("host-turn-1")
                .source("user").delivery(UserMessageDelivery.STEERING).turnId("turn-1").build();

        assertEquals("message-1", data.messageId());
        assertEquals("host-turn-1", data.clientTurnId());
        assertEquals(UserMessageDelivery.STEERING, data.delivery());
        assertEquals("turn-1", data.turnId());
        assertNull(data.hasSubmittedTask());
        assertFalse(MAPPER.valueToTree(data).has("hasSubmittedTask"));
        assertNull(data.agentAuthored());
        assertFalse(MAPPER.valueToTree(data).has("agentAuthored"));
        assertNull(data.responsesTextFormat());
        assertFalse(MAPPER.valueToTree(data).has("responsesTextFormat"));
    }
}
