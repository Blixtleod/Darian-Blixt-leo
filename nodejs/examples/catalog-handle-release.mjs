/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import assert from "node:assert/strict";
import { CopilotClient } from "@microsoft/copilot-sdk";

const runtimePath = process.argv[2];
if (!runtimePath) {
    throw new Error(
        "Usage: node examples/catalog-handle-release.mjs <runtime-path> [search-query]"
    );
}
const client = new CopilotClient({
    mode: "coding-agent",
    runtime: { kind: "spawned-stdio", path: runtimePath },
    github: { useLoggedInUser: false },
});
try {
    await client.start();
    // This same-checkout example uses the internal CLI migration API.
    const catalog = client["internalRpc"].catalog;
    const absent = await catalog.releaseHandles({
        handles: [
            { kind: "candidate", handle: "example-unissued-candidate" },
            { kind: "plan", handle: "example-unissued-plan" },
        ],
    });
    assert.deepEqual(absent, [false, false]);
    let released = 0;
    let rejectedRepeated = 0;
    if (process.argv[3]) {
        const search = await client.rpc.catalog.search({
            contract: { protocolVersion: 4, requiredCapabilities: [] },
            query: process.argv[3],
            kinds: ["mcp-server", "ai-skill"],
        });
        if (search.kind !== "succeeded") throw new Error(`Catalog search: ${search.kind}`);
        /** @type {import("../src/generated/rpc.js").CatalogReleaseHandlesRequest} */
        const request = {
            handles: search.candidates.flatMap((candidate) =>
                "handle" in candidate && candidate.handle
                    ? [{ kind: "candidate", handle: candidate.handle }]
                    : []
            ),
        };
        assert.deepEqual(
            await catalog.releaseHandles(request),
            request.handles.map(() => true)
        );
        assert.deepEqual(
            await catalog.releaseHandles(request),
            request.handles.map(() => false)
        );
        released = request.handles.length;
        rejectedRepeated = request.handles.length;
    }
    console.log(JSON.stringify({ absent, released, rejectedRepeated }));
} finally {
    await client.stop();
}
