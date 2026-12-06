/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { SessionPermissionsEvaluateManagedDenialRequest } from "../src/generated/rpc.js";
import type { CopilotSession } from "../src/index.js";

/** Configure one SDK-owned session, then observe its existing policy barriers. */
export async function configureSessionPolicy(
    session: CopilotSession,
    config: Parameters<CopilotSession["rpc"]["featureFlags"]["configure"]>[0],
    update: Parameters<CopilotSession["rpc"]["featureFlags"]["update"]>[0]
): Promise<string> {
    const configured = await session.rpc.featureFlags.configure(config);
    const changed = await session.rpc.featureFlags.update(update);
    const current = await session.rpc.featureFlags.read({
        flags: ["TOOL_SEARCH_DISABLED", "CATALOG_SEARCH"],
    });
    const before = await session.rpc.managedSettings.getCurrentSnapshot();
    await session.rpc.managedSettings.awaitPublished();
    await session.rpc.managedSettings.awaitApplied();
    const after = await session.rpc.managedSettings.getCurrentSnapshot();
    return JSON.stringify({
        sameService: configured.serviceId === changed.serviceId,
        revision: current.snapshot.revision,
        flags: current.flags,
        before,
        after,
    });
}

export async function inspectSessionPolicy(session: CopilotSession, cwd: string) {
    const permissions = await session.rpc.permissions.getAllowAll();
    const egress = await session.rpc.sandbox.getRemoteMcpEgress({ url: "https://example.com" });
    const context = await session.rpc.metadata.getWorkingDirectoryContext({ cwd });
    const additionalDirectories = await session.rpc.permissions.additionalDirectories.list();
    const customizations = await session["internalRpc"].customizations.getPolicy();
    const result = { permissions, egress, context, additionalDirectories, customizations };
    console.log("Session policy:", JSON.stringify(result));
    return result;
}

/** Preserve newer session choices while an application saves a sandbox preference. */
export async function adoptSavedSandboxPreference(
    session: CopilotSession,
    savePreference: () => Promise<
        Pick<
            Parameters<CopilotSession["rpc"]["sandbox"]["resetSessionChoices"]>[0],
            "config" | "configSource"
        >
    >
) {
    const accepted = await session.rpc.sandbox.getState();
    if (accepted.choiceRevision === undefined) {
        throw new Error("The runtime does not support conditional sandbox resets.");
    }
    const preference = await savePreference();
    const state = await session.rpc.sandbox.resetSessionChoices({
        ...preference,
        expectedChoice: { incarnation: accepted.incarnation, revision: accepted.choiceRevision },
    });
    console.log("Sandbox after saved preference:", JSON.stringify(state));
    return state;
}

/** Re-check an approved permission request so a managed deny still wins over the approval. */
export async function evaluateManagedDenial(
    session: CopilotSession,
    request: SessionPermissionsEvaluateManagedDenialRequest["request"]
) {
    const result = await session["internalRpc"].permissions.evaluateManagedDenial({ request });
    console.log("Managed denial:", JSON.stringify(result));
    return result;
}
