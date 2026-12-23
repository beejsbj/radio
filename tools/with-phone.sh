#!/usr/bin/env bash
# Run a command on the Mac while holding the Radio phone lock on bjslab.
#
#   tools/with-phone.sh <command> [args...]
#
# Exits with the command's exit code. The lock goes away when the command ends and when this script
# dies, kill -9 included: the command is then killed too, so nothing drives the phone without the lock.
# Exits 75 if the lock isn't free after 30 minutes. Losing the connection to bjslab kills the command.
#
# How: the lock is held by a remote shell that reads a heartbeat from us over SSH. A small local
# watcher writes it, and it is the only local process holding that pipe.
#
# RADIO_PHONE_HOST, RADIO_PHONE_LOCK and RADIO_PHONE_WAIT override the defaults (for the test).

set -u

host=${RADIO_PHONE_HOST:-bjslab}
lock=${RADIO_PHONE_LOCK:-/home/admin/.cache/cockpit-radio/phone.lock}
wait_s=${RADIO_PHONE_WAIT:-1800}

if [ $# -eq 0 ]; then
    echo "usage: $0 <command> [args...]" >&2
    exit 64
fi

tmp=$(mktemp -d "${TMPDIR:-/tmp}/with-phone.XXXXXX") || exit 70
mkfifo "$tmp/to" "$tmp/from" || exit 70

holder= watcher= cmd=

kill_tree() { # pid signal
    local child
    for child in $(pgrep -P "$1" 2>/dev/null); do kill_tree "$child" "$2"; done
    kill -"$2" "$1" 2>/dev/null
}

stop_command() {
    kill_tree "$cmd" TERM
    sleep 1 3>&-
    kill_tree "$cmd" KILL
}

cleanup() {
    if [ -n "$cmd" ] && kill -0 "$cmd" 2>/dev/null; then stop_command; fi
    if [ -n "$watcher" ]; then
        kill "$watcher" 2>/dev/null
        wait "$watcher" 2>/dev/null
    fi
    exec 3>&- 4<&-
    # The remote shell sees end of input and lets go; wait so the lock is free when we return.
    if [ -n "$holder" ]; then wait "$holder" 2>/dev/null; fi
    rm -rf "$tmp"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

# The remote side: take the lock, say so, then hold it while heartbeats keep coming.
remote="mkdir -p '$(dirname "$lock")' && exec flock -E 75 -o -w $wait_s '$lock' bash -c 'echo locked; while read -r -t 60 _; do :; done'"

ssh -o BatchMode=yes -o ControlPath=none -o ServerAliveInterval=10 -o ServerAliveCountMax=3 \
    "$host" "$remote" <"$tmp/to" >"$tmp/from" &
holder=$!

# Each open meets the matching one in the ssh job, so these don't hang even if ssh fails at once.
exec 3>"$tmp/to"
exec 4<"$tmp/from"

status=
read -r status <&4
if [ "$status" != locked ]; then
    exec 3>&-
    wait "$holder"
    rc=$?
    holder=
    echo "with-phone: could not take the phone lock on $host (exit $rc; 75 means it stayed busy)" >&2
    if [ "$rc" -eq 0 ]; then rc=70; fi
    exit "$rc"
fi

# The command gets our stdin and none of the lock's pipes.
"$@" <&0 3>&- 4<&- &
cmd=$!

script=$$
(
    trap - EXIT
    trap 'exit 0' TERM
    trap '' HUP INT PIPE
    while kill -0 "$cmd" 2>/dev/null; do
        if ! kill -0 "$script" 2>/dev/null; then
            # The script was killed: stop the command before the lock is released.
            stop_command
            exit 0
        fi
        if ! kill -0 "$holder" 2>/dev/null || ! echo . >&3 2>/dev/null; then
            echo "with-phone: lost the phone lock on $host; stopping the command" >&2
            stop_command
            exit 0
        fi
        sleep 1 3>&-
    done
) 4<&- &
watcher=$!
exec 3>&-

wait "$cmd"
rc=$?
cmd=
exit "$rc"
