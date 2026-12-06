/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

// AUTO-GENERATED FILE - DO NOT EDIT
// Generated from: api.schema.json

package com.microsoft.copilot.generated.rpc;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.io.IOException;
import java.util.Objects;

/**
 * Boolean bypass restriction, or a legacy mode string. True prevents bypass by default; false imposes no default restriction. Legacy strings remain accepted, including unknown strings that the runtime enforces fail-closed.
 * @since 1.0.0
 */
@javax.annotation.processing.Generated("copilot-sdk-codegen")
@JsonDeserialize(using = SessionManagedBypassPermissionsMode.Deserializer.class)
public sealed interface SessionManagedBypassPermissionsMode permits SessionManagedBypassPermissionsMode.BooleanValue, SessionManagedBypassPermissionsMode.StringValue {
    /** A boolean scalar. @param value the boolean value */
    @JsonDeserialize(using = JsonDeserializer.None.class)
    record BooleanValue(@JsonValue boolean value) implements SessionManagedBypassPermissionsMode {}

    /** An unrestricted legacy string scalar. @param value the string value */
    @JsonDeserialize(using = JsonDeserializer.None.class)
    record StringValue(@JsonValue String value) implements SessionManagedBypassPermissionsMode {
        /** Creates a string scalar. @param value the non-null string value */
        public StringValue { Objects.requireNonNull(value, "value"); }
    }

    /** Decodes only boolean and string JSON scalars, without coercion. */
    final class Deserializer extends JsonDeserializer<SessionManagedBypassPermissionsMode> {
        @Override
        public SessionManagedBypassPermissionsMode deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonToken token = parser.currentToken();
            if (token == JsonToken.VALUE_TRUE || token == JsonToken.VALUE_FALSE) {
                return new BooleanValue(parser.getBooleanValue());
            }
            if (token == JsonToken.VALUE_STRING) {
                return new StringValue(parser.getText());
            }
            return (SessionManagedBypassPermissionsMode) context.handleUnexpectedToken(SessionManagedBypassPermissionsMode.class, parser);
        }

        @Override
        public SessionManagedBypassPermissionsMode getNullValue(DeserializationContext context) throws JsonMappingException {
            return context.reportInputMismatch(SessionManagedBypassPermissionsMode.class, "Expected boolean or string.");
        }

        // Missing optional record components are not explicit JSON null.
        @Override
        public SessionManagedBypassPermissionsMode getAbsentValue(DeserializationContext context) {
            return null;
        }
    }
}
