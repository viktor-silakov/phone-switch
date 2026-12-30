# phone-switch

Turns an Android 16 phone into a Wi-Fi switch & router — no root.

No unlocked bootloader, no Gradle, no third-party Java dependencies. `phone-switch` invokes Android's `TetheringManager` through `app_process` as `com.android.shell`, starts a concurrent Wi-Fi SoftAP, and exits. Android keeps the hotspot running even after you unplug the USB cable.

It ships with a self-hosted web panel (`http://phoneswitch.local:8080`), persistent `<name>.local` and `<name>.ps` hostnames across random DHCP subnets, a zero-`sudo` SSH `ProxyCommand` (`dial`) over USB, a TCP/SOCKS5 bridge (`bridge`), a macOS `utun` second-network mode (`connect`), a compatibility checker (`doctor`), and an optional native Android companion app for cable-free reboot recovery.

## Why not just tap the Android hotspot toggle?

| # | Capability | Stock Android Hotspot | Travel Router (e.g. GL.iNet) | `phone-switch` |
|---|---|---|---|---|
| 1 | Zero extra hardware (uses phone + battery as UPS) | Yes | No | Yes |
| 2 | Scriptable CLI & local web UI (`phoneswitch.local:8080`) | No | Yes | Yes |
| 3 | Reach hotspot hosts over USB while laptop stays on its own Wi-Fi | No | Ethernet dongle | Yes (`dial`, `bridge`, `connect`) |
| 4 | Persistent `<name>.local` / `<name>.ps` hostnames across DHCP changes | No | Yes | Yes |
| 5 | Automatic settings rollback if AP fails to come up | No | Partial | Yes |
| 6 | Leaves system UI hotspot settings untouched | No | N/A | Yes |
| 7 | Root / unlocked bootloader required | No | N/A | No |

Note on terminology: Wi-Fi clients reach each other directly on the same `/24` LAN (~56 Mbps measured on shared 2.4 GHz), while USB access (`dial`, `bridge`, `connect`) relays TCP/SOCKS5 rather than acting as a raw L2 Ethernet bridge.

## Architecture

```text
                       Data plane (no USB cable needed)
  +------------------+     Wi-Fi SoftAP      +---------------------+     Wi-Fi / Cellular     +----------+
  | Hotspot hosts    | <===================> |  Android 16 phone   | <======================> | Internet |
  | (LAN + DHCP/NAT) |    ap0 / wlan2 (/24)  |  TetheringManager   |        uplink            +----------+
  +--------+---------+                       +----+-----------+----+
           |                                      |           |
           | HTTP :8080 + mDNS :5353              |           | Loopback HTTP :8081 (Bearer token)
           | (phoneswitch.local + <name>.local)   |           |
           +-----------------------> [phone-switch-panel] <---+--- [PhoneSwitch APK]
                                     (app_process, shell)               |
                                                                        | Loopback ADB TLS 1.3
                                                                        | (127.0.0.1:30000-61000)
                                                                        v
                                                                   [adbd -> start.sh]

                 USB host access (laptop stays on its own Wi-Fi)
  +-------------------------------+   adb exec-out /     +---------------------------+
  | Mac / Linux (Wi-Fi untouched) |     adb forward      | Bridge.java on phone      |
  |  • dial: SSH ProxyCommand     | ====================>| stdio TCP / RFC 1928      |---> Hotspot hosts
  |  • bridge: port / SOCKS5      |   no sudo for dial   | SOCKS5 + .ps/.local names |     (hotspot /24 only,
  |  • connect: utun (Apple ARM)  |   & bridge (TCP)     |                           |      no uplink/WAN)
  +-------------------------------+                      +---------------------------+
```

## Requirements

