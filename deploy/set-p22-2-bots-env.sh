#!/usr/bin/env bash
# set-p22-2-bots-env.sh: sets the P22-2 maker settings in the server's credo.env, before deploy.sh ships the
# P22-2 image (P22-0 decision 11: the new keys must be on the server first, or check_env_keys refuses the deploy).
#
#   scp deploy/set-p22-2-bots-env.sh david@<server>:/tmp/ && ssh david@<server> bash /tmp/set-p22-2-bots-env.sh
#
# For each key below: the line is replaced if the key is present (every line of it, in place), added at the
# end if it is missing. BOTS_MAKER_ANCHOR_PULL_DIVISOR and every other line are left exactly as they are.
# Before the first change it copies credo.env to credo.env.bak-<UTC timestamp> (mode kept). Idempotent: when
# every key already holds its value nothing is written and no backup is made. Prints only the BOTS_* lines
# afterwards, with the filter of print-bots-env.sh; no other line of credo.env is read out. Restarts nothing:
# deploy.sh restarts the stack with the new image right after.
#
# Optional argument: the credo.env to edit (default $CREDO_DIR/credo.env, CREDO_DIR default /opt/credo).
set -euo pipefail

env_file="${1:-${CREDO_DIR:-/opt/credo}/credo.env}"

SETTINGS=(
    BOTS_MAKER_FAIR_ANCHOR_WEIGHT_PCT=25
    BOTS_MAKER_SOFT_LIMIT_PCT=60
    BOTS_MAKER_SIZE_SKEW_PCT=50
    BOTS_MAKER_SKEW_CLIP=600
    BOTS_MAKER_MAX_SKEW_TICKS=5
)

die() { echo "set-p22-2-bots-env: $*" >&2; exit 2; }

[ "$(id -u)" -ne 0 ] || die "run as david, not root (credo.env must stay owned by david)"
[ -f "$env_file" ] || die "$env_file is missing"
[ -r "$env_file" ] && [ -w "$env_file" ] || die "cannot read and write $env_file (run as david)"

dir="$(dirname "$env_file")"
tmp="$dir/.$(basename "$env_file").p22-2.tmp"
trap 'rm -f "$tmp"' EXIT

# One pass: a line whose key (leading blanks allowed) is one of SETTINGS becomes KEY=value; every other line is
# printed as read. Keys never seen are appended at the end, in the order above.
( umask 077
  printf '%s\n' "${SETTINGS[@]}" | awk '
      NR == FNR { i = index($0, "="); key = substr($0, 1, i - 1); want[key] = $0; order[++n] = key; next }
      {
          line = $0
          sub(/^[[:space:]]+/, "", line)
          i = index(line, "=")
          key = (i > 0) ? substr(line, 1, i - 1) : ""
          if (key in want) { print want[key]; seen[key] = 1; next }
          print
      }
      END { for (k = 1; k <= n; k++) if (!(order[k] in seen)) print want[order[k]] }
  ' - "$env_file" > "$tmp" )

if cmp -s "$tmp" "$env_file"; then
    echo "set-p22-2-bots-env: every key already set; $env_file unchanged, no backup made"
else
    backup="$env_file.bak-$(date -u +%Y%m%dT%H%M%SZ)"
    cp -p "$env_file" "$backup"
    echo "set-p22-2-bots-env: backed up to $backup"
    chmod --reference="$env_file" "$tmp" 2>/dev/null || chmod 600 "$tmp"
    mv -f "$tmp" "$env_file"
    echo "set-p22-2-bots-env: $env_file updated"
fi

echo "BOTS_* lines now in $env_file:"
# The print-bots-env.sh filter: key=value lines whose key starts with BOTS_, leading blanks and CRs removed.
grep -E '^[[:space:]]*BOTS_[A-Z0-9_]+=' "$env_file" | sed -e 's/^[[:space:]]*//' -e 's/\r$//' | LC_ALL=C sort || true
