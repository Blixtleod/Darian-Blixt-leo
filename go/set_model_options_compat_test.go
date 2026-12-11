// Copyright (c) Microsoft Corporation. All rights reserved.

package copilot_test

import (
	"testing"

	copilot "github.com/microsoft/copilot-sdk/go/v2"
	legacy "github.com/microsoft/copilot-sdk/go/v2/testdata/set_model_options_legacy"
)

// The legacy package compiles only while SetModelOptions keeps its positional
// fields; the comparisons also require the struct to stay comparable.
func TestSetModelOptionsLegacyPositionalLiterals(t *testing.T) {
	if legacy.Empty != (copilot.SetModelOptions{}) {
		t.Errorf("positional empty SetModelOptions = %+v, want the zero value", legacy.Empty)
	}
	if legacy.Set.ReasoningEffort == nil || *legacy.Set.ReasoningEffort != "high" ||
		legacy.Set.FusionTier == nil || *legacy.Set.FusionTier != copilot.FusionTierHigh ||
		legacy.Set.ReasoningSummary != nil || legacy.Set.ContextTier != nil || legacy.Set.ModelCapabilities != nil ||
		legacy.Set.AutoTier != nil || legacy.Set.ResetAutoTier {
		t.Errorf("positional SetModelOptions = %+v, want ReasoningEffort high and FusionTier high only", legacy.Set)
	}
}
