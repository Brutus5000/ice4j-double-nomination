#!/usr/bin/env bash
# Usage:
#   ./run.sh              Deterministic tests: EqualPriorityPairsTest and TwoAgentsTest#whenThePairMissingFromTheValidListIsNominatedFirst
#   ./run.sh unforced     TwoAgentsTest#withoutInterference: plain ICE, repeated, in a CPU-limited container
#
# Environment:
#   CONTAINER_CLI   docker or podman (default: docker if installed, else podman)
#   ICE4J_VERSION   ice4j version to test (default 3.2-25-g05f5c66)
#   CPUS            CPU limit for "unforced" (default 0.2)
#   ITERATIONS      ICE runs for "unforced" (default 1500)
#   HEAD_START_MS   how long the controlled agent runs before the controlling one starts (default 100)
set -euo pipefail
cd "$(dirname "$0")"
scenario="${1:-deterministic}"

cli="${CONTAINER_CLI:-$(command -v docker >/dev/null 2>&1 && echo docker || echo podman)}"
image=ice4j-double-nomination
network=ice4j-double-nomination
ice4j_version="${ICE4J_VERSION:-3.2-25-g05f5c66}"

"$cli" build -q --build-arg "ICE4J_VERSION=${ice4j_version}" -t "$image" . >/dev/null

# The tests need an interface with an IPv4 and an IPv6 address, like the CI runner where the bug showed up.
if ! "$cli" network inspect "$network" >/dev/null 2>&1; then
    "$cli" network create --ipv6 --subnet 172.31.250.0/24 --subnet fd42:1ce4:0:1::/64 "$network" >/dev/null
fi

case "$scenario" in
  deterministic)
    "$cli" run --rm --network "$network" "$image" \
        "-Dtest=EqualPriorityPairsTest,TwoAgentsTest#whenThePairMissingFromTheValidListIsNominatedFirst" 2>&1 \
      | grep -vE "^\s+at |^\[ERROR\] *$|^\[ERROR\] (To see the full|Re-run Maven|For more information|\[Help 1\])" || true
    ;;
  unforced)
    "$cli" run --rm --network "$network" --cpus "${CPUS:-0.2}" "$image" \
        "-Dtest=TwoAgentsTest#withoutInterference" \
        "-Diterations=${ITERATIONS:-1500}" "-DheadStartMillis=${HEAD_START_MS:-100}" 2>&1 \
      | awk '/^[0-9]+ of [0-9]+ runs broken$/ { on = 1 } /runs broken:$/ || /^\[(INFO|WARNING|ERROR)\]/ { on = 0 } on' || true
    ;;
  *)
    echo "Unknown scenario: ${scenario} (expected: deterministic, unforced)" >&2
    exit 1
    ;;
esac
