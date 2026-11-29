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

const version = "1.4.0"

var (
	httpPort int = 51780
	udpPort  int = 51777
	lastLock string
	mu       sync.Mutex
	logOnce  sync.Once
	logFile  string
)

func init() {
	if v, err := strconv.Atoi(os.Getenv("LANLOCK_HTTP_PORT")); err == nil && v > 0 && v < 65536 {
		httpPort = v
	}
	if v, err := strconv.Atoi(os.Getenv("LANLOCK_UDP_PORT")); err == nil && v > 0 && v < 65536 {
		udpPort = v
	}
}

func main() {
	mode := "install"
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "--run":
			mode = "run"
		case "--install":
			mode = "install"
		case "--uninstall":
			mode = "uninstall"
		}
	}

	switch mode {
	case "run":
		if !acquireServiceMutex() {
			return
		}
		startServer("")
	case "uninstall":
		if !isElevated() {
			_ = elevate("--uninstall")
			return
		}
		doUninstall()
	default:
		if serviceRunning() {
			showMessage("LanLock 已在运行", "服务已经在后台运行。\n\n手机访问地址：\n"+accessURLs()+"\n\n如需重新配置，请先在任务管理器中结束 LanLock.exe 再双击本程序。")
			return
		}
		if !isElevated() {
			if err := elevate("--install"); err != nil {
				showMessage("需要管理员权限", "放行防火墙和设置开机自启需要管理员权限。\n\n请在弹出的“用户账户控制”窗口点击“是”。\n\n错误信息："+err.Error())
			}
			return
		}
		doInstall()
	}
}

func doInstall() {
	logf("开始一键配置 v%s", version)

	if err := configureFirewall(); err != nil {
		logf("防火墙配置失败: %v", err)
		showMessage("防火墙配置失败", "无法自动放行防火墙，手机将无法连接。\n\n"+err.Error()+"\n\n请尝试右键“以管理员身份运行”。")
		return
	}
	logf("防火墙已放行：TCP %d / UDP %d（仅局域网）", httpPort, udpPort)

	if err := setAutostart(); err != nil {
		logf("开机自启设置失败: %v", err)
		showMessage("开机自启设置失败", "防火墙已配置成功，但写入开机启动项失败。\n\n"+err.Error())
	} else {
		logf("已设置开机自动启动")
	}

	if !acquireServiceMutex() {
		showMessage("LanLock 已在运行", "检测到服务已经在后台运行。\n\n手机访问地址：\n"+accessURLs())
		return
	}

	startServer("install")
}

func doUninstall() {
	logf("开始卸载配置")
	removeFirewall()
	removeAutostart()
	logf("已删除防火墙规则和开机自启")
	showMessage("LanLock 已卸载", "已删除防火墙规则和开机自启项。\n\n如果服务仍在运行，请在任务管理器中结束 LanLock.exe。")
}

