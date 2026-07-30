package ffihost

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestResolveLibraryPath_NotFound(t *testing.T) {
	dir := t.TempDir()
	cliPath := filepath.Join(dir, "copilot")
	if err := os.WriteFile(cliPath, []byte("stub"), 0600); err != nil {
		t.Fatalf("WriteFile: %v", err)
	}

	_, err := ResolveLibraryPath(cliPath)
	if err == nil {
		t.Fatal("expected error when library is missing, got nil")
	}
	if !strings.Contains(err.Error(), NaturalLibraryName()) {
		t.Errorf("error should mention library name %q, got: %v", NaturalLibraryName(), err)
	}
}

func TestNaturalLibraryName_NonEmpty(t *testing.T) {
	if name := NaturalLibraryName(); name == "" {
		t.Error("NaturalLibraryName() returned empty string")
	}
}

func TestPrebuildsFolder_ValidOrEmpty(t *testing.T) {
	folder := PrebuildsFolder()
	// On supported platforms it should be non-empty and match <os>-<arch>.
	// On unsupported platforms it is empty; both outcomes are acceptable.
	if folder != "" && !strings.Contains(folder, "-") {
		t.Errorf("PrebuildsFolder() = %q, want <platform>-<arch> form", folder)
	}
}
