package copilot

import "testing"

func TestGetSDKProtocolVersion_MatchesConstant(t *testing.T) {
	got := GetSDKProtocolVersion()
	if got != SDKProtocolVersion {
		t.Errorf("GetSDKProtocolVersion() = %d, want SDKProtocolVersion (%d)", got, SDKProtocolVersion)
	}
}

func TestGetSDKProtocolVersion_IsPositive(t *testing.T) {
	if v := GetSDKProtocolVersion(); v <= 0 {
		t.Errorf("GetSDKProtocolVersion() = %d, want positive", v)
	}
}

func TestSDKProtocolVersion_StableAcrossMultipleCalls(t *testing.T) {
	first := GetSDKProtocolVersion()
	second := GetSDKProtocolVersion()
	if first != second {
		t.Errorf("GetSDKProtocolVersion() is not stable: got %d then %d", first, second)
	}
}