func startServer(notify string) {
	ips := localIPs()
	logf("局域网锁屏服务 v%s 启动，本机名称：%s", version, hostname())
	for _, ip := range ips {
		logf("手机访问地址: http://%s:%d", ip, httpPort)
	}
	if len(ips) == 0 {
		logf("警告: 未检测到局域网 IPv4 地址")
	}

	ln, err := net.Listen("tcp", fmt.Sprintf(":%d", httpPort))
	if err != nil {
		logf("HTTP 端口监听失败: %v", err)
		showMessage("LanLock 启动失败", fmt.Sprintf("端口 %d 被占用，可能旧版本仍在运行。\n\n请在任务管理器中结束 LanLock-Silent.exe / LanLock.exe 后重试。\n\n错误：%v", httpPort, err))
		return
	}

	go startUDP()

	mux := http.NewServeMux()
	mux.HandleFunc("/", indexHandler)
	mux.HandleFunc("/api/info", infoHandler)
	mux.HandleFunc("/api/lock", lockHandler)
	mux.HandleFunc("/api/shutdown", powerHandler("shutdown"))
	mux.HandleFunc("/api/reboot", powerHandler("reboot"))
	mux.HandleFunc("/api/closebrowser", closeBrowserHandler)
	mux.HandleFunc("/api/block", blockHandler)
	mux.HandleFunc("/favicon.ico", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusNoContent) })

	srv := &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second,
	}
	go func() {
		if err := srv.Serve(ln); err != nil {
			logf("HTTP 服务异常退出: %v", err)
		}
	}()
	logf("HTTP 服务已启动，监听 0.0.0.0:%d（所有网卡），等待手机控制...", httpPort)

	switch notify {
	case "install":
		showMessage("LanLock 安装完成", "已自动完成：\n"+
			"• 放行防火墙（端口 + 程序双重放行，仅局域网）\n"+
			"• 公用网络改为专用网络\n"+
			"• 设置开机自动启动\n\n"+
			"手机访问地址：\n"+accessURLs()+"\n\n"+
			"手机打不开？按顺序检查：\n"+
			"1. 手机和电脑连的是同一个 Wi-Fi（不是访客网络）\n"+
			"2. 路由器关闭了「AP 隔离 / 无线隔离」\n"+
			"3. 暂时退出 360、火绒、电脑管家等安全软件\n"+
			"4. 手机浏览器直接打开上面的地址测试\n\n"+
			"服务已在后台运行，之后每次登录 Windows 都会自动启动。\n"+
			"卸载请运行 卸载.bat，或执行：LanLock.exe --uninstall")
	case "ready":
		showMessage("LanLock 已启动", "手机访问地址：\n"+accessURLs())
	}

	select {}
}

func logf(format string, args ...interface{}) {
	line := fmt.Sprintf("[%s] %s\n", time.Now().Format("2006-01-02 15:04:05"), fmt.Sprintf(format, args...))
	fmt.Print(line)

	logOnce.Do(func() {
		name := "lanlock.log"
		if exe, err := os.Executable(); err == nil {
			p := filepath.Join(filepath.Dir(exe), name)
			if f, err := os.OpenFile(p, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); err == nil {
				_ = f.Close()
				logFile = p
				return
			}
		}
		dir := filepath.Join(os.Getenv("LOCALAPPDATA"), "LanLock")
		_ = os.MkdirAll(dir, 0755)
		logFile = filepath.Join(dir, name)
	})

	if logFile == "" {
		return
	}
	mu.Lock()
	defer mu.Unlock()
	if f, err := os.OpenFile(logFile, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0644); err == nil {
		_, _ = f.WriteString(line)
		_ = f.Close()
	}
}

func accessURLs() string {
	ips := localIPs()
	if len(ips) == 0 {
		return "未检测到局域网 IP，请检查网络连接"
	}
	var b strings.Builder
	for i, ip := range ips {
		if i > 0 {
			b.WriteString("\n")
		}
		fmt.Fprintf(&b, "http://%s:%d", ip, httpPort)
	}
	return b.String()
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
				continue
			}
			out = append(out, v4.String())
		}
	}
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

// same24 判断两个 IPv4 是否在同一个 /24 网段
func same24(a, b string) bool {
	as := strings.Split(a, ".")
	bs := strings.Split(b, ".")
	if len(as) != 4 || len(bs) != 4 {
		return false
	}
	return as[0] == bs[0] && as[1] == bs[1] && as[2] == bs[2]
}

// orderIPs 把与请求方同网段的地址排在前面，避免手机拿到虚拟网卡（VMware、WSL、VPN）的 IP
func orderIPs(remote net.IP) []string {
	ips := localIPs()
	r4 := remote.To4()
	if r4 == nil || len(ips) < 2 {
		return ips
	}
	rip := r4.String()
	out := make([]string, 0, len(ips))
	seen := map[string]bool{}
	for _, ip := range ips {
		if same24(ip, rip) {
			out = append(out, ip)
			seen[ip] = true
		}
	}
	for _, ip := range ips {
		if !seen[ip] {
			out = append(out, ip)
		}
	}
	return out
}

func remoteIP(r *http.Request) net.IP {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	return net.ParseIP(strings.Trim(host, "[]"))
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
	writeJSONStatus(w, http.StatusOK, v)
}

