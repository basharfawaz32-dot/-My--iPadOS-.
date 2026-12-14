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

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

/** The default network's IPv4 prefixes and next hop, which an app cannot read from Linux's
 * routing tables. Keep one subscription across panel reconnections and activity recreation. */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static NetworkLink current;
    private final File file;
    private Network active;
    private LinkProperties links;
    private NetworkCapabilities capabilities;

    private NetworkLink(File home) {
        file = new File(home, "network-v4");
    }

    static synchronized void start(Context context, File home) {
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null || (current != null && current.file.getParentFile().equals(home))) return;
        try {
            if (current != null) cm.unregisterNetworkCallback(current);
            current = new NetworkLink(home);
            cm.registerDefaultNetworkCallback(current);
            // Register before taking the initial snapshot so a handover during
            // startup cannot be missed. Callbacks take this same class lock.
            Network network = cm.getActiveNetwork();
            if (network != null) {
                current.active = network;
                current.links = cm.getLinkProperties(network);
                current.capabilities = cm.getNetworkCapabilities(network);
            }
            current.write();
        } catch (RuntimeException e) {
            if (current != null) {
                try {
                    cm.unregisterNetworkCallback(current);
                } catch (RuntimeException ignored) {}
                current.file.delete();
            }
            current = null;
            Log.w("iDroid", "Default network unavailable", e);
        }
    }

    // API 26+ supplies capabilities and link properties after onAvailable.
    // Only that event can select a new network. Never combine a previous
    // interface's address with the next one's transport or index.
    @Override public void onAvailable(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this || network.equals(active)) return;
            active = network;
            links = null;
            capabilities = null;
            write();
        }
    }

    @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(active)) return;
            capabilities = caps;
            if (links != null) write();
        }
    }

    @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(active)) return;
            links = properties;
            write();
        }
    }

    @Override public void onLost(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(active)) return;
            active = null;
            links = null;
            capabilities = null;
            write();
        }
    }

    // Final network-order word in each 16-byte network-v4 record:
    // default route (0), direct Wi-Fi (1), known transport (2), direct cellular (3),
    // direct Ethernet (4), Linux ifindex (8..31).
    private int flags(String name) {
        int value = 0;
        if (capabilities != null) {
            value |= 4;
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) value |= 2;
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) value |= 8;
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) value |= 16;
            }
        }
        if (name != null) {
            try {
                NetworkInterface iface = NetworkInterface.getByName(name);
                int index = iface == null ? 0 : iface.getIndex();
                if (index > 0 && index <= 0xffffff) value |= index << 8;
            } catch (SocketException | SecurityException ignored) {
                // Keep the IPv4 route usable when the interface is hidden.
            }
        }
        return value;
    }

    // One 16-byte record per IPv4 address. A direct default has no gateway.
    private void write() {
        LinkProperties properties = links;
        File tmp = new File(file.getParentFile(), "network-v4.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                if (properties != null) {
                    byte[] gateway = new byte[4];
                    int flags = flags(properties.getInterfaceName());
                    for (RouteInfo r : properties.getRoutes()) {
                        if (r.isDefaultRoute() && r.getDestination().getAddress() instanceof Inet4Address) {
                            flags |= 1;
                            if (r.getGateway() instanceof Inet4Address) gateway = r.getGateway().getAddress();
                            break;
                        }
                    }
                    for (LinkAddress a : properties.getLinkAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        out.write(a.getAddress().getAddress());
                        int prefix = a.getPrefixLength();
                        out.writeInt(prefix == 0 ? 0 : -1 << (32 - prefix));
                        out.write(gateway);
                        out.writeInt(flags);
                    }
                }
            }
            if (!tmp.renameTo(file)) throw new IOException("Cannot publish IPv4 routes");
            writeDns(properties);
        } catch (IOException e) {
            tmp.delete();
            file.delete();
            // No routes were published, so no DNS servers of this network either:
            // clear the previous network's list rather than leave it stale.
            writeDns(null);
            Log.w("iDroid", "Cannot update network-v4", e);
        }
    }

    // The default network's DNS servers, one per line, for the kernel's UDP resolver
    // fallback on devices where Android's dnsproxyd socket is not connectable from an
    // app UID (and there is no /etc/resolv.conf to fall back on).
    //
    // Never published while Private DNS is active on the default network: the guest
    // would query these servers in plaintext, bypassing the user's resolver policy
    // (strict mode must fail rather than fall back to plaintext). The public API
    // reports active-vs-not, not strict-vs-opportunistic, so active Private DNS
    // withholds the list entirely.
    private void writeDns(LinkProperties properties) {
        File dns = new File(file.getParentFile(), "network-dns");
        File tmp = new File(file.getParentFile(), "network-dns.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                if (properties != null && !privateDnsActive(properties))
                    for (InetAddress a : properties.getDnsServers()) {
                        String host = a.getHostAddress();
                        if (host != null) out.write((host + "\n").getBytes(StandardCharsets.UTF_8));
                    }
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
