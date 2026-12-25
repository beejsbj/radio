# SSH

Radio has a small SSH server, so a computer can open a terminal on the phone, run commands and copy files. It is off until you turn it on and add a key.

## Turn it on

In **Settings > Shell > SSH**, or let the agent do it with [`shell_ssh`](tools/shell.md#android_shell_ssh):

```json
{ "enabled": true, "add_key": "ssh-ed25519 AAAA... me@laptop" }
```

Radio listens on the phone only until you change **Settings > General > Binding address** to the network, or to one address of the phone, such as its VPN address. This also opens the MCP server, behind its own login, to every device that can reach that address, so choose only a network you trust. `shell_ssh` and the settings show where SSH listens.

Then, from the computer:

```sh
ssh -p 2222 radio@PHONE              # a terminal
ssh -p 2222 radio@PHONE getprop      # one command
scp -P 2222 photo.jpg radio@PHONE:Download/
```

Any user name works. The status shows the phone's key, to compare with what `ssh` shows the first time.

## What runs where

- **Terminals and commands** run as the adb shell user, like `adb shell`. Output, errors, exit codes and input are kept apart, so pipes work in both directions.
- **When ADB isn't ready**, they run as the Radio app instead, which may do much less, and say so first. A login is then no full terminal: what you type is not shown, and Ctrl-C and Ctrl-D do nothing. The same happens when elevated commands are off, or set to ask each time.
- **`scp` and `sftp`** run as the Radio app and start in the phone's shared storage. They also reach Radio's own private files, as the `shell_exec` tool does. Shared storage needs Android's "all files" permission, which Radio gives itself through ADB when a transfer starts. For other places, such as `/data/local/tmp`, use a command: `ssh ... 'cat > /data/local/tmp/tool' < tool`.

## Limits

- An agent with the `shell_ssh` tool can add a key, and the key keeps working after that agent's own access is taken away. The keys are listed in **Settings > Shell**, where you can remove them. To stop agents from adding any, turn the tool off in **Settings > MCP Tools**.
- It runs only while Radio's server runs, on the same network address. A server that listens on the phone only makes SSH listen on the phone only.
- Login is by key only. Passwords and port forwarding are not offered.
- An open login keeps the server from stopping after inactivity.
- The shell blocklist applies to commands given to `ssh`. It cannot see what is typed in a terminal.
- Changing the port or the keys ends open logins.
- `scp -O`, the old protocol, does not work.
- There is no Python, Git or package manager, and no `ssh` client to go from the phone to a computer. That is what Termux is for.

## How it is built

The server is [Apache MINA SSHD](https://github.com/apache/mina-sshd), in `app/src/main/kotlin/dev/burooj/cockpitradio/ssh`. The phone's own key is made once and kept encrypted with a key from the Android Keystore. Radio gives the library its own Bouncy Castle, because Android's has no Ed25519.
