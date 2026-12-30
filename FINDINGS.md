# Findings

Engineering notes, device behavior, and verified dead ends.

Tested on:
- **Redmi Note 14 Pro (MT6789)** — Android 16, HyperOS 3, unrooted, locked bootloader (Dec 22, 2026)
- **Xiaomi 13 (Snapdragon 8 Gen 2)** — Android 16, HyperOS 3, SIM card inserted, unrooted, locked bootloader (Dec 26, 2026)

## How SoftAP works without root

- `shell` (ADB uid 2000) holds `TETHER_PRIVILEGED` and `NETWORK_SETTINGS`, which is enough to start a hotspot via `TetheringManager`.
- This firmware has no `cmd wifi start-softap` subcommand, so `PhoneSwitch.java` runs via `app_process`.
- System services verify that the caller's package name matches its uid. A context from `ActivityThread.systemMain()` reports package `android` and `startTethering` fails with code 14. Wrapping it in a `ContextWrapper` returning `com.android.shell` resolves this.
- Android owns the hotspot lifecycle: `PhoneSwitch` exits immediately and the USB cable can be unplugged (verified).
- The Wi-Fi chip runs STA + AP concurrently (up to 16 clients on MT6789). Client-to-client traffic works with client isolation off.
- Android picks the upstream automatically (any Wi-Fi or cellular connection on the phone). Switching upstream Wi-Fi does not require restarting the hotspot.

## Subnets and DHCP

- In `auto` mode, Android picks a random subnet and remembers it until reboot.
- Firmware excludes `192.168.0.x`, `192.168.1.x`, `192.168.88.x`, `192.168.100.x`, and `10.0.x.x`–`10.10.x.x`.
- `setStaticIpv4Addresses` sets a custom subnet, but sets `singleClientAddr` internally: DHCP leases only one address (`.2`). Confirmed by inspecting firmware code.
- Running a custom DHCP server on the phone without root is impossible: binding UDP port 67 fails with `Permission denied`.
- Untested idea: a temporary test network (`MANAGE_TEST_NETWORKS`) occupying unwanted ranges might steer Android toward another `192.168.x.0`, though it would not help with firmware-excluded ranges like `192.168.100.x`.

## Radio band

- Android treats the requested SoftAP band as a hint. Requesting 5 GHz caused the system to widen the band and pick 2.4 GHz.
- Pinning explicit 5 GHz channel 149 also failed (the AP stayed on 2462 MHz). The experiment is preserved in the local `fixed-5ghz-channel` branch.
- On 2.4 GHz sharing the channel with the uplink, measured throughput to a host was ~56 Mbps (estimated from `ap0` interface counters).

## Failure modes

| # | Symptom | Cause | Fix |
|---|---|---|---|
| 1 | Host reports "wrong password" or timeout; `hostapd` logs `associated` then `disassociated` 4s later; `ap0`/`wlan2` RX counter stays 0 | Phone Wi-Fi stack wedged after repeated hotspot restarts | Reboot the phone and run `start`. Switching band or WPA3 did not recover it |
| 2 | `uplink` fails with rejection code 17 | Upstream AP has no free client slots (for example, an iPhone hotspot) | Disconnect another device from the upstream AP |
| 3 | `ping` from the phone drops packets while websites load normally | ICMP from this phone is unreliable | Check connectivity with an HTTP request instead |
| 4 | Hotspot and upstream share the same subnet | Routing conflict | Run `subnet auto`, then `restart` |
| 5 | Host does not reconnect after `restart`; no attempts in `logcat` | Host likely roamed to another saved Wi-Fi network | Re-select the hotspot manually on that host |

Checking internet connectivity from the phone (`curl` is not installed):

```sh
adb -d shell 'printf "HEAD /generate_204 HTTP/1.1\r\nHost: connectivitycheck.gstatic.com\r\nConnection: close\r\n\r\n" | nc -4 -w 4 connectivitycheck.gstatic.com 80 | head -1'
```

## USB bridge

- macOS cannot join two Wi-Fi networks simultaneously, so the host reaches hotspot devices via `adb forward` -> phone -> hotspot interface.
- macOS Screen Sharing (VNC) over the bridge is verified end-to-end. SMB and SSH have not been tested yet.
- Hotspot hosts should reach upstream LAN hosts via NAT; not yet tested directly from a hotspot host.

## Web panel

- Because a fixed IP breaks multi-client DHCP, the panel advertises a stable `phoneswitch.local` name via a built-in mDNS responder (`MdnsName.java`).
- Launching with `setsid nohup` detaches from `adb` (reparented to PID 1). Ports 8080 and 5353 on the hotspot interface bind without root.
- The panel binds only to the hotspot IP, making it unreachable from the uplink network, and checks `Host`, `Origin`, and `X-Phone-Switch` against DNS rebinding and CSRF.
- Verified: login, lockouts, API endpoints, mDNS resolution on the phone and from a macOS host on the hotspot.

## Settings and companion app

