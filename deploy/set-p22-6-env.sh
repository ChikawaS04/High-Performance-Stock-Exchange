#!/usr/bin/env bash
# set-p22-6-env.sh: sets the P22-6 maker ladder, gate cap and BOOK depth in the server's credo.env, before
# deploy.sh ships the P22-6 image (P22-0 decision 11: the new key must be on the server first, or
# check_env_keys refuses the deploy). The keys are every key whose value in deploy/credo.env.example differs
# from, or is missing in, the P22-5 example (65e2c05): the 45-level maker ladder held at 300 a level, its
# 17,000 limit with the soft limit at 30% (5,100 shares, as before), the open-order cap of 100 for every bot
# (at least 2 x 45 + 2), and BOOK_DEPTH_LEVELS a little above the ladder.
#
#   scp deploy/set-p22-6-env.sh david@<server>:/tmp/ && ssh david@<server> bash /tmp/set-p22-6-env.sh
#
# --revert restores exactly the P22-5 production values (BOTS_MAX_OPEN_ORDERS 30, BOTS_MAKER_LEVELS 10,
# BOTS_MAKER_MAX_POSITION 8500, BOTS_MAKER_SOFT_LIMIT_PCT 60, BOOK_DEPTH_LEVELS 20) and leaves the
# BOTS_MAKER_LEVEL_MAX_QTY line in place: the P22-5 image ignores it and check_env_keys only warns about it,
# as with the retained BOTS_MAKER_ANCHOR_PULL_DIVISOR. Without --revert, the P22-5 image would read 45 levels
# in its old 100 to 1,000 shape (40,500 a side) against a 17,000 limit and quote only about 21 a side.
# The rollback sequence is:
#
#   scp deploy/set-p22-6-env.sh david@<server>:/tmp/ && ssh david@<server> bash /tmp/set-p22-6-env.sh --revert
#   deploy/deploy.sh --tag 65e2c05520ae
#
# and the rollback's check_env_keys is expected to print one WARN, not refuse:
#
#   WARN credo.env has keys this tag's example does not name (ignored by Compose):
#   BOTS_MAKER_ANCHOR_PULL_DIVISOR BOTS_MAKER_LEVEL_MAX_QTY
#
# The forward deploy's check_env_keys prints only the BOTS_MAKER_ANCHOR_PULL_DIVISOR WARN, as before.
#
# For each key below: the line is replaced if the key is present (every line of it, in place), added at the
# end if it is missing. Every other line is left exactly as it is. Before the first change it copies credo.env
# to credo.env.bak-<UTC timestamp> (mode kept), in either mode. Idempotent: when every key already holds its
# value nothing is written and no backup is made. Prints only the BOTS_* and BOOK_DEPTH_LEVELS lines
# afterwards; no other line of credo.env is read out. Restarts nothing: deploy.sh restarts the stack with the
# image it deploys right after.
#
# Arguments, both optional: --revert, then the credo.env to edit (default $CREDO_DIR/credo.env, CREDO_DIR
# default /opt/credo).
set -euo pipefail

mode=apply
if [ "${1:-}" = "--revert" ]; then
    mode=revert
    shift
fi
env_file="${1:-${CREDO_DIR:-/opt/credo}/credo.env}"

if [ "$mode" = apply ]; then
    SETTINGS=(
        BOTS_MAX_OPEN_ORDERS=100
        BOTS_MAKER_LEVELS=45
        BOTS_MAKER_LEVEL_MAX_QTY=300
        BOTS_MAKER_MAX_POSITION=17000
        BOTS_MAKER_SOFT_LIMIT_PCT=30
        BOOK_DEPTH_LEVELS=60
    )
else
    SETTINGS=(
        BOTS_MAX_OPEN_ORDERS=30
        BOTS_MAKER_LEVELS=10
        BOTS_MAKER_MAX_POSITION=8500
        BOTS_MAKER_SOFT_LIMIT_PCT=60
        BOOK_DEPTH_LEVELS=20
    )
fi

die() { echo "set-p22-6-env: $*" >&2; exit 2; }

[ "$(id -u)" -ne 0 ] || die "run as david, not root (credo.env must stay owned by david)"
[ -f "$env_file" ] || die "$env_file is missing"
[ -r "$env_file" ] && [ -w "$env_file" ] || die "cannot read and write $env_file (run as david)"

dir="$(dirname "$env_file")"
tmp="$dir/.$(basename "$env_file").p22-6.tmp"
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
    echo "set-p22-6-env ($mode): every key already set; $env_file unchanged, no backup made"
else
    backup="$env_file.bak-$(date -u +%Y%m%dT%H%M%SZ)"
    cp -p "$env_file" "$backup"
    echo "set-p22-6-env ($mode): backed up to $backup"
    chmod --reference="$env_file" "$tmp" 2>/dev/null || chmod 600 "$tmp"
    mv -f "$tmp" "$env_file"
    echo "set-p22-6-env ($mode): $env_file updated"
fi

echo "BOTS_* and BOOK_DEPTH_LEVELS lines now in $env_file:"
# The print-bots-env.sh filter plus BOOK_DEPTH_LEVELS: key=value lines, leading blanks and CRs removed.
grep -E '^[[:space:]]*(BOTS_[A-Z0-9_]+|BOOK_DEPTH_LEVELS)=' "$env_file" | sed -e 's/^[[:space:]]*//' -e 's/\r$//' \
    | LC_ALL=C sort || true
