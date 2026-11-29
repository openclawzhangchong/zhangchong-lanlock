//go:build !windows

package main

// 仅用于非 Windows 平台本地测试，Windows 构建不会包含此文件。
func lockWorkstation() error {
	return nil
}
