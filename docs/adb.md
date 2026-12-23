# Built-in ADB (`:radio:adb`)

Radio includes its own local ADB client (`:radio:adb`, backed by `libadb-android` 3.1.1 + `conscrypt-android` 2.5.3 + the app's existing Bouncy Castle 1.86) so elevated shell commands run as `shell` (`uid=2000`) with no Shizuku or other helper app.

## How it works

- **Backend priority:** `ElevatedShellSelector` picks built-in ADB (`backend: "adb"`) first, then falls back to Shizuku, then `su`. The upstream Shizuku code is left unchanged.
- **No approval screen:** `ShellConfig` defaults `elevationEnabled = true` and `autoAllowElevation = true`, and `ShellCommandAuthorizerImpl` bypasses the interactive approval prompt so elevated ADB commands run like other shell commands. The blocklist and `elevationEnabled` switch still apply.
- **Key storage:** Radio generates a 2048-bit RSA keypair and self-signed X.509 certificate, encrypts the PKCS#8 private key bytes with an Android Keystore AES-256-GCM key, and writes them atomically to `noBackupFilesDir/radio_adb/adb_key.enc` (mode `0600`). When reloading the key after an app restart, modulus and public exponent are read from the PKCS#8 ASN.1 payload via Bouncy Castle if Conscrypt returns a non-CRT `RSAPrivateKey` (verified across `am force-stop` on the S10: 5/5 elevated `/mcp` calls succeeded with no re-pairing and no spurious `kill -9` logs).
- **Pairing from the phone:** Open **Settings > Shell > Built-in ADB > Pair**, then open **Developer options > Wireless debugging > Pair device with pairing code**.
  - When Radio's accessibility service is enabled and a pairing session is active, `AdbAccessibilityHelper` + `PairingCodeExtractor` capture the 6-digit pairing code automatically (and also capture the Wireless debugging connect port from the main Wireless debugging screen).
  - If accessibility is not enabled, the Shizuku-style pairing notification accepts the 6-digit code via `RemoteInput` reply.
  - On first connection, Radio grants itself `WRITE_SECURE_SETTINGS` via `pm grant` and sets `adb_allowed_connection_time = 0` so pairings do not auto-expire after 7 days.
- **Library choice:** `kadb:2.1.5` targets Java 25 bytecode (and `1.2.1..2.1.4` target Java 21), which fails JDK 17 JVM unit tests. `libadb-android:3.1.1` targets Java 8 bytecode; excluding its `bcprov-jdk15to18` transitive avoids clashes with `bcprov-jdk18on:1.86` / `bcpkix-jdk18on:1.86` already in `:app`.

## Tested findings on Galaxy S10 (Android 12, API 31)

### 1. mDNS discovery quirk on Samsung Android 12

Samsung's `mdnssd` reported `_adb-tls-pairing._tcp` immediately during pairing, but did **not** report `_adb-tls-connect._tcp` back to Radio itself (even with `CHANGE_WIFI_MULTICAST_STATE` and a `WifiManager.MulticastLock`). As a workaround, `PairingCodeExtractor.extractConnectPort` reads the displayed `IP address and port` row (including `contentDescription` on One UI) while visiting the Wireless debugging screen during pairing.

### 2. Wi-Fi off behavior

Tested through `/mcp` (`android_shell_exec` with `elevated: true`) with Shizuku not installed:

- **Without fixed TCP port (Wireless debugging only):** Turning Wi-Fi off sets `adb_wifi_enabled` from `1` to `0`, and elevated commands fail with an actionable message saying Wireless debugging is off. When Wi-Fi comes back on, Android chooses a new random TLS port.
- **With fixed TCP port (`tcpip:5555`):** `adbd` stays listening on port 5555 while Wi-Fi is off (`wifi_on=0`, `adb_wifi_enabled=0`, `service.adb.tcp.port=5555`). Elevated commands keep working (`window_animation_scale` changed `1.0 -> 0.5`, read back `0.5`, restored `1.0`, read back `1.0`).
  - **Exposure:** On this device `adbd` binds to all interfaces (`*:5555`), so other devices on the same LAN can reach TCP port 5555. `ro.adb.secure` is `1`: an unauthenticated `CNXN` probe from the LAN received `AUTH`, so ADB's RSA key check is still enforced.
  - Fixed port 5555 is kept **opt-in** via the **Enable fixed port 5555** button in **Settings > Shell > Built-in ADB**.

### 3. After a reboot (Android 12)

- **Cold reboot was skipped on this S10** because there is no USB data cable attached (battery-only), `handbook/s10/recovery.md` marks the reboot gate closed without a verified fallback data route or a person present, and Termux:Boot has not yet been cold-boot verified.
- **What we tested safely without rebooting:**
  - Radio successfully granted itself `WRITE_SECURE_SETTINGS` (`granted=true`).
  - `BootCompletedReceiver` attempts `Settings.Global.putInt(cr, "adb_wifi_enabled", 1)` on `ACTION_BOOT_COMPLETED` whenever `WRITE_SECURE_SETTINGS` is granted (unlike Shizuku, which gates this to Android 13+).
  - Toggling `adb_wifi_enabled` from `1 -> 0 -> 1` while `tcpip:5555` kept ADB reachable **did** bring Wireless debugging (`_adb-tls-connect._tcp`) right back up on Android 12.
  - After a reboot, `service.adb.tcp.port` resets, so `fixedTcpPort` is keyed by `Settings.Global.BOOT_COUNT` and ignored after a reboot.
- **If Wireless debugging does not come back automatically after a reboot:**
  1. If you have a USB data cable or an existing `adb` transport, run:
     `adb shell settings put global adb_wifi_enabled 1`
  2. Otherwise, unlock the phone, open **Settings > Developer options > Wireless debugging**, and turn **Use wireless debugging** on.
  3. On Samsung Android 12, if the TLS port changed and `mdnssd` does not report it, open **Settings > Shell > Built-in ADB > Pair** and briefly visit Wireless debugging (or enable fixed port 5555 once connected).
