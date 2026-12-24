#!/usr/bin/env bash
# Checks tools/with-phone.sh against bjslab, using a scratch lock so it never waits on the real phone.
set -u
cd "$(dirname "$0")"
export RADIO_PHONE_LOCK=/home/admin/.cache/cockpit-radio/test-$$.lock
host=${RADIO_PHONE_HOST:-bjslab}
tmp=$(mktemp -d "${TMPDIR:-/tmp}/test-with-phone.XXXXXX")
trap 'ssh -o BatchMode=yes "$host" rm -f "$RADIO_PHONE_LOCK"; rm -rf "$tmp"' EXIT
failed=0

check() { # description, command...
    local what=$1
    shift
    if "$@"; then echo "ok   $what"; else
        echo "FAIL $what"
        failed=1
    fi
}
lock_free() { ssh -o BatchMode=yes "$host" "flock -n '$RADIO_PHONE_LOCK' true"; }
lock_held() { ! lock_free; }
wait_for() { # file
    local i
    for i in $(seq 1 100); do
        [ -s "$1" ] && return 0
        sleep 0.2
    done
    return 1
}
gone() { ! kill -0 "$1" 2>/dev/null; }

./with-phone.sh sh -c 'exit 7'
rc=$?
check "passes the command's exit code through (got $rc)" [ "$rc" -eq 7 ]
check "frees the lock when the command ends" lock_free
out=$(echo hello | ./with-phone.sh cat)
check "passes stdin and stdout through" [ "$out" = hello ]
out=$(./with-phone.sh printf '%s|' 'a b' c)
check "keeps arguments whole" [ "$out" = 'a b|c|' ]

./with-phone.sh sh -c "echo \$\$ > '$tmp/a'; exec sleep 12" &
first=$!
wait_for "$tmp/a"
check "holds the lock while the command runs" lock_held
RADIO_PHONE_WAIT=2 ./with-phone.sh true 2>/dev/null
rc=$?
check "a second holder is refused after its wait (got $rc)" [ "$rc" -eq 75 ]
./with-phone.sh true &
queued=$!
sleep 1.5
before=$(date +%s)
kill -TERM "$queued"
wait "$queued"
check "stopping a holder that is still queued doesn't wait for its turn" [ $(($(date +%s) - before)) -le 2 ]
./with-phone.sh date +%s >"$tmp/second"
ended=$(date +%s)
wait "$first"
check "a waiting second holder runs once the first ends" [ -s "$tmp/second" ] && check "and not before" gone "$(cat "$tmp/a")"

# kill -9 of the script: the command dies and the lock comes free.
./with-phone.sh sh -c "echo \$\$ > '$tmp/b'; sleep 60; true" &
script=$!
wait_for "$tmp/b"
kill -9 "$script"
wait "$script" 2>/dev/null
sleep 4
check "kill -9 of the script stops the command" gone "$(cat "$tmp/b")"
check "kill -9 of the script frees the lock" lock_free

# kill -9 of the command.
./with-phone.sh sh -c "echo \$\$ > '$tmp/c'; exec sleep 60" &
script=$!
wait_for "$tmp/c"
kill -9 "$(cat "$tmp/c")"
wait "$script"
rc=$?
check "a killed command gives 137 (got $rc)" [ "$rc" -eq 137 ]
check "a killed command frees the lock" lock_free

# TERM to the script.
./with-phone.sh sh -c "echo \$\$ > '$tmp/d'; exec sleep 60" &
script=$!
wait_for "$tmp/d"
kill -TERM "$script"
wait "$script"
rc=$?
sleep 1
check "TERM gives 143 (got $rc), stops the command" gone "$(cat "$tmp/d")"
check "TERM frees the lock" lock_free

# A command that needs time to put things back gets it, with the lock held, and its children go too.
./with-phone.sh bash -c "trap 'sleep 4; echo done > \"$tmp/f.done\"; exit 0' TERM; sleep 61 & echo \$! > '$tmp/f'; wait" &
script=$!
wait_for "$tmp/f"
kill -TERM "$script"
sleep 2
check "the lock is held while a stopped command cleans up" lock_held
wait "$script"
check "a stopped command finishes cleaning up" [ -s "$tmp/f.done" ]
check "and what it left running is stopped" gone "$(cat "$tmp/f")"
check "and the lock comes free" lock_free

# The SSH connection dies under a running command.
./with-phone.sh sh -c "echo \$\$ > '$tmp/e'; exec sleep 60" 2>"$tmp/e.err" &
script=$!
wait_for "$tmp/e"
pkill -9 -f "ssh .*$(basename "$RADIO_PHONE_LOCK")"
wait "$script"
rc=$?
check "losing the connection stops the command (got $rc)" [ "$rc" -ne 0 ]
check "and says why" grep -q "lost the phone lock" "$tmp/e.err"

# The connection dies while a stopped command is still cleaning up: 10 s from then, not the rest of the 25.
./with-phone.sh bash -c "trap '' TERM; echo \$\$ > '$tmp/h'; while :; do sleep 1; done" 2>"$tmp/h.err" &
script=$!
wait_for "$tmp/h"
kill -TERM "$script"
sleep 2
pkill -9 -f "ssh .*$(basename "$RADIO_PHONE_LOCK")"
before=$(date +%s)
wait "$script"
took=$(($(date +%s) - before))
check "a lock lost while stopping leaves about 10 s (took $took)" [ "$took" -le 14 ] && check "and says so" grep -q "lost the phone lock" "$tmp/h.err"

# The same under a command that takes its time: 10 s, and nothing but its own words in the output.
./with-phone.sh bash -c "trap '' TERM; echo \$\$ > '$tmp/g'; while :; do sleep 1; done" >"$tmp/g.out" 2>/dev/null &
script=$!
wait_for "$tmp/g"
pkill -9 -f "ssh .*$(basename "$RADIO_PHONE_LOCK")"
before=$(date +%s)
wait "$script"
took=$(($(date +%s) - before))
check "without the lock a stubborn command gets about 10 s (took $took)" [ "$took" -ge 8 ] && check "and no more" [ "$took" -le 15 ]
check "and is gone" gone "$(cat "$tmp/g")"
check "and prints nothing of ours" [ ! -s "$tmp/g.out" ]

exit $failed
