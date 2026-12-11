/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { createInternalServerRpc } from "../src/generated/rpc.js";

/** Stage an IDE child's diagnostics before the host creates a session. */
export async function collectChildDebugLogs(
    debug: ReturnType<typeof createInternalServerRpc>["debug"],
    path: string,
    outputDirectory: string,
    childEnvironment: Record<string, string>
): Promise<string> {
    const result = await debug.collectLogsForHost({
        sessionId: "ide-startup",
        destination: { kind: "directory", outputDirectory },
        include: { events: false, processLogs: false, shellLogs: false },
        additionalEntries: [{ kind: "file", path, bundlePath: "child.log", required: true }],
        additionalEnvironments: [childEnvironment],
    });
    console.log("Debug logs staged:", result.path);
    return result.path;
}
