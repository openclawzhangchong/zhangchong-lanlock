//go:build windows

package main

import (
	"os/exec"
	"syscall"
	"unsafe"
)

const (
	ewxShutdown    = 0x00000001
	ewxReboot      = 0x00000002
	ewxPowerOff    = 0x00000008
	ewxForceIfHung = 0x00000010

	tokenAdjustPrivileges = 0x0020
	tokenQuery            = 0x0008
	sePrivilegeEnabled    = 0x00000002
	shutdownReasonPlanned = 0x80000000
	seShutdownName        = "SeShutdownPrivilege"
)

var (
	modadvapi32 = syscall.NewLazyDLL("advapi32.dll")
	moduser32   = syscall.NewLazyDLL("user32.dll")

	procOpenProcessToken      = modadvapi32.NewProc("OpenProcessToken")
	procLookupPrivilegeValueW = modadvapi32.NewProc("LookupPrivilegeValueW")
	procAdjustTokenPrivileges = modadvapi32.NewProc("AdjustTokenPrivileges")
	procExitWindowsEx         = moduser32.NewProc("ExitWindowsEx")
)

type luid struct {
	LowPart  uint32
	HighPart int32
}

type luidAndAttributes struct {
	Luid       luid
	Attributes uint32
}

type tokenPrivileges struct {
	PrivilegeCount uint32
	Privileges     [1]luidAndAttributes
}

// enableShutdownPrivilege 为当前进程开启 SeShutdownPrivilege（关机/重启需要）。
func enableShutdownPrivilege() error {
	var token syscall.Handle
	hProcess, _ := syscall.GetCurrentProcess()
	r, _, err := procOpenProcessToken.Call(
		uintptr(hProcess),
		uintptr(tokenAdjustPrivileges|tokenQuery),
		uintptr(unsafe.Pointer(&token)),
	)
	if r == 0 {
		return err
	}
	defer syscall.CloseHandle(token)

	var luidVal luid
	name, _ := syscall.UTF16PtrFromString(seShutdownName)
	r, _, err = procLookupPrivilegeValueW.Call(0, uintptr(unsafe.Pointer(name)), uintptr(unsafe.Pointer(&luidVal)))
	if r == 0 {
		return err
	}

	tp := tokenPrivileges{
		PrivilegeCount: 1,
		Privileges:     [1]luidAndAttributes{{Luid: luidVal, Attributes: sePrivilegeEnabled}},
	}
	r, _, err = procAdjustTokenPrivileges.Call(uintptr(token), 0, uintptr(unsafe.Pointer(&tp)), 0, 0, 0)
	if r == 0 {
		return err
	}
	return nil
}

// preparePower 在执行关机/重启前先检查权限，避免给手机端返回一个假的成功。
func preparePower() error {
	return enableShutdownPrivilege()
}

// systemPower 执行关机或重启：优先调用 ExitWindowsEx，失败再回落到系统 shutdown.exe。
func systemPower(kind string) error {
	flags := uint32(ewxForceIfHung)
	if kind == "reboot" {
		flags |= ewxReboot
	} else {
		flags |= ewxPowerOff
	}

	_ = enableShutdownPrivilege()
	r, _, err := procExitWindowsEx.Call(uintptr(flags), uintptr(shutdownReasonPlanned))
	if r != 0 {
		return nil
	}
	if e := powerFallback(kind); e != nil {
		if errno, ok := err.(syscall.Errno); ok && errno == 0 {
			return e
		}
		return err
	}
	return nil
}

func powerFallback(kind string) error {
	args := []string{"/f", "/t", "0"}
	if kind == "reboot" {
		args = append(args, "/r")
	} else {
		args = append(args, "/s")
	}
	cmd := exec.Command("shutdown.exe", args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	return cmd.Run()
}
