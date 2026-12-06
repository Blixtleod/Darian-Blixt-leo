/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";

/** Observe SQL todo intent through the SDK instead of a session facade. */
export function observeSqlIntent(
    session: CopilotSession,
    write: (line: string) => void = console.log
) {
    return session.on("assistant.intent", (event) => {
        write(`SQL intent: ${event.data.intent || "(none)"}`);
    });
}
