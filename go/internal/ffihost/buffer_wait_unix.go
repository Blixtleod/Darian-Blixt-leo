//go:build !copilot_no_inprocess && (darwin || linux) && (amd64 || arm64)

package ffihost

import "sync"

type receiveCondition struct {
	*sync.Cond
}

func newReceiveCondition(mu *sync.Mutex) *receiveCondition {
	return &receiveCondition{Cond: sync.NewCond(mu)}
}

func (c *receiveCondition) Wait() error {
	c.Cond.Wait()
	return nil
}

func (c *receiveCondition) Close() error {
	c.Broadcast()
	return nil
}
