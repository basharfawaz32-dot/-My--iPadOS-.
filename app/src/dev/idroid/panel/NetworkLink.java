// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.os.Build;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The default network's IPv4 prefixes and next hop, which an app cannot read from Linux's
 * routing tables. Keep one subscription across panel reconnections and activity recreation. */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static final InetAddress PROBE_V4;
    static {
        InetAddress probe = null;
        try { probe = InetAddress.getByAddress(new byte[]{(byte) 192, 0, 2, 1}); }
        catch (Exception ignored) { }
        PROBE_V4 = probe;
    }

    private static NetworkLink current;
    private final ConnectivityManager cm;
    private final File file;
    private Network active;
    private byte[] lastV4Bytes;
    private byte[] lastDnsBytes;

    private NetworkLink(ConnectivityManager cm, File home) {
        this.cm = cm;
        file = new File(home, "network-v4");
    }

    static synchronized void start(Context context, File home) {
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null || (current != null && current.file.getParentFile().equals(home))) return;
        try {
            if (current != null) cm.unregisterNetworkCallback(current);
            current = new NetworkLink(cm, home);
            current.active = cm.getActiveNetwork();
            current.write(current.active == null ? null : cm.getLinkProperties(current.active),
                          current.active == null ? null : cm.getNetworkCapabilities(current.active));
            cm.registerDefaultNetworkCallback(current);
        } catch (RuntimeException e) {
            current = null;
            Log.w("iDroid", "Default network unavailable", e);
        }
    }

    @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            active = network;
            write(properties, cm.getNetworkCapabilities(network));
        }
    }

    @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            active = network;
            write(cm.getLinkProperties(network), caps);
        }
    }

    @Override public void onLost(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(active)) return;
            active = null;
            write(null, null);
        }
    }

    // One 16-byte record per IPv4 address. A direct default (cellular or split-route VPN)
    // has a zero gateway with hasDefault = 1. Deduplicates writes when IP/mask/gw/DNS are unchanged.
    private void write(LinkProperties properties, NetworkCapabilities caps) {
        try {
            boolean hasInternet = caps != null
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            int written = 0;
            String lastIp = "";
            boolean lastDefault = false;
            ByteArrayOutputStream v4Buf = new ByteArrayOutputStream(64);
            try (DataOutputStream out = new DataOutputStream(v4Buf)) {
                if (properties != null) {
                    byte[] gateway = new byte[4];
                    boolean hasDefault = false;
                    for (RouteInfo r : properties.getRoutes()) {
                        boolean v4Dest = r.getDestination().getAddress() instanceof Inet4Address;
                        if (!v4Dest) continue;
                        boolean matchesPublic = r.isDefaultRoute()
                                || (PROBE_V4 != null && r.matches(PROBE_V4));
                        if (matchesPublic) {
                            hasDefault = true;
                            if (r.getGateway() instanceof Inet4Address) {
                                byte[] gw = r.getGateway().getAddress();
                                if ((gw[0] | gw[1] | gw[2] | gw[3]) != 0) gateway = gw;
                            }
                            if (r.isDefaultRoute()) break;
                        }
                    }
                    if (!hasDefault && hasInternet) hasDefault = true;
                    lastDefault = hasDefault;
                    for (LinkAddress a : properties.getLinkAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        out.write(a.getAddress().getAddress());
                        int prefix = a.getPrefixLength();
                        out.writeInt(prefix == 0 ? 0 : -1 << (32 - prefix));
                        out.write(gateway);
                        out.writeInt(hasDefault ? 1 : 0);
                        lastIp = a.getAddress().getHostAddress() + "/" + prefix;
                        written++;
                    }
                }
            }
            byte[] v4Bytes = v4Buf.toByteArray();
            byte[] dnsBytes = buildDnsBytes(properties);
            boolean v4Changed = lastV4Bytes == null || !Arrays.equals(lastV4Bytes, v4Bytes);
            boolean dnsChanged = lastDnsBytes == null || !Arrays.equals(lastDnsBytes, dnsBytes);
            if (!v4Changed && !dnsChanged) return;

            if (v4Changed) {
                File tmp = new File(file.getParentFile(), "network-v4.tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(v4Bytes);
                }
                if (!tmp.renameTo(file)) {
                    tmp.delete();
                    throw new IOException("Cannot publish IPv4 routes");
                }
                lastV4Bytes = v4Bytes;
            }
            if (dnsChanged) {
                writeDnsBytes(dnsBytes);
                lastDnsBytes = dnsBytes;
            }
            if (written > 0) {
                Log.i("iDroid-Native", "NetworkLink updated: " + lastIp
                        + " hasDefault=" + lastDefault + " internet=" + hasInternet
                        + " records=" + written);
            }
        } catch (IOException e) {
            file.delete();
            lastV4Bytes = null;
            lastDnsBytes = null;
            // No routes were published, so no DNS servers of this network either:
            // clear the previous network's list rather than leave it stale.
            writeDnsBytes(new byte[0]);
            Log.w("iDroid", "Cannot update network-v4", e);
        }
    }

    private byte[] buildDnsBytes(LinkProperties properties) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        if (properties != null && !privateDnsActive(properties)) {
            for (InetAddress a : properties.getDnsServers()) {
                String host = a.getHostAddress();
                if (host != null) {
                    byte[] line = (host + "\n").getBytes(StandardCharsets.UTF_8);
                    buf.write(line, 0, line.length);
                }
            }
        }
        return buf.toByteArray();
    }

    private void writeDnsBytes(byte[] dnsBytes) {
        File dns = new File(file.getParentFile(), "network-dns");
        File tmp = new File(file.getParentFile(), "network-dns.tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(dnsBytes);
            }
            if (!tmp.renameTo(dns)) throw new IOException("Cannot publish DNS servers");
        } catch (IOException e) {
            tmp.delete();
            dns.delete();
            Log.w("iDroid", "Cannot update network-dns", e);
        }
    }

    // isPrivateDnsActive arrived with Private DNS in API 28; below API 28 there is
    // no Private DNS policy to respect.
    private static boolean privateDnsActive(LinkProperties properties) {
        return Build.VERSION.SDK_INT >= 28 && properties.isPrivateDnsActive();
    }
}
