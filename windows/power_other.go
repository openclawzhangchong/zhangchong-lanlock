//go:build !windows

package main

import "errors"

// 仅用于非 Windows 平台本地测试，Windows 构建不会包含此文件。

func preparePower() error {
	return errors.New("关机/重启仅支持 Windows")
}

func systemPower(kind string) error {
	return errors.New("关机/重启仅支持 Windows")
}
