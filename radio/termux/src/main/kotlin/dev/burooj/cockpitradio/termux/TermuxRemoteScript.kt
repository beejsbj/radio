package dev.burooj.cockpitradio.termux

/**
 * Builds POSIX-safe shell wrappers for running commands in their own process group (with a pidfile
 * so cancellation truly kills the remote process tree without polluting stdout/stderr), plus the
 * `RUN_COMMAND` scripts used to start `sshd` and install the app's public key.
 */
object TermuxRemoteScript {
    private val VALID_ENV_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun isValidEnvName(name: String): Boolean = VALID_ENV_NAME.matches(name)

    fun hasNul(value: String): Boolean = value.indexOf('\u0000') >= 0

    fun singleQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    fun pidFilePath(processToken: String): String = "/tmp/radio-termux-$processToken.pid"

    /**
     * Termux does not have a writable `/tmp`; prefer `$TMPDIR`, falling back to `$HOME/.cache`, then `/tmp`.
     */
    fun pidFileExpr(processToken: String): String {
        val safeName = "radio-termux-$processToken.pid"
        return "\"\${TMPDIR:-\${HOME:-/tmp}}/$safeName\""
    }

    /**
     * Builds the remote command executed via SSH `exec`.
     * Records the session leader PID (also PGID when `setsid` is present) in a pidfile without
     * emitting anything to stdout or stderr.
     */
    fun buildExecCommand(
        request: TermuxExecRequest,
        processToken: String,
        useSetsid: Boolean = true,
    ): String {
        val inner =
            buildString {
                val pidExpr = pidFileExpr(processToken)
                append("pidfile=")
                append(pidExpr)
                append("; ")
                append("printf '%s\\n' \"\$\$\" > \"\$pidfile\" 2>/dev/null || true; ")
                append("trap 'rm -f \"\$pidfile\" 2>/dev/null || true' EXIT; ")
                if (!request.workdir.isNullOrBlank()) {
                    append("cd -- ")
                    append(singleQuote(request.workdir))
                    append(" || exit $?; ")
                }
                for ((name, value) in request.envs) {
                    require(isValidEnvName(name)) { "Invalid environment variable name: $name" }
                    require(!hasNul(value)) { "Environment variable value contains NUL: $name" }
                    append("export ")
                    append(name)
                    append('=')
                    append(singleQuote(value))
                    append("; ")
                }
                append("eval ")
                append(singleQuote(request.command))
            }
        val quotedInner = singleQuote(inner)
        return if (useSetsid) {
            // If setsid is present on the host, put the child shell in its own session/process group so
            // killing -$pgid stops the command AND every descendant it spawned.
            "if command -v setsid >/dev/null 2>&1; then exec setsid sh -c $quotedInner; else exec sh -c $quotedInner; fi"
        } else {
            "exec sh -c $quotedInner"
        }
    }

    /**
     * Builds a short command run over a separate exec channel to terminate the process group recorded
     * in the pidfile for [processToken]. Sends TERM first, waits briefly, then KILL if still alive.
     * Gives a command that only just started up to a second to write its pidfile.
     */
    fun buildKillCommand(processToken: String): String {
        val pidExpr = pidFileExpr(processToken)
        return """
            pidfile=$pidExpr
            tries=0
            while [ ! -s "${'$'}pidfile" ] && [ "${'$'}tries" -lt 10 ]; do
              tries=${'$'}((tries + 1))
              sleep 0.1 2>/dev/null || break
            done
            if [ -f "${'$'}pidfile" ]; then
              pid=${'$'}(cat "${'$'}pidfile" 2>/dev/null)
              case "${'$'}pid" in
                ''|*[!0-9]*) ;;
                *)
                  if ! kill -TERM -- "-${'$'}pid" 2>/dev/null; then
                    command -v pkill >/dev/null 2>&1 && pkill -TERM -P "${'$'}pid" 2>/dev/null || true
                    kill -TERM "${'$'}pid" 2>/dev/null || true
                  fi
                  sleep 0.2 2>/dev/null || sleep 1 2>/dev/null || true
                  if kill -0 -- "-${'$'}pid" 2>/dev/null || kill -0 "${'$'}pid" 2>/dev/null; then
                    if ! kill -KILL -- "-${'$'}pid" 2>/dev/null; then
                      command -v pkill >/dev/null 2>&1 && pkill -KILL -P "${'$'}pid" 2>/dev/null || true
                      kill -KILL "${'$'}pid" 2>/dev/null || true
                    fi
                  fi
                  ;;
              esac
              rm -f "${'$'}pidfile" 2>/dev/null || true
            fi
            """.trimIndent()
    }

    /**
     * `RUN_COMMAND` script to start an `sshd` that only this phone can reach. Runs when nothing answers on [port].
     *
     * It doesn't look for a running `sshd` first: one bound to the Wi-Fi address keeps running after Wi-Fi drops, but
     * no longer accepts connections. If the loopback port is taken after all, the new one exits by itself.
     * Generates host keys if missing. Does not touch any existing `sshd_config`, `sshd` or boot scripts.
     */
    fun buildStartSshdScript(port: Int): String =
        """
        if command -v sshd >/dev/null 2>&1; then
          if [ ! -f "${'$'}PREFIX/etc/ssh/ssh_host_ed25519_key" ]; then
            ssh-keygen -A >/dev/null 2>&1 || true
          fi
          "${'$'}(command -v sshd)" -o ListenAddress=127.0.0.1:$port -o PasswordAuthentication=no -o KbdInteractiveAuthentication=no
        fi
        """.trimIndent()

    /**
     * `RUN_COMMAND` script to idempotently append the app's **public** key to `~/.ssh/authorized_keys`.
     * Never removes or replaces existing keys.
     */
    fun buildAddAuthorizedKeyScript(publicKeyOpenSsh: String): String {
        val trimmed = publicKeyOpenSsh.trim()
        require(trimmed.isNotEmpty() && !trimmed.contains('\n') && !trimmed.contains('\r')) {
            "Public key must be a single non-empty OpenSSH line"
        }
        val quoted = singleQuote(trimmed)
        return """
            mkdir -p "${'$'}HOME/.ssh" && chmod 700 "${'$'}HOME/.ssh"
            touch "${'$'}HOME/.ssh/authorized_keys" && chmod 600 "${'$'}HOME/.ssh/authorized_keys"
            key=$quoted
            if ! grep -Fqx -- "${'$'}key" "${'$'}HOME/.ssh/authorized_keys"; then
              if [ -s "${'$'}HOME/.ssh/authorized_keys" ] && [ -n "${'$'}(tail -c 1 "${'$'}HOME/.ssh/authorized_keys")" ]; then
                printf '\n' >> "${'$'}HOME/.ssh/authorized_keys"
              fi
              printf '%s\n' "${'$'}key" >> "${'$'}HOME/.ssh/authorized_keys"
            fi
            """.trimIndent()
    }
}
