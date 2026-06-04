# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
HTTP client for the CarveTrace service-mode ingestion endpoint.

Wraps the wire contract documented in
`carvetrace-samples/carvetrace-service-ingestion/.../IngestionController.java` :

  POST /ingest
    Content-Type: application/x-protobuf
    X-CarveTrace-Event-Type: ai.inference | ai.oversight | ...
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
from typing import Optional, Tuple, Type, Union

import requests
from google.protobuf.message import Message

LOG = logging.getLogger("carvetrace_sdk.client")


def _build_parser_registry() -> dict[bytes, Type[Message]]:
    """CARVETRACE.FORGEABILITY Phase N2 — schema_hash → Parser registry. Mirrors Java's
    server-side `SchemaPayloadValidator` (carvetrace-service-ingestion Phase C). The
    `IngestionClient.submit` layer uses this to refuse X-stamped-as-Y at the SDK boundary
    BEFORE the HTTP round-trip, so an SDK caller that bypasses the high-level
    `record_inference` / `record_oversight` helpers (which run D3 derive-and-assert) is
    still caught locally.

    Entries are restricted to the proto types this SDK's generated bindings produce. New
    chain-event types should be added here as the SDK gains support."""
    from carvetrace_sdk._generated import ai_event_pb2, lifecycle_event_pb2
    from carvetrace_sdk.schema_hashes import (
        AI_INFERENCE,
        EXTERNAL_TIME_ANCHOR,
        HUMAN_OVERSIGHT,
    )

    return {
        AI_INFERENCE: ai_event_pb2.AiInferenceEvent,
        HUMAN_OVERSIGHT: ai_event_pb2.HumanOversightEvent,
        EXTERNAL_TIME_ANCHOR: lifecycle_event_pb2.ExternalTimeAnchor,
    }


_SCHEMA_HASH_PARSERS: dict[bytes, Type[Message]] = _build_parser_registry()


class SchemaPayloadMismatchError(ValueError):
    """Raised when the IngestionClient detects that `payload` does not parse cleanly as
    the proto type implied by `schema_hash`, OR when the round-trip re-serialise differs
    byte-for-byte from the supplied payload. Mirrors Java's `SchemaPayloadValidator`
    `PARSE_FAILED` / `ROUND_TRIP_MISMATCH` outcomes from Phase C.

    CARVETRACE.FORGEABILITY Phase N2 (2026-06-04) — the SDK-side defense-in-depth twin
    of the server's network-boundary refusal. Pre-N2, a caller invoking
    `IngestionClient.submit` directly with an `AiInferenceEvent` payload but
    `schema_hash=HUMAN_OVERSIGHT` would be accepted by the SDK and sent on the wire
    (the server would catch it via Phase C, but not every caller hits the server, and
    the SDK should be honest at its own boundary)."""


class UnknownSchemaHashError(ValueError):
    """Raised when `schema_hash` is not in the SDK's parser registry and the caller did
    NOT opt-in via `unverified_schema_hash=True`. The opt-in name is deliberately loud :
    if a legitimate caller has a chain-event type the SDK doesn't yet know about, they
    must declare it explicitly. Mirrors the `UNBOUND_OVERSIGHT` sentinel pattern."""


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


