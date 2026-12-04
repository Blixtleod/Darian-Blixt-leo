/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";
import type { ModelGetProviderReasoningDefaultRequest } from "../src/generated/rpc.js";

/** Read the initial provider effort without changing the session. */
export async function formatProviderReasoningDefault(
    session: CopilotSession,
    request: ModelGetProviderReasoningDefaultRequest
): Promise<string> {
    return JSON.stringify(await session["internalRpc"].model.getProviderReasoningDefault(request));
}

/** Render runtime-owned context choices without a second pricing policy. */
export async function formatModelContextTiers(session: CopilotSession): Promise<string> {
    await session.rpc.model.list({});
    const policy = await session.rpc.model.getSelectionPolicy();
    return JSON.stringify(
        policy.models
            .filter((model) => model.contextTiers?.length)
            .map(({ modelId, providerId, contextTiers, defaultContextTier }) => ({
                modelId,
                providerId,
                contextTiers,
                defaultContextTier,
            })),
        null,
        2
    );
}

/** Read whether the session account can select Auto without fetching models. */
export async function formatStartupAutoAvailability(session: CopilotSession): Promise<string> {
    const autoModeAvailable = await session["internalRpc"].model.isAutoAvailableForPicker();
    return JSON.stringify({ autoModeAvailable });
}

/** Read the controller's snapshot through a trusted host connection. */
export async function formatHostAutoAvailability(
    sessionId: string,
    resolve: (sessionId: string) => Promise<boolean>
): Promise<string> {
    return JSON.stringify({ autoModeAvailable: await resolve(sessionId) });
}
