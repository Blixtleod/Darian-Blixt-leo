/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import { pathToFileURL } from "node:url";
import {
    CopilotClient,
    RuntimeConnection,
    type CopilotSession,
    type McpSecretsDeleteRequest,
    type McpSecretsSaveRequest,
    type McpSecretsSaveResult,
    type SessionsHasEventsRequest,
    type SessionsHasEventsResult,
    type ShellBuildInteractiveEnvironmentRequest,
    type ShellBuildInteractiveEnvironmentResult,
} from "../src/index.js";
import type {
    createInternalServerRpc,
    createInternalSessionRpc,
    SessionsLoadWorkspaceRequest,
} from "../src/generated/rpc.js";

/** Read validated metadata before a host opens the session. */
export async function readUnopenedWorkspaceMetadata(
    client: CopilotClient,
    request: SessionsLoadWorkspaceRequest
): Promise<Record<string, unknown> | null> {
    const result = await client["internalRpc"].sessions.loadWorkspace(request);
    return result.workspaceJson
        ? (JSON.parse(result.workspaceJson) as Record<string, unknown>)
        : null;
}

/**
 * Follow a cloud task with the session's credential owner, without a setup bearer.
 *
 * After the attachment succeeds, read its registered link without reconstructing its origin:
 * ```ts
 * await followCloudTask(session, request);
 * console.log((await session.rpc.remote.getFrontendUrl()).frontendUrl);
 * ```
 */
export async function followCloudTask(
    session: CopilotSession,
    request: Omit<
        Parameters<
            ReturnType<typeof createInternalSessionRpc>["remote"]["attachMissionControl"]
        >[0],
        "publicSessionId"
    >
) {
    return session["internalRpc"].remote.attachMissionControl({
        ...request,
        publicSessionId: session.sessionId,
    });
}

/** Assemble cached Mission Control logs without another network request. */
export async function assembleRecordedCloudEvents(
    tasks: ReturnType<typeof createInternalServerRpc>["cloudTasks"],
    sessions: Parameters<
        ReturnType<typeof createInternalServerRpc>["cloudTasks"]["assembleSessionEvents"]
    >[0]["sessions"]
) {
    return tasks.assembleSessionEvents({ sessions });
}

/** Read the event log a recorded cloud timeline resumes to, without a session handle. */
export async function replayRecordedCloudEvents(
    tasks: ReturnType<typeof createInternalServerRpc>["cloudTasks"],
    eventsJson: string
) {
    return (await tasks.replaySessionEvents({ eventsJson })).events;
}

/** Wait for the cloud host without changing the caller's cleanup ownership. */
export async function waitForCloudHost(session: CopilotSession, timeoutMs?: number) {
    return session["internalRpc"].remote.waitForStart({ timeoutMs });
}

/** Read the connection target before a host attaches to a remote session. */
export async function readCloudSessionTarget(
    tasks: ReturnType<typeof createInternalServerRpc>["cloudTasks"],
    request: Parameters<ReturnType<typeof createInternalServerRpc>["cloudTasks"]["getSession"]>[0],
    credentialOwner?: CopilotSession
) {
    const result = await tasks.getSession({
        ...request,
        ...(credentialOwner ? { credentialSessionId: credentialOwner.sessionId } : {}),
    });
    if (!result.ok) throw new Error(result.errorMessage ?? "Cannot read cloud session");
    return JSON.parse(result.payloadJson ?? "null") as unknown;
}

/** Read a history mapping without opening the mapped task or claiming its session. */
export async function readCloudHistoryMapping(
    tasks: ReturnType<typeof createInternalServerRpc>["cloudTasks"],
    request: Parameters<
        ReturnType<typeof createInternalServerRpc>["cloudTasks"]["lookupCloudHistoryId"]
    >[0],
    credentialOwner?: CopilotSession
) {
    const result = await tasks.lookupCloudHistoryId({
        ...request,
        ...(credentialOwner ? { authSessionId: credentialOwner.sessionId } : {}),
    });
    return JSON.stringify(result);
}