- Under a Russian locale, `cmd wifi list-scan-results` prints scan ages with a decimal comma (`28,5`), which breaks `Double.parseDouble` unless replaced with `.`.
- Android does not refresh scan results on every `start-scan`; valid entries can be over a minute old, so the staleness cutoff is 3 minutes.
- A `WakeLock` acquired from `shell` only works if `PowerManager`'s `mContext` field is updated to the `com.android.shell` wrapper. Self-test command: `PhoneSwitch awake`.
- On HyperOS, `adb install` fails with `INSTALL_FAILED_USER_RESTRICTED` until the user enables "Install via USB".
- `input tap` and `input keyevent` fail on HyperOS with `INJECT_EVENTS`. A virtual USB HID touchscreen via `/system/bin/hid` (`tools/touch.py`) works instead. The HID descriptor must include Contact ID and Contact Count, otherwise Android treats it as a touchpad. Screen sleep/wake uses `cmd power sleep` and `cmd power wakeup 0`.
- An ordinary app cannot hold `TETHER_PRIVILEGED` (reserved for system packages and `shell`), so the companion app talks to the `shell`-owned panel over loopback (`127.0.0.1:8081`).
- Bash 3.2 expands `{a,b}` inside `"$(cmd "{\"a\":1,\"b\":2}")"`: store JSON containing commas in a variable first.
- Verified on a live hotspot without clients: applying settings (6s), 1-minute timed pause with screen off, stop/start, and automatic rollback when invalid settings fail to start (10s). Subnet stayed unchanged across restarts.
- Not yet tested live: MAC blocking, client isolation, hidden SSID, idle auto-shutdown, and automatic host reconnection after a panel-triggered restart.

## Cable-free startup (`autostart`)

- The companion app connects to `adbd` on its own phone (`127.0.0.1`, TLS 1.3) using a minimal custom client (`app/src/AdbShell.java`) and runs `start.sh` as `shell`.
- Wireless debugging uses a random port. mDNS (`_adb-tls-connect._tcp`) is unreliable: after a Redmi reboot the port is open, yet no mDNS announcement is sent and `adb mdns services` is empty. Instead, the app scans `127.0.0.1` ports `30000–61000` in parallel — closed ports refuse immediately, and only `adbd` replies `STLS` to an ADB `CNXN` greeting.
- On boot, Android 16 tries to restore Wireless debugging before Wi-Fi connects, causing it to turn right back off. Toggling it back on triggers the app's `JobScheduler` `TriggerContentUri` job.
- ADB keys expire after 7 days without a connection (`adb_allowed_connection_time`) unless "Disable adb authorization timeout" is enabled in Developer Options.
- `WRITE_SECURE_SETTINGS` is persisted asynchronously: rebooting within a second of `pm grant` loses the grant (hence the 12s wait in `autostart full`).
- `adb shell` consumes stdin from the calling script: pass `</dev/null` before `read`.
- Verified in an Android 16 emulator with a stub `start.sh`: pairing, manual button, toggle trigger, and full autostart.
- Verified on physical hardware after real reboots: notification, toggle reaction, button start (10s), background panel start (8s). Full post-toggle chain without pressing the button took 61s on the second reboot (54s JobScheduler delay + 7s start); `setTriggerContentMaxDelay(2000)` was added afterward (not yet re-measured on Redmi).
- Quick Settings shortcut: Developer options -> Quick settings developer tiles -> Wireless debugging. Turning Wireless debugging off afterward does not affect the running hotspot or panel.
- `autostart full` is not possible on Redmi without a SIM card: Xiaomi refuses to enable "USB debugging (Security settings)" without a SIM, causing `pm grant` to fail.
- HyperOS blocks boot launch by default: enable "Background autostart" (`appops get dev.phoneswitch.app 10008`).
- The hotspot subnet changes after a phone reboot in `auto` mode.

## Wireless debugging from a computer

- Only needed for controlling the phone from a computer without a cable; cannot be enabled remotely on Xiaomi without "USB debugging (Security settings)".
- Draft implementation lives in the local `wifi-control` branch (tested over USB only).

## Second network (`connect`)

- Packet path: `utun` -> `tun2socks` -> SOCKS5 bridge -> phone -> hotspot interface. Verified: macOS Screen Sharing and HTTP respond by host IP while the default route stays untouched.
- Only `net-up.sh` runs as root. It copies `tun2socks` to a root-only directory, verifies its SHA-256 checksum, and watches the parent bridge PID; when the bridge exits, the interface, route, and root helper clean up automatically (verified).
- USB Wi-Fi dongles were skipped due to poor driver support on modern macOS. For native `ping` and UDP, use a travel router in client mode over Ethernet.

## Xiaomi 13 notes

- Tested Dec 26, 2026: Android 16, HyperOS 3, Snapdragon 8 Gen 2, SIM card inserted. `shell` permissions match Redmi.
- Hotspot interface is named `wlan2` instead of `ap0`. Interface detection now parses `dumpsys tethering` (`<name> - TetheredState`).
- Cellular data works as the uplink when Wi-Fi is off; the panel reports mobile internet accordingly.
- Installing/updating the panel and app while the hotspot is running does not disconnect clients. `phoneswitch.local` resolves from a macOS hotspot host.
- Congested cellular links drop some initial TCP handshakes, so the internet probe runs 3 concurrent attempts and only reports offline after 3 consecutive misses. Without Wi-Fi, Android immediately disables Wireless debugging, so cable-free `autostart` does not work on cellular-only.
- With "Install via USB" and "USB debugging (Security settings)" enabled, `adb install` completes silently without on-screen prompts.
- Hotspot starts in 9s and served DHCP leases to 4 hosts. Requested 5 GHz, Android picked 2.4 GHz.
- `autostart full` works when the phone joins a known Wi-Fi network (previously allowed for debugging): after a real reboot, hotspot and panel came up hands-free 56s after unlock (app does not start before unlock).

## macOS notes

- In `zsh`, `log` is a shell builtin. Use `/usr/bin/log show` for system logs.
- Bash 3.2 treats `»` immediately after `$name` as part of the variable name; always write `${name}`.
