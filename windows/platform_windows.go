//go:build windows

package main

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

var (
	shell32          = windows.NewLazySystemDLL("shell32.dll")
	user32           = windows.NewLazySystemDLL("user32.dll")
	procShellExecute = shell32.NewProc("ShellExecuteW")
	procMessageBox   = user32.NewProc("MessageBoxW")
	serviceMutex     windows.Handle
)

func isElevated() bool {
	return windows.GetCurrentProcessToken().IsElevated()
}

func elevate(arg string) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	verb, _ := windows.UTF16PtrFromString("runas")
	file, _ := windows.UTF16PtrFromString(exe)
	params, _ := windows.UTF16PtrFromString(arg)
	dir, _ := windows.UTF16PtrFromString(filepath.Dir(exe))

	ret, _, _ := procShellExecute.Call(
		0,
		uintptr(unsafe.Pointer(verb)),
		uintptr(unsafe.Pointer(file)),
		uintptr(unsafe.Pointer(params)),
		uintptr(unsafe.Pointer(dir)),
		1, // SW_SHOWNORMAL
	)
	if ret <= 32 {
		return fmt.Errorf("用户取消了授权或启动失败（code %d）", ret)
	}
	return nil
}

func showMessage(title, text string) {
	t, _ := windows.UTF16PtrFromString(title)
	m, _ := windows.UTF16PtrFromString(text)
	// MB_OK | MB_ICONINFORMATION | MB_TOPMOST
	procMessageBox.Call(0, uintptr(unsafe.Pointer(m)), uintptr(unsafe.Pointer(t)), 0x00000040|0x00040000)
}

func serviceRunning() bool {
	name, _ := windows.UTF16PtrFromString(`Local\LanLockServiceMutex`)
	h, err := windows.CreateMutex(nil, false, name)
	if h != 0 {
		defer windows.CloseHandle(h)
	}
	return errors.Is(err, windows.ERROR_ALREADY_EXISTS)
}

func acquireServiceMutex() bool {
	name, _ := windows.UTF16PtrFromString(`Local\LanLockServiceMutex`)
	h, err := windows.CreateMutex(nil, false, name)
	if errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		if h != 0 {
			windows.CloseHandle(h)
		}
		return false
	}
	serviceMutex = h
	return true
}

func runHidden(name string, args ...string) (string, error) {
	cmd := exec.Command(name, args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: windows.CREATE_NO_WINDOW,
	}
	out, err := cmd.CombinedOutput()
	return strings.TrimSpace(string(out)), err
}

var firewallRules = []struct {
	name  string
	proto string
	port  string
}{
	{"LanLock-TCP-51780", "TCP", "51780"},
	{"LanLock-UDP-51777", "UDP", "51777"},
}

var legacyRuleNames = []string{
	"LanLock Discovery UDP 51777",
	"LanLock Control TCP 51780",
	"LanLock-TCP-51780",
	"LanLock-UDP-51777",
}

func configureFirewall() error {
	for _, n := range legacyRuleNames {
		_, _ = runHidden("netsh", "advfirewall", "firewall", "delete", "rule", "name="+n)
	}
	for _, r := range firewallRules {
		out, err := runHidden("netsh", "advfirewall", "firewall", "add", "rule",
			"name="+r.name,
			"dir=in",
			"action=allow",
			"protocol="+r.proto,
			"localport="+r.port,
			"remoteip=localsubnet",
			"profile=any",
			"enable=yes",
		)
		if err != nil {
			return fmt.Errorf("%s 端口放行失败：%v\n%s", r.proto, err, out)
		}
	}
	return nil
}

func removeFirewall() {
	for _, n := range legacyRuleNames {
		_, _ = runHidden("netsh", "advfirewall", "firewall", "delete", "rule", "name="+n)
	}
}

func setAutostart() error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	key, _, err := registry.CreateKey(registry.CURRENT_USER,
		`Software\Microsoft\Windows\CurrentVersion\Run`, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer key.Close()

	value := fmt.Sprintf(`"%s" --run`, exe)
	if err := key.SetStringValue("LanLock", value); err != nil {
		return err
	}

	// 清理旧版本写入启动目录的快捷方式，避免重复启动
	_ = os.Remove(filepath.Join(os.Getenv("APPDATA"),
		`Microsoft\Windows\Start Menu\Programs\Startup`, "LanLock.lnk"))
	return nil
}

func removeAutostart() {
	key, err := registry.OpenKey(registry.CURRENT_USER,
		`Software\Microsoft\Windows\CurrentVersion\Run`, registry.SET_VALUE)
	if err == nil {
		_ = key.DeleteValue("LanLock")
		_ = key.Close()
	}
	_ = os.Remove(filepath.Join(os.Getenv("APPDATA"),
		`Microsoft\Windows\Start Menu\Programs\Startup`, "LanLock.lnk"))
}
