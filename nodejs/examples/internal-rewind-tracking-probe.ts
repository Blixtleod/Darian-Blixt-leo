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

/** Starts file-change tracking for a session with local storage, and reports the new state. */
export async function enableFileChangeTracking(session: CopilotSession): Promise<boolean> {
    await session["internalRpc"].history.enableFileChangeTracking();
    const { fileChangeTrackingEnabled } = await session.rpc.history.listRewindPoints();
    console.log(`file-change tracking is ${fileChangeTrackingEnabled ? "enabled" : "disabled"}`);
    return fileChangeTrackingEnabled;
}

/** Stops file-change tracking for a session, and reports the new state. */
export async function disableFileChangeTracking(session: CopilotSession): Promise<boolean> {
    await session["internalRpc"].history.disableFileChangeTracking();
    const { fileChangeTrackingEnabled } = await session.rpc.history.listRewindPoints();
    console.log(`file-change tracking is ${fileChangeTrackingEnabled ? "enabled" : "disabled"}`);
    return fileChangeTrackingEnabled;
}
