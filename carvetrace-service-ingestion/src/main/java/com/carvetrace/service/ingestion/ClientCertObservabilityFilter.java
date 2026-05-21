/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package com.carvetrace.service.ingestion;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Logs the X.509 subject of the authenticated mTLS client (if any) on each
 * {@code /ingest} request — gives operators a per-request audit trail of
 * <em>which client pushed this event</em>.
 *
 * <p><strong>Preimage statement.</strong> The cert subject is OBSERVED only —
 * logged to stdout and exposed as a request attribute for downstream
 * controllers/metrics. It is NEVER mutated into the ingested proto, the
 * idempotency token, or any signed bytes. The cert subject signing into the
 * chain is a separate, operator-gated contract decision (not v0.4).
 *
 * <p>The filter is a no-op when the request did not present a client cert
 * (e.g. {@code /actuator/*} on the management port, or dev-mode plain HTTP).
 */
public final class ClientCertObservabilityFilter extends OncePerRequestFilter {

    private static final Logger LOG = Logger.getLogger(ClientCertObservabilityFilter.class.getName());

    /** Servlet request attribute name carrying the resolved subject DN for downstream use. */
    public static final String CLIENT_CERT_SUBJECT_ATTR = "carvetrace.client.cert.subject";

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        X509Certificate[] certs =
                (X509Certificate[]) request.getAttribute("jakarta.servlet.request.X509Certificate");
        if (certs != null && certs.length > 0) {
            String subjectDn = certs[0].getSubjectX500Principal().getName();
            request.setAttribute(CLIENT_CERT_SUBJECT_ATTR, subjectDn);
            // Log at FINE so production volumes don't spam INFO ; operators raise the level
            // when they need the audit trail.
            if (LOG.isLoggable(Level.FINE)) {
                LOG.fine(
                        "mtls.client_cert subject=" + subjectDn
                                + " path=" + request.getRequestURI());
            }
        }
        chain.doFilter(request, response);
    }
}