@dataclass(frozen=True)
class IngestionSyncResponse:
    """Parsed `/ingest-sync` response (H2). `event_hash_hex` is the 64-char hex
    encoding of the chain event hash for WRITTEN responses, OR the original event's
    hash for DEDUPLICATED responses. None on error responses."""

    status: str
    http_code: int
    event_hash_hex: Optional[str] = None
    idempotency_token: Optional[str] = None
    message: Optional[str] = None

    @property
    def written(self) -> bool:
        return self.status == "WRITTEN"

    @property
    def deduplicated(self) -> bool:
        return self.status == "DEDUPLICATED"

    @property
    def event_hash_bytes(self) -> Optional[bytes]:
        """Decoded 32-byte chain event hash, or None on error responses."""
        if self.event_hash_hex is None:
            return None
        from binascii import unhexlify

        return unhexlify(self.event_hash_hex)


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

    @staticmethod
    def _validate_schema_payload(
        schema_hash: bytes, payload: bytes, unverified_schema_hash: bool
    ) -> None:
        """CARVETRACE.FORGEABILITY Phase N2 (2026-06-04) — SDK-side derive-and-assert at the
        submit boundary. Mirror of Java's `SchemaPayloadValidator` (server, Phase C). Refuses
        X-stamped-as-Y locally so a caller invoking `IngestionClient.submit` directly
        (bypassing the high-level `record_inference` / `record_oversight` helpers that run
        D3 derive-and-assert) is still caught — defense-in-depth, and not every caller hits a
        server that runs Phase C.

        Strategy :
          1. Look up `schema_hash` in the parser registry.
          2. If known → try `parser.FromString(payload)` ; if parse fails, raise
             SchemaPayloadMismatchError. Then re-serialize with `.SerializeToString()` and
             byte-compare against the supplied `payload`. proto3 canonical wire format makes
             this a strict equivalence test for "the payload is a valid instance of the type
             implied by schema_hash". Mismatch raises SchemaPayloadMismatchError.
          3. If unknown → raise UnknownSchemaHashError, UNLESS the caller has opted in via
             `unverified_schema_hash=True`. The opt-in is loudly named ; legitimate use of
             future schema types or operator-defined types must declare it explicitly."""
        parser = _SCHEMA_HASH_PARSERS.get(schema_hash)
        if parser is None:
            if unverified_schema_hash:
                return  # loud opt-in honoured
            raise UnknownSchemaHashError(
                f"schema_hash {schema_hash.hex()} is not in the SDK's parser registry. "
                "If this is a legitimate schema the SDK does not yet know about, set "
                "unverified_schema_hash=True on the submit call to opt out of local "
                "validation (the server's Phase C SchemaPayloadValidator will still check "
                "at the network boundary). If this is a typo, use a constant from "
                "carvetrace_sdk.schema_hashes."
            )
        try:
            parsed = parser.FromString(payload)
        except Exception as e:
            raise SchemaPayloadMismatchError(
                f"payload does not parse as {parser.DESCRIPTOR.full_name} "
                f"(schema_hash={schema_hash.hex()}) : {e}. The header claims one type "
                "but the body is something else — refused locally before HTTP round-trip "
                "(Java parity : SchemaPayloadValidator.PARSE_FAILED)."
            ) from e
        re_serialized = parsed.SerializeToString()
        if re_serialized != payload:
            raise SchemaPayloadMismatchError(
                f"payload round-trip mismatch for {parser.DESCRIPTOR.full_name} "
                f"(schema_hash={schema_hash.hex()}) : the bytes parsed as the expected "
                "type but the canonical re-serialise differs from the supplied payload. "
                "This is the classic X-stamped-as-Y attack — the wire bytes are a "
                "different proto type that happens to share field-number/wire-type "
                "compatibility. Refused locally (Java parity : "
                "SchemaPayloadValidator.ROUND_TRIP_MISMATCH)."
            )

    def submit(
        self,
        *,
        payload: bytes,
        event_type: str,
        schema_hash: bytes,
        idempotency_token: bytes,
        request_id: Optional[str] = None,
        unverified_schema_hash: bool = False,
    ) -> IngestionResponse:
        """POST a single event synchronously. Returns parsed `IngestionResponse`.

        Args :
          payload          : raw proto bytes — what the engine signs. Pass through unchanged.
          event_type       : domain label (`ai.inference`, `ai.oversight`, ...).
          schema_hash      : 32-byte SHA-256 of the proto descriptor — use the constants
                             from `carvetrace_sdk.schema_hashes`.
          idempotency_token: non-empty bytes — deterministic per source message so a
                             redelivery is dedup'd by the chain's idempotency index.
          request_id       : optional client-side correlation id ; echoed back in the
                             response.
          unverified_schema_hash :
                             Phase N2 loud opt-out. Default False — submit derives-and-asserts
                             the payload against the proto type implied by schema_hash and
                             refuses X-stamped-as-Y locally. Set True ONLY for legitimate
                             unregistered schemas (future types the SDK doesn't yet know).

        Raises :
          ValueError on schema_hash width or empty token (caught early before the HTTP
          round-trip).
          SchemaPayloadMismatchError when payload does not match schema_hash (Phase N2).
          UnknownSchemaHashError when schema_hash is unregistered and opt-out not set.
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
        self._validate_schema_payload(schema_hash, payload, unverified_schema_hash)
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
        unverified_schema_hash: bool = False,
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
            unverified_schema_hash=unverified_schema_hash,
        )

    def submit_sync(
        self,
        *,
        payload: bytes,
        event_type: str,
        schema_hash: bytes,
        idempotency_token: bytes,
        unverified_schema_hash: bool = False,
    ) -> IngestionSyncResponse:
        """H2 synchronous ingestion. POSTs to `/ingest-sync` and returns the chain
        event hash inline. Use when the caller needs the hash immediately to populate
        a downstream `HumanOversightEvent.inference_event_hash` for cryptographic
        correlation (AI Act Article 14).

        The sync path goes through the SAME dedup gate as the async path (both
        ultimately call `RocksDbProducerContext.writeEvent` which contains the
        dedup-index lookup). A redelivery of the same token — whether via the sync
        or async surface, in either order — is absorbed by the gate. Pinned by the
        service-side `dedup_gate_fires_when_async_already_wrote` integration test.

        Returns :
          IngestionSyncResponse with `event_hash_hex` populated for WRITTEN and
          DEDUPLICATED outcomes ; None for validation-error responses.
        """
        if len(schema_hash) != 32:
            raise ValueError(
                f"schema_hash must be 32 bytes (got {len(schema_hash)}) — "
                "use carvetrace_sdk.schema_hashes constants"
            )
        if len(idempotency_token) == 0:
            raise ValueError(
                "idempotency_token MUST be non-empty per ingestion-semantics.md"
            )
        self._validate_schema_payload(schema_hash, payload, unverified_schema_hash)
        headers = {
            "Content-Type": "application/x-protobuf",
            "X-CarveTrace-Event-Type": event_type,
            "X-CarveTrace-Schema-Hash": schema_hash.hex(),
            "X-CarveTrace-Idempotency-Token": idempotency_token.hex(),
        }
        url = f"{self._base_url}/ingest-sync"
        try:
            resp = self._session.post(
                url, data=payload, headers=headers, timeout=self._timeout
            )
        except requests.RequestException as e:
            LOG.warning("ingest-sync POST failed at network layer : %s", e)
            raise
        try:
            body = resp.json()
        except ValueError:
            body = {"status": "UNKNOWN", "message": resp.text[:200]}
        return IngestionSyncResponse(
            status=body.get("status", "UNKNOWN"),
            http_code=resp.status_code,
            event_hash_hex=body.get("eventHash"),
            idempotency_token=body.get("idempotencyToken"),
            message=body.get("message"),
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
