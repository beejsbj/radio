# Radio's phone tools

Engines inside the app and MCP clients outside it use one set of tools. Upstream's guides describe the tools themselves.

## Inside the app

Inject `PhoneTools` (`radio/contract`). It works with the MCP server stopped. `available` lists the tools and changes with the permissions. Each has a group, so a model can be handed a few: `screen`, `touch`, `typing`, `system`, `apps`, `files`, `camera`, `notifications`, `location`, `shell`, `contacts`, `phone`, `messages`, `calendar`, and `other` for a tool nobody has sorted yet. A new tool goes in `ToolGroups.kt`.

A tool registered through `LoggedToolRegistrar` in `McpToolRegistration` is in both places at once.

## From outside, through `/mcp`

The server listens on the phone's own `127.0.0.1:8473`. It needs a token: copy it from the Server screen, or set one from a computer. A running server takes a new token only after a stop and start.

```bash
APP=dev.burooj.cockpitradio
MCP=com.danielealbano.androidremotecontrolmcp
TOKEN=choose-one
adb shell am broadcast -a $MCP.ADB_CONFIGURE -n $APP/$MCP.services.mcp.AdbConfigReceiver --es bearer_token "$TOKEN"
adb shell am start -n $APP/$MCP.services.mcp.AdbServiceTrampolineActivity --es action start   # or stop
adb forward tcp:8473 tcp:8473
curl -s http://127.0.0.1:8473/mcp -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"android_get_battery","arguments":{}}}'
```

- Every POST stands alone. There is no session to close.
- After a permission changes, list the tools again. The server doesn't announce it.
- To make a retry safe, add an `idempotency_key` of your own making to the arguments of any action. The same key acts once, also after a restart. Radio remembers the last 20,000 actions.

Upstream's [headless setup](guides/headless-setup.md) has the other settings.

## The question before sending, buying or deleting

Radio asks on the phone, whichever way the call came. An outside call waits 45 seconds, then counts silence as a no. If the button or the message changed after the yes, nothing is tapped. The switch is at the top of the MCP tools settings.

It is not asked for shell commands, calls, the Enter key, or a gesture that moves, such as slide to pay. It knows English labels only.

One place decides, `TapRisk`: from the title of the button or row, and from the lines under it apart from that. For an outside client it asks about the words it knows. Command has to say that a tap is harmless. Otherwise it is asked about, whatever the label says and also with the switch off. The words can still add a question to a tap that was called harmless.
