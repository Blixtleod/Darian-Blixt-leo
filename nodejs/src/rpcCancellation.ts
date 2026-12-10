/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

import { CancellationTokenSource, ResponseError } from "vscode-jsonrpc/node";
import type { MessageConnection } from "./jsonrpcTypes.js";

/** Bridges a caller's abort signal to standard JSON-RPC request cancellation. */
export async function sendCancellableRequest<R>(
    connection: MessageConnection,
    method: string,
    params: unknown,
    signal?: AbortSignal,
    rejectOnAbort = false
): Promise<R> {
    signal?.throwIfAborted();
    if (!signal) return connection.sendRequest<R>(method, params);
    if (method === "session.workflow.agent") {
        if (typeof params !== "object" || params === null) {
            throw new TypeError("Workflow agent request must be an object");
        }
        params = { ...params, cancellable: true };
    }

    const cancellation = new CancellationTokenSource();
    let rejectAbort: ((reason: unknown) => void) | undefined;
    const aborted =
        rejectOnAbort && method !== "host.transports.start"
            ? new Promise<never>((_, reject) => {
                  rejectAbort = reject;
              })
            : undefined;
    const abort = () => {
        cancellation.cancel();
        rejectAbort?.(signal.reason);
    };
    signal.addEventListener("abort", abort, { once: true });
    try {
        const request = connection.sendRequest<R>(method, params, cancellation.token);
        let result: R;
        try {
            result = await (aborted && method !== "host.transports.start"
                ? Promise.race([request, aborted])
                : request);
        } catch (error) {
            if (method === "host.transports.start" && signal.aborted) {
                // The runtime includes cleanup failures in cancellation response messages.
                if (
                    error instanceof ResponseError &&
                    error.code === -32800 &&
                    error.message === "Request cancelled" &&
                    error.data === undefined
                ) {
                    signal.throwIfAborted();
                }
                throw new AggregateError(
                    [signal.reason, error],
                    "Canceled listener startup failed"
                );
            }
            throw error;
        }
        if (method === "host.transports.start" && signal.aborted) {
            try {
                await connection.sendRequest("host.transports.stop", {
                    transportId: (result as { transportId: string }).transportId,
                });
            } catch (cleanup) {
                throw new AggregateError(
                    [signal.reason, cleanup],
                    "Canceled listener cleanup failed"
                );
            }
            signal.throwIfAborted();
        }
        return result;
    } finally {
        signal.removeEventListener("abort", abort);
        cancellation.dispose();
    }
}
