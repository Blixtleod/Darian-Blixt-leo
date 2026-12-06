/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { createInternalServerRpc } from "../src/generated/rpc.js";

/**
 * List the user and managed-policy hooks of a Copilot home without a session.
 * Disabled user hooks stay in the list with `enabled: false`, so a host can
 * re-enable them with `user.settings.setHookDisabled` and the row's `disableKey`.
 */
export async function listHookResources(
    hooks: ReturnType<typeof createInternalServerRpc>["hooks"],
    workingDirectory: string,
    configDir: string
) {
    const { hooks: rows } = await hooks.listResources({ workingDirectory, configDir });
    for (const row of rows) {
        const state = row.isPolicy ? "policy" : row.enabled ? "enabled" : "disabled";
        console.log(`${row.event} ${state}: ${row.name} (${row.disableKey})`);
    }
    return rows;
}
