package jp.espresso3389.methings.move

/** Some stores keep absolute paths, which contain the name of the app they were written by. */
internal object PathFix {
    /** Also matches `\/`, which is how JSON written on Android spells a slash. */
    fun rewrite(text: String, from: String, to: String): String =
        Regex("""(\\?/data\\?/(?:user\\?/\d+|data)\\?/)${Regex.escape(from)}(?=\\?/)""").replace(text) { it.groupValues[1] + to }
}
