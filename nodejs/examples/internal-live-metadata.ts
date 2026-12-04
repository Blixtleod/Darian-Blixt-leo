/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";

/** Reads the identity, workspace trust and config discovery that the live session holds, without workspace I/O. */
export async function readLiveMetadata(session: CopilotSession) {
    const live = await session["internalRpc"].metadata.getLiveMetadata();
    console.log(`session started at ${live.startTime} for client ${live.clientName ?? "(none)"}`);
    console.log(
        `workspace trust: ${live.authoritativeWorkspaceTrust ? "authoritative" : "not authoritative"}, ` +
            `config discovery: ${live.enableConfigDiscovery ? "on" : "off"}`
    );
    return live;
}
