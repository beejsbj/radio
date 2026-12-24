# Radio

Radio lets an AI agent use an Android phone: read the screen, tap, type, open apps, and work with files and notifications. It runs on the phone as one MCP server.

It is a fork of [Android Remote Control MCP](https://github.com/danielealbano/android-remote-control-mcp). Radio adds:

- **Shell and ADB in the same server.** Radio pairs with the phone's own ADB, so commands can run as the adb shell user without root, a computer or another app. The agent can do the pairing itself. See [shell tools](docs/tools/shell.md) and [ADB](docs/adb.md).
- **SSH into the phone.** Terminals, commands, `scp` and `sftp`, by key only, off until you add a key. See [SSH](docs/ssh.md).
- Android 12 support, and no ngrok or update checker.

Upstream's guides are in [`docs`](docs). Where they mention Shizuku, Radio uses its own ADB instead.

Two earlier versions, both voice apps, are shelved on [`radio-v1`](https://github.com/beejsbj/radio/tree/radio-v1) and [`radio-v2`](https://github.com/beejsbj/radio/tree/radio-v2).
