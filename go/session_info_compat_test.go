package copilot_test

import (
	"testing"

	copilot "github.com/microsoft/copilot-sdk/go/v2"
	legacy "github.com/microsoft/copilot-sdk/go/v2/testdata/session_info_legacy"
)

func TestSessionInfoLegacySourceCompatibility(t *testing.T) {
	want := copilot.SessionInfoData{InfoType: "notification", Message: "Ready"}
	if legacy.Info != want {
		t.Fatalf("positional SessionInfoData = %+v, want %+v", legacy.Info, want)
	}
	seen := map[copilot.SessionInfoData]bool{legacy.Info: true}
	if !seen[want] {
		t.Fatal("SessionInfoData map lookup failed")
	}
}
