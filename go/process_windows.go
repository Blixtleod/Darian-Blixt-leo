//go:build windows

package copilot

import (
	"encoding/binary"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"unsafe"
)

// configureProcAttr configures platform-specific process attributes.
// On Windows, this hides the console window to avoid distracting users in GUI apps.
func configureProcAttr(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow: true,
	}
}

type processTCPPeer struct {
	process       *os.Process
	local, remote netip.AddrPort
}

func identifyProcessTCPPeer(cmd *exec.Cmd, conn net.Conn) *processTCPPeer {
	if cmd == nil || conn == nil {
		return nil
	}
	ext := filepath.Ext(cmd.Path)
	if !strings.EqualFold(ext, ".cmd") && !strings.EqualFold(ext, ".bat") {
		return nil
	}
	local := conn.LocalAddr().(*net.TCPAddr).AddrPort()
	remote := conn.RemoteAddr().(*net.TCPAddr).AddrPort()
	return &processTCPPeer{
		process: cmd.Process,
		local:   netip.AddrPortFrom(local.Addr().Unmap(), local.Port()),
		remote:  netip.AddrPortFrom(remote.Addr().Unmap(), remote.Port()),
	}
}

// End only the launcher chain to the socket's peer. A whole-tree kill can
// also stop shared daemons or user commands that the runtime intended to detach.
func (peer *processTCPPeer) terminateLauncherChain() {
	_ = peer.process.WithHandle(func(handle uintptr) {
		root := syscall.Handle(handle)
		rootPID := uint32(peer.process.Pid)
		pid := tcpPeerPID(peer.remote, peer.local)
		if pid == 0 || pid == rootPID || !windowsProcessAlive(root) {
			return
		}

		type process struct {
			pid, parent uint32
			handle      syscall.Handle
		}
		var chain []process
		defer func() {
			for _, proc := range chain {
				_ = syscall.CloseHandle(proc.handle)
			}
		}()
		parents := windowsProcessParents()
		rootTime, ok := windowsProcessCreationTime(root)
		if !ok {
			return
		}
		const processQueryLimitedInformation = 0x1000
		seen := map[uint32]bool{}
		for pid != rootPID {
			parent := parents[pid]
			if parent == 0 || seen[pid] {
				return
			}
			seen[pid] = true
			child, err := syscall.OpenProcess(syscall.PROCESS_TERMINATE|processQueryLimitedInformation|syscall.SYNCHRONIZE, false, pid)
			if err != nil {
				return
			}
			chain = append(chain, process{pid: pid, parent: parent, handle: child})
			pid = parent
		}

		// Check ancestry again with the process handles held, so a PID reused
		// between the first snapshot and OpenProcess cannot be used to kill
		// an unrelated process. An ancestor must also predate its child.
		currentParents := windowsProcessParents()
		if tcpPeerPID(peer.remote, peer.local) != chain[0].pid || !windowsProcessAlive(root) {
			return
		}
		parentTime := rootTime
		for i := len(chain) - 1; i >= 0; i-- {
			proc := chain[i]
			born, ok := windowsProcessCreationTime(proc.handle)
			if !ok || born < parentTime || currentParents[proc.pid] != proc.parent || !windowsProcessAlive(proc.handle) {
				return
			}
			parentTime = born
		}
		for _, proc := range chain {
			_ = syscall.TerminateProcess(proc.handle, 1)
		}
	})
}

func windowsProcessAlive(handle syscall.Handle) bool {
	result, err := syscall.WaitForSingleObject(handle, 0)
	return err == nil && result == syscall.WAIT_TIMEOUT
}

func windowsProcessCreationTime(handle syscall.Handle) (int64, bool) {
	var creation, exit, kernel, user syscall.Filetime
	err := syscall.GetProcessTimes(handle, &creation, &exit, &kernel, &user)
	return creation.Nanoseconds(), err == nil
}

