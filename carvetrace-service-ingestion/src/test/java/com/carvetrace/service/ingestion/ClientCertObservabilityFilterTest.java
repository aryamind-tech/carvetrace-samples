/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Pins the {@link ClientCertObservabilityFilter} contract :
 *
 * <ul>
 *   <li>When the request carries a Servlet X.509 cert attribute (the standard mechanism
 *       Tomcat populates after a successful mTLS handshake), the filter extracts the
 *       subject DN and sets the {@code CLIENT_CERT_SUBJECT_ATTR} request attribute for
 *       downstream consumers.
 *   <li>When the request does NOT carry a cert (management port, dev plain HTTP), the
 *       filter is a transparent no-op.
 *   <li>The filter always invokes the chain — never short-circuits the request.
 * </ul>
 */
class ClientCertObservabilityFilterTest {

    @Test
    void filter_extracts_subject_when_cert_present() throws ServletException, IOException {
        ClientCertObservabilityFilter filter = new ClientCertObservabilityFilter();
        X509Certificate cert = makeSelfSignedCert("CN=test-client-1,O=Aryamind");

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/ingest");
        req.setAttribute(
                "jakarta.servlet.request.X509Certificate", new X509Certificate[] {cert});
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ProbeChain chain = new ProbeChain();

        filter.doFilter(req, resp, chain);

        assertEquals(true, chain.invoked, "filter must always invoke the chain");
        Object subject = req.getAttribute(ClientCertObservabilityFilter.CLIENT_CERT_SUBJECT_ATTR);
        assertEquals("CN=test-client-1,O=Aryamind", subject);
    }

    @Test
    void filter_is_noop_when_no_cert_present() throws ServletException, IOException {
        ClientCertObservabilityFilter filter = new ClientCertObservabilityFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/actuator/health");
        // No X509Certificate attribute set — simulates plain HTTP or management port.
        MockHttpServletResponse resp = new MockHttpServletResponse();
        ProbeChain chain = new ProbeChain();

        filter.doFilter(req, resp, chain);

        assertEquals(true, chain.invoked, "filter must invoke the chain even without a cert");
        assertNull(req.getAttribute(ClientCertObservabilityFilter.CLIENT_CERT_SUBJECT_ATTR));
    }

    /** Quick self-signed EC P-256 cert. Test-only ; never used as a trusted cert. */
    private static X509Certificate makeSelfSignedCert(String subjectDn) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            X500Principal subject = new X500Principal(subjectDn);
            long now = System.currentTimeMillis();
            X509v3CertificateBuilder builder =
                    new JcaX509v3CertificateBuilder(
                            subject,
                            BigInteger.valueOf(now),
                            new Date(now - 60_000),
                            new Date(now + 3_600_000),
                            subject,
                            kp.getPublic());
            var signer = new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate());
            return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class ProbeChain implements FilterChain {
        boolean invoked = false;

        @Override
        public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) {
            invoked = true;
        }
    }
}
