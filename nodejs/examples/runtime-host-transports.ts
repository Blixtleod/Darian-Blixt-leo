/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

// Set COPILOT_HOME to a private directory before running this example.
import { approveAll, CopilotClient, RuntimeConnection } from "../src/index.js";
import { createInternalSessionRpc } from "../src/generated/rpc.js";

const baseDirectory = process.env.COPILOT_HOME;
if (!baseDirectory) throw new Error("Set COPILOT_HOME to a private state directory");

await using owner = new CopilotClient({
    mode: "coding-agent",
    runtime: RuntimeConnection.forInProcess({ baseDirectory }),
    github: { token: "", useLoggedInUser: false },
});
await owner.start();
let resolveChanged: (sessionId: string) => void;
const changed = new Promise<string>((resolve) => {
    resolveChanged = resolve;
});
const unsubscribe = owner.onExtensionHostStateChanged((sessionId) => resolveChanged(sessionId));
try {
    await owner.setExtensionHostStateNotificationsEnabled(true);
    await using session = await owner.createSession({
        enableConfigDiscovery: false,
        extensions: { enabled: false },
        permissions: { onRequest: approveAll },
    });
    if ((await changed) !== session.sessionId) {
        throw new Error("The runtime notified an unexpected session");
    }
    const state = await createInternalSessionRpc(
        owner["connection"]!,
        session.sessionId
    ).extensions.getHostState();
    console.log(`The SDK observed the runtime extension state: opted out=${state.userOptedOut}.`);
} finally {
    await owner.setExtensionHostStateNotificationsEnabled(false);
    unsubscribe();
}
const listener = await owner.rpc.host.transports.start({
    protocol: "json-rpc",
    transport: "tcp",
});
try {
    const cancelled = new AbortController();
    const reason = new Error("Cancel the second listener");
    cancelled.abort(reason);
    try {
        await owner.rpc.host.transports.start(
            { protocol: "json-rpc", transport: "tcp" },
            { signal: cancelled.signal }
        );
        throw new Error("The canceled start unexpectedly succeeded");
    } catch (error) {
        if (error !== reason) throw error;
        console.log("The SDK rejected the canceled start.");
    }

    if (!listener.address) throw new Error("The runtime returned no listener address");
    const address = new URL(`tcp://${listener.address}`);
    await using peer = new CopilotClient({
        mode: "coding-agent",
        runtime: RuntimeConnection.forTcp(address.hostname, Number(address.port)),
    });
    await peer.start();
    const reply = await peer.ping("The original listener remains available.");
    console.log(reply.message);
} finally {
    await owner.rpc.host.transports.stop({ transportId: listener.transportId });
}
console.log("The runtime stopped the listener.");
