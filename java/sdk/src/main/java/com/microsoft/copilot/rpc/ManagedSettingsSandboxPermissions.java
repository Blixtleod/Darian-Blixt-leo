/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/
package com.microsoft.copilot.rpc;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Narrow bypass-permissions override for sandboxed execution.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ManagedSettingsSandboxPermissions {
    @JsonProperty("disableBypassPermissionsMode")
    private Boolean disableBypassPermissionsMode;

    /**
     * @return whether bypass-permissions mode is disabled during sandboxed
     *         execution, or {@code null} when unset
     */
    public Boolean getDisableBypassPermissionsMode() {
        return disableBypassPermissionsMode;
    }

    /**
     * Overrides this layer's default bypass restriction during sandboxed execution.
     * {@code false} permits sandboxed bypass unless another managed layer restricts
     * it; {@code true} prohibits it. Omit ({@code null}) to inherit the root
     * permission setting.
     *
     * @param value
     *            sandboxed bypass restriction override
     * @return this sandbox permissions object
     */
    public ManagedSettingsSandboxPermissions setDisableBypassPermissionsMode(Boolean value) {
        this.disableBypassPermissionsMode = value;
        return this;
    }
}
