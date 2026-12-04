// Copyright (c) Microsoft Corporation. All rights reserved.

package rpc

func toAgentMetadataModel(model Model) agentMetadataModel {
	result := agentMetadataModel{
		ID:               model.ID,
		Name:             model.Name,
		Vendor:           model.Vendor,
		ReasoningEfforts: model.SupportedReasoningEfforts,
	}
	if model.Billing != nil {
		result.BillingMultiplier = model.Billing.Multiplier
	}
	if supports := model.Capabilities.Supports; supports != nil {
		result.AdaptiveThinking = supports.AdaptiveThinking
	}
	return result
}
