// Copyright (c) Microsoft Corporation. All rights reserved.

package rpc_test

import (
	"testing"

	sdkrpc "github.com/microsoft/copilot-sdk/go/v2/rpc"
)

func TestManagedPolicyResultPreservesExistingUnkeyedLiterals(t *testing.T) {
	result := sdkrpc.PermissionsEvaluateManagedPolicyResult{false, true, false}
	if !result.PermissionRulesActive {
		t.Fatal("permission rules should remain active")
	}
}
