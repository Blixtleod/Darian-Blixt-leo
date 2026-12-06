//go:build !windows

package copilot

import (
	"net"
	"os"
	"os/exec"
)

type processTCPPeer struct {
	process *os.Process
}

func identifyProcessTCPPeer(_ *exec.Cmd, _ net.Conn) *processTCPPeer { return nil }
func (*processTCPPeer) terminateLauncherChain()                      {}

// configureProcAttr configures platform-specific process attributes.
// On non-Windows platforms, this is a no-op.
func configureProcAttr(cmd *exec.Cmd) {
	// No special configuration needed on non-Windows platforms
}
