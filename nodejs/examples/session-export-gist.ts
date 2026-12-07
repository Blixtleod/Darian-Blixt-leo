/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { createInternalSessionRpc } from "../src/generated/rpc.js";

/** Upload a prompt-mode session transcript with the session's credentials, as `copilot -p --share-gist` does. */
export async function exportSessionGist(
    github: ReturnType<typeof createInternalSessionRpc>["github"],
    files: Record<string, string>,
    description: string
): Promise<string> {
    const { url } = await github.createSecretGist({
        files: Object.fromEntries(
            Object.entries(files).map(([name, content]) => [name, { content }])
        ),
        description,
        useCase: "export",
    });
    console.log("Session export gist:", url);
    return url;
}
