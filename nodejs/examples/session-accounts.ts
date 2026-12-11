/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import type { CopilotClient } from "../src/index.js";

export async function readSharedAccounts(client: CopilotClient) {
    const accounts = await client.rpc.account.list();
    console.log(`Available shared accounts: ${accounts.length}`);
    return accounts;
}
