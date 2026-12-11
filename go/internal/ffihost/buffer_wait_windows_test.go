//go:build !copilot_no_inprocess && windows && (amd64 || arm64)

package ffihost

import (
	"sync"
	"syscall"
	"testing"
)

func TestReceiveConditionWakesFromNativeThread(t *testing.T) {
	for _, closeWhileWaiting := range []bool{false, true} {
		name := "broadcast"
		if closeWhileWaiting {
			name = "close"
		}
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			var mu sync.Mutex
			condition := newReceiveCondition(&mu)
			t.Cleanup(func() {
				mu.Lock()
				defer mu.Unlock()
				if err := condition.Close(); err != nil {
					t.Errorf("Close receive condition: %v", err)
				}
			})
			type observation struct {
				waiters int
				handle  syscall.Handle
				err     error
			}
			result := make(chan observation, 1)
			callback := syscall.NewCallback(func(_ uintptr) uintptr {
				mu.Lock()
				defer mu.Unlock()
				got := observation{waiters: condition.waiters}
				if closeWhileWaiting {
					got.err = condition.Close()
				} else {
					condition.Broadcast()
				}
				got.handle = condition.handle
				result <- got
				return 0
			})

			// The callback cannot notify until Wait releases this mutex.
			mu.Lock()
			thread, _, createErr := receiveKernel32.NewProc("CreateThread").Call(0, 0, callback, 0, 0, 0)
			if thread == 0 {
				mu.Unlock()
				t.Fatalf("Create native callback thread: %v", createErr)
			}
			t.Cleanup(func() {
				if err := syscall.CloseHandle(syscall.Handle(thread)); err != nil {
					t.Errorf("Close native callback thread: %v", err)
				}
			})
			waitErr := condition.Wait()
			mu.Unlock()
			if _, err := syscall.WaitForSingleObject(syscall.Handle(thread), syscall.INFINITE); err != nil {
				t.Fatalf("Join native callback thread: %v", err)
			}
			got := <-result
			if waitErr != nil || got.err != nil {
				t.Fatalf("Native callback wait: reader=%v, callback=%v", waitErr, got.err)
			}
			if got.waiters != 1 || got.handle == 0 {
				t.Fatalf("Native callback did not retain the active event: waiters=%d, handle=%v", got.waiters, got.handle)
			}
			mu.Lock()
			defer mu.Unlock()
			if closeWhileWaiting && condition.handle != 0 {
				t.Fatalf("Closed receive condition retained event handle %v", condition.handle)
			}
		})
	}
}
