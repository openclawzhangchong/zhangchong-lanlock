package com.lanlock.app;

import android.app.Activity;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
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
            return new Device(obj.optString("name", "Windows PC"), ip);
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

    private void lockDevice(String ip, Button button) {
        button.setEnabled(false);
        button.setText(R.string.sending);
        workers.execute(() -> {
            boolean ok = false;
            HttpURLConnection conn = null;
            try {
                URL url = new URL("http://" + ip + ":" + HTTP_PORT + "/api/lock");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(1500);
                conn.setReadTimeout(1500);
                ok = conn.getResponseCode() == HttpURLConnection.HTTP_OK;
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            final boolean result = ok;
            main.post(() -> {
                button.setEnabled(true);
                button.setText(R.string.lock);
                toast(result ? getString(R.string.locked) : getString(R.string.lock_failed));
            });
        });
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

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
