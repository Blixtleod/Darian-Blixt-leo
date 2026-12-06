/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";

/** Lists discovered provider selections separately from explicit model definitions. */
export async function listDiscoveredProviderModels(session: CopilotSession): Promise<string> {
    const discovered = await session.rpc.providers.models.listDiscovered();
    return JSON.stringify(discovered.selectionIds, null, 2);
}
