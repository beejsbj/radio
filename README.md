# Radio

Radio lets an AI agent use an Android phone: read the screen, tap, type, open apps, and work with files and notifications. It runs on the phone as one MCP server.

It is a fork of [Android Remote Control MCP](https://github.com/danielealbano/android-remote-control-mcp). The aim is to make shell and ADB part of the same server, with nothing else to install or wire up. That part isn't built yet: this branch is the base, with Radio's name and signing, Android 12 support, and no ngrok or update checker.

Upstream's guides are in [`docs`](docs).

Two earlier versions, both voice apps, are shelved on [`radio-v1`](https://github.com/beejsbj/radio/tree/radio-v1) and [`radio-v2`](https://github.com/beejsbj/radio/tree/radio-v2).