func windowsProcessParents() map[uint32]uint32 {
	snapshot, err := syscall.CreateToolhelp32Snapshot(syscall.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return nil
	}
	defer syscall.CloseHandle(snapshot)
	parents := map[uint32]uint32{}
	entry := syscall.ProcessEntry32{Size: uint32(unsafe.Sizeof(syscall.ProcessEntry32{}))}
	for err := syscall.Process32First(snapshot, &entry); ; err = syscall.Process32Next(snapshot, &entry) {
		if err == syscall.ERROR_NO_MORE_FILES {
			return parents
		}
		if err != nil {
			return nil
		}
		parents[entry.ProcessID] = entry.ParentProcessID
	}
}

var getExtendedTCPTable = sync.OnceValue(func() uintptr {
	load := syscall.NewLazyDLL("kernel32.dll").NewProc("LoadLibraryExW")
	const loadLibrarySearchSystem32 = 0x00000800
	name, _ := syscall.UTF16PtrFromString("iphlpapi.dll")
	module, _, _ := load.Call(uintptr(unsafe.Pointer(name)), 0, loadLibrarySearchSystem32)
	if module == 0 {
		return 0
	}
	proc, err := syscall.GetProcAddress(syscall.Handle(module), "GetExtendedTcpTable")
	if err != nil {
		_ = syscall.FreeLibrary(syscall.Handle(module))
	}
	return proc
})

func tcpPeerPID(local, remote netip.AddrPort) uint32 {
	proc := getExtendedTCPTable()
	if proc == 0 || local.Addr().Is4() != remote.Addr().Is4() {
		return 0
	}
	family := uintptr(syscall.AF_INET6)
	if local.Addr().Is4() {
		family = syscall.AF_INET
	} else if local.Addr().Zone() != "" || remote.Addr().Zone() != "" {
		return 0
	}
	const tcpTableOwnerPIDConnections = 4
	var data []byte
	var size uint32
	for range 3 {
		result, _, _ := syscall.SyscallN(proc, uintptr(unsafe.Pointer(unsafe.SliceData(data))),
			uintptr(unsafe.Pointer(&size)), 0, family, tcpTableOwnerPIDConnections, 0)
		if result == 0 {
			if int(size) > len(data) {
				return 0
			}
			return findTCPPeerPID(data[:size], local, remote)
		}
		// Limit scratch space during forced shutdown. Without a verified TCP
		// peer the SDK can still fall back to killing its direct child.
		if result != uintptr(syscall.ERROR_INSUFFICIENT_BUFFER) || size < 4 || size > 16<<20 {
			return 0
		}
		data = make([]byte, size)
	}
	return 0
}

func findTCPPeerPID(data []byte, local, remote netip.AddrPort) uint32 {
	const established = 5
	if len(data) < 4 {
		return 0
	}
	count := binary.LittleEndian.Uint32(data)
	data = data[4:]
	if local.Addr().Is4() {
		// MIB_TCPROW_OWNER_PID: state, local address/port, remote address/port, PID.
		for count > 0 && len(data) >= 24 {
			if binary.LittleEndian.Uint32(data) == established &&
				netip.AddrFrom4([4]byte(data[4:8])) == local.Addr() && binary.BigEndian.Uint16(data[8:10]) == local.Port() &&
				netip.AddrFrom4([4]byte(data[12:16])) == remote.Addr() && binary.BigEndian.Uint16(data[16:18]) == remote.Port() {
				return binary.LittleEndian.Uint32(data[20:24])
			}
			count--
			data = data[24:]
		}
	} else {
		// MIB_TCP6ROW_OWNER_PID also includes an interface scope ID per address.
		for count > 0 && len(data) >= 56 {
			if binary.LittleEndian.Uint32(data[48:52]) == established &&
				netip.AddrFrom16([16]byte(data[0:16])) == local.Addr() && binary.BigEndian.Uint16(data[20:22]) == local.Port() &&
				netip.AddrFrom16([16]byte(data[24:40])) == remote.Addr() && binary.BigEndian.Uint16(data[44:46]) == remote.Port() {
				return binary.LittleEndian.Uint32(data[52:56])
			}
			count--
			data = data[56:]
		}
	}
	return 0
}
