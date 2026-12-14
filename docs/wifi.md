# Nearby Wi-Fi networks and accessory routing

On the phone, open **iOS Wi-Fi 扫描权限** in the panel settings, allow precise
location and enable Android location services. Open Settings → Wi-Fi in iOS.
Android controls the radio and association. Selecting a new network in iOS does
not switch the Android connection.

## Scans

WifiLink reports the current association over `--wifi-socket`. WlanLink publishes
up to 32 nearby BSSIDs seen in the last 90 seconds. It atomically replaces
`wlan-scan` in the app's files directory every five seconds. The file contains
64-byte WIF1 records followed by one 64-byte RSN slot per record. The kernel
ignores snapshots older than 18 seconds.

On iOS 27.2.1 (24B156), wifid requests a scan with Apple80211 SET 10 or 86.
GET 11 enumerates matching channels after the scan completion event. GET 390
reads a separate UI cache, and GET 103 returns the current association. Only
wifid receives nearby entries. A scan request or a sparse UI cache creates
`wlan-refresh`. The panel requests an Android scan when the cache has at most
one entry and power and throttling limits allow it.

## Accessory network

On Android 14 or later, open **车机 Wi-Fi** to select a Wi-Fi network or
request a local hotspot connection. Choose an AirPlay service discovered on
that network. AccessoryRoute binds TCP sockets for the selected address and
port to that Android Network before connect. Other endpoints keep their normal
routing. Closing the session withdraws the selected endpoint.

## Limitations

Android may redact identifiers or throttle scans. Earlier device observations
included CoreWiFi reporting EINVAL at the end of some UI queries. Automatic
iAP2 network selection, additional negotiated ports and UDP media routing
are outside the selected TCP endpoint binding.
