# phone-switch

Turns an Android 16 phone into a Wi-Fi switch & router — no root.

No unlocked bootloader, no Gradle, no third-party Java dependencies. `phone-switch` invokes Android's `TetheringManager` through `app_process` as `com.android.shell`, starts a concurrent Wi-Fi SoftAP, and exits. Android keeps the hotspot running even after you unplug the USB cable.

It also ships with a self-hosted web panel (`http://phoneswitch.local:8080`), an optional native Android companion app that can bring the switch back up after a phone reboot without a computer, a TCP/SOCKS5 USB bridge, and a macOS `utun` mode that mounts the hotspot subnet as a second network while keeping your default Wi-Fi route untouched.

## What it does

- **Wi-Fi switch.** Devices join the phone's hotspot and talk to each other directly on the same `/24` subnet (client isolation is off by default). No internet connection required.
- **Wi-Fi or cellular router.** Connect the phone to an upstream Wi-Fi network (or use cellular data) and Android shares it with hotspot clients via NAT, DHCP, and DNS. Changing the uplink does not drop the hotspot.
- **Web control panel.** Runs on the phone at `http://phoneswitch.local:8080` (with a built-in mDNS responder) and binds only to the hotspot interface. Shows status, throughput, battery/temperature, Wi-Fi QR code, connected hosts (rename, ping, MAC block), hotspot settings with automatic rollback on failure, uplink scanner, and an event log.
- **Native companion app & cable-free reboot recovery.** Displays the QR code, credentials, and host list on the phone screen. After a one-time pairing (`autostart`), the app starts the switch over loopback wireless debugging (`127.0.0.1`, TLS 1.3) without a computer.
- **Second network & port bridge over USB.** Keep your Mac on its primary Wi-Fi while reaching hotspot hosts either directly by IP (`connect`, via `utun` + `tun2socks`) or per-port / SOCKS5 (`bridge`, via `adb forward`).

## Architecture

```text
                       Data plane (no USB cable needed)
  +------------------+     Wi-Fi SoftAP      +---------------------+     Wi-Fi / Cellular     +----------+
  | Hotspot hosts    | <===================> |  Android 16 phone   | <======================> | Internet |
  | (LAN + DHCP/NAT) |    ap0 / wlan2 (/24)  |  TetheringManager   |        uplink            +----------+
  +--------+---------+                       +----+-----------+----+
           |                                      |           |
           | HTTP :8080 + mDNS :5353              |           | Loopback HTTP :8081 (Bearer token)
           +-----------------------> [phone-switch-panel] <---+--- [PhoneSwitch APK]
                                     (app_process, shell)               |
                                                                        | Loopback ADB TLS 1.3
                                                                        | (127.0.0.1:30000-61000)
                                                                        v
                                                                   [adbd -> start.sh]

                 USB host access (host stays on its own Wi-Fi)
  +-------------------------------+     adb forward      +---------------------------+
  | Mac (primary Wi-Fi untouched) | ====================>| Bridge.java on phone      |
  |  • bridge: localhost:<port>   |   localabstract:     | TCP relay / RFC 1928      |---> Hotspot hosts
  |  • connect: utun -> tun2socks |   SOCKS5 (TCP only)  | SOCKS5 (hotspot /24 only) |     (no uplink/WAN)
  +-------------------------------+                      +---------------------------+
```

## Requirements

- **Phone:** Android 16 or newer (API 36+) with **USB Debugging** enabled. Tested on Redmi Note 14 Pro (MT6789) and Xiaomi 13 (Snapdragon 8 Gen 2) running HyperOS 3, unrooted, locked bootloader.
- **Host:** macOS (primary target; `connect` requires Apple Silicon `Darwin arm64`), USB cable, JDK 17+, and Android SDK (`platform-tools`, `build-tools`, `platforms/android-36`).
- **Environment:** If your Android SDK is not at `~/Library/Android/sdk`, export `ANDROID_HOME`.
- **UI language note:** The CLI prompts, web panel, and Android app UI strings are currently in Russian.

## Quick start

```sh
git clone https://github.com/viktor-silakov/phone-switch.git
cd phone-switch

./phone-switch start                  # build dex, push to phone, start hotspot
./phone-switch password               # print the generated Wi-Fi password
./phone-switch status                 # show hotspot interface, uplink, frequency, clients
./phone-switch uplink "MyWiFi"        # connect phone to an upstream Wi-Fi network
```

All settings are stored in `~/.config/phone-switch/config` (`0600`) and mirrored to `/data/local/tmp/phone-switch/settings` (`0700`, readable only by `shell`). Your phone's built-in hotspot settings are never modified.

### Commands

