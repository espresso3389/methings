package jp.espresso3389.methings.body

import android.os.Bundle

/** What became of a build that was handed to the bootstrap. */
data class BuildAnswer(val id: String, val sessionId: String, val version: String, val result: String, val detail: String) {
    /** The message for the agent. The user sees it in the chat too. */
    fun message(japanese: Boolean): String {
        fun say(en: String, ja: String) = if (japanese) ja else en
        val what = when (result) {
            "installed" -> if (detail == "auto") say(
                "It was installed without asking, as the user set it up, and is running now. Tell the user briefly what changed and go on with what is left, if anything.",
                "設定どおり確認なしで入り、この版が動いています。何が変わったかを短く報告し、残っている作業があれば続けてください。",
            ) else say(
                "The user agreed. This version is installed and running now. Tell the user briefly and go on with what is left, if anything.",
                "ユーザーが許可し、この版が入って動いています。短く報告し、残っている作業があれば続けてください。",
            )
            "declined" -> if (detail.isEmpty()) say(
                "The user declined it without a reason. The version before it is still running. Do not hand over another build before you have asked what to change.",
                "ユーザーは理由を書かずに断りました。前の版が動き続けています。何を直すかを聞くまで、次の版は渡さないでください。",
            ) else say(
                "The user declined it. The version before it is still running. The user's reason: $detail",
                "ユーザーが断りました。前の版が動き続けています。ユーザーが書いた理由：$detail",
            )
            "cancelled" -> say(
                "The user stopped it in Android's confirmation. The version before it is still running. Ask before you hand it over again.",
                "ユーザーがAndroidの確認画面で取り消しました。前の版が動き続けています。もう一度渡す前に、ユーザーに確かめてください。",
            )
            "broken" -> say(
                "It was installed but did not start, so the version before it was put back. Find the cause before you hand over another build.",
                "入りましたが起動しなかったため、前の版に戻りました。次の版を渡す前に、原因を調べてください。",
            ) + if (detail.isEmpty()) say(
                " It could not report an error.",
                "エラーの内容は届いていません。",
            ) else say("\nIts error:\n", "\nエラーの内容：\n") + "```\n" + detail.replace("```", "") + "\n```"
            else -> say(
                "It could not be installed. The version before it is still running. Cause: $detail",
                "入れられませんでした。前の版が動き続けています。原因：$detail",
            )
        }
        return say("[Your build $version]", "[渡した版 $version の結果]") + "\n" + what
    }

    companion object {
        fun of(b: Bundle?): BuildAnswer? {
            fun text(key: String) = b?.getString(key).orEmpty()
            return if (text("id").isEmpty()) null else BuildAnswer(text("id"), text("tag"), text("version"), text("result"), text("detail"))
        }
    }
}
