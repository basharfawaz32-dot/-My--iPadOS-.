// SPDX-License-Identifier: GPL-3.0-or-later

// The synthetic IO80211 interface, the Apple80211 layouts and parts of WifiLink are
// adapted from LemonFan-maker's bridge (#235, commit 5b1c594), GPL-3.0-or-later.
package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.TransportInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * The client end of ikernel's Wi-Fi link (kernel/hostlink.h): mirrors Android's live
 * Wi-Fi state, link properties, and signal metrics into iOS's en0 bridge (kernel/wifi.h).
 */
final class WifiLink {
    private static final int MAGIC = 0x46574449;  // 'IDWF'
    private static final byte[] FALLBACK_SSID = "ANDROID".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FALLBACK_BSSID = {0x02, (byte) 0xd2, 0x7a, 0x00, 0x00, 0x02};

    private static WifiLink instance;

    private final Context app;
    private final Object lock = new Object();
    private byte[] last;
    private boolean fresh;
    private LocalSocket socket;
    private boolean started;

    private volatile boolean wifiEnabled;
    private volatile Network activeWifiNetwork;
    private volatile NetworkCapabilities activeCaps;
    private volatile LinkProperties activeProps;

    private WifiLink(Context c) {
        app = c;
    }

    static File socketPath(Context c) {
        return new File(Kernel.home(c), "wifi.sock");
    }

    static synchronized void start(Context c) {
        if (instance == null) instance = new WifiLink(c.getApplicationContext());
        instance.begin();
    }

