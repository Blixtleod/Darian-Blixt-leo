/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/
package com.microsoft.copilot.rpc;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Sandboxed permission override injected by an SDK host at session startup.
 * Other sandbox settings are not accepted through this injection contract.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ManagedSettingsSandbox {
    @JsonProperty("permissions")
    private ManagedSettingsSandboxPermissions permissions;

    /**
     * @return the sandboxed permission override, or {@code null} when unset
     */
    public ManagedSettingsSandboxPermissions getPermissions() {
        return permissions;
    }

    /**
     * @param permissions
     *            sandboxed permission override
     * @return this sandbox override object
     */
    public ManagedSettingsSandbox setPermissions(ManagedSettingsSandboxPermissions permissions) {
        this.permissions = permissions;
        return this;
    }
}
