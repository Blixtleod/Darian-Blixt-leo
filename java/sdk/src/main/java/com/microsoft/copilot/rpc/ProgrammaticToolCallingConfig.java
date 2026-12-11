/*
 * Copyright (c) Microsoft Corporation. All rights reserved.
 * Licensed under the MIT License.
 */

package com.microsoft.copilot.rpc;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Opt in to programmatic tool calling, which exposes the {@code run_program}
 * tool so the model can call tools from a short program. Off by default for SDK
 * sessions. Not persisted: re-supply after runtime restart or cold resume.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProgrammaticToolCallingConfig {
    @JsonProperty("enabled")
    private Boolean enabled;

    /**
     * Gets the programmatic tool calling opt-in.
     *
     * @return true to opt in, false to disable, or null when unset
     */
    public Boolean getEnabled() {
        return enabled;
    }

    /**
     * Enables or disables programmatic tool calling.
     *
     * @param enabled
     *            the opt-in, or null when unset
     * @return this config for method chaining
     */
    public ProgrammaticToolCallingConfig setEnabled(Boolean enabled) {
        this.enabled = enabled;
        return this;
    }
}
