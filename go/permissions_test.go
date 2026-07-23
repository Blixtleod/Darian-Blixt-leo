package copilot

import (
	"testing"

	"github.com/github/copilot-sdk/go/rpc"
)

func TestPermissionHandlerApproveAll_ReturnsNonNilDecision(t *testing.T) {
	decision, err := PermissionHandler.ApproveAll(
		rpc.RawPermissionRequest{},
		PermissionInvocation{SessionID: "test-session"},
	)
	if err != nil {
		t.Fatalf("ApproveAll() returned unexpected error: %v", err)
	}
	if decision == nil {
		t.Fatal("ApproveAll() returned nil decision, want non-nil")
	}
}

func TestPermissionHandlerApproveAll_ReturnsApproveOnceKind(t *testing.T) {
	decision, _ := PermissionHandler.ApproveAll(
		rpc.RawPermissionRequest{},
		PermissionInvocation{},
	)
	if decision.Kind() != rpc.PermissionDecisionKindApproveOnce {
		t.Errorf("ApproveAll() Kind() = %q, want %q", decision.Kind(), rpc.PermissionDecisionKindApproveOnce)
	}
}

func TestPermissionHandlerApproveAll_IgnoresRequest(t *testing.T) {
	// ApproveAll should return the same decision regardless of the request.
	requests := []rpc.PermissionRequest{
		rpc.RawPermissionRequest{Discriminator: "read"},
		rpc.RawPermissionRequest{Discriminator: "write"},
		rpc.PermissionRequestShell{},
	}
	for _, req := range requests {
		d, err := PermissionHandler.ApproveAll(req, PermissionInvocation{})
		if err != nil {
			t.Errorf("ApproveAll(%T) error = %v", req, err)
		}
		if d == nil || d.Kind() != rpc.PermissionDecisionKindApproveOnce {
			t.Errorf("ApproveAll(%T) = %v, want approve-once", req, d)
		}
	}
}
