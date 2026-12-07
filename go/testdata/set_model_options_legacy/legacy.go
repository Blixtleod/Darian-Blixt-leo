// Copyright (c) Microsoft Corporation. All rights reserved.

// Package legacy builds model switch options the way code written before
// model-switch compaction confirmations does, so the SDK must keep compiling it.
package legacy

import copilot "github.com/microsoft/copilot-sdk/go/v2"

var (
	effort = "high"
	tier   = copilot.FusionTierHigh

	Empty = copilot.SetModelOptions{nil, nil, nil, nil, nil, false, nil}
	Set   = copilot.SetModelOptions{&effort, nil, nil, nil, nil, false, &tier}
)