- **Phone:** Android 16 or newer (API 36+) with **USB Debugging** enabled. Tested on Redmi Note 14 Pro (MT6789) and Xiaomi 13 (Snapdragon 8 Gen 2) running stock HyperOS 3 (unrooted, locked bootloader).
- **Host (prebuilt JAR):** macOS or Linux + USB cable + `adb`. Drop a prebuilt `phone-switch.jar` from [Releases](https://github.com/viktor-silakov/phone-switch/releases) into `build/` — no JDK or Android SDK needed.
- **Host (building from source):** JDK 17+ and Android SDK (`platform-tools`, `build-tools`, `platforms/android-36`). Export `ANDROID_HOME` if your SDK is not in `~/Library/Android/sdk` or `~/Android/Sdk`.
- **`connect` mode:** Apple Silicon macOS (`Darwin arm64`) only. Use `dial` or `bridge` on Intel macOS and Linux.

## Quick start

```sh
git clone https://github.com/viktor-silakov/phone-switch.git
cd phone-switch

./phone-switch doctor                 # passive compatibility check (safe to share in Issues)
./phone-switch start                  # build (or use prebuilt jar), push, start hotspot
./phone-switch password               # print the generated Wi-Fi password
./phone-switch status                 # show hotspot interface, uplink, frequency, clients
./phone-switch uplink "MyWiFi"        # connect phone to an upstream Wi-Fi network
```

Settings live in `~/.config/phone-switch/config` (`0600`) and mirror to `/data/local/tmp/phone-switch/settings` (`0700`, `shell`-only). Your phone's built-in hotspot settings are never changed.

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
| 9 | `./phone-switch panel [on\|off\|password]` | Start/stop the web panel or print the `admin` password |
| 10 | `./phone-switch app` | Build (or use prebuilt) companion APK, install, and link via `app_token` |
| 11 | `./phone-switch autostart [full]` | Pair the companion app with on-device wireless debugging |
| 12 | `./phone-switch dial <host> <port>` | Zero-`sudo` stdio TCP relay over `adb exec-out` (for SSH `ProxyCommand`) |
| 13 | `./phone-switch bridge [<host>:<port> [local]]` | Forward a single TCP port or run a SOCKS5 proxy (`localhost:1080`) |
| 14 | `./phone-switch connect` | Mount the hotspot `/24` as a second network on Apple Silicon macOS |
| 15 | `./phone-switch doctor` | Print an anonymized Markdown device compatibility report |
| 16 | `./phone-switch build [app]` | Compile `build/phone-switch.jar` (or `build/phone-switch.apk` with `app`) |

## Zero-`sudo` SSH jump (`dial`) and persistent hostnames

Android randomizes the hotspot subnet after a reboot in `subnet auto` mode. Instead of chasing changing IP addresses, give a device a label once in the web panel (stored by MAC as `name.<mac>`):

- **From other Wi-Fi hosts:** the built-in mDNS responder publishes `<label>.local` alongside `phoneswitch.local`.
- **Over USB via SSH (`ProxyCommand`):** add one block to `~/.ssh/config` — works on macOS (Intel & Apple Silicon) and Linux with zero `sudo`, zero local ports, and zero `tun2socks`:

```sshconfig
Host *.ps
  ProxyCommand /path/to/phone-switch dial %h %p
```

Then run `ssh nas.ps`, `scp file nas.ps:/tmp/`, or VS Code Remote-SSH while your laptop stays on its primary Wi-Fi.

- **Over USB via SOCKS5 (`bridge`):**

```sh
./phone-switch bridge                                     # SOCKS5 on localhost:1080
curl --socks5-hostname 127.0.0.1:1080 http://nas.ps/      # resolves label or DHCP name on phone
```

You can also forward a single port directly:

```sh
./phone-switch bridge nas.ps:5900                         # localhost:15900 -> nas.ps:5900
./phone-switch bridge nas.ps:22 2222                      # localhost:2222  -> nas.ps:22
```

Do not kill a `bridge` by local port — the shared `adb` daemon owns the listener socket (`pkill -f "phone-switch bridge nas.ps:5900"`).

## Second network on Apple Silicon macOS (`connect`)

```sh
./phone-switch connect                # prompts for admin password; Ctrl+C to disconnect
open vnc://192.0.2.10                 # replace with a host IP from `status`
```

Only the hotspot `/24` routes through a `utun` interface backed by [tun2socks](https://github.com/xjasonlyu/tun2socks) (pinned version and SHA-256 checksums) over the USB SOCKS5 bridge. Your Mac's default internet route stays untouched, and stopping the command or unplugging the phone cleans up the `utun` interface and route automatically.

## Web panel

```sh
./phone-switch panel                  # start now; future `start` calls bring it up too
./phone-switch panel password         # print password (username: admin)
./phone-switch panel off              # stop the panel
```

From any device connected to the hotspot, open `http://phoneswitch.local:8080` (or `http://<gateway-ip>:8080`).

| # | Tab | Capabilities |
|---|---|---|
| 1 | Overview | Internet probe, uplink info, real frequency, live TX/RX throughput, total traffic, battery/temperature, Wi-Fi QR code, restart, timed pause, screen-off |
| 2 | Hosts | Persistent labels (`<name>.local` / `<name>.ps`), ICMP ping from phone, MAC blocklist |
| 3 | Hotspot | SSID, password, WPA2 or WPA2/WPA3, hidden SSID, band, client limit, client isolation, idle auto-shutdown, fixed subnet |
| 4 | Internet | Scan nearby networks and switch upstream Wi-Fi |
| 5 | Log | Client join/leave, internet drops, panel logins, restarts |
| 6 | Panel | Change the panel password |

Hotspot changes restart the AP. If the new configuration fails to obtain an IPv4 address, the panel automatically rolls back to the previous settings.

## Companion app and cable-free reboot recovery

```sh
./phone-switch app
```

The script compiles `app/` directly with `aapt2`, `javac`, `d8`, `zipalign`, and `apksigner` (no Gradle). On HyperOS, if "Install via USB" is disabled in Developer Options, the script pushes `PhoneSwitch.apk` to `/sdcard/Download` so you can install it manually and re-run `./phone-switch app` to pass `app_token` via `run-as`.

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

## Compatibility matrix (`doctor`)

Run `./phone-switch doctor` with a phone plugged in over USB to print a passive, anonymized Markdown report (no SSIDs, MACs, IPs, serials, or local paths). Tested devices so far:

| # | Device | SoC | Android / ROM | `TETHER_PRIVILEGED` | Interface | Notes |
|---|---|---|---|---|---|---|
| 1 | Redmi Note 14 Pro | MT6789 | Android 16 / HyperOS 3 | PASS | `ap0` | Up to 16 clients, ~56 Mbps on shared 2.4 GHz; SIM needed for `autostart full` |
| 2 | Xiaomi 13 | Snapdragon 8 Gen 2 | Android 16 / HyperOS 3 | PASS | `wlan2` | Wi-Fi & mobile uplink, `autostart full` verified (~56s after unlock) |

Have another Android 16 phone (or curious what `shell` exposes on Android 13–15)? Open an Issue with your `./phone-switch doctor` output.

## How it works under the hood

- **Privileged tethering without root.** Android's `shell` user (uid `2000`) holds `TETHER_PRIVILEGED` and `NETWORK_SETTINGS`. `PhoneSwitch.java` runs via `app_process`, bootstraps `ActivityThread.systemMain()`, and wraps the system context in a `ContextWrapper` reporting package `com.android.shell` so binder uid-to-package checks succeed (without the wrapper, `startTethering` fails with code 14).
- **Zero third-party libraries.** The phone-side runtime (`src/*.java`) and companion app (`app/src/*.java`) are ~2,300 lines of plain Java built directly with `javac` and `d8`:
  - `MdnsName.java`: minimal RFC 6762 mDNS responder (`A` + `NSEC`) for `phoneswitch.local` and `<label>.local`.
  - `Qr.java`: standalone ISO/IEC 18004 QR encoder (byte mode, ECC level M, versions 1–10).
  - `Bridge.java`: stdio TCP relay (`dial`), local abstract socket forwarder, and RFC 1928 SOCKS5 server with `.ps`/`.local` name resolution.
  - `AdbShell.java`: minimal TLS 1.3 ADB client for on-device loopback execution.
  - `tools/touch.py`: virtual USB HID touchscreen helper via `/system/bin/hid` (for HyperOS devices that block `input tap`).
- **Security boundaries.**
  - Hotspot and panel secrets (`password`, `panel_password`, `app_token`) are piped via `stdin` (never `argv`) and stored with `0600`/`0700` permissions. Joining an already-saved uplink Wi-Fi passes only its numeric network ID; joining a *new* uplink Wi-Fi passes its passphrase to Android's `cmd wifi connect-network` command.
  - The web panel listens only on the hotspot IP (unreachable from the uplink network), enforces `Host` matching (blocks DNS rebinding), requires `Origin` + `X-Phone-Switch: 1` on `POST` (CSRF protection), sets `HttpOnly; SameSite=Strict` cookies, and locks out an IP for 60 seconds after 5 failed logins.
  - `Bridge.java` verifies that every target IPv4 address falls inside the active hotspot subnet, preventing `dial`, `bridge`, and `connect` from pivoting to the uplink LAN or the internet.
  - `AdbShell.java` connects only to `127.0.0.1` and skips TLS server certificate verification because `adbd` uses an ephemeral self-signed certificate; authentication relies on the app's paired RSA client key.
  - `net-up.sh` (the only root-privileged script) copies `tun2socks` into a root-only temporary directory and verifies its SHA-256 checksum before execution.

For firmware findings, device-specific quirks, and tested dead ends, see [FINDINGS.md](FINDINGS.md).

## Limitations

- **Fixed subnet limits DHCP to one client.** `subnet <ip>` calls `setStaticIpv4Addresses`, which enables `singleClientAddr` in Android's tether DHCP: only `.2` gets a lease. Additional clients need static IPs on that `/24` (mask `255.255.255.0`, gateway and DNS set to the router IP). Use `subnet auto` for full DHCP.
- **Band selection is advisory.** Requesting 5 GHz (`band=5` or `auto`) may still land on 2.4 GHz if Android widens the band. Check real frequency with `status`.
- **TCP only on `dial`, `bridge`, and `connect`.** None of them forward ICMP `ping`, UDP, or LAN multicast discovery over USB.
- **Wi-Fi required for cable-free autostart.** Android turns off Wireless debugging automatically without Wi-Fi, so `autostart` does not work on cellular-only setups.
- **Untested advanced SoftAP toggles.** MAC blocking, client isolation, hidden SSID, and idle auto-shutdown are wired to `SoftApConfiguration.Builder` and validated in `Settings.java`, but have not yet been live-tested with physical clients (see [FINDINGS.md](FINDINGS.md)).
- **Panel transport is HTTP.** Traffic is protected at the Wi-Fi layer (WPA2/WPA3), not HTTPS — do not share the hotspot password with untrusted devices.

## FAQ

**Does this require root or an unlocked bootloader?**
No. Both tested phones run stock HyperOS 3 with locked bootloaders. Everything runs under `com.android.shell` via ADB.

**Does the USB cable have to stay connected?**
No. Once `start` finishes, Android owns the hotspot and `phone-switch-panel` runs detached via `setsid nohup`. You only need the cable for `dial`, `bridge`, `connect`, or initial setup.

**Why can't the Android app control the hotspot directly?**
Android restricts `TETHER_PRIVILEGED` to system apps and `shell`. The app talks to the `shell`-owned panel over `127.0.0.1:8081` using a bearer token, and starts it after a reboot over loopback wireless debugging.

**Why does `uplink` fail with rejection code 17?**
Status code 17 (`ASSOC-REJECT`) means the upstream AP has reached its client limit (common on iPhone personal hotspots). Disconnect another device from the upstream AP and retry.

**Clients see the hotspot but get "wrong password" or timeout even with the right password.**
After repeated restarts in a row, the phone's Wi-Fi stack can wedge (`adb logcat | grep hostapd` shows `associated` followed by `disassociated` 4 seconds later, while RX bytes on `ap0`/`wlan2` stay at 0). Reboot the phone and run `./phone-switch start`.

## License

[MIT](LICENSE)
