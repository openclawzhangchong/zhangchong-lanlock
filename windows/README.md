# LanLock — 局域网锁屏控制（Windows 10/11 64 位）

手机和电脑连同一个 Wi-Fi，手机即可自动发现局域网内的电脑，点一下按钮锁定屏幕。

**Windows 端只有一个 `LanLock.exe`：双击就自动放行防火墙、设置开机自启并开始运行，不需要安装 Python，也不需要手动改任何设置。**

> 安全提示：当前版本无需密码，同一局域网内任何设备都能锁屏，请只在可信网络中使用。

---

## 一、电脑端：双击一个 exe 即可

1. 把 `LanLock.exe` 放到一个固定目录，例如 `C:\LanLock\LanLock.exe`（不要放在压缩包里直接运行）。
2. **双击 `LanLock.exe`**，弹出「用户账户控制」时点「**是**」。
3. 稍等片刻会弹出「LanLock 安装完成」，里面直接列出**手机访问地址**，例如：
   ```
   http://192.168.1.23:51780
   ```
   点「确定」后服务就在后台运行了，窗口不会常驻。

它会自动完成三件事：

- 添加入站防火墙规则：TCP `51780`、UDP `51777`，**仅允许局域网**

- 写入当前用户的开机启动项（注册表 `HKCU\...\Run`），以后每次登录 Windows 自动后台启动，**不会每次弹 UAC**

- 立即启动服务

> 如果 Windows SmartScreen 提示「未知发布者」，点「更多信息 → 仍要运行」即可（exe 没有购买代码签名证书）。

### 查看访问地址

- 安装完成弹窗里会直接显示
- 或打开 exe 同目录的 `lanlock.log`，里面有 `手机访问地址: http://...`
- 如果目录不可写，日志会放到 `%LOCALAPPDATA%\LanLock\lanlock.log`

### 卸载

双击 `卸载.bat`（会自动请求管理员权限），会删除防火墙规则和开机自启。若服务仍在运行，在任务管理器里结束 `LanLock.exe` 即可。

也可以在命令行执行：

```
LanLock.exe --uninstall
```

---

## 二、手机端

### 方式 A：安卓 APP（推荐）

安装 `LanLock-Android-debug.apk`，打开后自动扫描局域网，点电脑卡片上的「锁定」。

### 方式 B：网页版

手机浏览器打开电脑的访问地址，例如 `http://192.168.1.23:51780`，页面自动扫描同网段电脑，点「锁定」。可「添加到主屏幕」。

---

## 三、工作原理

- `LanLock.exe` 正常双击 = 安装模式：UAC 提权 → 配置防火墙和自启 → 启动服务
- 开机自启时以 `LanLock.exe --run` 运行，只启动服务，不弹 UAC、不重复配置
- 服务监听 `TCP 51780`（网页 + 控制接口）和 `UDP 51777`（局域网发现应答）
- 锁屏调用 Windows API `user32.dll!LockWorkStation`，等效 `Win + L`
- 单实例互斥：重复双击不会启动多个服务

端口可用环境变量 `LANLOCK_HTTP_PORT`、`LANLOCK_UDP_PORT` 修改；改 HTTP 端口后需同步修改 `web/index.html` 里的 `const PORT`。

---

## 四、常见问题

| 现象 | 解决办法 |
|---|---|
| 双击后没有反应 | 看是否被 SmartScreen 拦截；看 `lanlock.log`；确认 UAC 点了「是」 |
| 手机扫不到电脑 | 确认手机和电脑同一网段；确认安装时防火墙配置成功；关闭路由器的「AP 隔离 / 访客网络隔离」 |
| 点锁定没反应 | 电脑必须处于已登录的桌面状态；远程桌面断开后需回到本机会话 |
| 提示端口被占用 | 旧版本可能仍在运行，任务管理器结束 `LanLock.exe` / `LanLock-Silent.exe` 后重试 |
| 换电脑/移动了 exe 位置 | 重新双击一次 `LanLock.exe`，会更新自启路径 |
| 公司电脑装不上 | 可能被组策略禁止写入 Run 项或修改防火墙，需要 IT 放行 |

---

## 五、自行编译

需要 Go 1.21+：

```bash
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -H windowsgui" -o LanLock.exe .
```

源码文件：

- `main.go`：服务端、HTTP API、UDP 发现、日志
- `platform_windows.go`：UAC 提权、防火墙、注册表自启、单实例、弹窗
- `lock_windows.go`：调用 `LockWorkStation`
- `web/index.html`：手机网页控制端（编译时嵌入 exe）
