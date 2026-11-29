//go:build !windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"strings"
)

const (
	blockBegin = "# >>> LanLock video block >>>"
	blockEnd   = "# <<< LanLock video block <<<"
	blockNote  = "# 由 LanLock 添加：屏蔽视频网站"
)

var blockDomains = []string{
	"bilibili.com", "www.bilibili.com", "m.bilibili.com", "api.bilibili.com",
	"live.bilibili.com", "space.bilibili.com", "search.bilibili.com",
	"douyin.com", "www.douyin.com", "m.douyin.com", "v.douyin.com", "live.douyin.com",
}

func hostsFile() string { return "/etc/hosts" }

func blockEnabled() bool {
	data, err := os.ReadFile(hostsFile())
	if err != nil {
		return false
	}
	return strings.Contains(string(data), blockBegin)
}

func stripBlock(text string) string {
	start := strings.Index(text, blockBegin)
	if start < 0 {
		return text
	}
	rel := strings.Index(text[start:], blockEnd)
	if rel < 0 {
		return text[:start]
	}
	end := start + rel + len(blockEnd)
	for end < len(text) && (text[end] == '\n' || text[end] == '\r') {
		end++
	}
	return text[:start] + text[end:]
}

func flushDNS() {
	_, _ = exec.Command("resolvectl", "flush-caches").Output()
	_, _ = exec.Command("systemd-resolve", "--flush-caches").Output()
}

func applyDohPolicy(on bool) {}

func setBlock(on bool) error {
	path := hostsFile()
	data, err := os.ReadFile(path)
	if err != nil {
		return fmt.Errorf("读取 hosts 失败: %v", err)
	}
	text := string(data)
	if on && !strings.Contains(text, blockBegin) {
		if _, e := os.Stat(path + ".lanlock.bak"); os.IsNotExist(e) {
			_ = os.WriteFile(path+".lanlock.bak", data, 0644)
		}
	}
	text = stripBlock(text)
	if on {
		var b strings.Builder
		if !strings.HasSuffix(text, "\n") && text != "" {
			b.WriteString("\n")
		}
		b.WriteString(blockBegin + "\n" + blockNote + "\n")
		for _, d := range blockDomains {
			b.WriteString("0.0.0.0 " + d + "\n")
			b.WriteString(":: " + d + "\n")
		}
		b.WriteString(blockEnd + "\n")
		text += b.String()
	}
	_ = os.Chmod(path, 0666)
	if err := os.WriteFile(path, []byte(text), 0666); err != nil {
		return fmt.Errorf("写入 hosts 失败: %v", err)
	}
	flushDNS()
	applyDohPolicy(on)
	return nil
}