| # | Command | What it does |
|---|---|---|
| 1 | `./phone-switch start` | Start the hotspot (and web panel if enabled) |
| 2 | `./phone-switch stop` | Stop the hotspot |
| 3 | `./phone-switch restart` | Apply changed settings by restarting the hotspot |
| 4 | `./phone-switch status` | Show interface, uplink, real hotspot/uplink MHz, and clients |
| 5 | `./phone-switch setup` | Interactively change SSID, password, and band (`auto`/`2`/`5`) |
| 6 | `./phone-switch subnet 192.168.50.1` | Set a fixed `/24` router IP (revert with `subnet auto`) |
| 7 | `./phone-switch uplink "<SSID>"` | Join a saved or new upstream Wi-Fi network |
| 8 | `./phone-switch password` | Print the hotspot password |
| 9 | `./phone-switch panel [off\|password]` | Start/stop the web panel or print the `admin` password |
| 10 | `./phone-switch app` | Build and install the companion APK and link it via `app_token` |
| 11 | `./phone-switch autostart [full]` | Pair the companion app with on-device wireless debugging |
| 12 | `./phone-switch connect` | Mount the hotspot `/24` as a second network on Apple Silicon macOS |
| 13 | `./phone-switch bridge [<host>:<port> [local]]` | Forward a single TCP port or run a SOCKS5 proxy (`localhost:1080`) |
| 14 | `./phone-switch build` | Compile `src/*.java` into `build/phone-switch.jar` |

## Web panel

```sh
./phone-switch panel                  # start now; future `start` calls bring it up too
./phone-switch panel password         # print password (username: admin)
./phone-switch panel off              # stop the panel
```

From any device connected to the hotspot, open `http://phoneswitch.local:8080` (or `http://<gateway-ip>:8080` if mDNS is unavailable).

| # | Tab | Capabilities |
|---|---|---|
| 1 | Overview | Internet check, uplink info, real frequency, live TX/RX throughput, total traffic, battery/temperature, Wi-Fi QR code, restart, timed pause, screen-off |
| 2 | Hosts | Custom labels, ICMP ping check from phone, MAC blocklist |
| 3 | Hotspot | SSID, password, WPA2 or WPA2/WPA3, hidden SSID, band, client limit, client isolation, idle auto-shutdown, fixed subnet |
| 4 | Internet | Scan nearby networks and switch upstream Wi-Fi |
| 5 | Log | Client join/leave, internet drops, panel logins, restarts |
| 6 | Panel | Change the panel password |

Hotspot changes restart the AP. If the new configuration fails to come up with an IPv4 address, the panel automatically rolls back to the previous settings.

## Companion app and cable-free reboot recovery

```sh
./phone-switch app
```

The script compiles `app/` directly with `aapt2`, `javac`, `d8`, `zipalign`, and `apksigner` (no Gradle). On HyperOS, if "Install via USB" is disabled in Developer Options, the script pushes `PhoneSwitch.apk` to `/sdcard/Download` so you can install it manually and re-run `./phone-switch app` to hand over `app_token` via `run-as`.

To recover after a phone reboot without plugging into a computer:

```sh
./phone-switch autostart              # one-time setup over USB
```

1. On the phone, open **Settings -> Developer options -> Wireless debugging**, enable it, and tap **Pair device with pairing code**.
2. Enter the port and 6-digit code in the terminal.
3. On Xiaomi/HyperOS, allow **Background autostart** and notifications for PhoneSwitch.
4. Optional: add **Wireless debugging** to Quick Settings tiles, and enable **Disable adb authorization timeout** so Android does not expire the app's key after 7 days.

After a reboot (while the phone is connected to Wi-Fi), toggle Wireless debugging on: the app detects the setting change via `JobScheduler` (`TriggerContentUri`), probes loopback ports `30000–61000` for `adbd`, connects over TLS 1.3 with its own RSA key, and runs `start.sh` as `shell`.

`./phone-switch autostart full` grants `WRITE_SECURE_SETTINGS` so the app can toggle Wireless debugging on by itself after unlock. On Xiaomi phones, granting that permission temporarily requires **USB debugging (Security settings)**, which needs a SIM card inserted.

## Second network and USB bridge

macOS cannot join two Wi-Fi networks at once. `phone-switch` gives a USB-connected Mac two ways to reach hotspot hosts without leaving its primary Wi-Fi:

### Full subnet via `connect` (Apple Silicon macOS)

```sh
./phone-switch connect                # prompts for admin password; Ctrl+C to disconnect
open vnc://192.0.2.10                 # replace with a host IP from `status`
```

