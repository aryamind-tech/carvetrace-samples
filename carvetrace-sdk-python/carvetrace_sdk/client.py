# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
HTTP client for the CarveTrace service-mode ingestion endpoint.

Wraps the wire contract documented in
`carvetrace-samples/carvetrace-service-ingestion/.../IngestionController.java` :

  POST /ingest
    Content-Type: application/x-protobuf
    X-CarveTrace-Event-Type: ai.inference | human.oversight | ...
    X-CarveTrace-Schema-Hash: <64-char hex>
    X-CarveTrace-Idempotency-Token: <hex, non-empty>
    X-CarveTrace-Request-Id: <client-id>      (optional)
    body = raw proto bytes (the canonical preimage the engine signs)

The client supports two modes :

* `submit(...)` — synchronous POST. Returns the parsed `IngestionResponse`. Raises on
  network error or unexpected HTTP status.
* `submit_async(...)` — fire-and-forget via a small `ThreadPoolExecutor` so the caller's
  decision path is not blocked by the HTTP round-trip. Returns a `concurrent.futures.Future`
  that resolves to the `IngestionResponse`.

Preimage statement : the client passes `payload` bytes to `requests.post` without any
mutation — no parsing, no canonicalisation, no normalisation. The bytes ARE the preimage.
"""

from __future__ import annotations

import logging
from concurrent.futures import Future, ThreadPoolExecutor
from dataclasses import dataclass
from typing import Optional, Tuple, Union

import requests

LOG = logging.getLogger("carvetrace_sdk.client")


@dataclass(frozen=True)
class IngestionResponse:
    """Parsed `/ingest` response. `status` mirrors the JSON `status` field
    (`BUFFERED` | `BUFFER_FULL` | `INVALID_*` | `EMPTY_IDEMPOTENCY_TOKEN`)."""

    status: str
    http_code: int
    idempotency_token: Optional[str] = None
    message: Optional[str] = None

    @property
    def buffered(self) -> bool:
        return self.status == "BUFFERED"

    @property
    def buffer_full(self) -> bool:
        return self.status == "BUFFER_FULL"


class IngestionClient:
    """Thin REST client for a single `carvetrace-service-ingestion` instance.

    Thread-safe : the underlying `requests.Session` is reused across calls (HTTP keep-alive)
    and is documented as thread-safe under read-mostly use. The `ThreadPoolExecutor` used
    by `submit_async` is created lazily on first use.
    """

    def __init__(
        self,
        base_url: str,
        timeout_seconds: float = 10.0,
        session: Optional[requests.Session] = None,
        async_workers: int = 4,
        client_cert: Optional[Union[str, Tuple[str, str]]] = None,
        ca_bundle: Optional[Union[str, bool]] = None,
    ):
        """
        Args :
          base_url        : root URL of the carvetrace-service-ingestion deployment, e.g.
                            `'https://ingest.example.com:8443'` for prod (mTLS) or
                            `'http://localhost:8080'` for the local dev profile.
          timeout_seconds : per-request HTTP timeout.
          session         : optional caller-supplied requests.Session (testing hook).
          async_workers   : ThreadPoolExecutor size for submit_async.
          client_cert     : H1 mTLS — path to client cert+key (str for combined PEM, or
                            tuple `(cert_path, key_path)` for separate files). The SDK presents
                            this cert during the TLS handshake. Omit for non-mTLS deployments
                            (dev / behind a proxy that terminates TLS upstream).
          ca_bundle       : H1 mTLS — path to a CA bundle PEM the SDK uses to verify the
                            server's cert. `True` (default) uses the system bundle ; `False`
                            disables verification (NEVER do that in production).
        """
        if not base_url:
            raise ValueError("base_url is required (e.g. 'http://localhost:8080')")
        self._base_url = base_url.rstrip("/")
        self._timeout = timeout_seconds
        self._session = session or requests.Session()
        if client_cert is not None:
            self._session.cert = client_cert
        if ca_bundle is not None:
            self._session.verify = ca_bundle
        self._async_workers = async_workers
        self._executor: Optional[ThreadPoolExecutor] = None

    def submit(
        self,
        *,
        payload: bytes,
        event_type: str,
        schema_hash: bytes,
        idempotency_token: bytes,
        request_id: Optional[str] = None,
    ) -> IngestionResponse:
        """POST a single event synchronously. Returns parsed `IngestionResponse`.

        Args :
          payload          : raw proto bytes — what the engine signs. Pass through unchanged.
          event_type       : domain label (`ai.inference`, `human.oversight`, ...).
          schema_hash      : 32-byte SHA-256 of the proto descriptor — use the constants
                             from `carvetrace_sdk.schema_hashes`.
          idempotency_token: non-empty bytes — deterministic per source message so a
                             redelivery is dedup'd by the chain's idempotency index.
          request_id       : optional client-side correlation id ; echoed back in the
                             response.

        Raises :
          ValueError on schema_hash width or empty token (caught early before the HTTP
          round-trip).
          requests.RequestException on network / HTTP errors.
        """
        if len(schema_hash) != 32:
            raise ValueError(
                f"schema_hash must be 32 bytes (got {len(schema_hash)}) — "
                "use carvetrace_sdk.schema_hashes constants"
            )
        if len(idempotency_token) == 0:
            raise ValueError(
                "idempotency_token MUST be non-empty per ingestion-semantics.md ; "
                "every ingestion adapter is required to supply a deterministic-per-message "
                "token so the chain dedup gate absorbs redeliveries"
            )
        headers = {
            "Content-Type": "application/x-protobuf",
            "X-CarveTrace-Event-Type": event_type,
            "X-CarveTrace-Schema-Hash": schema_hash.hex(),
            "X-CarveTrace-Idempotency-Token": idempotency_token.hex(),
        }
        if request_id is not None:
            headers["X-CarveTrace-Request-Id"] = request_id
        url = f"{self._base_url}/ingest"
        try:
            resp = self._session.post(
                url, data=payload, headers=headers, timeout=self._timeout
            )
        except requests.RequestException as e:
            LOG.warning("ingest POST failed at network layer : %s", e)
            raise
        try:
            body = resp.json()
        except ValueError:
            body = {"status": "UNKNOWN", "message": resp.text[:200]}
        return IngestionResponse(
            status=body.get("status", "UNKNOWN"),
            http_code=resp.status_code,
            idempotency_token=body.get("idempotencyToken"),
            message=body.get("message"),
        )

    def submit_async(
        self,
        *,
        payload: bytes,
        event_type: str,
        schema_hash: bytes,
        idempotency_token: bytes,
        request_id: Optional[str] = None,
    ) -> Future[IngestionResponse]:
        """Fire-and-forget POST off the caller's thread. Returns a `Future` so callers
        can optionally inspect the result later. The caller's decision-path latency is
        not blocked by the HTTP round-trip.

        If `submit` would raise on validation, the future resolves to that exception."""
        if self._executor is None:
            self._executor = ThreadPoolExecutor(
                max_workers=self._async_workers,
                thread_name_prefix="carvetrace-sdk-async",
            )
        return self._executor.submit(
            self.submit,
            payload=payload,
            event_type=event_type,
            schema_hash=schema_hash,
            idempotency_token=idempotency_token,
            request_id=request_id,
        )

    def close(self) -> None:
        """Release the underlying HTTP session and async executor."""
        if self._executor is not None:
            self._executor.shutdown(wait=True)
            self._executor = None
        self._session.close()

    def __enter__(self) -> "IngestionClient":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()
