/* Copyright (c) Microsoft Corporation. All rights reserved. */

import type { CopilotSession } from "../src/index.js";

/** Read live callback availability through the internal session route. */
export async function readCallbackCapabilities(session: CopilotSession) {
    const capabilities = await session["internalRpc"].ui.getCallbackCapabilities();
    console.log("UI callback capabilities:", capabilities);
    return capabilities;
}
