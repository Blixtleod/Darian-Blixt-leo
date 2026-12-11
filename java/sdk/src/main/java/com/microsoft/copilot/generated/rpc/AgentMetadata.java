/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot.generated.rpc;

import java.util.Objects;

import com.microsoft.copilot.CopilotClient;
import com.microsoft.copilot.CopilotExperimental;

/**
 * Conversions from catalog models to agent metadata generation inputs.
 */
@CopilotExperimental
final class AgentMetadata {
    private AgentMetadata() {
    }

    /**
     * Converts a model returned by {@link CopilotClient#listModels()} to a metadata
     * generation input.
     *
     * @param model
     *            the catalog model
     * @return the model facts used for metadata generation
     */
    static AgentMetadataModel toAgentMetadataModel(Model model) {
        Objects.requireNonNull(model, "model");
        var supports = model.capabilities().supports();
        return AgentMetadataModel.builder().id(model.id()).name(model.name()).vendor(model.vendor())
                .billingMultiplier(model.billing() == null ? null : model.billing().multiplier())
                .reasoningEfforts(model.supportedReasoningEfforts())
                .adaptiveThinking(supports == null ? null : supports.adaptiveThinking()).build();
    }
}
