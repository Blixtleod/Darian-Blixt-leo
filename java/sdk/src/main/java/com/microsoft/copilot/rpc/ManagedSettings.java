/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/
package com.microsoft.copilot.rpc;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Managed settings an SDK host may inject at session create or resume,
 * including the narrow sandboxed permission override.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ManagedSettings {
    @JsonProperty("permissions")
    private ManagedSettingsPermissions permissions;

    @JsonProperty("sandbox")
    private ManagedSettingsSandbox sandbox;

    /** @return the managed permission policy, or {@code null} when unset */
    public ManagedSettingsPermissions getPermissions() {
        return permissions;
    }

    /**
     * @param permissions
     *            managed permission policy
     * @return this settings object
     */
    public ManagedSettings setPermissions(ManagedSettingsPermissions permissions) {
        this.permissions = permissions;
        return this;
    }

    /**
     * @return the sandboxed permission override, or {@code null} when unset
     */
    public ManagedSettingsSandbox getSandbox() {
        return sandbox;
    }

    /**
     * Sets the sandboxed permission override. Does not configure or enable the
     * sandbox.
     *
     * @param sandbox
     *            sandboxed permission override
     * @return this settings object
     */
    public ManagedSettings setSandbox(ManagedSettingsSandbox sandbox) {
        this.sandbox = sandbox;
        return this;
    }
}
