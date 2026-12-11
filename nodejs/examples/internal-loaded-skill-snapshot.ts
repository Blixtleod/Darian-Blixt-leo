/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotClient, CopilotSession } from "../src/index.js";
import {
    createInternalSessionRpc,
    type SessionSkillsLoadedSnapshotResult,
} from "../src/generated/rpc.js";

export async function inspectLoadedSessionSkills(
    client: CopilotClient,
    session: CopilotSession
): Promise<SessionSkillsLoadedSnapshotResult> {
    const rpc = createInternalSessionRpc(client["connection"]!, session.sessionId);
    const result = await rpc.skills.getLoadedSnapshot();
    console.log(`${result.skills.length} published skills; no discovery requested`);
    return result;
}
