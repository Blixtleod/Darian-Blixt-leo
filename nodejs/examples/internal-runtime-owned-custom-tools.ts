/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";

/**
 * Tells the runtime to settle the session's custom-tool permission requests in
 * unattended Assisted Autopilot, because this host's handler does not answer them.
 */
export async function handCustomToolPermissionsToRuntime(session: CopilotSession): Promise<void> {
    await session["internalRpc"].permissions.setRuntimeOwnedCustomTools({ enabled: true });
    console.log(`runtime settles custom-tool permissions for session ${session.sessionId}`);
}