    private void begin() {
        if (started) return;
        started = true;

        WifiManager wm = app.getSystemService(WifiManager.class);
        try {
            wifiEnabled = wm != null && wm.isWifiEnabled();
        } catch (SecurityException ignored) {
            wifiEnabled = false;
        }

        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm != null) {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            ConnectivityManager.NetworkCallback cb;
            if (Build.VERSION.SDK_INT >= 31) {
                cb = new ConnectivityManager.NetworkCallback(
                        ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                    @Override
                    public void onAvailable(Network network) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                        if (!isWifi(caps)) return;
                        activeWifiNetwork = network;
                        activeCaps = caps;
                        activeProps = cm.getLinkProperties(network);
                        publish();
                    }

                    @Override
                    public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                        if (!isWifi(caps) ||
                                (activeWifiNetwork != null && !activeWifiNetwork.equals(network))) return;
                        activeWifiNetwork = network;
                        activeCaps = caps;
                        publish();
                    }

                    @Override
                    public void onLinkPropertiesChanged(Network network, LinkProperties props) {
                        if (activeWifiNetwork == null || !activeWifiNetwork.equals(network)) return;
                        activeProps = props;
                        publish();
                    }

                    @Override
                    public void onLost(Network network) {
                        if (network.equals(activeWifiNetwork)) {
                            activeWifiNetwork = null;
                            activeCaps = null;
                            activeProps = null;
                            publish();
                        }
                    }
                };
            } else {
                cb = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                        if (!isWifi(caps)) return;
                        activeWifiNetwork = network;
                        activeCaps = caps;
                        activeProps = cm.getLinkProperties(network);
                        publish();
                    }

                    @Override
                    public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                        if (!isWifi(caps) ||
                                (activeWifiNetwork != null && !activeWifiNetwork.equals(network))) return;
                        activeWifiNetwork = network;
                        activeCaps = caps;
                        publish();
                    }

                    @Override
                    public void onLinkPropertiesChanged(Network network, LinkProperties props) {
                        if (activeWifiNetwork == null || !activeWifiNetwork.equals(network)) return;
                        activeProps = props;
                        publish();
                    }

                    @Override
                    public void onLost(Network network) {
                        if (network.equals(activeWifiNetwork)) {
                            activeWifiNetwork = null;
                            activeCaps = null;
                            activeProps = null;
                            publish();
                        }
                    }
                };
            }
            try {
                cm.registerNetworkCallback(req, cb);
            } catch (SecurityException ignored) {
            }

            // Seed the initial snapshot only from a Wi-Fi default network; cellular and
            // Ethernet must never be presented as the bridge's en0.
            try {
                Network cur = cm.getActiveNetwork();
                if (cur != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(cur);
                    if (hasInternet(caps)) {
                        activeWifiNetwork = cur;
                        activeCaps = caps;
                        activeProps = cm.getLinkProperties(cur);
                    }
                }
            } catch (SecurityException ignored) {
            }
        }

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(intent.getAction())) {
                    int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE,
                            WifiManager.WIFI_STATE_UNKNOWN);
                    if (state == WifiManager.WIFI_STATE_ENABLED) wifiEnabled = true;
                    else if (state == WifiManager.WIFI_STATE_DISABLED) wifiEnabled = false;
                } else {
                    WifiManager w = app.getSystemService(WifiManager.class);
                    try {
                        if (w != null) wifiEnabled = w.isWifiEnabled();
                    } catch (SecurityException ignored) {
                    }
                }
                publish();
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.RSSI_CHANGED_ACTION);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else
            app.registerReceiver(receiver, filter);

        publish();
        new Thread(this::run, "wifi-link").start();
    }

    private static boolean isWifi(NetworkCapabilities caps) {
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    private static boolean hasInternet(NetworkCapabilities caps) {
        return isWifi(caps) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
    }

    @SuppressWarnings("deprecation")
    private WifiInfo currentWifiInfo(NetworkCapabilities caps) {
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null;
        if (Build.VERSION.SDK_INT >= 29 && caps != null) {
            TransportInfo ti = caps.getTransportInfo();
            if (ti instanceof WifiInfo) return (WifiInfo) ti;
        }
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm != null) {
            try {
                return wm.getConnectionInfo();
            } catch (SecurityException ignored) {
            }
        }
        return null;
    }

    private void publish() {
        NetworkCapabilities caps = activeCaps;
        LinkProperties props = activeProps;
        boolean connected = activeWifiNetwork != null && hasInternet(caps);
        // Radio power is the Wi-Fi switch; association is the selected Wi-Fi network.
        // A connected network implies the radio is on even before the broadcast arrives.
        boolean powered = wifiEnabled || connected;
        boolean associated = connected;

        int rssi = -52;
        int freq = 5180;
        int speed = 866;
        byte[] ssidBytes = FALLBACK_SSID;
        byte[] bssidBytes = FALLBACK_BSSID;

        WifiInfo info = currentWifiInfo(caps);
        if (info != null) {
            try {
                int r = info.getRssi();
                if (r > -120 && r < 0) rssi = r;
                int f = info.getFrequency();
                if (f >= 2400 && f <= 7200) freq = f;
                int s = Build.VERSION.SDK_INT >= 29 ? info.getTxLinkSpeedMbps() : info.getLinkSpeed();
                if (s <= 0) s = info.getLinkSpeed();
                if (s > 0) speed = s;
            } catch (SecurityException ignored) {
            }
        }

        byte[] ip4 = new byte[4];
        byte[] mask4 = new byte[4];
        byte[] gw4 = new byte[4];
        boolean hasDefault = false;
        if (associated && props != null) {
            for (LinkAddress la : props.getLinkAddresses()) {
                InetAddress addr = la.getAddress();
                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                    ip4 = addr.getAddress();
                    int prefix = Math.max(0, Math.min(32, la.getPrefixLength()));
                    int m = prefix == 0 ? 0 : (int) (0xffffffffL << (32 - prefix));
                    mask4[0] = (byte) ((m >>> 24) & 0xff);
                    mask4[1] = (byte) ((m >>> 16) & 0xff);
                    mask4[2] = (byte) ((m >>> 8) & 0xff);
                    mask4[3] = (byte) (m & 0xff);
                    break;
                }
            }
            for (RouteInfo ri : props.getRoutes()) {
                if (!ri.isDefaultRoute()) continue;
                hasDefault = true;
                InetAddress gw = ri.getGateway();
                if (gw instanceof Inet4Address) {
                    gw4 = gw.getAddress();
                    break;
                }
            }
        }

        // 88-byte little-endian record: u32 'IDWF' + wifi::Report (84 bytes).
        ByteBuffer b = ByteBuffer.allocate(88).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putInt(powered ? 1 : 0);
        b.putInt(associated ? 1 : 0);
        b.putInt(rssi);
        b.putInt(freq);
        b.putInt(speed);
        b.put(ip4);    // network byte order
        b.put(mask4);  // network byte order
        b.put(gw4);    // network byte order
        int slen = associated ? Math.min(ssidBytes.length, 32) : 0;
        b.putInt(slen);
        byte[] ssidField = new byte[32];
        if (slen > 0) System.arraycopy(ssidBytes, 0, ssidField, 0, slen);
        b.put(ssidField);
        b.put(bssidBytes, 0, 6);
        b.put((byte) (hasDefault ? 1 : 0));
        b.put(new byte[9]);  // reserved

        synchronized (lock) {
            last = b.array();
            fresh = true;
            lock.notifyAll();
        }
    }

    private static byte[] parseMac(String s) {
        if (s == null || "02:00:00:00:00:00".equals(s)) return null;
        String[] parts = s.split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) out[i] = (byte) Integer.parseInt(parts[i], 16);
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    private void run() {
        while (true) {
            byte[] report;
            LocalSocket s;
            synchronized (lock) {
                while (!fresh) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                report = last;
                fresh = false;
                s = socket;
            }
            try {
                if (s == null) s = connect();
                OutputStream out = s.getOutputStream();
                out.write(report);
                out.flush();
            } catch (IOException e) {
                lost(s);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException x) {
                    return;
                }
            }
        }
    }

    private LocalSocket connect() throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socketPath(app).getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                throw new IOException("unexpected wifi socket peer");
        } catch (IOException e) {
            s.close();
            throw e;
        }
        synchronized (lock) {
            socket = s;
        }
        new Thread(() -> {
            try {
                while (s.getInputStream().read() >= 0) {
                }
            } catch (IOException ignored) {
            }
            lost(s);
        }, "wifi-link-watch").start();
        return s;
    }

    private void lost(LocalSocket s) {
        synchronized (lock) {
            if (socket != s) return;
            socket = null;
            fresh = true;
            lock.notifyAll();
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
