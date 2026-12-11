/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotClient, CopilotSession } from "../src/index.js";
import {
    createInternalSessionRpc,
    type AgentAvailableSnapshotResult,
} from "../src/generated/rpc.js";

export async function inspectAvailableSessionAgents(
    client: CopilotClient,
    session: CopilotSession
): Promise<AgentAvailableSnapshotResult> {
    const rpc = createInternalSessionRpc(client["connection"]!, session.sessionId);
    const result = await rpc.agent.getAvailableSnapshot();
    console.log(`${result.agents.length} available custom agents; no discovery requested`);
    const selected = (result.selectedAgent as { name?: string } | undefined)?.name;
    console.log(`selected custom agent: ${selected ?? "none"}`);
    return result;
}
