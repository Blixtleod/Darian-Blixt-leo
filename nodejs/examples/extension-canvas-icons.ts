/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { approveAll, CopilotClient, RuntimeConnection } from "../src/index.js";

const [workspace, configDirectory, runtimePath] = process.argv.slice(2);
const cliDirectory = fileURLToPath(new URL("../../../../dist-cli", import.meta.url));
if (!workspace || !configDirectory) {
    throw new Error(
        "Usage: tsx examples/extension-canvas-icons.ts <workspace-with-extensions> <isolated-config-directory> [runtime-path]"
    );
}

const client = new CopilotClient({
    mode: "coding-agent",
    runtime: RuntimeConnection.forSpawnedStdio({
        path: runtimePath ?? process.env.COPILOT_CLI_PATH,
        baseDirectory: resolve(configDirectory),
        env: { COPILOT_CLI_ENABLED_FEATURE_FLAGS: "EXTENSIONS" },
    }),
    github: { useLoggedInUser: false },
    extensions: {
        launchProvider: {
            resolve: async (request) => ({
                launch: {
                    executable: process.execPath,
                    args: [join(cliDirectory, "preloads", "extension_bootstrap.mjs")],
                    env: {
                        COPILOT_CLI_DIST_DIR: cliDirectory,
                        EXTENSION_PATH: request.modulePath,
                    },
                },
            }),
        },
    },
});
try {
    await client.start();
    await using session = await client.createSession({
        workingDirectory: resolve(workspace),
        configDirectory: resolve(configDirectory),
        enableConfigDiscovery: true,
        model: "example-model",
        github: { capi: { enabled: false } },
        inference: {
            defaultProvider: "example",
            providers: [
                {
                    name: "example",
                    type: "openai",
                    baseUrl: "http://127.0.0.1:1",
                    apiKey: "example",
                },
            ],
        },
        permissions: { onRequest: approveAll },
        extensions: {
            enabled: true,
            sdkPath: fileURLToPath(new URL("../dist", import.meta.url)),
        },
        canvases: { requestRenderer: true },
    });
    await session.rpc.extensions.reload();
    console.log(JSON.stringify((await session.rpc.canvas.list()).canvases, null, 2));
} finally {
    const errors = await client.stop();
    if (errors.length) throw new AggregateError(errors, "The example runtime did not stop cleanly");
}
