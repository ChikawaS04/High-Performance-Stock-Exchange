#!/usr/bin/env bash
# set-p24-7a-2-env.sh: adds the P24-7a-2 demo keys to the server's credo.env, before deploy.sh ships the P24-7a-2
# image (the new keys must be on the server first, or check_env_keys refuses the deploy). DEMO_START_CASH and
# DEMO_START_POSITION are what CREDO Demo's account is reset to, in whole dollars and shares; blank means the venue's
# default, 1000000 and 200. They act only while AUTH_ENFORCED=true. Neither is a secret.
#
#   scp deploy/set-p24-7a-2-env.sh david@<server>:/tmp/ && ssh david@<server> bash /tmp/set-p24-7a-2-env.sh
#
# No --revert: an older image ignores the DEMO_* lines, and the rollback's check_env_keys only warns about them
# ("credo.env has keys this tag's example does not name").
#
# For each key below: a line that is present is left as it is, whatever its value; a missing key is added at the end,
# blank. Every other line is left exactly as it is. Before the first change it copies credo.env to
# credo.env.bak-<UTC timestamp> (mode kept). Idempotent: with every key present nothing is written and no backup is
# made. Prints key names only, never a value from credo.env. Restarts nothing: deploy.sh restarts the stack with the
# image it deploys right after.
#
# Argument, optional: the credo.env to edit (default $CREDO_DIR/credo.env, CREDO_DIR default /opt/credo).
set -euo pipefail

env_file="${1:-${CREDO_DIR:-/opt/credo}/credo.env}"

SETTINGS=(
    DEMO_START_CASH=
    DEMO_START_POSITION=
)

die() { echo "set-p24-7a-2-env: $*" >&2; exit 2; }

[ "$(id -u)" -ne 0 ] || die "run as david, not root (credo.env must stay owned by david)"
[ -f "$env_file" ] || die "$env_file is missing"
[ -r "$env_file" ] && [ -w "$env_file" ] || die "cannot read and write $env_file (run as david)"

dir="$(dirname "$env_file")"
tmp="$dir/.$(basename "$env_file").p24-7a-2.tmp"
trap 'rm -f "$tmp"' EXIT

# One pass: every line is printed as read. Keys never seen are appended at the end, in the order above.
( umask 077
  printf '%s\n' "${SETTINGS[@]}" | awk '
      NR == FNR { i = index($0, "="); key = substr($0, 1, i - 1); want[key] = $0; order[++n] = key; next }
      {
          line = $0
          sub(/^[[:space:]]+/, "", line)
          i = index(line, "=")
          if (i > 0) seen[substr(line, 1, i - 1)] = 1
          print
      }
      END { for (k = 1; k <= n; k++) if (!(order[k] in seen)) print want[order[k]] }
  ' - "$env_file" > "$tmp" )

if cmp -s "$tmp" "$env_file"; then
    echo "set-p24-7a-2-env: every key already there; $env_file unchanged, no backup made"
else
    backup="$env_file.bak-$(date -u +%Y%m%dT%H%M%SZ)"
    cp -p "$env_file" "$backup"
    echo "set-p24-7a-2-env: backed up to $backup"
    chmod --reference="$env_file" "$tmp" 2>/dev/null || chmod 600 "$tmp"
    mv -f "$tmp" "$env_file"
    echo "set-p24-7a-2-env: $env_file updated"
fi

# Key names only: no value is read out.
echo "DEMO_* keys now in $env_file:"
grep -E '^[[:space:]]*DEMO_[A-Z0-9_]+=' "$env_file" | sed -e 's/^[[:space:]]*//' -e 's/=.*$//' | LC_ALL=C sort || true
