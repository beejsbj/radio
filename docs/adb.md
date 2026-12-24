# Built-in ADB (`:radio:adb`)

Radio includes its own local ADB client (`:radio:adb`, backed by a corrected copy of `libadb-android` 3.1.1 + `conscrypt-android` 2.5.3 + the app's existing Bouncy Castle 1.86) so elevated shell commands run as `shell` (`uid=2000`) with no Shizuku or other helper app.

## How it works

- **Backend priority:** `ElevatedShellSelector` picks built-in ADB (`backend: "adb"`), and `su` on a rooted phone without it. Upstream's Shizuku code stays in the tree, unused, so that upstream changes still merge.
- **No approval by default:** elevated commands are on by default and run without asking. The blocklist always applies. To be asked for each command, turn off **Auto-allow elevation requests** in **Settings > Shell**.
- **Agents can set it up:** `shell_adb_pair`, `shell_adb_connect` and `shell_status` do what the settings page does, see [`tools/shell.md`](tools/shell.md#turning-on-access).
- **Input, terminals and large output:** commands get standard input, their own terminal and its size through ADB's shell protocol, which is what [SSH](ssh.md) uses. A command that prints faster than anyone reads waits after about 1 MB.
- **A command is never run twice:** Radio retries only when the request certainly never left the phone. If the connection breaks after that, the command is reported as "outcome unknown" and is not run again.
- **Key storage:** Radio generates a 2048-bit RSA keypair and self-signed X.509 certificate, encrypts the PKCS#8 private key bytes with an Android Keystore AES-256-GCM key, and writes them atomically to `noBackupFilesDir/radio_adb/adb_key.enc` (mode `0600`). When reloading the key after an app restart, modulus and public exponent are read from the PKCS#8 ASN.1 payload via Bouncy Castle if Conscrypt returns a non-CRT `RSAPrivateKey` (verified across `am force-stop` on the S10: 5/5 elevated `/mcp` calls succeeded with no re-pairing and no spurious `kill -9` logs).
- **Pairing from the phone:** Open **Settings > Shell > Built-in ADB > Pair**, then open **Developer options > Wireless debugging > Pair device with pairing code**.
  - When Radio's accessibility service is enabled and a pairing session is active, `AdbAccessibilityHelper` + `PairingCodeExtractor` capture the 6-digit pairing code automatically (and also capture the Wireless debugging connect port from the main Wireless debugging screen).
  - If accessibility is not enabled, the Shizuku-style pairing notification accepts the 6-digit code via `RemoteInput` reply.
  - A pairing session gives up after 5 minutes.
  - After pairing, Radio grants itself `WRITE_SECURE_SETTINGS` via `pm grant` and sets `adb_allowed_connection_time = 0`. Radio needs this: for Wireless debugging, Android counts the 7 days from the pairing, not from the last use, so without it Radio would lose ADB a week after pairing. That setting is global: it stops **every** ADB authorization on the phone from expiring, not only Radio's. Radio keeps the old value and puts it back on **Clear key**. If it was already `0`, Radio leaves it alone.
- **Which port, and whose:** Radio tries the port from mDNS, then the last one that worked, then a fixed port only if Radio itself switched it on. It never guesses 5555. ADB proves who the client is, not who the server is, so before sending a command Radio writes a random value through the connection (`settings put global radio_adb_proof`), reads it back from Android's own settings, and deletes it. A listener that only accepts the key gets no command. Radio signs ADB's older sign-this-token challenge only on the fixed port it switched on itself; anywhere else that challenge could be adbd's own, passed on by another app to borrow Radio's key.
- **Repair on demand:** when a command finds no working connection, Radio checks Wi-Fi, switches Wireless debugging back on if it is off, asks mDNS for 2 seconds, and then searches the phone's own ephemeral ports. The whole repair is limited to 10 seconds.
- **Discovery runs only while it is needed:** mDNS discovery and its multicast lock are held while pairing or looking for a port, and released afterwards.
- **The copied library:** `radio/adb/src/main/java/io/github/muntashirakon/adb` holds the parts of `libadb-android` Radio uses, with fixes that cannot be made from outside. `radio/adb/UPSTREAM.md` lists them.
- **Library choice:** `kadb:2.1.5` targets Java 25 bytecode (and `1.2.1..2.1.4` target Java 21), which fails JDK 17 JVM unit tests. `libadb-android:3.1.1` is plain Java 8, and works with the `bcprov-jdk18on:1.86` / `bcpkix-jdk18on:1.86` already in `:app`.

## Tested findings on Galaxy S10 (Android 12, API 31)

### 1. Finding the port

Samsung's `mdnssd` reports `_adb-tls-pairing._tcp` promptly, but does not always report `_adb-tls-connect._tcp` back to Radio, so the port can change without Radio hearing about it. `PairingCodeExtractor.extractConnectPort` also reads the port from the Wireless debugging screen during pairing.

The search of last resort **binds** each port rather than connecting to it: a port that cannot be bound is taken, and only those get a connection attempt. A connect scan did not work. On Android each `connect()` goes through `netd`, and with the screen off 30 seconds covered only about 1,500 to 18,000 of the 28,232 ephemeral ports. Binding covered all of them in under a second. With a stale saved port and mDNS skipped in a test build, repair through this search took about 2 seconds, three times out of three, screen off.

### 2. Wi-Fi and Wireless debugging going off

Tested through `/mcp` (`android_shell_exec` with `elevated: true`) with Shizuku not installed:

- **Wireless debugging switched off:** the next command switched it back on and ran (about 2 seconds).
- **Wi-Fi dropped and restored:** Android leaves Wireless debugging off. The next command switched it back on, found the new port and ran (about 2 seconds), with the screen on and unlocked.
- **Unfamiliar access point:** if the phone is on an access point where Wireless debugging was never set to "Always allow", switching it on raises Android's **Allow wireless debugging on this network?** prompt. With the screen locked, the setting stays off until someone taps **Allow**, and elevated commands fail with a message saying so. A locked screen on an always-allowed network has not been tested.
- **The permission can be lost:** installing a build of Radio that does not declare `WRITE_SECURE_SETTINGS` revokes the grant, and Radio cannot switch Wireless debugging on until it is granted again (the **Refresh** button does that while connected).
- **With fixed TCP port (`tcpip:5555`):** `adbd` stays listening on port 5555 while Wi-Fi is off (`wifi_on=0`, `adb_wifi_enabled=0`, `service.adb.tcp.port=5555`), and elevated commands keep working.
  - **Exposure:** on this device `adbd` binds to all interfaces (`*:5555`), so other devices on the same LAN can reach TCP port 5555. `ro.adb.secure` is `1`: an unauthenticated `CNXN` probe from the LAN received `AUTH`, so ADB's RSA key check is still enforced.
  - Fixed port 5555 is **off unless switched on** with **Enable fixed port 5555** in **Settings > Shell > Built-in ADB**.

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
  3. The next elevated command finds the new port by itself. **Refresh** in **Settings > Shell** does the same.
