#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 3 ]]; then
  echo "Usage: bash tools/test-hermes-ci.sh PYTHON HERMES_SOURCE PRIVATE_TEST_DIRECTORY" >&2
  exit 2
fi

python=$1
hermes=$2
test_dir=$3
repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
umask 077
mkdir -p "$test_dir"/{home,hermes,tmp,config,cache,data,state,runtime}

# Keep pytest and Hermes Agent clear of the runner's credentials, config and plug-ins.
run_python() {
  env -i PATH=/usr/bin:/bin LANG=C.UTF-8 HOME="$test_dir/home" TMPDIR="$test_dir/tmp" \
    XDG_CONFIG_HOME="$test_dir/config" XDG_CACHE_HOME="$test_dir/cache" \
    XDG_DATA_HOME="$test_dir/data" XDG_STATE_HOME="$test_dir/state" \
    XDG_RUNTIME_DIR="$test_dir/runtime" HERMES_HOME="$test_dir/hermes" \
    HERMES_DISABLE_LAZY_INSTALLS=1 PYTEST_DISABLE_PLUGIN_AUTOLOAD=1 \
    PYTHONNOUSERSITE=1 PYTHONDONTWRITEBYTECODE=1 PYTHONPATH="$hermes:$repo/plugin" \
    SPOKEN_STYLE_DIR="$test_dir/no-private-spoken-style" "$python" "$@"
}

cd "$repo/plugin"
run_python - "$hermes" <<'PY'
import socket
import sys
from pathlib import Path

# The caller starts a fresh Linux network namespace and brings up only loopback.
if {name for _, name in socket.if_nameindex()} != {"lo"}:
    sys.exit("Hermes Agent CI requires a loopback-only network namespace")
with socket.socket() as listener:
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    with socket.create_connection(listener.getsockname(), timeout=1):
        pass

# These are the exact imports conftest uses to decide whether to skip the suite.
import gateway.platforms.base
import hermes_cli.profiles

source = Path(sys.argv[1]).resolve()
for module in (gateway.platforms.base, hermes_cli.profiles):
    if not Path(module.__file__).resolve().is_relative_to(source):
        sys.exit(f"{module.__name__} came from outside the pinned Hermes Agent source")
print(f"Verified Hermes Agent imports and loopback on Python {sys.version.split()[0]}")
PY

reports="$test_dir/hermes-results.xml"
# Card and toolset tests also use the marker, despite their filenames.
members=$(grep -lw requires_hermes cockpit/tests/test_*.py)
mapfile -t modules <<<"$members"
run_python -m pytest -q -p no:cacheprovider -rfEs --junitxml="$reports" "${modules[@]}"
run_python - "$reports" "${modules[@]}" <<'PY'
import sys
import xml.etree.ElementTree as ET

cases = list(ET.parse(sys.argv[1]).iter("testcase"))
for path in sys.argv[2:]:
    module = path.removesuffix(".py").replace("/", ".")
    count = sum((case.get("classname", "") + ".").startswith(module + ".") for case in cases)
    if not count:
        sys.exit(f"No tests reported for {module}")
    print(f"{module}: {count} cases")
skips = [
    (case.get("classname"), case.get("name"), skipped.get("type"))
    for case in cases
    for skipped in case.findall("skipped")
]
expected = [
    (
        "cockpit.tests.test_adapter_hermes",
        "test_ottos_spoken_style_hook_fires_for_a_voice_turn_and_not_for_typing",
        "pytest.skip",
    )
]
if skips != expected:
    sys.exit(f"Expected only the private spoken-style test to skip. Observed {skips!r}")
if len(cases) <= len(skips) or any(
    case.find("failure") is not None or case.find("error") is not None for case in cases
):
    sys.exit("Hermes Agent CI did not complete with passing test cases")
print(f"Verified {len(cases) - len(skips)} passing tests and exactly one private spoken-style skip")
PY
