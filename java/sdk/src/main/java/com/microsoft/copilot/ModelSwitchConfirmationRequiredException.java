/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import com.microsoft.copilot.generated.rpc.SessionModelSwitchToResult;

/**
 * Reports that
 * {@link CopilotSession#setModel(com.microsoft.copilot.rpc.SetModelOptions)} or
 * another {@code setModel} overload did not switch models because the
 * conversation needs a compaction decision first.
 * <p>
 * The selected model is unchanged. Call
 * {@link CopilotSession#switchModel(com.microsoft.copilot.rpc.SetModelOptions)}
 * with
 * {@link com.microsoft.copilot.rpc.SetModelOptions#setCompactionDecision(String)}
 * set to {@code "compact"} to compact and switch, or {@code "cancel"} to keep
 * the current model. Calls to
 * {@link java.util.concurrent.CompletableFuture#get()} wrap this exception in
 * an {@link java.util.concurrent.ExecutionException}; calls to
 * {@link java.util.concurrent.CompletableFuture#join()} wrap it in a
 * {@link java.util.concurrent.CompletionException}.
 *
 * @since 2.0.0
 */
public final class ModelSwitchConfirmationRequiredException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    static final String CONFIRMATION_REQUIRED_STATUS = "confirmation_required";

    private final transient SessionModelSwitchToResult result;

    /**
     * Creates the exception for a switch the runtime did not apply.
     *
     * @param result
     *            the runtime's result, whose status is
     *            {@code confirmation_required}
     * @since 2.0.0
     */
    public ModelSwitchConfirmationRequiredException(SessionModelSwitchToResult result) {
        super("The model switch needs a compaction decision before it can be applied. "
                + "Call switchModel with setCompactionDecision to answer it.");
        this.result = result;
    }

    /**
     * Returns the runtime's result for the switch: its {@code status} is
     * {@code confirmation_required} and its {@code confirmation} describes the
     * compaction.
     *
     * @return the runtime's result, or {@code null} after deserialization
     * @since 2.0.0
     */
    @CopilotExperimental
    public SessionModelSwitchToResult getResult() {
        return result;
    }
}
