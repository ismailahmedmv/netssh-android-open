package com.picad.netssh

/** Why a terminal isn't connected, in words for the user. The same words as on the iPhone. */
data class SessionEnd(val kind: Kind, val message: String) {
    /** FAILED: it never connected. LOST: the connection broke. ENDED: the shell ended on its own, for example with "exit". */
    enum class Kind(val title: String, val again: String) { FAILED("Couldn't connect", "Try again"), LOST("Connection lost", "Reconnect"), ENDED("Session ended", "Reconnect") }

    companion object {
        fun failed(e: Throwable) = SessionEnd(Kind.FAILED, friendlySshError(e))
        /** After a session that was connected for [ms]. [e]: what broke it; null when the shell ended on its own. [silent]: the app gave up on a server that didn't answer. */
        fun after(ms: Long, e: Throwable?, silent: Boolean = false): SessionEnd {
            val time = duration(ms)
            if (e == null && !silent) return SessionEnd(Kind.ENDED, "You were connected for $time.")
            val quiet = silent || generateSequence(e) { it.cause }.take(10).any { it.message?.contains("keep-alive", true) == true }
            return SessionEnd(Kind.LOST, if (quiet) "The server stopped answering after $time." else "The connection was closed after $time.")
        }
        /** "less than a minute", "14 minutes", "2 hours" */
        fun duration(ms: Long): String {
            val minutes = ms / 60_000
            if (minutes < 1) return "less than a minute"
            val (n, unit) = if (minutes < 60) minutes to "minute" else if (minutes < 48 * 60) minutes / 60 to "hour" else minutes / 60 / 24 to "day"
            return "$n $unit${if (n == 1L) "" else "s"}"
        }
    }
}
