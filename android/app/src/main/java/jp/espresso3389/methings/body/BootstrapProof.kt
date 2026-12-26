package jp.espresso3389.methings.body

import java.security.PublicKey
import java.security.Signature

/** Decides whether an app holds the key this app was signed with. That makes it our bootstrap, whoever built it. */
internal object BootstrapProof {
    /** In front of the nonce, so that an answer cannot serve as any other signature. */
    private const val TEXT = "me.things body link v1\n"

    fun holds(key: PublicKey, nonce: ByteArray, proof: ByteArray): Boolean = runCatching {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(TEXT.toByteArray(Charsets.US_ASCII))
            update(nonce)
            verify(proof)
        }
    }.getOrDefault(false)
}
