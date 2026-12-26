package jp.espresso3389.methings.body

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootstrapProofTest {
    private fun pair() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    @Test
    fun onlyTheHolderOfTheSigningKeyIsTheBootstrap() {
        val mine = pair()
        val nonce = ByteArray(32) { it.toByte() }
        fun answer(text: String, n: ByteArray) = Signature.getInstance("SHA256withECDSA").run {
            initSign(mine.private); update(text.toByteArray()); update(n); sign()
        }
        val good = answer("me.things body link v1\n", nonce)
        assertTrue(BootstrapProof.holds(mine.public, nonce, good))
        assertFalse("another key", BootstrapProof.holds(pair().public, nonce, good))
        assertFalse("an old answer", BootstrapProof.holds(mine.public, ByteArray(32), good))
        assertFalse("a signature made for something else", BootstrapProof.holds(mine.public, nonce, answer("", nonce)))
        assertFalse(BootstrapProof.holds(mine.public, nonce, ByteArray(0)))
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        assertFalse("the official app's kind of key", BootstrapProof.holds(rsa.public, nonce, good))
    }
}
