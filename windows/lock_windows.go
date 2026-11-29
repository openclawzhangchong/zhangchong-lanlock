//go:build windows

package main

import "syscall"

// lockWorkstation 调用 Windows API 锁定当前交互会话。
func lockWorkstation() error {
	user32 := syscall.NewLazyDLL("user32.dll")
	proc := user32.NewProc("LockWorkStation")
	ret, _, err := proc.Call()
	if ret == 0 {
		return err
	}
	return nil
}
