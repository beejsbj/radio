#!/usr/bin/env bash
# T-222 criterion 3 + one-line-per-tool, round 3, on the final head. Run under the plugin lock.
# Otto's approvals go to manual for this window only; every routed profile's config is backed up
# and checked equal after the restore; main's deployed plugin (cd1aed6) goes back from a clean
# checkout; ntfy settings are compared before and after; access-check.sh runs at the end.
set -uo pipefail
export PATH=$HOME/.local/bin:$PATH
S=/mnt/server-ssd/BJsWorkspace/scratch
B=$S/cockpit-radio-t222-green; M=$S/cockpit-radio-t222-main
key=/home/admin/.cache/cockpit-radio/t222-proof.key
H=/home/admin/.hermes
cfg=$H/profiles/otto/config.yaml
bak=$(mktemp -d /home/admin/.cache/cockpit-radio/t222-backup.XXXXXX)
changes=/home/admin/.cache/cockpit-radio/t222-config-changes.log
base=http://<bjslab tailnet address>:8643/cockpit/v0
py=$H/hermes-agent/venv/bin/python
profiles="accountant burooj-inc coach cook klaw librarian otto rose"
auth() { printf 'Authorization: Bearer %s\n' "$(cat "$key")"; }
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
ready() {
  for _ in $(seq 1 60); do
    [ "$(curl -s -m 5 -o /dev/null -w '%{http_code}' -H @<(auth) "$base/bots")" = 200 ] && return 0
    sleep 2
  done
  return 1
}
restart() {
  for _ in $(seq 1 20); do
    "$1/plugin/restart-gateway.sh" T-222 "$2" && return 0
    sleep 30
  done
  return 1
}
mode() { echo "approval mode check ($1):"; HERMES_HOME=$H/profiles/otto "$py" "$M/plugin/proof/approval-mode-check.py" 2>&1 | grep -E "approval mode|guardian consulted" | cut -c1-120 | sed 's/^/  /'; }
blocks() { echo "--- Otto's config, $1:"; sed -n '/^approvals:/,/^  deny:/p' "$cfg" | sed '$d'; sed -n '/^display:/,/^[a-z_]*:/p' "$cfg" | sed '$d'; }
ntfy() { python3 -c 'import yaml; c=yaml.safe_load(open("/home/admin/.hermes/config.yaml")); e=c["platforms"]["cockpit"]["extra"]; print("ntfy_base_url=%s ntfy_token_secret_id=%s" % (e.get("ntfy_base_url"), e.get("ntfy_token_secret_id")))'; }
restored=0
restore() {
  [ $restored = 1 ] && return; restored=1
  echo "== $(now) restore Otto's config and every routed profile"
  cp -p "$bak/otto.yaml" "$cfg" && printf '%s\totto config.yaml restored from backup\n' "$(now)" >> "$changes"
  COCKPIT_PYTHON=$py "$B/plugin/profile-display.sh" --remove 2>&1 | grep -E "Unset|rror" | sed "s|$H/||"
  blocks "restored"
  mode "after restore"
  all_equal=1
  for p in $profiles; do
    if cmp -s "$bak/$p.yaml" "$H/profiles/$p/config.yaml"; then echo "  $p: byte-identical to its backup"
    elif python3 -c 'import yaml,sys; sys.exit(0 if yaml.safe_load(open(sys.argv[1]))==yaml.safe_load(open(sys.argv[2])) else 1)' "$bak/$p.yaml" "$H/profiles/$p/config.yaml"; then echo "  $p: equal as YAML (formatting differs)"
    else echo "  $p: DIFFERS from its backup"; all_equal=0; fi
  done
  echo "== restore main's deployed plugin ($(git -C "$M" rev-parse --short HEAD), clean: $(git -C "$M" status --short | wc -l) changes)"
  "$M/plugin/install.sh" 2>&1 | grep -E "installed" || true
  hermes config unset display.platforms.cockpit 2>&1 | grep -v 'Command helper' || true
  restart "$M" "restore deployed main plugin $(git -C "$M" rev-parse --short HEAD) after the T-222 live proof" || echo "RESTORE RESTART FAILED"
  ready && echo "plugin answering again"
  echo "INSTALLED_FROM $(cat ~/.hermes/plugins/cockpit/INSTALLED_FROM)"
  echo "ntfy after:  $(ntfy)"
  echo "== access-check.sh (main's)"
  "$M/plugin/proof/access-check.sh" 2>&1 | sed 's/^/  /'
  rm -f "$key"; [ -e "$key" ] || echo "key file deleted"
  if [ $all_equal = 1 ]; then rm -rf "$bak"; printf '%s\tprofile backups deleted (all restored configs equal)\n' "$(now)" >> "$changes"; echo "backups deleted"
  else echo "BACKUPS KEPT at $bak"; fi
}
trap restore EXIT
echo "== $(now) before: INSTALLED_FROM $(cat ~/.hermes/plugins/cockpit/INSTALLED_FROM)"
echo "ntfy before: $(ntfy)"
for p in $profiles; do cp -p "$H/profiles/$p/config.yaml" "$bak/$p.yaml" || exit 1; done
printf '%s\t8 routed profile configs backed up to %s; otto approvals.mode manual for the T-222 live proof\n' "$(now)" "$bak" >> "$changes"
blocks "before"
mode "before"
python3 - "$cfg" <<'PY' || exit 1
import sys
p = sys.argv[1]; s = open(p).read()
assert s.count("\napprovals:\n") == 1 and "\n  mode:" not in s.split("\napprovals:\n", 1)[1].split("\n\n", 1)[0]
open(p, "w").write(s.replace("\napprovals:\n", "\napprovals:\n  mode: manual\n", 1))
PY
echo "== $(now) Otto's approvals manual"
mode "manual window"
echo "== install branch plugin ($(git -C "$B" rev-parse --short HEAD))"
"$B/plugin/install.sh" 2>&1 | grep -E "installed|cockpit.tool_progress" | sed "s|$H/||"
blocks "with the branch plugin installed"
restart "$B" "branch plugin t-222 $(git -C "$B" rev-parse --short HEAD) for the live proof (Otto approvals manual for this window)" || { echo "gateway never idle; not run"; exit 1; }
ready || { echo "plugin did not answer after restart"; exit 1; }
echo "INSTALLED_FROM $(cat ~/.hermes/plugins/cockpit/INSTALLED_FROM)"
echo "== approval proof"
RAW_OUT=$S/t222-c3b-approval.sse "$B/plugin/proof/approve-run.sh" "$key" otto
proof=$?
echo "approve-run.sh exit $proof"
echo "== one tool-using turn"
RAW_OUT=$S/t222-c3b-tool.sse "$B/plugin/proof/ask-bot.sh" "$key" otto "Use your terminal tool to run exactly this one command: date -u — then reply with its output on one line." | cut -c1-170
python3 - $S/t222-c3b-approval.sse $S/t222-c3b-tool.sse <<'PY'
import json, sys
for f in sys.argv[1:]:
    ev = [json.loads(l[6:]) for l in open(f) if l.startswith("data: ")]
    tools = [e for e in ev if e["type"] == "tool.started"]
    progress = [e for e in ev if e["type"] in ("message.delta", "message.completed") and e["data"].get("text", "").lstrip().startswith(("💻", "🔧", "⚙", "⚡"))]
    print(f"{f.rsplit('/',1)[1]}: {len(tools)} tool.started, {len(progress)} tool-progress message events")
PY
restore
exit $proof
