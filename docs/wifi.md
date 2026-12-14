# iDroid 虚拟 Wi-Fi

## 当前手机

主应用通过 BluetoothLink 初始化 WlanLink。

1. 打开 iDroid 设置中的「iOS Wi-Fi 扫描权限」，按需允许精确位置并开启系统定位。
2. 让 Android 连接目标网络，在 iDroid 中启动手机。
3. 查看 iOS 设置 → Wi-Fi，再到通用 → CarPlay 车载。若首次提示 Wi-Fi 已关闭，可在该页选择「打开 Wi-Fi」。搜索页仅证明入口可用。车机验证见 [carplay.md](carplay.md)。

## 数据流和边界

实机记录中，GET19 电源、GET51 地区和 GET27/254 信道查询成功。提供 20 MHz 主信道后，iOS 发出 SET10（5528 字节）5 GHz 扫描请求。授权后确认原生设置能显示当前网络、连接勾选和多个附近热点。未授权时名称可能为空。

wifid 在两个 PF_SYSTEM 事件套接字安装 1/6/1 过滤器。返回带 en0 和 M_SCAN_DONE 的事件后，守护进程发出 GET11，单条缓冲区 2280 字节。GET103 匹配已关联的 SSID 和 BSSID。GET390 枚举缓存，部分查询结束时 CoreWiFi 仍报告 EINVAL。兼容范围仅按本机固件验证。

BluetoothLink 设置 IDROID_WIFI=1。ikernel 注册 wlan、AppleWLANDriver 和 IO80211Interface。wifid 通过 en0 查询无线电、链路、信道和扫描缓存。Android 保持对物理网卡的控制。普通网络使用现有 Android 网络路径，车机端点使用独立路由选择。

WlanLink 将 WIF1 链路状态、扫描记录和 RSN 信息写入应用私有目录，使用临时文件原子替换 wlan-state。此处不存热点密码。

附近热点采用 90 秒内的结果。仍与 WifiInfo 双重匹配的当前网络可使用旧信标的安全信息和实时信号。缓存不足时通过已认证的 SCN1 请求限频刷新。系统限频、后台冻结和定位设置可能影响结果。原生主动选择新网络、修改宿主无线电状态、iAP2 自动入网及无线投屏仍未打通。

WinPlay 1.3.2 的现有局域网模式已验证蓝牙交接到 Wi-Fi，使用 Android 当前网络。组播锁仅在 iAP 会话期间使用。见 [CarPlay 实测范围](carplay.md)。
