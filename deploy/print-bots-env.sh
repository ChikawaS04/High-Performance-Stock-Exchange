#!/usr/bin/env bash
# print-bots-env.sh: read-only. Prints the BOTS_* lines of the server's credo.env and nothing else
# (P22-1, A4), so they can be compared with deploy/credo.env.example. BOTS_* values are bot settings,
# never secrets; no other line of credo.env is read out. Writes nothing and changes nothing.
#
#   scp deploy/print-bots-env.sh david@<server>:/tmp/ && ssh david@<server> bash /tmp/print-bots-env.sh
#
# Optional argument: the credo.env to read (default $CREDO_DIR/credo.env, CREDO_DIR default /opt/credo).
set -euo pipefail

env_file="${1:-${CREDO_DIR:-/opt/credo}/credo.env}"
[ -r "$env_file" ] || { echo "print-bots-env: cannot read $env_file (run as david)" >&2; exit 2; }

# Key=value lines whose key starts with BOTS_, leading blanks and CRs removed; comments never match.
grep -E '^[[:space:]]*BOTS_[A-Z0-9_]+=' "$env_file" | sed -e 's/^[[:space:]]*//' -e 's/\r$//' | LC_ALL=C sort || true
