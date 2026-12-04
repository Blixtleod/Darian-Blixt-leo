/* Copyright (c) Microsoft Corporation. All rights reserved. */

// Run with: pnpm exec tsx src/sdk/nodejs/examples/permission-paths.ts <same-checkout copilot-runtime path>
import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join, resolve } from "node:path";
import { CopilotClient, RuntimeConnection } from "../src/index.js";

const runtimePath = process.argv[2];
if (!runtimePath) {
    throw new Error("Usage: permission-paths.ts <same-checkout copilot-runtime path>");
}
const home = await mkdtemp(resolve(".copilot-permission-paths-"));
const workspace = join(home, "workspace");
const extra = join(home, "extra");
const nextWorkspace = join(home, "next-workspace");
const client = new CopilotClient({
    mode: "coding-agent",
    runtime: RuntimeConnection.forSpawnedStdio({
        path: resolve(runtimePath),
        env: { ...process.env, COPILOT_HOME: join(home, "profile") },
    }),
    github: { useLoggedInUser: false },
});
try {
    await Promise.all([workspace, extra, nextWorkspace].map((path) => mkdir(path)));
    await using session = await client.createSession({
        workingDirectory: workspace,
        model: "example/example-model",
        inference: {
            providers: [
                {
                    name: "example",
                    type: "openai",
                    baseUrl: "http://127.0.0.1:1",
                    apiKey: "example",
                },
            ],
            models: [{ provider: "example", id: "example-model" }],
        },
        github: { capi: { enabled: false } },
    });
    const providerStatus = await session["internalRpc"].provider.getSelectedModelUsageStatus();
    assert.equal(providerStatus.hasCustomProvider, true);
    const initial = await session.rpc.permissions.paths.list();
    assert.equal(initial.primary, workspace);
    await session.rpc.permissions.configure({
        paths: { unrestricted: false, includeTempDirectory: false, workspacePath: workspace },
    });
    const checkExtra = () =>
        session.rpc.permissions.paths.isPathWithinAllowedDirectories({
            path: join(extra, "file.txt"),
        });
    assert.equal((await checkExtra()).allowed, false);
    assert.equal((await session.rpc.permissions.paths.add({ path: extra })).success, true);
    const granted = await checkExtra();
    assert.equal(granted.allowed, true);
    assert.equal(
        (await session.rpc.permissions.paths.updatePrimary({ path: nextWorkspace })).success,
        true
    );
    const updated = await session.rpc.permissions.paths.list();
    assert.equal(updated.primary, nextWorkspace);
    const withinWorkspace = await session.rpc.permissions.paths.isPathWithinWorkspace({
        path: join(nextWorkspace, "file.txt"),
    });
    assert.equal(withinWorkspace.allowed, true);
    console.log(
        JSON.stringify({
            additionalDirectoryAllowed: granted.allowed,
            primaryUpdated: updated.primary === nextWorkspace,
            selectedModelUsesCustomProvider: providerStatus.hasCustomProvider,
            withinWorkspace: withinWorkspace.allowed,
        })
    );
} finally {
    try {
        await client.stop();
    } finally {
        await rm(home, { recursive: true, force: true });
    }
}
