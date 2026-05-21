/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import org.bouncycastle.jce.ECNamedCurveTable;

/**
 * EC P-256 PKCS#8 PEM key loader with generate-on-absent fallback. Pattern lifted from
 * {@code sample-ai-inference/AiInferenceApp} so the service runtime works out of the box without
 * a manual key-gen step ; production deployments pre-provision the PEM file and the
 * generate-on-absent path is never taken.
 *
 * <p><strong>Preimage statement.</strong> This loader produces a {@link KeyPair} that the
 * downstream {@code RocksDbProducerContext} uses to sign event preimages. The loader itself
 * does NOT sign or hash anything — it just decodes / generates key bytes.
 */
final class KeyMaterial {

    private KeyMaterial() {}

    static KeyPair loadOrCreate(Path keyPath) throws Exception {
        if (Files.isRegularFile(keyPath)) {
            String pem = Files.readString(keyPath);
            int b = pem.indexOf("-----BEGIN PRIVATE KEY-----");
            int e = pem.indexOf("-----END PRIVATE KEY-----");
            if (b < 0 || e < 0) {
                throw new IllegalStateException(
                        "PEM file at " + keyPath + " missing PRIVATE KEY framing");
            }
            String body =
                    pem.substring(b + "-----BEGIN PRIVATE KEY-----".length(), e)
                            .replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(body);
            PrivateKey priv =
                    KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
            PublicKey pub = derivePublicKey(priv);
            return new KeyPair(pub, priv);
        }
        // Generate-on-absent (demo-friendly default ; production pre-provisions).
        Files.createDirectories(keyPath.getParent());
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(pkcs8);
        Files.writeString(
                keyPath, "-----BEGIN PRIVATE KEY-----\n" + b64 + "\n-----END PRIVATE KEY-----\n");
        Path pubPath = keyPath.resolveSibling("producer-pubkey.pem");
        byte[] x509 = kp.getPublic().getEncoded();
        String pubB64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(x509);
        Files.writeString(
                pubPath, "-----BEGIN PUBLIC KEY-----\n" + pubB64 + "\n-----END PUBLIC KEY-----\n");
        return kp;
    }

    /**
     * Derive the EC public key from the loaded private key via BouncyCastle EC point math —
     * same approach as the sample. PKCS#8 PEMs commonly omit the public key, so we
     * reconstitute it from the private scalar : Q = d × G.
     */
    private static PublicKey derivePublicKey(PrivateKey priv) throws Exception {
        ECPrivateKey ecPriv = (ECPrivateKey) priv;
        ECParameterSpec params = ecPriv.getParams();
        BigInteger d = ecPriv.getS();
        org.bouncycastle.jce.spec.ECParameterSpec bcParams =
                ECNamedCurveTable.getParameterSpec("secp256r1");
        org.bouncycastle.math.ec.ECPoint q = bcParams.getG().multiply(d).normalize();
        ECPoint javaPoint =
                new ECPoint(
                        q.getAffineXCoord().toBigInteger(),
                        q.getAffineYCoord().toBigInteger());
        return KeyFactory.getInstance("EC")
                .generatePublic(new ECPublicKeySpec(javaPoint, params));
    }
}
