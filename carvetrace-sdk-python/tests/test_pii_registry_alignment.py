# Copyright (c) 2026 Aryamind SARL
# Licensed under the Apache License, Version 2.0
"""
Alignment guard between the Python ``carvetrace_sdk.pii.PII_FIELDS`` literal and the
ground-truth ``pii-fields.properties`` file in carvetrace-protocol. Mirrors the role of
``tests/test_schema_hash_alignment.py`` for the PII registry.

If the Python literal drifts from the .properties file, the SDK and the Java engine disagree
on which fields require pseudonymization — exactly the bug the registry exists to prevent.
"""

from __future__ import annotations

from pathlib import Path

from carvetrace_sdk.pii import PII_FIELDS

# Best-effort relative paths to the protocol module's resource file. The repo layout under
# /home/othman/projects/ keeps carvetrace-protocol as a sibling of carvetrace-samples ; some
# CI mirrors may flatten that into a single working directory.
_CANDIDATE_RELS = (
    "../../../carvetrace-protocol/src/main/resources/pii-fields.properties",
    "../../carvetrace-protocol/src/main/resources/pii-fields.properties",
)


def _parse_properties(path: Path) -> dict[str, frozenset[str]]:
    parsed: dict[str, frozenset[str]] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        # Java .properties allows '=' and ':' as separators ; the carvetrace file uses '='.
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        fields = {f.strip() for f in value.split(",") if f.strip()}
        if fields:
            parsed[key.strip()] = frozenset(fields)
    return parsed


def _resolve_properties() -> Path | None:
    here = Path(__file__).resolve()
    for rel in _CANDIDATE_RELS:
        candidate = (here.parent / rel).resolve()
        if candidate.exists():
            return candidate
    return None


def test_python_registry_matches_properties_file() -> None:
    properties_path = _resolve_properties()
    if properties_path is None:
        # The protocol sibling repo isn't on disk — common in published-wheel CI. Skip
        # cleanly rather than fail, since the alignment cannot be verified here.
        import pytest

        pytest.skip(
            "carvetrace-protocol/src/main/resources/pii-fields.properties not found "
            "next to the Python SDK ; alignment cannot be checked"
        )
    java_side = _parse_properties(properties_path)
    assert PII_FIELDS == java_side, (
        "carvetrace_sdk.pii.PII_FIELDS drifted from "
        f"{properties_path}. Python view : {PII_FIELDS}. "
        f"Properties view : {java_side}. "
        "Restore both sides in lock-step — they are the source of truth for which "
        "proto fields the SDK refuses to write without a PII posture."
    )
