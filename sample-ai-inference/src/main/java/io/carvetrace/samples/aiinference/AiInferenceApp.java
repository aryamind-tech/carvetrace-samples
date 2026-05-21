/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.aiinference;

import com.carvetrace.sdk.adapter.rocksdb.RocksDbProducerContext;
import com.carvetrace.sdk.chain.ProducerContext;
import com.carvetrace.sdk.pro.spring.outbox.OutboxEntry;
import com.carvetrace.sdk.pro.spring.outbox.OutboxRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * sample-ai-inference — v0.1.2 demo of CarveTrace patterns for EU AI Act Article 12 compliance.
 *
 * <p>Workflow :
 *
 * <ul>
 *   <li>POST /infer — AI inference via {@code AiModelService} ; result signed via
 *       {@code @CarveOutboxProducer} → outbox row → scheduler publishes via the
 *       {@link #carveOutboxProducerPublisher} bean.
 *   <li>POST /oversight — human reviewer's verdict on an inference ; same outbox path.
 * </ul>
 *
 * <p>v0.1.2 — when the configured signing key + carve-data dir exist, the outbox publisher
 * is a REAL EventProducer-backed publisher that signs + chains the event into the producer's
 * RocksDB. When they don't (e.g. in unit tests where the SDK runtime is excluded), the
 * publisher falls back to a logging stub so the rest of the app keeps working.
 */
@SpringBootApplication
public class AiInferenceApp {

    private static final Logger LOG = Logger.getLogger(AiInferenceApp.class.getName());
    private static final String DEFAULT_PRODUCER_ID = "ai-inference";
    private static final int DEFAULT_SHARD_ID = 0;

    public static void main(String[] args) {
        SpringApplication.run(AiInferenceApp.class, args);
    }

    /**
     * v0.1.2 — REAL outbox publisher : opens a RocksDbProducerContext over the configured
     * carvetrace.store.embedded-data-dir, loads the operator's PEM signing key from
     * carvetrace.signing.key-path, wraps with EventProducer, and publishes each outbox row
     * via {@code producer.write().payload(entry.getPayload()).eventType(entry.getEventType())
     * .send()}.
     *
     * <p>Activated only when {@code carvetrace.store.embedded-data-dir} is set ; otherwise
     * the {@link #stubOutboxPublisher} bean wins. This split keeps the unit tests (which
     * exclude the SDK runtime auto-config) green while production runs get the real chain
     * write.
     */
    @Bean
    @ConditionalOnProperty(name = "carvetrace.store.embedded-data-dir")
    public BiConsumer<OutboxEntry, OutboxRepository> carveOutboxProducerPublisher(
            @Value("${carvetrace.store.embedded-data-dir}") Path dataDir,
            @Value("${carvetrace.signing.key-path}") Path keyPath) {
        try {
            KeyPair kp = loadOrCreateKeyPair(keyPath);
            // RocksDbProducerContext is single-writer per (producerId, shardId). We hold one
            // for the lifetime of the bean ; spring closes it on context shutdown via
            // AutoCloseable detection.
            ProducerContext ctx = new RocksDbProducerContext(
                    DEFAULT_PRODUCER_ID, DEFAULT_SHARD_ID, dataDir, kp);
            LOG.info("[ai-inference outbox] real ProducerContext-backed publisher wired"
                    + " (dataDir=" + dataDir + ")");
            return (entry, repo) -> {
                try {
                    // Direct ProducerContext.writeEvent — bypasses sdk-pro EventProducer's
                    // CausalContext path so we don't need preview-features-enabled JVM.
                    String eventType = entry.getEventType() == null ? "" : entry.getEventType();
                    ctx.writeEvent(
                            entry.getPayload(),
                            eventType,
                            new byte[32],
                            List.of(),
                            null);
                } catch (Exception e) {
                    LOG.log(Level.WARNING,
                            "[ai-inference outbox] chain write failed for entry "
                                    + entry.getId() + ": " + e.getMessage());
                    throw new RuntimeException(e);
                }
            };
        } catch (Exception e) {
            LOG.log(Level.WARNING,
                    "[ai-inference outbox] failed to wire EventProducer publisher; falling back"
                            + " to stub: " + e.getMessage());
            return stubPublisher();
        }
    }

    /**
     * Test / demo fallback : logging stub. Used when carvetrace.store.embedded-data-dir is
     * not set or when the real publisher's bean construction fails.
     */
    @Bean
    @ConditionalOnMissingBean
    public BiConsumer<OutboxEntry, OutboxRepository> stubOutboxPublisher() {
        LOG.info("[ai-inference outbox] stub publisher wired (no chain write)");
        return stubPublisher();
    }

    private static BiConsumer<OutboxEntry, OutboxRepository> stubPublisher() {
        return (entry, repo) -> System.out.println(
                "[ai-inference outbox stub] entry=" + entry.getId()
                        + " producer=" + entry.getProducerId()
                        + " type=" + entry.getEventType()
                        + " bytes=" + (entry.getPayload() == null ? 0 : entry.getPayload().length));
    }

    /**
     * Load an EC P-256 PKCS#8 PEM key from disk, or generate + persist one if the file is
     * absent (demo convenience). Production keys are typically pre-provisioned ; the
     * generate-on-absent path keeps demo.sh working without manual key creation.
     */
    private static KeyPair loadOrCreateKeyPair(Path keyPath) throws Exception {
        if (Files.isRegularFile(keyPath)) {
            String pem = Files.readString(keyPath);
            int b = pem.indexOf("-----BEGIN PRIVATE KEY-----");
            int e = pem.indexOf("-----END PRIVATE KEY-----");
            String body = pem.substring(b + "-----BEGIN PRIVATE KEY-----".length(), e)
                    .replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(body);
            java.security.PrivateKey priv = KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(der));
            // Reconstruct public key from private key parameters via BouncyCastle.
            java.security.PublicKey pub = derivePublicKey(priv);
            return new KeyPair(pub, priv);
        }
        // Generate on the fly + persist.
        Files.createDirectories(keyPath.getParent());
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(pkcs8);
        Files.writeString(keyPath,
                "-----BEGIN PRIVATE KEY-----\n" + b64 + "\n-----END PRIVATE KEY-----\n");
        // Also write the public key as a sibling file for the verifier auto-discovery.
        Path pubPath = keyPath.resolveSibling("producer-pubkey.pem");
        byte[] x509 = kp.getPublic().getEncoded();
        String pubB64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(x509);
        Files.writeString(pubPath,
                "-----BEGIN PUBLIC KEY-----\n" + pubB64 + "\n-----END PUBLIC KEY-----\n");
        return kp;
    }

    private static java.security.PublicKey derivePublicKey(java.security.PrivateKey priv) {
        java.security.interfaces.ECPrivateKey ecPriv = (java.security.interfaces.ECPrivateKey) priv;
        java.security.spec.ECParameterSpec params = ecPriv.getParams();
        java.math.BigInteger d = ecPriv.getS();
        org.bouncycastle.jce.spec.ECParameterSpec bcParams =
                org.bouncycastle.jce.ECNamedCurveTable.getParameterSpec("secp256r1");
        org.bouncycastle.math.ec.ECPoint q = bcParams.getG().multiply(d).normalize();
        java.security.spec.ECPoint javaPoint = new java.security.spec.ECPoint(
                q.getAffineXCoord().toBigInteger(), q.getAffineYCoord().toBigInteger());
        try {
            return KeyFactory.getInstance("EC")
                    .generatePublic(new java.security.spec.ECPublicKeySpec(javaPoint, params));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
