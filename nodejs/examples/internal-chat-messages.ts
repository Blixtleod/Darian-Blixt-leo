/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";

/** Reads the session's chat history, writing large deferred shell output under `outputDir`. */
export async function getChatMessages(
    session: CopilotSession,
    outputDir: string,
    pathSeparator: string
): Promise<unknown[]> {
    const { messages } = await session["internalRpc"].history.getChatMessages({
        outputDir,
        pathSeparator,
    });
    console.log(`chat history has ${messages.length} messages`);
    return messages;
}
