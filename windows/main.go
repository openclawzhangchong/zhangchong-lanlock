package main

import (
	"embed"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

//go:embed web/index.html
var webFS embed.FS

const version = "1.0.0"

var (
	httpPort int = 51780
	udpPort  int = 51777
	lastLock string
	mu       sync.Mutex
)

func init() {
	if v, err := strconv.Atoi(os.Getenv("LANLOCK_HTTP_PORT")); err == nil && v > 0 && v < 65536 {
		httpPort = v
	}
	if v, err := strconv.Atoi(os.Getenv("LANLOCK_UDP_PORT")); err == nil && v > 0 && v < 65536 {
		udpPort = v
	}
}

func logf(format string, args ...interface{}) {
	line := fmt.Sprintf("[%s] %s\n", time.Now().Format("2006-01-02 15:04:05"), fmt.Sprintf(format, args...))
	fmt.Print(line)
	mu.Lock()
	defer mu.Unlock()
	if exe, err := os.Executable(); err == nil {
		p := filepath.Join(filepath.Dir(exe), "lanlock.log")
		if f, err := os.OpenFile(p, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); err == nil {
			_, _ = f.WriteString(line)
			_ = f.Close()
		}
	}
}

func localIPs() []string {
	var out []string
	ifaces, err := net.Interfaces()
	if err != nil {
		return out
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip == nil || ip.IsLoopback() {
				continue
			}
			v4 := ip.To4()
			if v4 == nil || v4[0] == 169 && v4[1] == 254 {
				continue // 跳过自动私有地址（链路本地）
			}
			out = append(out, v4.String())
		}
	}
	// 优先展示家用/办公网地址，虚拟网卡地址靠后
	priority := func(s string) int {
		if strings.HasPrefix(s, "192.168.") || strings.HasPrefix(s, "10.") {
			return 0
		}
		if strings.HasPrefix(s, "172.") {
			return 1
		}
		return 2
	}
	sort.SliceStable(out, func(i, j int) bool { return priority(out[i]) < priority(out[j]) })
	return out
}

func hostname() string {
	h, err := os.Hostname()
	if err != nil || h == "" {
		return "Windows-PC"
	}
	return h
}

func setCORS(w http.ResponseWriter) {
	w.Header().Set("Access-Control-Allow-Origin", "*")
	w.Header().Set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
	w.Header().Set("Access-Control-Allow-Headers", "Content-Type")
}

func writeJSON(w http.ResponseWriter, v interface{}) {
	setCORS(w)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(v)
}

func infoHandler(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]interface{}{
		"type":     "lanlock",
		"ver":      version,
		"name":     hostname(),
		"host":     hostname(),
		"http":     fmt.Sprintf("http://0.0.0.0:%d", httpPort),
		"ips":      localIPs(),
		"lastLock": lastLock,
		"os":       "Windows",
	})
}

func lockHandler(w http.ResponseWriter, r *http.Request) {
	setCORS(w)
	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	if err := lockWorkstation(); err != nil {
		logf("锁屏指令执行失败: %v", err)
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	lastLock = time.Now().Format("2006-01-02 15:04:05")
	logf("收到锁屏指令，已执行 LockWorkStation，来源=%s", r.RemoteAddr)
	writeJSON(w, map[string]interface{}{"ok": true, "time": lastLock})
}

func indexHandler(w http.ResponseWriter, r *http.Request) {
	data, err := webFS.ReadFile("web/index.html")
	if err != nil {
		http.Error(w, "页面未找到", http.StatusNotFound)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(data)
}

func startUDP() {
	addr := &net.UDPAddr{IP: net.IPv4zero, Port: udpPort}
	conn, err := net.ListenUDP("udp4", addr)
	if err != nil {
		logf("UDP 发现服务启动失败（端口 %d）: %v", udpPort, err)
		return
	}
	defer conn.Close()
	buf := make([]byte, 2048)
	logf("局域网发现服务已启动，UDP 端口 %d", udpPort)
	for {
		n, remote, err := conn.ReadFromUDP(buf)
		if err != nil || n == 0 {
			continue
		}
		msg := string(buf[:n])
		if !strings.Contains(strings.ToUpper(msg), "LANLOCK_DISCOVER") {
			continue
		}
		ips := localIPs()
		httpAddr := ""
		if len(ips) > 0 {
			httpAddr = fmt.Sprintf("http://%s:%d", ips[0], httpPort)
		}
		resp := map[string]interface{}{
			"type": "lanlock",
			"ver":  version,
			"name": hostname(),
			"host": hostname(),
			"http": httpAddr,
			"ips":  ips,
		}
		b, _ := json.Marshal(resp)
		_, _ = conn.WriteToUDP(b, remote)
		logf("响应发现请求: %s", remote.IP.String())
	}
}

func main() {
	logf("局域网锁屏服务 v%s 启动中...", version)
	ips := localIPs()
	logf("本机名称: %s", hostname())
	for _, ip := range ips {
		logf("手机访问地址: http://%s:%d", ip, httpPort)
	}
	if len(ips) == 0 {
		logf("警告: 未检测到局域网 IPv4 地址，请检查网络连接")
	}

	go startUDP()

	mux := http.NewServeMux()
	mux.HandleFunc("/", indexHandler)
	mux.HandleFunc("/api/info", infoHandler)
	mux.HandleFunc("/api/lock", lockHandler)
	mux.HandleFunc("/favicon.ico", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusNoContent) })

	srv := &http.Server{
		Addr:              fmt.Sprintf(":%d", httpPort),
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second,
	}
	logf("HTTP 服务已启动，端口 %d，等待手机控制...", httpPort)
	if err := srv.ListenAndServe(); err != nil {
		logf("HTTP 服务异常退出: %v", err)
		time.Sleep(5 * time.Second)
	}
}
