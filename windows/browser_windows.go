//go:build windows

package main

import (
	"strings"
	"time"
)

// browserTargets 是要关闭的浏览器进程名。Chrome 与 Edge 的子进程（渲染、GPU）
// 都带同样的镜像名，按 IMAGENAME 结束即可整棵一起带走。
var browserTargets = []string{"chrome.exe", "msedge.exe"}

// procCount 统计某个镜像名当前在跑的进程数量。
func procCount(image string) int {
	out, err := runHidden("tasklist", "/FI", "IMAGENAME eq "+image, "/FO", "CSV", "/NH")
	if err != nil {
		return 0
	}
	n := 0
	for _, line := range strings.Split(out, "\n") {
		if strings.Contains(line, image) {
			n++
		}
	}
	return n
}

// closeBrowsers 关闭 Chrome 与 Edge。
// 第一步不带 /F，等于点窗口右上角的关闭按钮，浏览器会正常保存会话；
// 第二步对 2 秒后仍未退出的残留进程强制结束。
// 返回每个镜像名实际关闭的进程数。
func closeBrowsers() (map[string]int, error) {
	result := make(map[string]int, len(browserTargets))

	for _, image := range browserTargets {
		before := procCount(image)
		if before == 0 {
			result[image] = 0
			continue
		}

		// 温和关闭：Chrome / Edge 会保存标签页与表单状态后退出
		_, _ = runHidden("taskkill", "/IM", image, "/T")
		time.Sleep(2000 * time.Millisecond)

		// 强制结束卡住不退的进程
		_, _ = runHidden("taskkill", "/F", "/IM", image, "/T")
		time.Sleep(300 * time.Millisecond)

		after := procCount(image)
		if after < 0 {
			after = 0
		}
		closed := before - after
		if closed < 0 {
			closed = 0
		}
		result[image] = closed
	}

	return result, nil
}
