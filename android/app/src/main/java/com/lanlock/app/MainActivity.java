package com.lanlock.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {

    private static final int HTTP_PORT = 51780;
    private static final int UDP_PORT = 51777;

    // 下载地址集中在这里，换仓库只改一行
    private static final String REPO = "openclawzhangchong/zhangchong-lanlock";
    private static final String APK_URL = "https://github.com/" + REPO + "/releases/latest/download/LanLock-Android-debug.apk";
    private static final String EXE_URL = "https://github.com/" + REPO + "/releases/latest/download/LanLock-Windows-x64.zip";
    private static final String SITE_URL = "https://openclawzhangchong.github.io/zhangchong-lanlock/";
    private static final String API_LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";

    private static final int MENU_UPDATE = 1;
    private static final int MENU_EXE = 2;
    private static final int MENU_APK = 3;
    private static final int MENU_SITE = 4;

    private final Map<String, Device> devices = Collections.synchronizedMap(new LinkedHashMap<>());
    private final ExecutorService orchestrator = Executors.newSingleThreadExecutor();
    private final ExecutorService workers = Executors.newFixedThreadPool(48);
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView statusText;
    private LinearLayout deviceList;
    private EditText manualIp;
    private volatile boolean scanning = false;

    private static class Device {
        final String name;
        final String ip;
        boolean blocked;   // 该电脑当前是否已屏蔽视频网站

        Device(String name, String ip) {
            this.name = name;
            this.ip = ip;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        deviceList = findViewById(R.id.deviceList);
        manualIp = findViewById(R.id.manualIp);

        findViewById(R.id.scanButton).setOnClickListener(v -> discover());
        findViewById(R.id.addButton).setOnClickListener(v -> addManual());
        findViewById(R.id.menuButton).setOnClickListener(this::showMenu);

        render();
        discover();
    }

    @Override
    protected void onDestroy() {
        orchestrator.shutdownNow();
        workers.shutdownNow();
        super.onDestroy();
    }

    private void discover() {
        if (scanning) return;
        scanning = true;
        devices.clear();
        render();
        statusText.setText(R.string.scanning);

        orchestrator.execute(() -> {
            List<String> prefixes = localSubnetPrefixes();

            // 第一路：UDP 广播发现（服务端 UDP 51777 会应答，回包来源地址即最佳连接地址）
            udpDiscover(prefixes);

            // 第二路：HTTP 网段扫描，兼容广播被路由器拦截的情况
            List<String> ips = new ArrayList<>();
            for (String p : prefixes) {
                for (int i = 1; i <= 254 && ips.size() < 762; i++) ips.add(p + "." + i);
            }
            if (!ips.isEmpty()) {
                CountDownLatch latch = new CountDownLatch(ips.size());
                for (String ip : ips) {
                    workers.execute(() -> {
                        try {
                            Device d = probe(ip);
                            if (d != null) addDevice(d);
                        } finally {
                            latch.countDown();
                        }
                    });
                }
                try {
                    latch.await(25, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            final int count = devices.size();
            scanning = false;
            main.post(() -> {
                statusText.setText(count > 0 ? getString(R.string.done, count) : getString(R.string.done_none));
                render();
            });
        });
    }

    private void udpDiscover(List<String> prefixes) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(700);
            byte[] req = "LANLOCK_DISCOVER".getBytes(StandardCharsets.UTF_8);

            List<String> targets = new ArrayList<>();
            targets.add("255.255.255.255");
            for (String p : prefixes) targets.add(p + ".255");
            for (String t : targets) {
                try {
                    socket.send(new DatagramPacket(req, req.length, InetAddress.getByName(t), UDP_PORT));
                } catch (Exception ignored) {
                }
            }

            long deadline = System.currentTimeMillis() + 2500;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < deadline) {
                try {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    socket.receive(packet);
                    String text = new String(packet.getData(), packet.getOffset(),
                            packet.getLength(), StandardCharsets.UTF_8);
                    JSONObject obj = new JSONObject(text);
                    if (!"lanlock".equals(obj.optString("type"))) continue;
                    String name = obj.optString("name", "Windows PC");

                    // 回包的来源地址，就是服务端能被我方访问到的地址，优先使用它
                    String ip = packet.getAddress() != null
                            ? packet.getAddress().getHostAddress() : null;
                    if (!validIp(ip) || ip.startsWith("0.")) {
                        ip = pickIp(obj.optJSONArray("ips"), prefixes);
                    }
                    if (validIp(ip)) addDevice(new Device(name, ip));
                } catch (java.net.SocketTimeoutException e) {
                    break;
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (socket != null) socket.close();
        }
    }

    private static String pickIp(JSONArray arr, List<String> prefixes) {
        if (arr == null) return null;
        String fallback = null;
        for (int i = 0; i < arr.length(); i++) {
            String ip = arr.optString(i, "");
            if (!validIp(ip)) continue;
            if (fallback == null) fallback = ip;
            for (String p : prefixes) {
                if (ip.startsWith(p + ".")) return ip;
            }
        }
        return fallback;
    }

    private Device probe(String ip) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + ":" + HTTP_PORT + "/api/info");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(700);
            conn.setReadTimeout(700);
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            String body = readAll(conn.getInputStream());
            JSONObject obj = new JSONObject(body);
            if (!"lanlock".equals(obj.optString("type"))) return null;
            Device d = new Device(obj.optString("name", "Windows PC"), ip);
            d.blocked = obj.optBoolean("blocked", false);
            return d;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void addManual() {
        String ip = manualIp.getText().toString().trim();
        if (!validIp(ip)) {
            toast(getString(R.string.bad_ip));
            return;
        }
        workers.execute(() -> {
            Device d = probe(ip);
            main.post(() -> {
                if (d != null) {
                    addDevice(d);
                    render();
                    manualIp.setText("");
                    toast(getString(R.string.added) + "：" + d.name);
                } else {
                    toast(getString(R.string.not_found));
                }
            });
        });
    }

    private void addDevice(Device d) {
        if (d != null && validIp(d.ip)) devices.put(d.ip, d);
    }

    // 锁定无需确认，直接执行
    private void lockDevice(String ip, Button button) {
        sendCommand(ip, "lock", button);
    }

    private void confirmPower(String ip, String name, String act, Button button) {
        boolean reboot = "reboot".equals(act);
        new AlertDialog.Builder(this)
                .setTitle(reboot ? R.string.confirm_reboot_title : R.string.confirm_shutdown_title)
                .setMessage(getString(reboot ? R.string.confirm_reboot_msg : R.string.confirm_shutdown_msg, name))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.confirm, (d, w) -> sendCommand(ip, act, button))
                .show();
    }

    private void sendCommand(String ip, String act, Button button) {
        final int labelRes = "lock".equals(act) ? R.string.lock
                : ("reboot".equals(act) ? R.string.reboot : R.string.shutdown);
        final int doneRes = "lock".equals(act) ? R.string.locked
                : ("reboot".equals(act) ? R.string.reboot_sent : R.string.shutdown_sent);
        final int failRes = "lock".equals(act) ? R.string.lock_failed : R.string.power_failed;

        button.setEnabled(false);
        button.setText(R.string.sending);
        workers.execute(() -> {
            boolean ok = false;
            HttpURLConnection conn = null;
            try {
                URL url = new URL("http://" + ip + ":" + HTTP_PORT + "/api/" + act);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(1500);
                conn.setReadTimeout(2500);
                ok = conn.getResponseCode() == HttpURLConnection.HTTP_OK;
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            final boolean result = ok;
            main.post(() -> {
                button.setEnabled(true);
                button.setText(labelRes);
                toast(getString(result ? doneRes : failRes));
            });
        });
    }

    // 关闭浏览器前确认一次，避免误触关掉正在编辑的页面
    private void confirmBrowser(Device d, Button button) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.confirm_browser_title)
                .setMessage(getString(R.string.confirm_browser_msg, d.name))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.confirm, (dlg, w) -> closeBrowser(d, button))
                .show();
    }

    private void closeBrowser(Device d, Button button) {
        button.setEnabled(false);
        button.setText(R.string.sending);
        workers.execute(() -> {
            JSONObject res = postCommand(d.ip, "/api/closebrowser", null);
            final int n = res == null ? -1 : res.optInt("total", 0);
            main.post(() -> {
                button.setEnabled(true);
                button.setText(R.string.close_browser);
                if (n < 0) {
                    toast(getString(R.string.block_failed));
                } else {
                    toast(getString(n > 0 ? R.string.browser_closed : R.string.browser_none, n));
                }
            });
        });
    }

    private void toggleBlock(Device d, Button button) {
        final boolean turnOn = !d.blocked;
        new AlertDialog.Builder(this)
                .setTitle(turnOn ? R.string.confirm_block_title : R.string.confirm_unblock_title)
                .setMessage(getString(turnOn ? R.string.confirm_block_msg : R.string.confirm_unblock_msg, d.name))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.confirm, (dlg, w) -> runBlock(d, turnOn, button))
                .show();
    }

    private void runBlock(Device d, boolean turnOn, Button button) {
        button.setEnabled(false);
        button.setText(R.string.sending);
        workers.execute(() -> {
            JSONObject res = postCommand(d.ip, "/api/block", turnOn);
            boolean ok = res != null && res.optBoolean("ok", false);
            if (ok) d.blocked = res.optBoolean("blocked", turnOn);
            final boolean success = ok;
            final boolean state = res == null ? turnOn : res.optBoolean("blocked", turnOn);
            main.post(() -> {
                button.setEnabled(true);
                button.setText(state ? R.string.unblock_video : R.string.block_video);
                button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                        state ? 0xFF1C8A63 : 0xFF6D3FD0));
                if (!success) {
                    toast(getString(R.string.block_failed));
                } else {
                    toast(getString(state ? R.string.block_on : R.string.block_off));
                }
                render();
            });
        });
    }

    /**
     * 发送带 JSON 体的 POST。payload 为 null 时只发一个空 POST（关闭浏览器用）。
     * 返回服务端的 JSON，失败返回 null。
     */
    private JSONObject postCommand(String ip, String path, Boolean on) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + ":" + HTTP_PORT + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(1500);
            // 写 hosts + 刷新 DNS 需要几秒，读超时放宽
            conn.setReadTimeout(8000);
            if (on != null) {
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                conn.getOutputStream().write(("{\"on\":" + on + "}").getBytes("UTF-8"));
            }
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            return new JSONObject(readAll(conn.getInputStream()));
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void render() {
        deviceList.removeAllViews();
        if (devices.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.empty);
            empty.setTextColor(0xFF96A1BD);
            empty.setTextSize(13f);
            empty.setPadding(8, 40, 8, 40);
            deviceList.addView(empty);
            return;
        }
        List<Device> snapshot;
        synchronized (devices) {
            snapshot = new ArrayList<>(devices.values());
        }
        for (Device d : snapshot) {
            View card = LayoutInflater.from(this).inflate(R.layout.device_item, deviceList, false);
            ((TextView) card.findViewById(R.id.deviceName)).setText(d.name);
            ((TextView) card.findViewById(R.id.deviceIp)).setText(d.ip + ":" + HTTP_PORT);

            Button lock = card.findViewById(R.id.lockButton);
            lock.setOnClickListener(v -> lockDevice(d.ip, lock));

            Button reboot = card.findViewById(R.id.rebootButton);
            reboot.setOnClickListener(v -> confirmPower(d.ip, d.name, "reboot", reboot));

            Button shutdown = card.findViewById(R.id.shutdownButton);
            shutdown.setOnClickListener(v -> confirmPower(d.ip, d.name, "shutdown", shutdown));

            Button browser = card.findViewById(R.id.browserButton);
            browser.setOnClickListener(v -> confirmBrowser(d, browser));

            Button block = card.findViewById(R.id.blockButton);
            block.setText(d.blocked ? R.string.unblock_video : R.string.block_video);
            block.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                    d.blocked ? 0xFF1C8A63 : 0xFF6D3FD0));
            block.setOnClickListener(v -> toggleBlock(d, block));

            deviceList.addView(card);
        }
    }

    // 列出手机所有可用的 IPv4 /24 网段，Wi-Fi 优先；跳过移动数据、VPN 等虚拟网卡
    private static List<String> localSubnetPrefixes() {
        LinkedHashSet<String> wifi = new LinkedHashSet<>();
        LinkedHashSet<String> other = new LinkedHashSet<>();
        try {
            java.util.Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName() == null ? "" : ni.getName();
                if (n.startsWith("rmnet") || n.startsWith("dummy") || n.startsWith("p2p")
                        || n.startsWith("tun") || n.startsWith("ppp")) continue;
                java.util.Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (!validIp(ip) || ip.startsWith("169.254.")) continue;
                    String prefix = ip.substring(0, ip.lastIndexOf('.'));
                    if (n.startsWith("wlan")) wifi.add(prefix);
                    else other.add(prefix);
                }
            }
        } catch (Exception ignored) {
        }
        List<String> out = new ArrayList<>(wifi);
        for (String p : other) {
            if (!out.contains(p)) out.add(p);
        }
        if (out.size() > 3) out = new ArrayList<>(out.subList(0, 3));
        return out;
    }

    private static boolean validIp(String s) {
        if (s == null) return false;
        String[] p = s.split("\\.");
        if (p.length != 4) return false;
        for (String part : p) {
            try {
                int v = Integer.parseInt(part);
                if (v < 0 || v > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toString(StandardCharsets.UTF_8.name());
    }

    // ---------------- 菜单：检查更新 / 下载地址 ----------------

    private void showMenu(View anchor) {
        PopupMenu popup = new PopupMenu(this, anchor);
        popup.getMenu().add(0, MENU_UPDATE, 0, R.string.menu_update);
        popup.getMenu().add(0, MENU_EXE, 1, R.string.menu_exe);
        popup.getMenu().add(0, MENU_APK, 2, R.string.menu_apk);
        popup.getMenu().add(0, MENU_SITE, 3, R.string.menu_site);
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case MENU_UPDATE:
                    checkUpdate();
                    return true;
                case MENU_EXE:
                    showLinkDialog(R.string.menu_exe, EXE_URL, R.string.copied_exe);
                    return true;
                case MENU_APK:
                    showLinkDialog(R.string.menu_apk, APK_URL, R.string.copied_apk);
                    return true;
                case MENU_SITE:
                    openUrl(SITE_URL);
                    return true;
                default:
                    return false;
            }
        });
        popup.show();
    }

    // 把下载地址完整显示出来，可复制、可直接用浏览器打开
    private void showLinkDialog(int titleRes, String url, int copiedRes) {
        new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setMessage(url)
                .setNeutralButton(R.string.copy, (d, w) -> copyText(url, copiedRes))
                .setPositiveButton(R.string.open_link, (d, w) -> openUrl(url))
                .setNegativeButton(R.string.close, null)
                .show();
    }

    private void copyText(String text, int msgRes) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("LanLock", text));
        toast(getString(msgRes));
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            toast(getString(R.string.no_browser));
        }
    }

    private String currentVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    private void checkUpdate() {
        toast(getString(R.string.checking_update));
        workers.execute(() -> {
            String tag = null;
            String apk = APK_URL;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(API_LATEST).openConnection();
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "LanLock-Android");
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                if (conn.getResponseCode() == HttpURLConnection.HTTP_OK) {
                    JSONObject obj = new JSONObject(readAll(conn.getInputStream()));
                    tag = obj.optString("tag_name", "");
                    JSONArray assets = obj.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.optJSONObject(i);
                            if (a != null && "LanLock-Android-debug.apk".equals(a.optString("name"))) {
                                apk = a.optString("browser_download_url", APK_URL);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }

            final String latestTag = tag;
            final String downloadUrl = apk;
            main.post(() -> {
                String cur = currentVersion();
                if (latestTag == null || latestTag.isEmpty()) {
                    toast(getString(R.string.update_failed));
                    return;
                }
                if (compareVersion(latestTag, cur) <= 0) {
                    toast(getString(R.string.update_latest, cur));
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle(R.string.update_title)
                        .setMessage(getString(R.string.update_msg, cur, latestTag))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.update_now, (d, w) -> openUrl(downloadUrl))
                        .show();
            });
        });
    }

    // 比较 "v1.3.0" 与 "1.3" 这类版本号
    private static int compareVersion(String a, String b) {
        String[] x = a.replaceAll("[^0-9.]", "").split("\\.");
        String[] y = b.replaceAll("[^0-9.]", "").split("\\.");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int va = i < x.length ? parseIntSafe(x[i]) : 0;
            int vb = i < y.length ? parseIntSafe(y[i]) : 0;
            if (va != vb) return va > vb ? 1 : -1;
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
