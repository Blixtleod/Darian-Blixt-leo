/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

using System.Diagnostics.CodeAnalysis;
using Microsoft.Copilot.Rpc;

namespace Microsoft.Copilot;

/// <summary>Conversions from catalog models to agent metadata generation inputs.</summary>
[Experimental(Diagnostics.Experimental)]
internal static class AgentMetadata
{
    /// <summary>Converts a model returned by <see cref="CopilotClient.ListModelsAsync"/> to a metadata generation input.</summary>
    /// <param name="model">The catalog model.</param>
    /// <returns>The model facts used for metadata generation.</returns>
    internal static AgentMetadataModel ToAgentMetadataModel(this Model model)
    {
        ArgumentNullException.ThrowIfNull(model);
        return new()
        {
            Id = model.Id,
            Name = model.Name,
            Vendor = model.Vendor,
            BillingMultiplier = model.Billing?.Multiplier,
            ReasoningEfforts = model.SupportedReasoningEfforts,
            AdaptiveThinking = model.Capabilities.Supports?.AdaptiveThinking,
        };
    }
}
