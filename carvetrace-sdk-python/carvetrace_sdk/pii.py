# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
B-fail-loud PII guardrail for the Python SDK. Mirrors the Java
``com.carvetrace.sdk.pii.PiiPosture`` + ``EventProducer.pseudonymizer / acknowledgePiiSelfManaged``
contract.

Why this exists
---------------
The chain is immutable : clear-text PII written into it cannot be deleted. The SDK refuses to
let a negligent caller silently write a proto payload whose descriptor declares PII fields
(per the static registry below) without first selecting a posture :

* ``Producer.with_pseudonymizer(p)`` — SDK auto-pseudonymizes the marked fields before
  ``SerializeToString`` ; the wire bytes contain only pseudonyms.
* ``Producer.acknowledge_pii_self_managed()`` — caller declares upstream pseudonymization ;
  the SDK serialises the proto verbatim.

If neither is selected and a PII-bearing payload is submitted, ``PiiUnacknowledgedError`` is
raised. This is a TRACEABILITY guardrail, not a compliance guarantee : the SDK does not
generate keys, does not redact free-form fields, and does not enforce a specific
pseudonymization scheme.

Source of truth
---------------
The registry is mirrored from ``carvetrace-protocol/src/main/resources/pii-fields.properties``.
Alignment is verified by ``tests/test_pii_registry_alignment.py``.

Free-form text fields (e.g. ``HumanOversightEvent.rationale``) are intentionally NOT listed.
Pseudonymizing prose destroys audit value ; operators MUST redact upstream. Tracked as
TD-RATIONALE for a future proto bump (rationale_hash + rationale_ref off-chain).
"""

from __future__ import annotations

from typing import Dict, FrozenSet, Optional, Protocol, runtime_checkable

# ----------------------------------------------------------------------
# Static registry — mirror of pii-fields.properties.
#
# Add a new entry HERE and in the .properties file together. The
# alignment test fails if they drift.
# ----------------------------------------------------------------------
PII_FIELDS: Dict[str, FrozenSet[str]] = {
    "com.carvetrace.protocol.ai.AiInferenceEvent": frozenset(
        {"input_data_reference", "subject_pseudonym"}
    ),
    "com.carvetrace.protocol.ai.HumanOversightEvent": frozenset({"reviewer_id"}),
}


def pii_fields_of(message_full_name: str) -> FrozenSet[str]:
    """Return the set of PII-marked field names for the given proto full name."""
    return PII_FIELDS.get(message_full_name, frozenset())


@runtime_checkable
class Pseudonymizer(Protocol):
    """Minimal pseudonymizer interface mirroring the Java ``Pseudonymizer``.

    Implementations MUST be deterministic : ``pseudonymize(c, x)`` MUST return the same
    pseudonym across calls for the same ``(category, plaintext)`` pair. Otherwise equality
    joins across events break. The SDK does not provide a default implementation — callers
    supply one suited to their key management story (HMAC, format-preserving, etc.).
    """

    def pseudonymize(self, category: str, plaintext: str) -> str:
        ...  # pragma: no cover


class PiiUnacknowledgedError(RuntimeError):
    """Raised when a PII-bearing proto payload is submitted without a configured posture.

    Resolution : wrap your ``IngestionClient`` in ``Producer.with_pseudonymizer(p)`` or
    ``Producer.acknowledge_pii_self_managed()`` before calling ``record_inference`` /
    ``record_oversight``.
    """

    def __init__(self, message_full_name: str, pii_fields: FrozenSet[str]) -> None:
        self.message_full_name = message_full_name
        self.pii_fields = pii_fields
        super().__init__(
            f"Payload {message_full_name} carries PII-marked field(s) {sorted(pii_fields)} "
            "but the producer has no PII posture configured. The chain is immutable — "
            "clear-text PII written here cannot be deleted. Wrap your IngestionClient in "
            "Producer.with_pseudonymizer(my_pseudonymizer) (SDK auto-pseudonymizes the "
            "fields before serialization) or Producer.acknowledge_pii_self_managed() (you "
            "have pseudonymized upstream and accept responsibility)."
        )


class Producer:
    """Wraps an ``IngestionClient`` with a declared PII posture. The ``record_inference``
    and ``record_oversight`` helpers require a ``Producer`` (not a raw client) so the
    guardrail is always in force.

    Construction
    ------------
    Two factory methods (mutually exclusive) :

    >>> producer = Producer.with_pseudonymizer(client, my_pseudonymizer)
    >>> producer = Producer.acknowledge_pii_self_managed(client)

    Threading mirrors the underlying ``IngestionClient``.
    """

    def __init__(
        self,
        client,
        *,
        pseudonymizer: Optional[Pseudonymizer] = None,
        pii_self_managed: bool = False,
    ) -> None:
        if pseudonymizer is not None and pii_self_managed:
            raise ValueError(
                "pseudonymizer and pii_self_managed are mutually exclusive — pick one"
            )
        if pseudonymizer is None and not pii_self_managed:
            raise ValueError(
                "Producer requires a PII posture : pass pseudonymizer=... or "
                "pii_self_managed=True. See carvetrace_sdk.pii docstring."
            )
        self._client = client
        self._pseudonymizer = pseudonymizer
        self._pii_self_managed = pii_self_managed

    @classmethod
    def with_pseudonymizer(cls, client, pseudonymizer: Pseudonymizer) -> "Producer":
        return cls(client, pseudonymizer=pseudonymizer)

    @classmethod
    def acknowledge_pii_self_managed(cls, client) -> "Producer":
        return cls(client, pii_self_managed=True)

    @property
    def client(self):
        return self._client

    def prepare(self, proto):
        """Apply the producer's posture to a proto payload BEFORE ``SerializeToString``.

        * No registered PII fields → returns the proto unchanged.
        * Posture = self-managed → returns the proto unchanged.
        * Posture = pseudonymizing → returns a NEW proto with PII fields replaced.

        Raises ``PiiUnacknowledgedError`` only if no posture is set, which the constructor
        already prevents — defensive belt-and-suspenders.
        """
        full_name = proto.DESCRIPTOR.full_name
        fields = pii_fields_of(full_name)
        if not fields:
            return proto
        if self._pii_self_managed:
            return proto
        if self._pseudonymizer is None:
            # Defensive : constructor enforces one of the two postures is set.
            raise PiiUnacknowledgedError(full_name, fields)
        new_proto = proto.__class__()
        new_proto.CopyFrom(proto)
        for field_name in fields:
            if field_name not in new_proto.DESCRIPTOR.fields_by_name:
                raise ValueError(
                    f"PII registry lists {field_name!r} on {full_name} but the proto "
                    "has no such field — registry/proto drift"
                )
            current = getattr(new_proto, field_name)
            # v0 scope : string scalars only. Repeated containers are not `str`, so this
            # also filters out repeated string PII fields (none currently registered).
            # Matches Java ProtoPiiWalker behaviour.
            if not isinstance(current, str):
                continue
            if not current:
                # Empty / unset : leave as-is. Pseudonymizing "" yields a deterministic but
                # useless string ; the value carries no PII either way.
                continue
            setattr(
                new_proto,
                field_name,
                self._pseudonymizer.pseudonymize(field_name, current),
            )
        return new_proto
