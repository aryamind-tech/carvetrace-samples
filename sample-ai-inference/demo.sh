#!/usr/bin/env bash
# CarveTrace v0.1.1 — sample-ai-inference end-to-end demo script.
#
# Workflow :
#   1. Build the sample app
#   2. Start it in the background
#   3. Wait for it to be healthy
#   4. Send 5 inference requests
#   5. Send 5 oversight verdicts
#   6. (Optional, if `carvetrace` is on PATH) generate a signed PDF report
#   7. (Optional) verify the report offline
#   8. Stop the app

set -euo pipefail

cd "$(dirname "$0")"

echo "==> Building sample-ai-inference..."
mvn -q clean package -DskipTests

JAR="$(ls target/sample-ai-inference-*.jar | grep -v 'original-' | head -1)"
echo "==> Starting $JAR..."
java -jar "$JAR" > /tmp/ai-inference.log 2>&1 &
APP_PID=$!
trap 'echo "==> Stopping app (pid $APP_PID)..."; kill "$APP_PID" 2>/dev/null || true' EXIT

echo "==> Waiting for app to start (max 30s)..."
for i in $(seq 1 30); do
    if curl -sf http://localhost:8080/infer -X POST \
            -H 'Content-Type: application/json' \
            -d '{"caseId":"warmup","resumeText":""}' >/dev/null 2>&1; then
        break
    fi
    sleep 1
done

echo "==> Sending 5 inferences..."
for i in 1 2 3 4 5; do
    text=""
    case $i in
        1) text="experienced senior architect with 10 years" ;;
        2) text="lead developer 7 years" ;;
        3) text="junior intern 1 year" ;;
        4) text="senior staff engineer architect" ;;
        5) text="recent graduate" ;;
    esac
    resp=$(curl -s -X POST http://localhost:8080/infer \
        -H 'Content-Type: application/json' \
        -d "{\"caseId\":\"hr-2026-00$i\",\"resumeText\":\"$text\"}")
    echo "  case hr-2026-00$i → $resp"
done

echo "==> Sending 5 oversight verdicts..."
for i in 1 2 3 4 5; do
    action="APPROVE"
    [ $((i % 3)) -eq 0 ] && action="OVERRIDE"
    [ $((i % 5)) -eq 0 ] && action="ESCALATE"
    curl -s -X POST http://localhost:8080/oversight \
        -H 'Content-Type: application/json' \
        -d "{\"caseId\":\"hr-2026-00$i\",\"reviewer\":\"alice@hr.local\",\"action\":\"$action\"}"
    echo "  case hr-2026-00$i → $action"
done

echo "==> Letting outbox scheduler drain (3s)..."
sleep 3

echo "==> Last 10 lines of app log :"
tail -10 /tmp/ai-inference.log

if command -v carvetrace >/dev/null 2>&1; then
    echo "==> Generating signed PDF report via carvetrace report..."
    OPERATOR_KEY="${HOME}/carvetrace-sample/keys/operator.pem"
    if [ -f "$OPERATOR_KEY" ]; then
        carvetrace report \
            --carve-data "${HOME}/carvetrace-sample/ai-data" \
            --signing-key "$OPERATOR_KEY" \
            --output /tmp/may-2026-ai-audit.pdf \
            --format pdf
        echo "  → /tmp/may-2026-ai-audit.pdf"

        echo "==> Verifying offline..."
        carvetrace verify /tmp/may-2026-ai-audit.pdf || true
    else
        echo "  ⚠ no operator key at $OPERATOR_KEY — skipping report generation"
    fi
else
    echo "==> carvetrace CLI not on PATH — skipping report generation"
    echo "    To complete the demo, build carvetrace-cli + add it to PATH, then re-run."
fi

echo "==> Demo complete."
