package org.methings.bootstrap;

import android.security.keystore.*;
import com.android.apksig.ApkSigner;
import java.io.File;
import java.math.BigInteger;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;
import javax.security.auth.x500.X500Principal;

/** This device's own body-signing key. It never leaves the Android Keystore. */
final class Keys {
    private static final String ALIAS = "body";

    static synchronized KeyStore.PrivateKeyEntry entry() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(ALIAS)) {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
            g.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new java.security.spec.ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(new X500Principal("CN=me.things self body"))
                .setCertificateSerialNumber(BigInteger.ONE)
                .setCertificateNotAfter(new Date(System.currentTimeMillis() + 30L * 365 * 86400000))
                .build());
            g.generateKeyPair();
        }
        return new KeyStore.PrivateKeyEntry((PrivateKey) ks.getKey(ALIAS, null),
            new java.security.cert.Certificate[] { ks.getCertificate(ALIAS) });
    }

    /**
     * Shows the body that this app holds the key the body was signed with. That makes this its bootstrap,
     * whoever built it. The fixed text in front keeps the answer from being used as any other signature.
     */
    static byte[] prove(byte[] nonce) throws Exception {
        if (nonce == null || nonce.length != 32) throw new IllegalArgumentException("nonce");
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(entry().getPrivateKey());
        s.update("me.things body link v1\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        s.update(nonce);
        return s.sign();
    }

    static byte[] certSha256() throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(entry().getCertificate().getEncoded());
    }

    static void sign(File in, File out) throws Exception {
        KeyStore.PrivateKeyEntry e = entry();
        ApkSigner.SignerConfig c = new ApkSigner.SignerConfig.Builder("body", e.getPrivateKey(),
            Collections.singletonList((X509Certificate) e.getCertificate())).build();
        new ApkSigner.Builder(Collections.singletonList(c)).setInputApk(in).setOutputApk(out).setMinSdkVersion(31)
            .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true).setV4SigningEnabled(false)
            .build().sign();
    }
}
