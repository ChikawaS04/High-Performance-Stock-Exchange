#!/usr/bin/env bash
# set-p24-2-env.sh: adds the P24-2 authentication keys to the server's credo.env, before deploy.sh ships the
# P24-2 image (the new keys must be on the server first, or check_env_keys refuses the deploy). The keys are every
# AUTH_* key of deploy/credo.env.example: AUTH_ENFORCED=false (the venue reads it and shows it in /health; nothing
# acts on it before P24-3), AUTH_ALLOWED_ORIGINS=https://davidsexchange.com (the only origin a POST to /auth is
# accepted from), and every other AUTH_* key blank, which means the venue's default. None of them is a secret.
#
#   scp deploy/set-p24-2-env.sh david@<server>:/tmp/ && ssh david@<server> bash /tmp/set-p24-2-env.sh
#
# No --revert: an older image ignores the AUTH_* lines, and the rollback's check_env_keys only warns about them
# ("credo.env has keys this tag's example does not name").
#
# For each key below: the line is replaced if the key is present (every line of it, in place), added at the end
# if it is missing. Every other line is left exactly as it is. Before the first change it copies credo.env to
# credo.env.bak-<UTC timestamp> (mode kept). Idempotent: when every key already holds its value nothing is written
# and no backup is made. Prints key names only, never a value from credo.env. Restarts nothing: deploy.sh
# restarts the stack with the image it deploys right after.
#
# Argument, optional: the credo.env to edit (default $CREDO_DIR/credo.env, CREDO_DIR default /opt/credo).
set -euo pipefail

env_file="${1:-${CREDO_DIR:-/opt/credo}/credo.env}"

SETTINGS=(
    AUTH_ENFORCED=false
    AUTH_ALLOWED_ORIGINS=https://davidsexchange.com
    AUTH_SESSION_IDLE_MS=
    AUTH_SESSION_MAX_MS=
    AUTH_ADMIN_IDLE_MS=
    AUTH_ADMIN_MAX_MS=
    AUTH_DEMO_IDLE_MS=
    AUTH_DEMO_MAX_MS=
    AUTH_DEMO_RATE_PER_HOUR=
    AUTH_SETUP_LINK_TTL_MS=
    AUTH_LOGIN_RATE=
    AUTH_LOGIN_BURST=
    AUTH_EMAIL_RATE=
    AUTH_EMAIL_BURST=
    AUTH_PUBLIC_RATE=
    AUTH_PUBLIC_BURST=
    AUTH_LOCKOUT_FAILURES=
    AUTH_LOCKOUT_MS=
)

die() { echo "set-p24-2-env: $*" >&2; exit 2; }

[ "$(id -u)" -ne 0 ] || die "run as david, not root (credo.env must stay owned by david)"
[ -f "$env_file" ] || die "$env_file is missing"
[ -r "$env_file" ] && [ -w "$env_file" ] || die "cannot read and write $env_file (run as david)"

dir="$(dirname "$env_file")"
tmp="$dir/.$(basename "$env_file").p24-2.tmp"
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
    echo "set-p24-2-env: every key already set; $env_file unchanged, no backup made"
else
    backup="$env_file.bak-$(date -u +%Y%m%dT%H%M%SZ)"
    cp -p "$env_file" "$backup"
    echo "set-p24-2-env: backed up to $backup"
    chmod --reference="$env_file" "$tmp" 2>/dev/null || chmod 600 "$tmp"
    mv -f "$tmp" "$env_file"
    echo "set-p24-2-env: $env_file updated"
fi

# Key names only: no value is read out.
echo "AUTH_* keys now in $env_file:"
grep -E '^[[:space:]]*AUTH_[A-Z0-9_]+=' "$env_file" | sed -e 's/^[[:space:]]*//' -e 's/=.*$//' | LC_ALL=C sort || true
