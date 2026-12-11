/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotClient, CopilotSession } from "../src/index.js";
import type { SessionDynamicContextConfig } from "../src/generated/rpc.js";

/** Configure a context board for an SDK host's background memory agent. */
export async function configureContextBoard(
    session: CopilotSession,
    config: SessionDynamicContextConfig
): Promise<string> {
    const before = await session.rpc.dynamicContext.getConfig();
    await session.rpc.dynamicContext.setConfig(config);
    const after = await session.rpc.dynamicContext.getConfig();
    return JSON.stringify({ before: before.config, after: after.config }, null, 2);
}

/** Read the board count through the same SDK operation that the CLI uses. */
export async function inspectContextBoardCount(client: CopilotClient, session: CopilotSession) {
    const result = await client["internalRpc"].sessions.getBoardEntryCount({
        sessionId: session.sessionId,
    });
    console.log(JSON.stringify({ sessionId: session.sessionId, ...result }));
    return result;
}
