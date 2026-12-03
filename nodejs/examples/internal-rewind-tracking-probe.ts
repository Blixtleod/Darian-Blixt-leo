/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";

/** Reports whether a resumed session tracked file changes in an earlier run. */
export async function wasFileChangeTrackingActive(session: CopilotSession): Promise<boolean> {
    const { active } = await session["internalRpc"].history.wasFileChangeTrackingActive();
    console.log(`file-change tracking was ${active ? "active" : "inactive"} before this resume`);
    return active;
}
