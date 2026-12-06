//go:build !copilot_no_inprocess && windows && (amd64 || arm64)

package ffihost

import (
	"errors"
	"os"
	"sync"
	"syscall"
)

var (
	receiveKernel32    = syscall.NewLazyDLL("kernel32.dll")
	receiveCreateEvent = receiveKernel32.NewProc("CreateEventW")
	receiveSetEvent    = receiveKernel32.NewProc("SetEvent")
	receiveResetEvent  = receiveKernel32.NewProc("ResetEvent")
)

// Windows purego callbacks do not install the Unix cgo runtime integration.
// Wait in a syscall so Go accounts for the native response source. This uses
// one OS thread per waiting reader instead of parking it on a Go condition.
type receiveCondition struct {
	mu      *sync.Mutex
	handle  syscall.Handle
	waiters int
	closed  bool
}

func newReceiveCondition(mu *sync.Mutex) *receiveCondition {
	return &receiveCondition{mu: mu}
}

// The caller holds mu for Wait, Broadcast, and Close.
func (c *receiveCondition) Wait() error {
	if c.handle == 0 {
		// A manual-reset event retains a wakeup across the mutex-to-kernel handoff.
		handle, _, err := receiveCreateEvent.Call(0, 1, 0, 0)
		if handle == 0 {
			return os.NewSyscallError("CreateEventW", err)
		}
		c.handle = syscall.Handle(handle)
	}
	if result, _, err := receiveResetEvent.Call(uintptr(c.handle)); result == 0 {
		return os.NewSyscallError("ResetEvent", err)
	}
	handle := c.handle
	c.waiters++
	c.mu.Unlock()
	_, err := syscall.WaitForSingleObject(handle, syscall.INFINITE)
	c.mu.Lock()
	c.waiters--
	err = os.NewSyscallError("WaitForSingleObject", err)
	if c.closed && c.waiters == 0 {
		err = errors.Join(err, c.closeHandle())
	}
	return err
}

func (c *receiveCondition) Broadcast() {
	if c.handle != 0 {
		if result, _, err := receiveSetEvent.Call(uintptr(c.handle)); result == 0 {
			panic(os.NewSyscallError("SetEvent", err))
		}
	}
}

func (c *receiveCondition) Close() error {
	c.closed = true
	c.Broadcast()
	// A waiting syscall still owns the handle until it reacquires mu.
	if c.waiters == 0 {
		return c.closeHandle()
	}
	return nil
}

func (c *receiveCondition) closeHandle() error {
	if c.handle == 0 {
		return nil
	}
	handle := c.handle
	c.handle = 0
	return os.NewSyscallError("CloseHandle", syscall.CloseHandle(handle))
}
