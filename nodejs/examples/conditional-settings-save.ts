/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import assert from "node:assert/strict";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { CopilotClient, RuntimeConnection } from "../src/index.js";
import type { createInternalServerRpc, UserSettingsHostContext } from "../src/generated/rpc.js";

// The caller owns an isolated profile. Never pass a real user settings directory.
export async function demonstrateConditionalSettingsSave(
    settings: ReturnType<typeof createInternalServerRpc>["user"]["settings"],
    directory: string,
    context?: UserSettingsHostContext
) {
    const path = join(directory, "settings.json");
    const original =
        '{"theme":"light","ownedFutureSetting":true,"custom":{"signed":-9223372036854775808,"unsigned":18446744073709551615}}\n';
    await writeFile(path, original);
    const loaded = await settings.loadForEdit({ configDir: directory }, { numericMode: "exact" });
    assert.equal(loaded.status, "ok");
    assert(
        loaded.settings && typeof loaded.settings === "object" && !Array.isArray(loaded.settings)
    );
    const custom = loaded.settings.custom;
    assert.deepEqual(custom, { signed: -9223372036854775808n, unsigned: 18446744073709551615n });
    const saved = await settings.writeAllIfUnchanged({
        settings: { theme: "dark", custom },
        expectedFileText: original,
        context,
    });
    assert.equal(saved, true);
    const snapshot = await readFile(path, "utf8");
    assert.match(snapshot, /"signed":\s*-9223372036854775808\b/);
    assert.match(snapshot, /"unsigned":\s*18446744073709551615\b/);
    assert.equal(JSON.parse(snapshot).theme, "dark");
    assert.equal(Object.hasOwn(JSON.parse(snapshot), "ownedFutureSetting"), false);
    assert.deepEqual(custom, { signed: -9223372036854775808n, unsigned: 18446744073709551615n });

    const rejectedSettings = Object.freeze({
        custom: Object.freeze({ unsigned: 18446744073709551616n }),
    });
    await assert.rejects(
        settings.writeAllIfUnchanged({
            settings: rejectedSettings,
            expectedFileText: snapshot,
            context,
        }),
        /integer outside the runtime's exact range/
    );
    assert.equal(rejectedSettings.custom.unsigned, 18446744073709551616n);
    assert.equal(await readFile(path, "utf8"), snapshot);

    const concurrent = '// Another editor saved this file.\n{"theme":"dim"}\n';
    await writeFile(path, concurrent);
    const stale = await settings.writeAllIfUnchanged({
        settings: { theme: "light", custom },
        expectedFileText: snapshot,
        context,
    });
    assert.equal(stale, false);
    assert.equal(await readFile(path, "utf8"), concurrent);
    console.log(
        JSON.stringify({
            saved,
            stale,
            concurrentFilePreserved: true,
            exactIntegersPreserved: true,
            outOfRangeRejected: true,
        })
    );
    return { saved, stale };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    const directory = await mkdtemp(join(process.cwd(), ".conditional-settings-example-"));
    const client = new CopilotClient({
        mode: "coding-agent",
        runtime: RuntimeConnection.forSpawnedStdio({
            path: process.env.COPILOT_CLI_PATH,
            baseDirectory: directory,
            env: { ...process.env, COPILOT_HOME: directory },
        }),
        github: { useLoggedInUser: false },
    });
    try {
        await client.start();
        await demonstrateConditionalSettingsSave(client["internalRpc"].user.settings, directory);
    } finally {
        try {
            await client.stop();
        } finally {
            await rm(directory, { recursive: true, force: true });
        }
    }
}
