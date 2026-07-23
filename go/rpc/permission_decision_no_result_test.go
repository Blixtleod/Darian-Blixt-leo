// Copyright (c) GitHub. All rights reserved.

package rpc

import (
	"encoding/json"
	"testing"
)

// Compile-time check that PermissionDecisionNoResult implements PermissionDecision.
var _ PermissionDecision = PermissionDecisionNoResult{}

func TestPermissionDecisionNoResult_Kind(t *testing.T) {
	d := PermissionDecisionNoResult{}
	if got := d.Kind(); got != "no-result" {
		t.Errorf("Kind() = %q, want %q", got, "no-result")
	}
}

func TestPermissionDecisionNoResult_MarshalJSON(t *testing.T) {
	d := PermissionDecisionNoResult{}
	data, err := json.Marshal(d)
	if err != nil {
		t.Fatalf("MarshalJSON() error: %v", err)
	}

	var got struct {
		Kind string `json:"kind"`
	}
	if err := json.Unmarshal(data, &got); err != nil {
		t.Fatalf("Unmarshal error: %v", err)
	}
	if got.Kind != "no-result" {
		t.Errorf("marshaled kind = %q, want %q", got.Kind, "no-result")
	}
}

func TestPermissionDecisionNoResult_MarshalJSON_NoExtraFields(t *testing.T) {
	d := PermissionDecisionNoResult{}
	data, err := json.Marshal(d)
	if err != nil {
		t.Fatalf("MarshalJSON() error: %v", err)
	}

	var m map[string]json.RawMessage
	if err := json.Unmarshal(data, &m); err != nil {
		t.Fatalf("Unmarshal error: %v", err)
	}
	if len(m) != 1 {
		t.Errorf("expected exactly 1 field, got %d: %v", len(m), m)
	}
}
