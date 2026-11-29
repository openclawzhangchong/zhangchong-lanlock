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
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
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
    private final ExecutorService workers = Executors.newFixedThreadPool(32);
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
            String prefix = localSubnetPrefix();

            // 第一路：UDP 广播发现（服务端 UDP 51777 会应答）
            udpDiscover(prefix);

            // 第二路：HTTP 网段扫描，兼容 UDP 广播被路由器拦截的情况
            final int[] found = {0};
            if (prefix != null) {
                List<String> ips = new ArrayList<>();
                for (int i = 1; i <= 254; i++) ips.add(prefix + "." + i);
                CountDownLatch latch = new CountDownLatch(ips.size());
                for (String ip : ips) {
                    workers.execute(() -> {
                        try {
                            Device d = probe(ip);
                            if (d != null) {
                                addDevice(d);
                                found[0]++;
                            }
                        } finally {
                            latch.countDown();
                        }
                    });
                }
                try {
                    latch.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            final int count = devices.size();
            scanning = false;
            main.post(() -> {
                statusText.setText(getString(R.string.done, count));
                render();
            });
        });
    }

    private void udpDiscover(String prefix) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(900);
            byte[] req = "LANLOCK_DISCOVER".getBytes(StandardCharsets.UTF_8);
            try {
                socket.send(new DatagramPacket(req, req.length,
                        InetAddress.getByName("255.255.255.255"), UDP_PORT));
            } catch (Exception ignored) {
            }
            if (prefix != null) {
                try {
                    socket.send(new DatagramPacket(req, req.length,
                            InetAddress.getByName(prefix + ".255"), UDP_PORT));
                } catch (Exception ignored) {
                }
            }

            long deadline = System.currentTimeMillis() + 2200;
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
                    JSONArray ips = obj.optJSONArray("ips");
                    if (ips != null) {
                        for (int i = 0; i < ips.length(); i++) {
                            String ip = ips.getString(i);
                            if (validIp(ip)) addDevice(new Device(name, ip));
                        }
                    } else {
                        String ip = packet.getAddress().getHostAddress();
                        addDevice(new Device(name, ip));
                    }
                } catch (Exception e) {
                    if (e instanceof java.net.SocketTimeoutException) break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (socket != null) socket.close();
        }
    }

    private Device probe(String ip) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + ip + ":" + HTTP_PORT + "/api/info");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(800);
            conn.setReadTimeout(800);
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

    private String localSubnetPrefix() {
        String ip = null;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int addr = wm.getConnectionInfo().getIpAddress();
                if (addr != 0) ip = intToIp(addr);
            }
        } catch (Exception ignored) {
        }
        if (ip == null || !validIp(ip) || ip.startsWith("0.")) {
            try {
                java.util.Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                while (ifaces.hasMoreElements()) {
                    NetworkInterface ni = ifaces.nextElement();
                    if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                    java.util.Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        String candidate = a.getHostAddress();
                        if (validIp(candidate) && !candidate.startsWith("169.254.")) {
                            ip = candidate;
                            break;
                        }
                    }
                    if (ip != null) break;
                }
            } catch (Exception ignored) {
            }
        }
        if (ip == null) return null;
        String[] parts = ip.split("\\.");
        return parts[0] + "." + parts[1] + "." + parts[2];
    }

    private static String intToIp(int addr) {
        return String.format(Locale.US, "%d.%d.%d.%d",
                addr & 0xff, (addr >> 8) & 0xff, (addr >> 16) & 0xff, (addr >> 24) & 0xff);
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