/** Build the metadata a host registers after cloud-task creation. */
export async function readCloudTaskMetadata(
    tasks: ReturnType<typeof createInternalServerRpc>["cloudTasks"],
    request: Parameters<
        ReturnType<typeof createInternalServerRpc>["cloudTasks"]["buildSessionMetadata"]
    >[0]
) {
    return JSON.stringify(await tasks.buildSessionMetadata(request));
}

/** Select recorded sessions before a host downloads their logs. */
export async function planCloudTaskLogs(
    tasks: ReturnType<typeof createInternalServerRpc>["cloudTasks"],
    request: Parameters<
        ReturnType<typeof createInternalServerRpc>["cloudTasks"]["planSessionLogs"]
    >[0]
) {
    return JSON.stringify(await tasks.planSessionLogs(request));
}

/** Read task-derived metadata before a host reconstructs a remote session. */
export async function readCloudSessionFacets(
    tasks: ReturnType<typeof createInternalServerRpc>["cloudTasks"],
    request: Parameters<
        ReturnType<typeof createInternalServerRpc>["cloudTasks"]["resolveSessionFacets"]
    >[0]
) {
    const facets = await tasks.resolveSessionFacets(request);
    return JSON.stringify(facets);
}

/** Require a current credential before a host deletes a cloud task. */
export async function deleteAuthenticatedCloudTask(
    tasks: ReturnType<typeof createInternalServerRpc>["cloudTasks"],
    request: Parameters<ReturnType<typeof createInternalServerRpc>["cloudTasks"]["delete"]>[0]
) {
    const result = await tasks.delete({ ...request, requireCredential: true });
    return {
        credentialResolved: result.credentialResolved,
        deleted: result.ok,
        error: result.errorMessage,
    };
}

/** Check a saved session and prepare a shell environment without exposing host credentials. */
export async function inspectHostHelperServices(
    client: CopilotClient,
    sessionId: string
): Promise<string> {
    const { exists }: SessionsHasEventsResult = await client.rpc.sessions.hasEvents({
        sessionId,
    } satisfies SessionsHasEventsRequest);
    const { environment }: ShellBuildInteractiveEnvironmentResult =
        await client.rpc.shell.buildInteractiveEnvironment({
            hostEnvironment: {
                PATH: process.env.PATH ?? "",
                GITHUB_TOKEN: "example-secret-that-must-not-reach-the-shell",
                COPILOT_SUPERVISED: "1",
            },
            additionalBlockedNames: ["COPILOT_SUPERVISED"],
            caseInsensitive: process.platform === "win32",
        } satisfies ShellBuildInteractiveEnvironmentRequest);
    return JSON.stringify(
        {
            hasEvents: exists,
            shellVariableNames: Object.keys(environment).sort(),
            gitConfig: environment.GIT_CONFIG_VALUE_0,
        },
        null,
        2
    );
}

/** Stage a credential for an MCP configuration UI, then remove the unused credential. */
export async function stageMcpCredential(client: CopilotClient) {
    const secretId = "example-mcp/api-key";
    const result: McpSecretsSaveResult = await client.rpc.mcp.secrets.save({
        secretId,
        value: "example-credential",
    } satisfies McpSecretsSaveRequest);
    await client.rpc.mcp.secrets.delete({ secretId } satisfies McpSecretsDeleteRequest);
    return {
        placeholder: "${secret:example-mcp/api-key}",
        usedKeychain: result.usedKeychain,
        removed: true,
    };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    const directory = process.argv[2];
    if (!directory) {
        throw new Error("Usage: tsx examples/host-helper-services.ts <isolated-config-directory>");
    }
    const client = new CopilotClient({
        mode: "coding-agent",
        runtime: RuntimeConnection.forSpawnedStdio({
            path: process.env.COPILOT_CLI_PATH,
            baseDirectory: directory,
        }),
    });
    try {
        await client.start();
        console.log(JSON.stringify(await stageMcpCredential(client)));
        await using session = await client.createSession({
            enableConfigDiscovery: false,
            instructions: { skipCustomInstructions: true },
        });
        console.log(JSON.stringify(await session.rpc.remote.getFrontendUrl()));
    } finally {
        await client.stop();
    }
}
