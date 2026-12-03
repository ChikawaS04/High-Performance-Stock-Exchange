#!/usr/bin/env bash
# soak.sh: the P22-1 bot soak harness, run in Git Bash from anywhere. It builds the backend, then runs
# soak.SoakRunner, which starts a local venue on port 18080 (scratch data and Aeron folders, no
# database, no Alpaca key) and the five bots with the BOTS_* values of deploy/credo.env.example, one
# seed after another, and writes app/backend/soak-output/<time>-<label>/ (git ignores it).
#
#   app/backend/scripts/soak.sh                                  the baseline: seeds 1,1,2,3, 45 min each
#   app/backend/scripts/soak.sh --minutes 30 --label skew-a --set BOTS_MAKER_SKEW_CLIP=600
#                                                                a screening run (under 45 min always is)
#
# Flags go to SoakRunner: --seeds --minutes --label --screening --set KEY=VALUE --values --out.
# Nothing else may run meanwhile (no test suites, no other venue). The script refuses to start while
# 18080 is in use, and on exit (normal, error or Ctrl+C) it frees 18080 and stops any bots process
# the harness left, so no forked JVM survives it.
set -euo pipefail

PORT=18080
BACKEND="$(cd "$(dirname "$0")/.." && pwd)"
cd "$BACKEND"
export JAVA_HOME="${JAVA_HOME:-/c/Program Files/Java/jdk-21}"

listeners() {   # PIDs listening on the port
    netstat -ano | tr -d '\r' | awk -v p=":$PORT" '$2 ~ p"$" && $4 == "LISTENING" { print $5 }' | sort -u
}

cleanup() {
    local pid
    for pid in $(listeners); do
        echo "soak.sh: stopping PID $pid, still listening on $PORT"
        taskkill //F //T //PID "$pid" > /dev/null 2>&1 || true
    done
    # A bots JVM the harness started runs with test-classes on its classpath; nothing else does.
    powershell.exe -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" |
        Where-Object { \$_.CommandLine -like '*test-classes*participant.ParticipantSimMain*' } |
        ForEach-Object { Write-Output ('soak.sh: stopping leftover bots PID ' + \$_.ProcessId); Stop-Process -Id \$_.ProcessId -Force }" \
        2> /dev/null | tr -d '\r' || true
    if [ -n "$(listeners)" ]; then echo "soak.sh: WARNING port $PORT is still in use"; else echo "soak.sh: port $PORT is free"; fi
}

if [ -n "$(listeners)" ]; then
    echo "soak.sh: REFUSED: port $PORT is in use (PID $(listeners | tr '\n' ' ')); stop it first" >&2
    exit 2
fi
trap cleanup EXIT

echo "soak.sh: building (mvn -DskipTests package)"
mvn -q -DskipTests package

CP="$(cygpath -w target/app.jar);$(cygpath -w target/test-classes);$(cygpath -w target/lib)\\*"
"$JAVA_HOME/bin/java" -cp "$CP" soak.SoakRunner "$@"
