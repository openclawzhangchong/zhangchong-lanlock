//go:build !windows

package main

import (
	"os/exec"
	"strings"
	"time"
)

var browserTargets = []string{"chrome", "msedge"}

func runHidden(name string, args ...string) (string, error) {
	cmd := exec.Command(name, args...)
	out, err := cmd.CombinedOutput()
	return string(out), err
}

func procCount(image string) int {
	// 只匹配进程名开头，避免 pkill -f 误伤命令行里含 chrome 字样的无关进程
	out, err := runHidden("pgrep", "-c", "-f", "^"+image+"( |$)")
	if err != nil {
		return 0
	}
	n := 0
	for _, line := range strings.Split(out, "\n") {
		line = strings.TrimSpace(line)
		if line != "" {
			n++
		}
	}
	return n
}

func closeBrowsers() (map[string]int, error) {
	result := make(map[string]int, len(browserTargets))
	for _, image := range browserTargets {
		before := procCount(image)
		_, _ = runHidden("pkill", "-TERM", "-f", "^"+image+"( |$)")
		time.Sleep(2 * time.Second)
		_, _ = runHidden("pkill", "-KILL", "-f", "^"+image+"( |$)")
		result[image] = before
	}
	return result, nil
}
