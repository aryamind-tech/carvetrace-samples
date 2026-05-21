#!/usr/bin/env bash
# Regenerate carvetrace_sdk/_generated/ai_event_pb2.py from the carvetrace-protocol .proto.
#
# Run after a `.proto` schema change in carvetrace-protocol. The schema-hash alignment
# constants in carvetrace_sdk/schema_hashes.py MUST be re-extracted from the Java side
# after any descriptor change ; otherwise import-time validation will (correctly) fail
# and refuse to ship orphan events.
#
# Requires : protoc on PATH (or PROTOC env var), the carvetrace-protocol repo cloned
# beside this one (../../carvetrace-protocol).

set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK_ROOT="$(cd "$HERE/.." && pwd)"
PROTO_REPO="${PROTO_REPO:-$SDK_ROOT/../../carvetrace-protocol}"

if [[ ! -d "$PROTO_REPO/src/main/proto" ]]; then
    echo "ERROR : carvetrace-protocol not found at $PROTO_REPO (set PROTO_REPO env var)" >&2
    exit 1
fi

PROTOC="${PROTOC:-protoc}"
if ! command -v "$PROTOC" >/dev/null 2>&1; then
    echo "ERROR : protoc not on PATH ; set PROTOC=/path/to/protoc" >&2
    exit 1
fi

mkdir -p "$SDK_ROOT/carvetrace_sdk/_generated"
touch "$SDK_ROOT/carvetrace_sdk/_generated/__init__.py"
"$PROTOC" \
    --python_out="$SDK_ROOT/carvetrace_sdk/_generated" \
    --proto_path="$PROTO_REPO/src/main/proto" \
    ai_event.proto

echo "Regenerated $SDK_ROOT/carvetrace_sdk/_generated/ai_event_pb2.py from $PROTO_REPO"
echo "REMEMBER : re-run tests/test_schema_hash_alignment.py before shipping."
