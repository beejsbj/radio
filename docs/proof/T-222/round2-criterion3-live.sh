#!/usr/bin/env bash
# T-222 criterion 3, round 2. Run under the plugin lock. Otto's approvals go to manual for this
# window only (backup, restore, both logged); branch plugin live for one approval proof and one
# tool-using turn; then main's newest plugin and Otto's own config are restored.
set -uo pipefail
export PATH=$HOME/.local/bin:$PATH
S=/mnt/server-ssd/BJsWorkspace/scratch
B=$S/cockpit-radio-t222-green; M=$S/cockpit-radio-t222-main
key=/home/admin/.cache/cockpit-radio/t222-proof.key
cfg=/home/admin/.hermes/profiles/otto/config.yaml
bak=/home/admin/.cache/cockpit-radio/t222-otto-config.yaml.bak
changes=/home/admin/.cache/cockpit-radio/t222-config-changes.log
base=http://<bjslab tailnet address>:8643/cockpit/v0
py=$HOME/.hermes/hermes-agent/venv/bin/python
auth() { printf 'Authorization: Bearer %s\n' "$(cat "$key")"; }
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
ready() {
  for _ in $(seq 1 60); do
    [ "$(curl -s -m 5 -o /dev/null -w '%{http_code}' -H @<(auth) "$base/bots")" = 200 ] && return 0
    sleep 2
  done
  return 1
}
restart() {  # restart-gateway.sh restarts only an idle gateway; try for up to 10 minutes
  for _ in $(seq 1 20); do
    "$1/plugin/restart-gateway.sh" T-222 "$2" && return 0
    sleep 30
  done
  return 1
}
mode() { echo "approval mode check ($1):"; HERMES_HOME=/home/admin/.hermes/profiles/otto "$py" "$M/plugin/proof/approval-mode-check.py" 2>&1 | grep -E "approval mode|guardian consulted|verdict" | cut -c1-140 | sed 's/^/  /'; }
restored=0
restore() {
  [ $restored = 1 ] && return; restored=1
  echo "== restore Otto's config"
  cp -p "$bak" "$cfg" && printf '%s\totto config.yaml restored from %s\n' "$(now)" "$bak" >> "$changes"
  echo "sha256 now:    $(sha256sum < "$cfg" | cut -c1-16)  (before: $orig_sha)"
  mode "after restore"
  echo "== restore main's plugin ($(git -C "$M" rev-parse --short HEAD))"
  "$M/plugin/install.sh" 2>&1 | grep -E "installed|Set display" || true
  hermes config unset display.platforms.cockpit 2>&1 | grep -v 'Command helper' || true
  restart "$M" "restore main plugin $(git -C "$M" rev-parse --short HEAD) and Otto's approval mode after the T-222 approval proof" || echo "RESTORE RESTART FAILED"
  ready && echo "plugin answering again"
  echo "INSTALLED_FROM $(cat ~/.hermes/plugins/cockpit/INSTALLED_FROM)  origin/main $(git -C "$M" ls-remote origin refs/heads/main | cut -f1)"
  rm -f "$key"; [ -e "$key" ] || echo "key file deleted"
}
trap restore EXIT
echo "== $(now) before: INSTALLED_FROM $(cat ~/.hermes/plugins/cockpit/INSTALLED_FROM)"
orig_sha=$(sha256sum < "$cfg" | cut -c1-16)
echo "== Otto's approvals to manual for the proof window"
cp -p "$cfg" "$bak" || exit 1
printf '%s\totto config.yaml backed up to %s (sha256 %s); approvals.mode manual added for the T-222 approval proof\n' "$(now)" "$bak" "$orig_sha" >> "$changes"
python3 - "$cfg" <<'PY' || exit 1
import sys
p = sys.argv[1]; s = open(p).read()
assert s.count("\napprovals:\n") == 1 and "\n  mode:" not in s.split("\napprovals:\n", 1)[1].split("\n\n", 1)[0]
open(p, "w").write(s.replace("\napprovals:\n", "\napprovals:\n  mode: manual\n", 1))
PY
mode "manual window"
echo "== install branch plugin ($(git -C "$B" rev-parse --short HEAD))"
"$B/plugin/install.sh" 2>&1 | grep -E "installed|Set display" || exit 1
restart "$B" "branch plugin t-222 $(git -C "$B" rev-parse --short HEAD) for the approval proof (Otto approvals manual for this window)" || { echo "gateway never idle; not run"; exit 1; }
ready || { echo "plugin did not answer after restart"; exit 1; }
echo "INSTALLED_FROM $(cat ~/.hermes/plugins/cockpit/INSTALLED_FROM)"
echo "== approval proof"
RAW_OUT=$S/t222-c3-approval.sse "$B/plugin/proof/approve-run.sh" "$key" otto
proof=$?
echo "approve-run.sh exit $proof"
echo "== one tool-using turn"
RAW_OUT=$S/t222-c3-tool.sse "$B/plugin/proof/ask-bot.sh" "$key" otto "Use your terminal tool to run exactly this one command: date -u — then reply with its output on one line." | cut -c1-170
python3 - $S/t222-c3-approval.sse $S/t222-c3-tool.sse <<'PY'
import json, sys
for f in sys.argv[1:]:
    ev = [json.loads(l[6:]) for l in open(f) if l.startswith("data: ")]
    tools = [e for e in ev if e["type"] == "tool.started"]
    progress = [e for e in ev if e["type"] == "message.completed" and e["data"].get("text", "").lstrip().startswith(("💻", "🔧", "⚙"))]
    print(f"{f.rsplit('/',1)[1]}: {len(tools)} tool.started, {len(progress)} tool-progress messages (doubled lines)")
PY
restore
exit $proof
