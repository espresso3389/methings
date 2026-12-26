package jp.espresso3389.methings.move

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor

/** Answers the other me.things on this phone, and hands it the data after the user approved that. */
class MoveProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val c = context!!
        val who = callingPackage
        if (who != Move.other(c)) throw SecurityException("Not for $who")
        return when (method) {
            "turn" -> Move.turn(c).let { t -> Bundle().apply { putBoolean("awake", t.awake); putLong("number", t.number) } }
            "commit" -> Move.commit(c, who, arg, extras?.getString("sha"))
            else -> throw IllegalArgumentException(method)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read only")
        return ParcelFileDescriptor.open(
            Move.openOffered(context!!, callingPackage, uri.getQueryParameter("token"), uri.pathSegments),
            ParcelFileDescriptor.MODE_READ_ONLY,
        )
    }

    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<String>?) = 0
}
