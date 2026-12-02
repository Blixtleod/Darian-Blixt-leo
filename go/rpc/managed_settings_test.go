// Copyright (c) Microsoft Corporation. All rights reserved.

package rpc

import (
	"context"
	"encoding/json"
	"testing"
	"time"
)

func TestManagedSettingsResolveRequestEncoding(t *testing.T) {
	selectionID := "selected-account"
	for _, test := range []struct {
		name   string
		params *ManagedSettingsResolveRequest
		want   string
	}{
		{"nil", nil, `{}`},
		{"selected", &ManagedSettingsResolveRequest{SelectionID: &selectionID}, `{"selectionId":"selected-account"}`},
	} {
		t.Run(test.name, func(t *testing.T) {
			client, requests, stop := startWireRecorder(1, json.RawMessage(`{}`), "managedSettings.resolve")
			defer stop()
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			if _, err := NewServerRPC(client).ManagedSettings.Resolve(ctx, test.params); err != nil {
				t.Fatal(err)
			}
			if got := receiveWireParams(t, ctx, requests); string(got) != test.want {
				t.Fatalf("params = %s, want %s", got, test.want)
			}
		})
	}
}
