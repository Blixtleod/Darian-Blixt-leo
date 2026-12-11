/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotClient, CopilotSession } from "../src/index.js";
import { createInternalSessionRpc } from "../src/generated/rpc.js";

/**
 * Reads the host-provided MCP configuration state. Only the session's original
 * host may read it, so an ordinary SDK client receives the runtime's refusal.
 */
export async function readHostMcpConfigState(
    client: CopilotClient,
    session: CopilotSession
): Promise<string> {
    const rpc = createInternalSessionRpc(client["connection"]!, session.sessionId);
    try {
        const state = await rpc.mcp.getConfigState({ awaitReload: false });
        const outcome = `MCP reload revision ${state.reloadRevision}`;
        console.log(outcome);
        return outcome;
    } catch (error) {
        const outcome = `MCP configuration state refused: ${(error as Error).message}`;
        console.log(outcome);
        return outcome;
    }
}
