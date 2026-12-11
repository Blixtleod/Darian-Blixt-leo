/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";

/** Reports the session's Copilot API endpoint and whether its events log records subagents. */
export async function readSessionEndpointSettings(session: CopilotSession) {
    const { copilotUrl, eventsLogIncludesSubagents } =
        await session["internalRpc"].settings.snapshot();
    console.log(
        `Copilot API endpoint: ${copilotUrl ?? "default"}; subagent events logged: ${eventsLogIncludesSubagents}`
    );
    return { copilotUrl, eventsLogIncludesSubagents };
}
