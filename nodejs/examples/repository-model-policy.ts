/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import { pathToFileURL } from "node:url";
import { CopilotClient, RuntimeConnection, type CopilotSession } from "../src/index.js";
import {
    createInternalSessionRpc,
    type ModelGetRepositoryPolicyResult,
} from "../src/generated/rpc.js";

/** Present repository restrictions without changing the session's selected model. */
export async function inspectRepositoryModelPolicy(
    session: CopilotSession,
    cwd?: string
): Promise<ModelGetRepositoryPolicyResult> {
    const result = await createInternalSessionRpc(
        session["connection"],
        session.sessionId
    ).model.getRepositoryPolicy({ cwd });
    console.log(JSON.stringify(result, null, 2));
    return result;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    const cwd = process.argv[2];
    const baseDirectory = process.argv[3];
    if (!cwd || !baseDirectory) {
        throw new Error("Usage: repository-model-policy.ts <directory> <settings-directory>");
    }
    await using client = new CopilotClient({
        mode: "empty",
        runtime: RuntimeConnection.forInProcess({ baseDirectory }),
    });
    await using session = await client.createSession({
        workingDirectory: cwd,
        enableConfigDiscovery: false,
        tools: { availableTools: [] },
    });
    await inspectRepositoryModelPolicy(session, cwd);
}
