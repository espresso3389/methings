package jp.espresso3389.methings.move

import java.io.File
import jp.espresso3389.methings.util.AtomicFiles

/**
 * Which of two installed me.things apps acts as this device. The number grows each time that changes, so two
 * apps that both think they are awake can tell which one is right. Kept in one small file per app.
 */
internal data class Turn(val awake: Boolean, val number: Long, val token: String = "") {
    /** What the other app says. [NEW] is an app that has not decided yet. */
    sealed interface Other {
        data object Absent : Other
        /** Installed, but an earlier version or not able to start. */
        data object Silent : Other
        data class Says(val turn: Turn) : Other
    }

    companion object {
        val NEW = Turn(awake = false, number = 0)

        fun read(f: File): Turn? = f.takeIf { it.exists() }?.readText()?.trim()?.split(' ')?.let { p ->
            Turn(p[0] == "awake", p[1].toLong(), p.getOrElse(2) { "" })
        }

        fun write(f: File, t: Turn) {
            f.absoluteFile.parentFile!!.mkdirs()
            AtomicFiles.writeText(f, "${if (t.awake) "awake" else "asleep"} ${t.number} ${t.token}".trim())
        }

        /** True if this app may act as the device. [body] breaks the tie: a body is always the later arrival. */
        fun mayWake(mine: Turn?, other: Other, body: Boolean): Boolean {
            if (mine != null && !mine.awake) return false
            val his = when (other) {
                Other.Absent -> return true
                Other.Silent -> return mine != null || !body
                is Other.Says -> other.turn
            }
            if (mine != null) return !his.awake || his.number < mine.number || (his.number == mine.number && !body)
            return if (his == NEW) !body else false
        }

        fun next(mine: Turn?, other: Other): Turn =
            // An app that does not answer may be one ahead.
            Turn(true, maxOf(mine?.number ?: 0, (other as? Other.Says)?.turn?.number ?: 0) + if (other == Other.Silent) 2 else 1)
    }
}
