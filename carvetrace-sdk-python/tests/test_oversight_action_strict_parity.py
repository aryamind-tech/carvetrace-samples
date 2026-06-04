# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
CARVETRACE.FORGEABILITY Phase D4 — pins the Python SDK's parity with Java's
`com.carvetrace.sdk.oversight.OversightEmitter.parseActionStrict`. UNSPECIFIED
is the proto enum default (= 0) and the silent fallback when a caller forgets to
set the field ; allowing it through would let an honest-looking
HumanOversightEvent land on the chain with action=0, which downstream tooling
cannot classify as a meaningful Article 14 review verdict. Java rejects this at
the emitter API boundary ; Python now matches.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Dict, List

import pytest

from carvetrace_sdk import (
    DecisionId,
    OversightAction,
    Producer,
    record_oversight,
)
from carvetrace_sdk.client import IngestionResponse


@dataclass
class CapturingClient:
    calls: List[Dict[str, Any]] = field(default_factory=list)

    def submit(self, **kwargs) -> IngestionResponse:
        self.calls.append(dict(kwargs))
        return IngestionResponse(
            status="BUFFERED",
            http_code=202,
            idempotency_token=kwargs["idempotency_token"].hex(),
        )


def _producer(client) -> Producer:
    return Producer.acknowledge_pii_self_managed(client)


def _kwargs(action: OversightAction) -> dict:
    return dict(
        decision_id=DecisionId("ct-test"),
        reviewer_id="alice",
        action=action,
        rationale="checked",
        reviewer_key_fingerprint=bytes(32),
        inference_event_hash=bytes(32),
    )


@pytest.mark.parametrize(
    "honest_action",
    [
        OversightAction.APPROVE,
        OversightAction.ESCALATE,
        OversightAction.DEFER,
    ],
)
def test_honest_actions_pass(honest_action: OversightAction) -> None:
    client = CapturingClient()
    record_oversight(_producer(client), **_kwargs(honest_action))
    assert len(client.calls) == 1


def test_UNSPECIFIED_action_is_REJECTED_at_API_boundary() -> None:
    """THE D4 GAP-CLOSE PROOF : UNSPECIFIED is the proto enum default. Pre-D4 the
    Python SDK accepted it and wrote `action=0` on the wire — meaningless as an
    Article 14 review verdict. Post-D4 the SDK refuses loudly at the API boundary,
    matching Java's parseActionStrict (which has no UNSPECIFIED case)."""
    client = CapturingClient()
    with pytest.raises(ValueError) as ei:
        record_oversight(_producer(client), **_kwargs(OversightAction.UNSPECIFIED))
    err_str = str(ei.value)
    assert "UNSPECIFIED" in err_str
    assert "APPROVE" in err_str  # message names the valid alternatives
    assert client.calls == []  # nothing submitted
