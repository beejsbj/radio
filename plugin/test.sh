#!/usr/bin/env bash
# Run the cockpit plugin's tests: the contract tests and, when Hermes Agent is importable, the
# adapter tests that run inside a Hermes Agent test setup.
#
#   plugin/test.sh                       # uses ~/.hermes/hermes-agent when it exists
#   HERMES_AGENT_DIR=/path plugin/test.sh
#   COCKPIT_RECORD_FIXTURES=1 plugin/test.sh   # rewrite contract/fixtures/v0 from the tests
#
# On bjslab, run it through the heavy-job queue:
#   cockpit resources run --profile local-small -- plugin/test.sh
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
hermes_dir="${HERMES_AGENT_DIR:-$HOME/.hermes/hermes-agent}"
deps="$here/.testdeps"

if [ -x "$hermes_dir/venv/bin/python" ]; then
  python="$hermes_dir/venv/bin/python"
  export PYTHONPATH="$deps:$hermes_dir${PYTHONPATH:+:$PYTHONPATH}"
else
  python="${PYTHON:-python3}"
  export PYTHONPATH="$deps${PYTHONPATH:+:$PYTHONPATH}"
  echo "Hermes Agent not found at $hermes_dir: running the Hermes-free tests only" >&2
fi

if ! PYTHONPATH="$deps" "$python" -c "import pytest" 2>/dev/null; then
  uv pip install --quiet --python "$python" --target "$deps" "pytest==8.4.2" \
    $("$python" -c "import aiohttp" 2>/dev/null || echo "aiohttp==3.12.15" "pyyaml==6.0.2")
fi

cd "$here"
exec "$python" -m pytest -q -p no:cacheprovider cockpit/tests "$@"
