# LanLock — 手机局域网锁屏 Windows 电脑

手机和 Windows 10/11 电脑连同一个 Wi-Fi，手机即可**自动发现**局域网内的电脑，点一下按钮**锁定电脑屏幕**。无需密码，服务端为独立 exe，支持开机自启。

## 功能

- 安卓 APP 自动发现局域网可控电脑（UDP 发现 + HTTP 网段扫描双保险）
- 手机网页版控制端（无需安装 APP，电脑服务端直接托管）
- 一键锁屏（调用 Windows `LockWorkStation`，等效 `Win + L`）
- Windows 服务端单文件 exe，64 位，无需 Python/运行时环境
- 开机自启 / 防火墙一键配置脚本

> 安全提示：当前版本**无密码验证**，同一局域网内任何设备都可以锁屏，请只在可信网络中使用。

## 目录

| 目录 | 说明 |
|---|---|
| `windows/` | Windows 服务端源码（Go）、编译好的 exe、开机自启/防火墙脚本、网页控制端 |
| `android/` | 安卓 APP 源码（Java + Gradle），可编译出 debug APK |

## 快速开始

### 电脑端

1. 从 [Releases](https://github.com/openclawzhangchong/lanlock/releases) 下载 `LanLock-Windows-x64.zip` 并解压到电脑（建议 `C:\LanLock`）
2. 双击 `放行防火墙.bat`（弹 UAC 点「是」）
3. 双击 `设置开机自启.bat`
4. 打开 `lanlock.log` 查看手机访问地址，如 `http://192.168.1.23:51780`

### 手机端

- **推荐**：从 [Releases](https://github.com/openclawzhangchong/lanlock/releases) 下载 `LanLock-Android-debug.apk` 安装，打开后自动扫描局域网
- 或用浏览器打开电脑的访问地址，使用网页版，无需安装

## 自行编译

Windows 服务端（需要 Go）：

```bash
cd windows
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -o LanLock.exe .
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -ldflags "-H windowsgui" -o LanLock-Silent.exe .
```

安卓 APP（需要 Android SDK 34 + JDK 17+）：

```bash
cd android
./gradlew assembleDebug
# 输出: app/build/outputs/apk/debug/app-debug.apk
```

`gradle-wrapper.properties` 使用腾讯云 Gradle 镜像，国内网络可直接构建。

## 通信协议

- UDP `51777`：向该端口发送包含 `LANLOCK_DISCOVER` 的数据包，服务端返回 JSON 应答
- HTTP `51780`：`GET /api/info` 返回设备信息，`POST /api/lock` 执行锁屏

详见 `windows/README.md`。
