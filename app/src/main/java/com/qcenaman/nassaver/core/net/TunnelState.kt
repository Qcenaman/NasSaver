package com.qcenaman.nassaver.core.net

/** What the Funnel helper last reported on its output: lines "MTS LOGIN|URL|ERROR <text>". */
data class TunnelState(val status: String = "off", val url: String = "", val login: String = "", val error: String = "") {
    /** The state after one more line from the helper. */
    fun after(line: String): TunnelState {
        val t = line.trim()
        if (!t.startsWith("MTS ")) return this
        val kind = t.substringAfter("MTS ").substringBefore(' ')
        val v = t.substringAfter("MTS $kind", "").trim()
        return when (kind) {
            "LOGIN" -> copy(status = "needs Tailscale sign-in", login = v, error = "")
            "URL" -> copy(status = "up", url = v.trimEnd('/'), login = "", error = "")
            "ERROR" -> copy(status = "error", error = v)
            else -> this
        }
    }

    /** One line for the status page. */
    fun describe(): String = when {
        url.isNotEmpty() && status == "up" -> "$url  (share links only)"
        login.isNotEmpty() -> "waiting for the one-time Tailscale sign-in: open $login"
        error.isNotEmpty() -> "$status: $error"
        else -> status
    }

    companion object {
        /** Wait before the next restart: doubles from 2 s to 5 min, back to 2 s after a run of 2 min or more. */
        fun nextBackoff(prev: Long, ranMs: Long): Long = if (ranMs >= 120_000L) 2_000L else (prev * 2).coerceIn(2_000L, 300_000L)
    }
}
