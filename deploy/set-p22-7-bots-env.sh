#!/usr/bin/env bash
# set-p22-7-bots-env.sh: removes the retired BOTS_MAKER_ANCHOR_PULL_DIVISOR from the server's credo.env, before
# deploy.sh ships the P22-7 image. P22-2 retired the key and the server kept its line only so a rollback past
# P22-2 would pass the old tag's key check. No rollback target needs it any more: the credo.env.example of
# 9f95777, f1c29d3, 65e2c05 and 784c99c names no divisor (only 403c4ab's did), and the P22-7 deploy prunes
# 403c4ab (credo-server.sh keeps 5 tags). With the line gone, check_env_keys stops giving its WARN.
#
#   scp deploy/set-p22-7-bots-env.sh david@<server>:/tmp/ && ssh david@<server> bash /tmp/set-p22-7-bots-env.sh
#
# Deletes every line whose key (leading blanks allowed) is BOTS_MAKER_ANCHOR_PULL_DIVISOR, the same key rule as
# check_env_keys (credo-lib.sh credo_env_keys). Comments and every other line are left exactly as they are.
# Before the change it copies credo.env to credo.env.bak-<UTC timestamp> (mode kept). Idempotent: when the key
# is already absent nothing is written and no backup is made. Prints only the BOTS_* lines afterwards, with the
# filter of print-bots-env.sh; no other line of credo.env is read out. Restarts nothing: deploy.sh restarts the
# stack with the new image right after.
#
# Expected check_env_keys afterwards: the P22-7 deploy and a rollback to 784c99cad6d9 give no WARN; a rollback
# to 65e2c05520ae (after set-p22-6-env.sh --revert) gives one WARN naming BOTS_MAKER_LEVEL_MAX_QTY, not refused.
# To put the line back, restore the backup this script names.
#
# Optional argument: the credo.env to edit (default $CREDO_DIR/credo.env, CREDO_DIR default /opt/credo).
set -euo pipefail

env_file="${1:-${CREDO_DIR:-/opt/credo}/credo.env}"

RETIRED=BOTS_MAKER_ANCHOR_PULL_DIVISOR

die() { echo "set-p22-7-bots-env: $*" >&2; exit 2; }

[ "$(id -u)" -ne 0 ] || die "run as david, not root (credo.env must stay owned by david)"
[ -f "$env_file" ] || die "$env_file is missing"
[ -r "$env_file" ] && [ -w "$env_file" ] || die "cannot read and write $env_file (run as david)"

dir="$(dirname "$env_file")"
tmp="$dir/.$(basename "$env_file").p22-7.tmp"
trap 'rm -f "$tmp"' EXIT

# One pass: a line whose key (leading blanks allowed) is the retired key is dropped; every other line is printed
# as read.
( umask 077
  awk -v retired="$RETIRED" '
      {
          line = $0
          sub(/^[[:space:]]+/, "", line)
          i = index(line, "=")
          key = (i > 0) ? substr(line, 1, i - 1) : ""
          if (key == retired) { next }
          print
      }
  ' "$env_file" > "$tmp" )

if cmp -s "$tmp" "$env_file"; then
    echo "set-p22-7-bots-env: $RETIRED already absent; $env_file unchanged, no backup made"
else
    backup="$env_file.bak-$(date -u +%Y%m%dT%H%M%SZ)"
    cp -p "$env_file" "$backup"
    echo "set-p22-7-bots-env: backed up to $backup"
    chmod --reference="$env_file" "$tmp" 2>/dev/null || chmod 600 "$tmp"
    mv -f "$tmp" "$env_file"
    echo "set-p22-7-bots-env: $env_file updated ($RETIRED removed)"
fi

echo "BOTS_* lines now in $env_file:"
# The print-bots-env.sh filter: key=value lines whose key starts with BOTS_, leading blanks and CRs removed.
grep -E '^[[:space:]]*BOTS_[A-Z0-9_]+=' "$env_file" | sed -e 's/^[[:space:]]*//' -e 's/\r$//' | LC_ALL=C sort || true
