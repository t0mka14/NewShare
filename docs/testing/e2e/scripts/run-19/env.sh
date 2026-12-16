# Source from the repo root (Linux, bash or zsh):   . docs/testing/e2e/scripts/run-19/env.sh
# Needs E2E_VENV (a venv with playwright + chromium) and E2E_STATE_DIR (a scratch folder outside the repo). Nothing secret is set here.
: "${E2E_VENV:?set E2E_VENV to the venv folder}" ; : "${E2E_STATE_DIR:?set E2E_STATE_DIR to a scratch folder}"
REPO="$(pwd)"; R="$REPO/docs/testing/e2e/scripts"
export PY="$E2E_VENV/bin/python"
export E2E_BASE="${E2E_BASE:-http://localhost:10001}"          # the local test server; never malenia
export E2E_MMDD="${E2E_MMDD:-$(date +%m%d)}"                   # fix it once for the whole run, it is part of every name
export E2E_HEADLESS="${E2E_HEADLESS:-1}"
export R19="$R/run-19" PYTHONIOENCODING=utf-8
export PYTHONPATH="$R/common:$R/run-19"
D="$(date +%Y-%m-%d)"
export E2E_CONTEXT="${E2E_CONTEXT:-$REPO/docs/testing/e2e/reports/$D-context.json}"
export E2E_SECRETS="${E2E_SECRETS:-$REPO/docs/testing/e2e/reports/$D-secrets.json}"   # gitignored (*-secrets.json)
export E2E_RUN_DIR="${E2E_RUN_DIR:-$REPO/docs/testing/e2e/reports/$D-run-19-typed-participant-fields}"
mkdir -p "$E2E_RUN_DIR/screenshots" "$E2E_RUN_DIR/logs"
echo "base=$E2E_BASE mmdd=$E2E_MMDD run_dir=$E2E_RUN_DIR"