Only the hotspot `/24` is routed through a `utun` interface backed by [tun2socks](https://github.com/xjasonlyu/tun2socks) (downloaded automatically with pinned version and SHA-256 checksums) over the USB SOCKS5 bridge. Default internet routing stays on your Mac's Wi-Fi. When you stop the command or unplug the phone, the route and `utun` interface are cleaned up automatically.

### Single port or SOCKS5 via `bridge`

```sh
./phone-switch bridge workstation:5900      # forwards localhost:15900 -> workstation:5900
./phone-switch bridge workstation:22 2222   # forwards localhost:2222  -> workstation:22
./phone-switch bridge                       # SOCKS5 proxy on localhost:1080
```

You can pass a hostname from `status` or an IP address. To keep a bridge running in the background:

```sh
nohup ./phone-switch bridge workstation:5900 >/dev/null 2>&1 &
pkill -f "phone-switch bridge workstation:5900"
```

Do not kill a bridge by local port — the shared `adb` daemon owns the listener socket.

## How it works under the hood

- **Privileged tethering without root.** Android's `shell` user (uid `2000`) holds `TETHER_PRIVILEGED` and `NETWORK_SETTINGS`. `PhoneSwitch.java` runs via `app_process`, bootstraps `ActivityThread.systemMain()`, and wraps the system context in a `ContextWrapper` reporting package `com.android.shell` so binder uid-to-package checks succeed (without the wrapper, `startTethering` fails with code 14).
- **Zero third-party libraries.** The entire phone-side runtime (`src/*.java`) and companion app (`app/src/*.java`) are ~2,200 lines of plain Java built directly with `javac` and `d8`:
  - `MdnsName.java`: minimal RFC 6762 mDNS responder for `phoneswitch.local` (`A` + `NSEC`).
  - `Qr.java`: standalone ISO/IEC 18004 QR encoder (byte mode, ECC level M, versions 1–10).
  - `Bridge.java`: local abstract socket TCP relay and RFC 1928 SOCKS5 server.
  - `AdbShell.java`: minimal TLS 1.3 ADB client for on-device loopback execution.
  - `tools/touch.py`: virtual USB HID touchscreen helper using `/system/bin/hid` (for HyperOS devices that block `input tap`).
- **Security boundaries.**
  - Secrets are sent over `stdin`, never passed in `argv`, and stored with `0600`/`0700` permissions.
  - The web panel listens only on the hotspot IP (unreachable from the uplink network), enforces `Host` matching (blocks DNS rebinding), requires `Origin` + `X-Phone-Switch: 1` on `POST` (CSRF protection), sets `HttpOnly; SameSite=Strict` cookies, and locks out an IP for 60 seconds after 5 failed logins.
  - `Bridge.java` verifies that every target IPv4 address falls inside the active hotspot subnet, preventing the bridge from pivoting to the uplink LAN or the internet.
  - `net-up.sh` (the only root-privileged script) copies `tun2socks` into a root-only temporary directory and verifies its SHA-256 checksum before execution.

For firmware findings, device-specific quirks, and tested dead ends, see [FINDINGS.md](FINDINGS.md).

## Limitations

- **Fixed subnet limits DHCP to one client.** Using `subnet <ip>` calls `setStaticIpv4Addresses`, which puts Android's tether DHCP into `singleClientAddr` mode: only `.2` is leased automatically. Additional clients need static IPs on that `/24` (mask `255.255.255.0`, gateway and DNS set to the router IP). Use `subnet auto` for full DHCP on an Android-selected subnet.
- **Band selection is advisory.** Requesting 5 GHz (`band=5` or `auto`) may still result in 2.4 GHz if Android widens the band. Check the actual operating frequency with `status`.
- **TCP only on `connect` and `bridge`.** Neither forwards ICMP `ping`, UDP, or LAN multicast discovery.
- **Wi-Fi required for cable-free autostart.** Android turns off Wireless debugging automatically when the phone has no Wi-Fi connection, so `autostart` does not work on cellular-only setups.
- **Client cap depends on hardware.** Redmi Note 14 Pro (MT6789) supports up to 16 concurrent clients.
- **Panel transport is HTTP.** Traffic is encrypted at the Wi-Fi layer (WPA2/WPA3), not HTTPS — do not share the hotspot password with untrusted devices.

## FAQ

**Does this require root or an unlocked bootloader?**
No. Both tested phones run stock HyperOS 3 with locked bootloaders. Everything runs under `com.android.shell` via ADB.

**Does the USB cable have to stay connected?**
No. Once `start` finishes, Android owns the hotspot and `phone-switch-panel` runs detached via `setsid nohup`. You only need the cable for `connect`, `bridge`, or initial setup.

**Why can't the Android app control the hotspot directly?**
Android restricts `TETHER_PRIVILEGED` to system apps and `shell`. The app talks to the `shell`-owned panel over `127.0.0.1:8081` using a bearer token, and starts it after a reboot over loopback wireless debugging.

**Why does `uplink` fail with rejection code 17?**
Status code 17 (`ASSOC-REJECT`) means the upstream AP has reached its client limit (common on iPhone personal hotspots). Disconnect another device from the upstream AP and retry.

**Clients see the hotspot but get "wrong password" or timeout even with the right password.**
After repeated restarts in a row, the phone's Wi-Fi stack can wedge (`adb logcat | grep hostapd` shows `associated` followed by `disassociated` 4 seconds later, while RX bytes on `ap0`/`wlan2` stay at 0). Reboot the phone and run `./phone-switch start`.

## License

[MIT](LICENSE)
