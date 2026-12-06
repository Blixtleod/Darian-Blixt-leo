/* Copyright (c) Microsoft Corporation. All rights reserved. */

import type { CopilotSession } from "../src/index.js";

/** Read the session capabilities held by the local runtime through the internal session route. */
export async function readLocalCapabilities(session: CopilotSession) {
    const capabilities = await session["internalRpc"].capabilities.getLocal();
    console.log("Local session capabilities:", capabilities);
    console.log("Cached session capabilities:", session.capabilities);
    return capabilities;
}
