/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotSession } from "../src/index.js";

/** The runtime discovers applicable instructions as part of the SDK tool operation. */
export async function viewFileWithInstructions(session: CopilotSession, path: string) {
    await session.rpc.tools.initializeAndValidate();
    const result = await session.rpc.tools.execute({ name: "view", arguments: { path } });
    const notifications = (await session.getEvents()).filter(
        (event) =>
            event.type === "system.notification" &&
            event.data.kind.type === "instruction_discovered" &&
            event.data.kind.triggerTool === "view" &&
            event.data.kind.triggerFile === path
    );
    console.log(`The SDK file view has ${notifications.length} instruction notifications.`);
    return { result, notifications };
}
