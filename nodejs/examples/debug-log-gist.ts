/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { createInternalSessionRpc } from "../src/generated/rpc.js";

/** Upload reviewed debug logs with the session's credentials and debug error messages. */
export async function uploadDebugLogGist(
    github: ReturnType<typeof createInternalSessionRpc>["github"],
    files: Record<string, string>,
    description: string
): Promise<string> {
    const { url } = await github.createSecretGist({
        files: Object.fromEntries(
            Object.entries(files).map(([name, content]) => [name, { content }])
        ),
        description,
        useCase: "debug",
    });
    console.log("Debug log gist:", url);
    return url;
}
