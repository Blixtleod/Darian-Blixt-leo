/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import assert from "node:assert/strict";
import { mkdir } from "node:fs/promises";
import { resolve } from "node:path";
import { CopilotClient, RuntimeConnection } from "../src/index.js";

// Run with an isolated directory: tsx examples/permission-initialization.ts <directory>
const directory = process.argv[2];
if (!directory) {
    throw new Error("Usage: tsx examples/permission-initialization.ts <isolated-directory>");
}
const home = resolve(directory);
const workspace = resolve(home, "workspace");
const granted = resolve(home, "granted");
await mkdir(workspace, { recursive: true });
await mkdir(granted, { recursive: true });

const client = new CopilotClient({
    mode: "coding-agent",
    github: { token: "", useLoggedInUser: false },
    runtime: RuntimeConnection.forSpawnedStdio({
        path: process.env.COPILOT_CLI_PATH,
        baseDirectory: workspace,
        env: { ...process.env, COPILOT_HOME: home },
    }),
});
try {
    await client.start();
    await using session = await client.createSession({
        workingDirectory: workspace,
        enableConfigDiscovery: false,
        instructions: { skipCustomInstructions: true },
        github: { fetchManagedSettings: false },
    });
    const configuration = {
        paths: {
            additionalDirectories: [granted],
            includeTempDirectory: false,
            unrestricted: false,
        },
        approveAllToolPermissionRequests: true,
        urls: { unrestricted: true },
    };
    const original = structuredClone(configuration);
    await session.rpc.permissions.configure(configuration);
    const policy = await session.rpc.permissions.getAllowAll();

    // The existing SDK read also materializes a missing permission service.
    const paths = await session.rpc.permissions.paths.list();
    assert.deepEqual(await session.rpc.permissions.paths.list(), paths);
    assert.deepEqual(await session.rpc.permissions.getAllowAll(), policy);
    assert.deepEqual(configuration, original);
    assert(
        (await session.rpc.permissions.paths.isPathWithinAllowedDirectories({ path: granted }))
            .allowed
    );
    console.log(
        JSON.stringify({ primary: paths.primary, grantPreserved: true, policyPreserved: true })
    );
} finally {
    await client.stop();
}
