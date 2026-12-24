# Copied libadb-android source

`src/main/java/io/github/muntashirakon/adb` is a copy of part of
[libadb-android](https://github.com/MuntashirAkon/libadb-android) 3.1.1, used under Apache-2.0
(`LICENSE-Apache-2.0`). The files that upstream marks BSD-3-Clause come from Cameron Gutman's AdbLib,
Copyright 2013 Cameron Gutman (`LICENSE-BSD-3-Clause`).

Left out, because Radio does not use them: `LocalServices`, `PRNGFixes`, `android/AdbMdns`,
`android/AndroidUtils`, and the methods that needed them.

## Changes

Each is marked `Radio:` in the code.

- **A new TLS context for every connection.** Upstream kept the first one, with its key, until the
  process ended. After clearing the key and pairing again, the old key was still the one presented.
- **No lost replies.** `open()` waited without checking first, so an answer that came quickly was
  missed and the caller waited for ever.
- **A command given up on while it opens is closed** when the answer comes. Upstream left it running.
- **"Refused", "never sent" and "broken" are different exceptions** (`AdbStreamRefusedException`,
  `AdbNotConnectedException`, plain `IOException`), so Radio knows when trying again is safe.
- **Time limits** on connecting and on every read while pairing. Failed attempts close their socket.
- **No signature without TLS** unless the caller allows it (`setAllowPlainAuth`).
- **A closed stream lets go of its buffer** (up to 1 MB) at once.
- **Commands with accents, emoji or other scripts work.** Upstream sized the packet by characters.
- **A stream closed without a last packet ends** instead of making its reader wait for ever.
- **Unread output is limited to about 1 MB a stream.** Upstream always asked for more, so a command that
  prints faster than it is read filled the memory. Now it waits.
- **The packet size a peer names is capped** at what this Android version uses.
- Version checks for Android older than 12 are gone, and the peer's details are no longer logged.
