//go:build windows

package copilot_test

import (
	"context"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	copilot "github.com/microsoft/copilot-sdk/go/v2"
)

func TestOwnedWindowsBatchTCPShutdown(t *testing.T) {
	node, err := exec.LookPath("node")
	if err != nil {
		t.Fatal("shutdown fixture requires Node.js:", err)
	}
	fixture, err := filepath.Abs("../test/harness/stdio-shutdown-runtime.cjs")
	if err != nil {
		t.Fatal(err)
	}
	for _, row := range []struct {
		name     string
		mode     string
		batchExt string
		barePath bool
		force    bool
	}{
		{name: "healthy cmd launcher", mode: "shutdown-exit", batchExt: ".cmd"},
		{name: "unanswered shutdown behind cmd launcher", mode: "shutdown-gated", batchExt: ".cmd"},
		{name: "force stop behind a cmd launcher found on PATH", mode: "shutdown-gated", batchExt: ".cmd", barePath: true, force: true},
		{name: "healthy bat launcher", mode: "shutdown-exit", batchExt: ".bat"},
		{name: "unanswered shutdown behind bat launcher", mode: "shutdown-gated", batchExt: ".bat"},
		{name: "force stop behind a bat launcher found on PATH", mode: "shutdown-gated", batchExt: ".BAT", barePath: true, force: true},
		{name: "unanswered shutdown behind direct Node launcher", mode: "shutdown-gated"},
	} {
		t.Run(row.name, func(t *testing.T) {
			dir := t.TempDir()
			write := func(name, contents string) string {
				t.Helper()
				path := filepath.Join(dir, name)
				if err := os.WriteFile(path, []byte(contents), 0o600); err != nil {
					t.Fatal(err)
				}
				return path
			}
			preload := write("detached.cjs", `
const fs = require("node:fs");
const { spawn } = require("node:child_process");
const child = spawn(process.execPath, ["-e", "setTimeout(() => {}, 45000)"], {
    detached: true,
    stdio: "ignore",
});
child.on("error", (error) => { throw error; });
child.unref();
fs.writeFileSync(process.argv[4] + ".detached", String(child.pid));
setTimeout(() => process.exit(0), 45000).unref();
`)
			launcher := write("launcher.cjs", `
const [pidFile, ...args] = process.argv.slice(2);
require("node:fs").writeFileSync(pidFile, String(process.pid));
const child = require("node:child_process").spawn(process.execPath, args, { stdio: "inherit" });
child.on("exit", (code) => process.exit(code ?? 1));
`)
			path := node
			runtimePID := filepath.Join(dir, "runtime.pid")
			launcherPID := filepath.Join(dir, "launcher.pid")
			args := []string{launcher, launcherPID, "--require", preload, fixture, filepath.Join(dir, "cleanup"), row.mode, runtimePID, "--fixture-tcp"}
			var env []string
			if row.batchExt != "" {
				path = write("copilot"+row.batchExt, `@"`+node+`" %*`+"\r\n")
				if row.barePath {
					path = "copilot"
					env = []string{"PATH=" + dir + ";" + os.Getenv("PATH"), "PATHEXT=.COM;.EXE;.BAT;.CMD"}
				}
			}
			client := copilot.NewClient(&copilot.ClientOptions{
				Mode:    copilot.ModeCodingAgent,
				Runtime: copilot.SpawnedTCPConnection{Path: path, Args: args, Env: env},
				GitHub:  copilot.ClientGitHubOptions{UseLoggedInUser: copilot.Bool(false)},
			})
			t.Cleanup(client.ForceStop)

			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			defer cancel()
			if err := client.Start(ctx); err != nil {
				t.Fatal("Start failed:", err)
			}
			runtimeProcess := openShutdownFixtureProcess(t, runtimePID)
			launcherProcess := openShutdownFixtureProcess(t, launcherPID)
			detachedProcess := openShutdownFixtureProcess(t, runtimePID+".detached")
			address := net.JoinHostPort("127.0.0.1", strconv.Itoa(client.RuntimePort()))

			if row.force {
				runShutdownWithWatchdog(t, func() error {
					client.ForceStop()
					return nil
				})
			} else if err := client.Stop(); row.mode == "shutdown-gated" {
				if err == nil || !strings.Contains(err.Error(), "timed out gracefully shutting down runtime") {
					t.Errorf("Stop error = %v, want the graceful shutdown timeout", err)
				} else if strings.Contains(err.Error(), "timed out waiting for CLI process to exit after kill") {
					t.Errorf("Stop did not reap the launcher and runtime: %v", err)
				}
			} else if err != nil {
				t.Errorf("Stop failed: %v", err)
			}

			for name, process := range map[string]*os.Process{"runtime": runtimeProcess, "Node launcher": launcherProcess} {
				if !shutdownFixtureExited(t, process, 3000) {
					t.Errorf("%s still running after shutdown", name)
				}
			}
			if conn, err := net.DialTimeout("tcp", address, time.Second); err == nil {
				conn.Close()
				t.Error("runtime port still accepts connections after shutdown")
			}
			if shutdownFixtureExited(t, detachedProcess, 0) {
				t.Error("shutdown also killed the intentionally detached process")
			}
		})
	}
}

func openShutdownFixtureProcess(t *testing.T, pidFile string) *os.Process {
	t.Helper()
	data, err := os.ReadFile(pidFile)
	if err != nil {
		t.Fatal(err)
	}
	pid, err := strconv.Atoi(string(data))
	if err != nil || pid <= 0 {
		t.Fatalf("invalid fixture PID: %q", data)
	}
	process, err := os.FindProcess(pid)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_ = process.Kill()
		_ = process.Release()
	})
	return process
}

func shutdownFixtureExited(t *testing.T, process *os.Process, timeoutMS uint32) bool {
	t.Helper()
	var result uint32
	var waitErr error
	if err := process.WithHandle(func(handle uintptr) {
		result, waitErr = syscall.WaitForSingleObject(syscall.Handle(handle), timeoutMS)
	}); err != nil {
		t.Fatal(err)
	}
	if waitErr != nil {
		t.Fatal(waitErr)
	}
	return result == syscall.WAIT_OBJECT_0
}
