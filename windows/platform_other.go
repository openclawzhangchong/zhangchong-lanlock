//go:build !windows

package main

import "fmt"

// 以下实现仅用于非 Windows 平台本地调试，不会进入 Windows 构建。

func isElevated() bool { return true }

func elevate(arg string) error { return nil }

func showMessage(title, text string) {
	fmt.Printf("\n[%s]\n%s\n\n", title, text)
}

func serviceRunning() bool { return false }

func acquireServiceMutex() bool { return true }

func configureFirewall() error { return nil }

func removeFirewall() {}

func setAutostart() error { return nil }

func removeAutostart() {}
