/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import { homedir } from "node:os";
import { pathToFileURL } from "node:url";
import { CopilotClient, RuntimeConnection, type CopilotSession } from "../src/index.js";

type DefaultRequest = Parameters<CopilotSession["internalRpc"]["model"]["resolveDefault"]>[0];
type SelectionRequest = Parameters<CopilotSession["internalRpc"]["model"]["resolveSelection"]>[0];
type PublicCatalog = Awaited<ReturnType<CopilotSession["rpc"]["model"]["list"]>>["list"];

/** Preserve public provider references in the captured resolver catalog. */
export function defaultResolutionCatalog(models: PublicCatalog): DefaultRequest["models"] {
    return models.map((model) => {
        if (
            model === null ||
            typeof model !== "object" ||
            Array.isArray(model) ||
            typeof model.id !== "string" ||
            typeof model.name !== "string"
        ) {
            throw new Error("Model catalog entries must contain an id and name.");
        }
        const provider = model.provider;
        const providerId =
            provider !== null &&
            typeof provider === "object" &&
            !Array.isArray(provider) &&
            typeof provider.id === "string"
                ? provider.id
                : undefined;
        return { ...model, id: model.id, name: model.name, modelProviderId: providerId };
    });
}

/** Describe the default selection without changing the live session or its settings. */
export async function formatDefaultModel(
    session: CopilotSession,
    request: DefaultRequest
): Promise<string> {
    const selection = await session["internalRpc"].model.resolveDefault(request);
    return JSON.stringify(selection, null, 2);
}

/** Describe a captured selection without changing the live session. */
export async function formatSelectedModel(
    session: CopilotSession,
    request: SelectionRequest
): Promise<string> {
    return JSON.stringify(await session["internalRpc"].model.resolveSelection(request), null, 2);
}

/** Resolve a captured selection through the trusted controller host. */
export async function formatControllerSelectedModel(
    resolveSelection: (
        request: SelectionRequest
    ) => ReturnType<CopilotSession["internalRpc"]["model"]["resolveSelection"]>,
    request: SelectionRequest
): Promise<string> {
    return JSON.stringify(await resolveSelection(request), null, 2);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    const baseDirectory = process.argv[2];
    const configDir = process.argv[3];
    if (!baseDirectory || !configDir) {
        throw new Error("Usage: model-default-resolution.ts <base-directory> <settings-directory>");
    }
    await using client = new CopilotClient({
        mode: "coding-agent",
        runtime: { ...RuntimeConnection.forInProcess(), baseDirectory },
    });
    await using session = await client.createSession({});
    const models = defaultResolutionCatalog((await session.rpc.model.list({})).list);
    console.log(
        await formatDefaultModel(session, {
            settingsContext: {
                configDir,
                homeDirectory: homedir(),
                environment: process.env,
            },
            models,
            autoAvailable: false,
            gptDefaultEnabled: false,
        })
    );
}
