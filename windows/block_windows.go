//go:build windows

package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

const (
	blockBegin = "# >>> LanLock video block >>>"
	blockEnd   = "# <<< LanLock video block <<<"
	blockNote  = "# 由 LanLock 添加：屏蔽视频网站。解除请在手机端点「解除拦截」"
)

// blockDomains 是需要屏蔽的域名。只列 bilibili 与抖音的主站、接口与常用 CDN。
// 0.0.0.0 比 127.0.0.1 更彻底：连本机监听服务都不会被请求到。
var blockDomains = []string{
	// --- bilibili ---
	"bilibili.com",
	"www.bilibili.com",
	"m.bilibili.com",
	"api.bilibili.com",
	"app.bilibili.com",
	"passport.bilibili.com",
	"live.bilibili.com",
	"space.bilibili.com",
	"search.bilibili.com",
	"static.hdslb.com",
	"s1.hdslb.com",
	"i0.hdslb.com",
	"upos-sz-mirrorali.bilivideo.com",
	"upos-sz-mirror08c.bilivideo.com",
	"upos-hz-mirrorakam.bilivideo.com",
	"cn-hb-cu-01.bilivideo.com",
	"biliapi.net",
	"biliapi.com",
	// --- 抖音 ---
	"douyin.com",
	"www.douyin.com",
	"m.douyin.com",
	"v.douyin.com",
	"live.douyin.com",
	"www.douyinpic.com",
	"p3-sign.douyinpic.com",
	"p6-sign.douyinpic.com",
	"douyinvod.com",
	"www.douyinvod.com",
	"api.amemv.com",
}

func hostsFile() string {
	root := os.Getenv("SystemRoot")
	if root == "" {
		root = `C:\Windows`
	}
	return filepath.Join(root, "System32", "drivers", "etc", "hosts")
}

// blockEnabled 判断当前是否处于拦截状态。
func blockEnabled() bool {
	data, err := os.ReadFile(hostsFile())
	if err != nil {
		return false
	}
	return strings.Contains(string(data), blockBegin)
}

// stripBlock 从 hosts 文本中移除我们写入的区块。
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
	// 连同区块后面的换行一起清掉，避免反复开关留下空行
	for end < len(text) && (text[end] == '\n' || text[end] == '\r') {
		end++
	}
	return text[:start] + text[end:]
}

func flushDNS() {
	_, _ = runHidden("ipconfig", "/flushdns")
}

// applyDohPolicy 关闭 / 还原 Chrome 与 Edge 的「安全 DNS」策略。
// 浏览器一旦启用 DoH，解析会绕过 hosts，拦截会失效，所以拦截期间必须关掉。
func applyDohPolicy(on bool) {
	keys := []string{
		`HKLM\SOFTWARE\Policies\Google\Chrome`,
		`HKLM\SOFTWARE\Policies\Microsoft\Edge`,
	}
	for _, key := range keys {
		if on {
			_, _ = runHidden("reg", "add", key, "/v", "DnsOverHttpsMode", "/t", "REG_SZ", "/d", "off", "/f")
		} else {
			_, _ = runHidden("reg", "delete", key, "/v", "DnsOverHttpsMode", "/f")
		}
	}
}

// setBlock 打开或关闭视频站点拦截。
func setBlock(on bool) error {
	path := hostsFile()
	data, err := os.ReadFile(path)
	if err != nil {
		return fmt.Errorf("读取 hosts 失败: %v", err)
	}
	text := string(data)

	// 第一次开启时备份原始 hosts，方便手动恢复
	if on && !strings.Contains(text, blockBegin) {
		backup := path + ".lanlock.bak"
		if _, statErr := os.Stat(backup); os.IsNotExist(statErr) {
			_ = os.WriteFile(backup, data, 0644)
		}
	}

	text = stripBlock(text)

	if on {
		var b strings.Builder
		if !strings.HasSuffix(text, "\n") && text != "" {
			b.WriteString("\r\n")
		}
		b.WriteString(blockBegin + "\r\n")
		b.WriteString(blockNote + "\r\n")
		for _, d := range blockDomains {
			b.WriteString("0.0.0.0 " + d + "\r\n")
			b.WriteString(":: " + d + "\r\n")
		}
		b.WriteString(blockEnd + "\r\n")
		text += b.String()
	}

	// hosts 偶尔会被安全软件设成只读
	_ = os.Chmod(path, 0666)
	if err := os.WriteFile(path, []byte(text), 0666); err != nil {
		return fmt.Errorf("写入 hosts 失败（需要管理员权限）: %v", err)
	}

	flushDNS()
	applyDohPolicy(on)
	return nil
}
