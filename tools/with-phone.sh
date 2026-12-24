#!/usr/bin/env bash
# Run a command on the Mac while holding the Radio phone lock on bjslab.
#
#   tools/with-phone.sh <command> [args...]
#
# Exits with the command's exit code. The lock goes away when the command ends and when this script
# dies, kill -9 included: the command is stopped too. Exits 75 if the lock isn't free after 30 minutes.
# A command being stopped gets TERM and 25 seconds to put the phone back before kill -9. The lock is held until then.
# If the connection to bjslab is lost, so is the lock. The command then gets 10 seconds, the only time anything may
# drive the phone without the lock: a phone left changed is worse for whoever has it next.
# The command sees RADIO_PHONE_LOCK_HELD=1.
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

holder= watcher= cmd= status=
stop_by=0

descendants() { # pid
    local child
    for child in $(pgrep -P "$1" 2>/dev/null); do
        echo "$child"
        descendants "$child"
    done
}

# TERM these processes, then kill -9 whatever is left at stop_by.
stop_pids() { # pid...
    local pid alive
    kill -TERM "$@" 2>/dev/null
    while [ "$SECONDS" -lt "$stop_by" ]; do
        alive=
        for pid in "$@"; do kill -0 "$pid" 2>/dev/null && alive=1; done
        [ -z "$alive" ] && return
        if ! kill -0 "$holder" 2>/dev/null && [ "$stop_by" -gt $((SECONDS + 10)) ]; then
            echo "with-phone: lost the phone lock on $host while stopping" >&2
            stop_by=$((SECONDS + 10))
        fi
        # Keeps the lock. Not the builtin: bash 3.2 would print the unsent dots later, once the connection is gone.
        { /bin/echo . >&3; } 2>/dev/null
        sleep 0.2 3>&-
    done
    for pid in "$@"; do kill -KILL $(descendants "$pid") "$pid" 2>/dev/null; done
}

# The command goes first and alone: it may still need its children to put the phone back. Then what it left behind.
stop_command() {
    local rest
    stop_by=$((SECONDS + 25)) # one limit for all of it
    rest=$(descendants "$cmd")
    stop_pids "$cmd"
    # shellcheck disable=SC2086 # one pid per word
    if [ -n "$rest" ]; then
        if [ "$stop_by" -lt $((SECONDS + 2)) ]; then stop_by=$((SECONDS + 2)); fi
        stop_pids $rest
    fi
}

cleanup() {
    trap '' HUP INT TERM # a second Ctrl-C must not cut this short
    if [ -n "$watcher" ]; then
        if [ -n "$cmd" ] && kill -0 "$cmd" 2>/dev/null; then
            : >"$tmp/stop" # the watcher holds the lock, so it does the stopping
        elif [ ! -e "$tmp/stopping" ]; then
            kill "$watcher" 2>/dev/null
        fi
        wait "$watcher" 2>/dev/null
    fi
    if [ -n "$cmd" ] && kill -0 "$cmd" 2>/dev/null; then stop_command; fi
    exec 3>&- 4<&-
    # Still queued for the lock: nothing to hand back, so don't wait for our turn.
    if [ -n "$holder" ] && [ "$status" != locked ]; then kill "$holder" 2>/dev/null; fi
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

# Ctrl-C and a closed terminal reach every process here. This one ignores them: it holds the lock while we clean up.
(
    trap - EXIT TERM
    trap '' HUP INT
    exec ssh -o BatchMode=yes -o ControlPath=none -o ServerAliveInterval=10 -o ServerAliveCountMax=3 \
        "$host" "$remote" <"$tmp/to" >"$tmp/from"
) &
holder=$!

# Each open meets the matching one in the ssh job, so these don't hang even if ssh fails at once.
exec 3>"$tmp/to"
exec 4<"$tmp/from"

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
RADIO_PHONE_LOCK_HELD=1 "$@" <&0 3>&- 4<&- &
cmd=$!

script=$$
(
    trap - EXIT
    trap 'exit 0' TERM
    trap '' HUP INT PIPE
    stop_all() {
        : 2>/dev/null >"$tmp/stopping"
        trap '' TERM
        stop_command
        exit 0
    }
    while kill -0 "$cmd" 2>/dev/null; do
        # Asked to, or the script was killed: stop the command before the lock is released.
        if [ -e "$tmp/stop" ] || ! kill -0 "$script" 2>/dev/null; then stop_all; fi
        if ! kill -0 "$holder" 2>/dev/null || ! { /bin/echo . >&3; } 2>/dev/null; then
            echo "with-phone: lost the phone lock on $host; stopping the command" >&2
            stop_all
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