func writeJSONStatus(w http.ResponseWriter, code int, v interface{}) {
	setCORS(w)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func infoHandler(w http.ResponseWriter, r *http.Request) {
	ips := orderIPs(remoteIP(r))
	httpAddr := ""
	if len(ips) > 0 {
		httpAddr = fmt.Sprintf("http://%s:%d", ips[0], httpPort)
	}
	writeJSON(w, map[string]interface{}{
		"type":     "lanlock",
		"ver":      version,
		"name":     hostname(),
		"host":     hostname(),
		"http":     httpAddr,
		"port":     httpPort,
		"ips":      ips,
		"lastLock": lastLock,
		"blocked":  blockEnabled(),
		"os":       "Windows",
	})
}

// closeBrowserHandler 关闭电脑上的 Chrome 与 Edge。
func closeBrowserHandler(w http.ResponseWriter, r *http.Request) {
	setCORS(w)
	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	result, err := closeBrowsers()
	if err != nil {
		logf("关闭浏览器失败: %v", err)
		writeJSONStatus(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	total := 0
	for _, n := range result {
		total += n
	}
	logf("收到关闭浏览器指令，结果=%v，来源=%s", result, r.RemoteAddr)
	writeJSON(w, map[string]interface{}{
		"ok":     true,
		"closed": result,
		"total":  total,
		"time":   time.Now().Format("2006-01-02 15:04:05"),
	})
}

// blockHandler 开启 / 关闭 bilibili 与 抖音 的访问拦截。
// POST {"on": true} 开启，POST {"on": false} 解除，GET 查询状态。
func blockHandler(w http.ResponseWriter, r *http.Request) {
	setCORS(w)
	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if r.Method == http.MethodGet {
		writeJSON(w, map[string]interface{}{"ok": true, "blocked": blockEnabled()})
		return
	}
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}

	var body struct {
		On *bool `json:"on"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.On == nil {
		writeJSONStatus(w, http.StatusBadRequest, map[string]interface{}{"ok": false, "error": "请求体需要 {\"on\": true/false}"})
		return
	}

	if err := setBlock(*body.On); err != nil {
		logf("设置视频拦截失败: %v", err)
		writeJSONStatus(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}

	label := "解除拦截"
	if *body.On {
		label = "开启拦截"
	}
	logf("%s bilibili / 抖音，来源=%s", label, r.RemoteAddr)
	writeJSON(w, map[string]interface{}{
		"ok":      true,
		"blocked": blockEnabled(),
		"domains": len(blockDomains),
		"time":    time.Now().Format("2006-01-02 15:04:05"),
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
		writeJSONStatus(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	lastLock = time.Now().Format("2006-01-02 15:04:05")
	logf("收到锁屏指令，已执行 LockWorkStation，来源=%s", r.RemoteAddr)
	writeJSON(w, map[string]interface{}{"ok": true, "time": lastLock})
}

// powerHandler 处理关机 / 重启。响应先返回给手机，1.5 秒后再真正执行，
// 这样手机端能在系统断电或断网前收到确认。
func powerHandler(kind string) http.HandlerFunc {
	label := "关机"
	if kind == "reboot" {
		label = "重启"
	}
	return func(w http.ResponseWriter, r *http.Request) {
		setCORS(w)
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		if err := preparePower(); err != nil {
			logf("%s指令被拒绝（权限不足）: %v", label, err)
			writeJSONStatus(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": "权限不足，请以管理员身份运行 LanLock 后再试"})
			return
		}
		logf("收到%s指令，1.5 秒后执行，来源=%s", label, r.RemoteAddr)
		writeJSON(w, map[string]interface{}{"ok": true, "action": kind, "time": time.Now().Format("2006-01-02 15:04:05")})
		go func() {
			time.Sleep(1500 * time.Millisecond)
			if err := systemPower(kind); err != nil {
				logf("%s执行失败: %v", label, err)
				return
			}
			logf("%s已执行", label)
		}()
	}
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
		if !strings.Contains(strings.ToUpper(string(buf[:n])), "LANLOCK_DISCOVER") {
			continue
		}
		ips := orderIPs(remote.IP)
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
