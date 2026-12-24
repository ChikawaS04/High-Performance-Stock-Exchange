#!/usr/bin/env bash
# check-files.sh: static checks of everything deploy/ ships (P16-11). Run from anywhere in the repo:
#
#   bash deploy/test/check-files.sh
#
#  1. bash -n on every shell script under deploy/ and app/backend/docker/;
#  2. shellcheck on them when it is installed (says so when it is not; never installs it);
#  3. no CR in any file under deploy/ or app/backend/docker/, in the working tree and in an extract of
#     `git -c core.autocrlf=false archive HEAD` (what deploy.sh ships);
#  4. the P16-10 files: deploy/Caddyfile holds REPLACE_WITH_HASH, and neither it nor install-caddy.sh holds a
#     bcrypt string ($2a$, $2b$, $2y$);
#  5. credo-lib.sh's pure helpers on planted input: the log-line filters, the previous-tag and IMAGE_TAG messages,
#     the /health field readers, the asset, Caddy-mode, time-window and secret-value helpers, and the lock probe
#     (where flock exists; Git Bash has none);
#  6. the two Caddy access modes rendered by install-caddy.sh --render, and the HSTS value kept in step;
#  7. flood-client.mjs never staged for the server, and syntax-checked with node when it is installed;
#  8. every deploy.sh mode without its optional flags, under --dry-run: exit 0 and some output (set -e traps).
# CRs are counted with tr, never grep: Git Bash's grep cannot be trusted with a CR pattern. Both detectors are
# first proven on planted files (a CRLF file, a bcrypt-shaped string), so a pass is not a broken detector.
# Exit 1 on any failure.
set -uo pipefail

cd "$(git rev-parse --show-toplevel)" || exit 2
fails=0
ok()   { echo "PASS  $*"; }
bad()  { echo "FAIL  $*"; fails=$((fails + 1)); }
crs()  { tr -cd '\r' < "$1" | wc -c; }
has_bcrypt() {
    grep -qF -e '$2a$' -e '$2b$' -e '$2y$' "$1" || grep -qE '\$2[aby]\$[0-9]{2}\$[./A-Za-z0-9]{53}' "$1"
}

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Positive controls.
printf 'a\r\nb\r\n' > "$tmp/crlf.txt"
printf 'a\nb\n' > "$tmp/lf.txt"
printf 'credo %s\n' '$2a$14$abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0' > "$tmp/hash.txt"
if [ "$(crs "$tmp/crlf.txt")" -eq 2 ] && [ "$(crs "$tmp/lf.txt")" -eq 0 ] && has_bcrypt "$tmp/hash.txt" \
    && ! has_bcrypt "$tmp/lf.txt"; then
    ok "detectors find a planted CRLF file and a planted bcrypt string, and nothing in an LF file"
else
    bad "a detector does not work on its planted file; the checks below cannot be trusted"
fi

mapfile -t scripts < <(git ls-files --cached --others --exclude-standard -- 'deploy/*.sh' 'deploy/**/*.sh' 'app/backend/docker/*.sh' | sort -u)
for s in "${scripts[@]}"; do
    if bash -n "$s" 2> "$tmp/err"; then ok "bash -n $s"; else bad "bash -n $s: $(cat "$tmp/err")"; fi
done

if command -v shellcheck > /dev/null 2>&1; then
    for s in "${scripts[@]}"; do
        if shellcheck -x -S warning "$s"; then ok "shellcheck $s"; else bad "shellcheck $s"; fi
    done
else
    echo "SKIP  shellcheck is not installed"
fi

mapfile -t shipped < <(git ls-files --cached --others --exclude-standard -- deploy app/backend/docker | sort -u)
cr=()
for f in "${shipped[@]}"; do
    [ -f "$f" ] && [ "$(crs "$f")" -ne 0 ] && cr+=("$f")
done
[ "${#cr[@]}" -eq 0 ] && ok "no CR in the working tree (${#shipped[@]} files)" || bad "CR in the working tree: ${cr[*]}"

mkdir -p "$tmp/archive"
git -c core.autocrlf=false -c core.eol=lf archive --format=tar HEAD -- deploy app/backend/docker | tar -x -C "$tmp/archive"
cra=()
n=0
while IFS= read -r -d '' f; do
    n=$((n + 1))
    [ "$(crs "$f")" -ne 0 ] && cra+=("${f#"$tmp/archive/"}")
done < <(find "$tmp/archive" -type f -print0)
[ "${#cra[@]}" -eq 0 ] && ok "no CR in git archive HEAD of deploy/ and app/backend/docker/ ($n files, core.autocrlf=false)" \
    || bad "CR in the archive of HEAD: ${cra[*]}"

if [ -f deploy/Caddyfile ]; then
    n=$(grep -c 'REPLACE_WITH_HASH' deploy/Caddyfile || true)
    [ "$n" -ge 1 ] && ok "deploy/Caddyfile holds REPLACE_WITH_HASH ($n)" || bad "deploy/Caddyfile has no REPLACE_WITH_HASH"
else
    bad "deploy/Caddyfile is missing"
fi
for f in deploy/Caddyfile deploy/install-caddy.sh; do
    [ -f "$f" ] || { bad "$f is missing"; continue; }
    if has_bcrypt "$f"; then bad "$f contains a bcrypt string"; else ok "$f holds no bcrypt string"; fi
done

# 6. The two Caddy access modes (P16-13): both rendered by install-caddy.sh --render from the repo copy, which
#    must keep exactly one `import private` and one placeholder. caddy validate runs in the live check (it needs
#    the caddy binary); here the renders are checked as text.
n=$(grep -cE '^[[:space:]]*import[[:space:]]+(private|public)[[:space:]]*$' deploy/Caddyfile || true)
[ "$n" -eq 1 ] && grep -qE '^[[:space:]]*import[[:space:]]+private[[:space:]]*$' deploy/Caddyfile \
    && ok "deploy/Caddyfile has one access import line, and it is 'import private'" \
    || bad "deploy/Caddyfile must have exactly one access import line, 'import private'"
n=$(grep -c 'REPLACE_WITH_HASH' deploy/Caddyfile || true)
[ "$n" -eq 1 ] && ok "deploy/Caddyfile holds REPLACE_WITH_HASH exactly once" || bad "deploy/Caddyfile holds REPLACE_WITH_HASH $n times (want 1)"
planted='$2a$14$abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0'
if printf '%s\n' "$planted" | bash deploy/install-caddy.sh --render private --source deploy/Caddyfile --out "$tmp/private.caddy" > /dev/null \
    && bash deploy/install-caddy.sh --render public --source deploy/Caddyfile --out "$tmp/public.caddy" < /dev/null > /dev/null; then
    grep -qE '^[[:space:]]*import[[:space:]]+private[[:space:]]*$' "$tmp/private.caddy" && has_bcrypt "$tmp/private.caddy" \
        && ! grep -q REPLACE_WITH_HASH "$tmp/private.caddy" && ! grep -qE '^[[:space:]]*import[[:space:]]+public' "$tmp/private.caddy" \
        && ok "private render: imports private, holds the planted hash, no placeholder, no public import" \
        || bad "private render is wrong"
    grep -qE '^[[:space:]]*import[[:space:]]+public[[:space:]]*$' "$tmp/public.caddy" && ! has_bcrypt "$tmp/public.caddy" \
        && ! grep -qE '^[[:space:]]*import[[:space:]]+private' "$tmp/public.caddy" \
        && ok "public render: imports public, no import of private, no hash" || bad "public render is wrong"
    [ "$(diff "$tmp/public.caddy" deploy/Caddyfile | grep -c '^[<>]')" -eq 2 ] \
        && ok "public render differs from the repo copy in the import line only" || bad "public render changes more than the import line"
    [ "$(crs "$tmp/private.caddy")" -eq 0 ] && [ "$(crs "$tmp/public.caddy")" -eq 0 ] && ok "renders hold no CR" || bad "a render holds a CR"
else
    bad "install-caddy.sh --render failed"
fi
printf '%s\n' 'not-a-hash' | bash deploy/install-caddy.sh --render private --source deploy/Caddyfile --out "$tmp/bad.caddy" > /dev/null 2>&1 \
    && bad "--render private accepted a value that is not a bcrypt hash" || ok "--render private refuses a value that is not a bcrypt hash"
printf 'x {\n\timport private\n}\n' > "$tmp/foreign.caddy"
bash deploy/install-caddy.sh --render public --source "$tmp/foreign.caddy" --out "$tmp/bad.caddy" > /dev/null 2>&1 \
    && bad "--render accepted a source without the snippets and placeholder" || ok "--render refuses a source that is not the repo layout"
hsts_cf=$(sed -n -E 's/^[[:space:]]*header Strict-Transport-Security "([^"]*)"$/\1/p' deploy/Caddyfile)
hsts_srv=$(sed -n -E 's/^HSTS_EXPECTED="([^"]*)"$/\1/p' deploy/credo-server.sh)
hsts_inst=$(sed -n -E 's/^EXPECT_HSTS="([^"]*)"$/\1/p' deploy/install-caddy.sh)
[ -n "$hsts_cf" ] && [ "$hsts_cf" = "$hsts_srv" ] && [ "$hsts_cf" = "$hsts_inst" ] \
    && ok "HSTS value '$hsts_cf' is the same in the Caddyfile, credo-server.sh and install-caddy.sh" \
    || bad "HSTS values differ: Caddyfile '$hsts_cf', credo-server.sh '$hsts_srv', install-caddy.sh '$hsts_inst'"

# 7. The flood client runs on the PC only: deploy.sh stages named files, and none of them is flood-client.mjs.
if grep -nE 'STAGE|scp' deploy/deploy.sh | grep -q 'flood-client'; then bad "deploy.sh stages or copies flood-client.mjs"
else ok "flood-client.mjs is never staged or copied to the server"; fi
if command -v node > /dev/null 2>&1; then
    node --check deploy/flood-client.mjs 2> "$tmp/err" && ok "node --check deploy/flood-client.mjs" || bad "node --check flood-client.mjs: $(cat "$tmp/err")"
else
    echo "SKIP  node is not installed; flood-client.mjs not syntax-checked"
fi

# 8. Every deploy.sh mode without its optional flags, under --dry-run (P16-13 follow-up): each must exit 0 and
#    print something. Under set -e an assignment like cmd="...$( [ "$password" -eq 1 ] && echo x)" returns 1 when
#    the flag is absent and ends the script silently, which is how `deploy.sh --check` failed at acceptance step 3.
#    A dry run touches nothing remote (every ssh and scp line is printed instead), and the work folder it keeps
#    is removed here. CHECK_DEPLOY_SH points the row at another copy (used to prove it fails on the old line).
deploy_sh="${CHECK_DEPLOY_SH:-deploy/deploy.sh}"
dry_fail=""
n=0
while IFS= read -r m; do
    n=$((n + 1))
    # shellcheck disable=SC2086
    out=$(bash "$deploy_sh" $m --dry-run < /dev/null 2>&1); rc=$?
    for w in $(sed -n 's/^deploy.sh: dry run: work folder kept at //p' <<< "$out"); do
        case "$w" in /tmp/*|"${TMPDIR:-/tmp}"/*|"${TEMP:-/tmp}"/*) rm -rf "$w" ;; esac
    done
    if [ "$rc" -ne 0 ] || [ -z "$(grep -v 'work folder kept at' <<< "$out")" ]; then
        dry_fail="$dry_fail [$m: exit $rc, $(grep -vc 'work folder kept at' <<< "$out") line(s)]"
    fi
done <<'EOF'
--check
--restart-exchange
--crash-exchange --yes
--bounce-postgres --yes
--probe-ports
--drill
--flood
--caddy public
--caddy private
--tag 000000000000
--tag 000000000000 --force
EOF
if [ -z "$dry_fail" ]; then
    ok "$deploy_sh --dry-run: all $n modes without their optional flags exit 0 and print their lines"
else
    bad "$deploy_sh --dry-run: modes that failed or printed nothing:$dry_fail"
fi

# 5. The pure helpers of credo-lib.sh (Session G): the log-line filters on planted lines in the formats pinned by
#    ResendLogTest, CatchUpLogTest, ResendService and SessionController, with a logger prefix, and the
#    previous-tag and IMAGE_TAG messages on planted histories.
# shellcheck source=../credo-lib.sh
( CREDO_DIR="$tmp/credo" BENCH_ROOT="$tmp/bench"; . deploy/credo-lib.sh
  eq() { if [ "$2" = "$3" ]; then echo "PASS  $1"; else echo "FAIL  $1: got [$2], want [$3]"; fi; }
  p='2026-11-25 19:11:02.123 INFO  [resend] net.ResendService - '
  q='2026-11-25 19:11:03.456 INFO  [bots] participant.ParticipantClient - '
  log="${p}RESEND fromSeq 2864 to 3004: 141 frames to /172.30.0.10:41234 in 87 ms (read 141 events, 22560 bytes from position 458752)
${p}RESEND fromSeq 1 to 5: 5 frames to peer in 2 ms
${p}RESEND fromSeq 3494 from /172.30.0.10:4100 rejected: 4 resends already pending
${p}RESEND fromSeq 3494 from /172.30.0.10:4100: already caught up at seq 3493; nothing to resend
${q}MAKER caught up through seq 3350 in 412 ms (RESEND from seq 3178, 2 request(s), offline 6150 ms); trading resumes
${q}NOISE caught up through seq 3350 in 12 ms (RESEND from seq 3351, 1 request(s)); trading resumes
${q}MAKER lost its connection to ws://exchange:8080/ws (closed 1006); reconnecting
${q}INST lost its connection to ws://exchange:8080/ws (closed 1006); reconnecting
${q}MAKER lost its connection to ws://exchange:8080/ws (again); reconnecting
${p}Opening the session for business date 20261125 (ASML, tick 100, lot 1, scale 10000)
${p}Session open for business date 20261125
${p}Cleared business date 20261124: 812 fill(s), volume 1000, 5 obligation(s); balances and positions
${p}Session for business date 20261126 is open (recovered); trading resumes"
  eq "credo_resend_lines finds the 2 completions" "$(credo_resend_lines <<< "$log" | wc -l | tr -d ' ')" 2
  eq "credo_resend_lines keeps the read figures" "$(credo_resend_lines <<< "$log" | head -n 1)" \
     "RESEND fromSeq 2864 to 3004: 141 frames to /172.30.0.10:41234 in 87 ms (read 141 events, 22560 bytes from position 458752)"
  eq "credo_resend_busy_lines finds the 1 BUSY refusal" "$(credo_resend_busy_lines <<< "$log" | wc -l | tr -d ' ')" 1
  eq "credo_catchup_lines finds 2 catch-ups, names first" "$(credo_catchup_lines <<< "$log" | awk '{ print $1 }' | tr '\n' ' ')" "MAKER NOISE "
  eq "credo_catchup_lines keeps a line with no offline part" "$(credo_catchup_lines <<< "$log" | tail -n 1)" \
     "NOISE caught up through seq 3350 in 12 ms (RESEND from seq 3351, 1 request(s))"
  eq "credo_lost_names gives each bot once" "$(credo_lost_names <<< "$log" | tr '\n' ' ')" "INST MAKER "
  eq "credo_session_open_lines skips the Opening and Cleared lines" "$(credo_session_open_lines <<< "$log" | tr '\n' '|')" \
     "Session open for business date 20261125|Session for business date 20261126 is open (recovered)|"
  eq "filters print nothing and succeed on an empty log" "$(credo_resend_lines <<< ""; credo_catchup_lines <<< ""; echo rc=$?)" "rc=0"

  h="$tmp/history"
  : > "$h"
  eq "previous ok: no history file" "$(credo_previous_ok "$tmp/none" aaaaaaaaaaaa)" ""
  printf '%s\n' "2026-11-21T19:07:00Z bc8a03a54d09 attempt flyway=9 snapshot=2" "2026-11-21T19:08:00Z bc8a03a54d09 ok flyway=9 snapshot=2" \
      "2026-11-21T19:20:00Z bc8a03a54d09 attempt flyway=9 snapshot=2" "2026-11-21T19:21:00Z bc8a03a54d09 ok flyway=9 snapshot=2" > "$h"
  eq "previous ok: only the target recorded ok gives none" "$(credo_previous_ok "$h" bc8a03a54d09)" ""
  printf '%s\n' "t1 aaaaaaaaaaaa ok flyway=9 snapshot=2" "t2 bbbbbbbbbbbb ok flyway=9 snapshot=2" "t3 bbbbbbbbbbbb ok flyway=9 snapshot=2" > "$h"
  eq "previous ok: A, B, B again with target B gives A" "$(credo_previous_ok "$h" bbbbbbbbbbbb)" aaaaaaaaaaaa
  printf '%s\n' "t1 aaaaaaaaaaaa ok flyway=9 snapshot=2" "t2 cccccccccccc attempt flyway=9 snapshot=2" "t3 cccccccccccc failed flyway=9 snapshot=2" > "$h"
  eq "previous ok: a failed attempt is never named" "$(credo_previous_ok "$h" bbbbbbbbbbbb)" aaaaaaaaaaaa
  eq "previous ok: target C after its failure gives A" "$(credo_previous_ok "$h" cccccccccccc)" aaaaaaaaaaaa
  eq "tag note: same tag" "$(credo_tag_note bc8a03a54d09 bc8a03a54d09)" "IMAGE_TAG unchanged (bc8a03a54d09)"
  eq "tag note: other tag" "$(credo_tag_note aaaaaaaaaaaa bbbbbbbbbbbb)" "IMAGE_TAG set to bbbbbbbbbbbb (was aaaaaaaaaaaa)"
  eq "tag note: unset" "$(credo_tag_note "" bbbbbbbbbbbb)" "IMAGE_TAG set to bbbbbbbbbbbb (was unset)"

  # The compatibility floor, the rollback hint and the owner warning (P24-3).
  CREDO_ENV="$tmp/credo-floor.env"
  printf 'AUTH_ENFORCED=false\nDB_PASSWORD=PLANTEDSECRET\n' > "$CREDO_ENV"
  o="t1 aaaaaaaaaaaa ok flyway=15 snapshot=3"
  printf '%s\n' "$o" > "$h"
  eq "floor: no history" "$(credo_floor_of "$tmp/none" flyway) $(credo_floor_of "$tmp/none" journal 1)" "0 - 1 -"
  eq "floor: a history from before the journal field is schema 1" "$(credo_floor_of "$h" journal 1)" "1 -"
  eq "floor: the snapshot and its tag" "$(credo_floor_of "$h" snapshot)" "3 aaaaaaaaaaaa"
  eq "hint: no journal field anywhere needs no --force" "$(credo_rollback_hint "$h" aaaaaaaaaaaa 15 3 "")" "deploy/deploy.sh --tag aaaaaaaaaaaa"
  eq "owner warning: none before journal 2" "$(credo_owner_warning "$h" "")" ""
  printf '%s\n' "$o" "t2 bbbbbbbbbbbb attempt flyway=15 snapshot=3 journal=2" "t3 bbbbbbbbbbbb failed flyway=15 snapshot=3 journal=2" > "$h"
  eq "floor: an attempt that failed still sets the journal floor" "$(credo_floor_of "$h" journal 1)" "2 bbbbbbbbbbbb"
  eq "hint: an unlabelled image is below journal 2" "$(credo_rollback_hint "$h" aaaaaaaaaaaa 15 3 "")" \
     "deploy/deploy.sh --tag aaaaaaaaaaaa --force (it is below the compatibility floor V15, snapshot schema 3, journal schema 2, ownership 0, clearing 0)"
  eq "hint: an image of journal 2 is not" "$(credo_rollback_hint "$h" cccccccccccc 15 3 2)" "deploy/deploy.sh --tag cccccccccccc"
  eq "hint: an older migration still needs --force" "$(credo_rollback_hint "$h" cccccccccccc 14 3 2 | grep -c -e --force)" 1
  eq "owner warning: none for an image of journal 2" "$(credo_owner_warning "$h" 2)" ""
  warn="WARN a rollback below journal schema 2 reassigns every owner to participant 1 once AUTH_ENFORCED=true."
  eq "owner warning: not enforced" "$(credo_owner_warning "$h" "")" "$warn It is not true now, so unless it was true earlier every order is participant 1's already"
  printf 'AUTH_ENFORCED=true\nDB_PASSWORD=PLANTEDSECRET\n' > "$CREDO_ENV"
  eq "owner warning: enforced" "$(credo_owner_warning "$h" 1)" \
     "$warn It is true now, so such a rollback is refused: --force does not override that, only --force-reassign-owners beside it does"
  eq "hint: enforced, it names both flags" "$(credo_rollback_hint "$h" aaaaaaaaaaaa 15 3 "" | grep -c -e '--tag aaaaaaaaaaaa --force --force-reassign-owners (')" 1
  eq "hint: enforced, an image of journal 2 needs neither" "$(credo_rollback_hint "$h" cccccccccccc 15 3 2)" "deploy/deploy.sh --tag cccccccccccc"
  eq "hint: enforced, below the migrations only needs --force alone" "$(credo_rollback_hint "$h" cccccccccccc 14 3 2 | grep -c reassign)" 0

  # The ownership floor (P24-4): same schemas, so only the label tells the images apart.
  h4="$tmp/history4"
  printf '%s\n' "$o journal=2" "t2 dddddddddddd attempt flyway=15 snapshot=3 journal=2 ownership=1" > "$h4"
  eq "floor: a history from before the ownership field is 0" "$(credo_floor_of "$h" ownership)" "0 -"
  eq "floor: an attempt sets the ownership floor" "$(credo_floor_of "$h4" ownership)" "1 dddddddddddd"
  own="WARN a rollback below ownership 1 stops keeping participants apart once AUTH_ENFORCED=true."
  eq "ownership warning: none before ownership 1" "$(credo_ownership_warning "$h" "")" ""
  eq "ownership warning: none for an image of ownership 1" "$(credo_ownership_warning "$h4" 1)" ""
  eq "ownership warning: enforced" "$(credo_ownership_warning "$h4" "")" \
     "$own It is true now, so such a rollback is refused: --force does not override that, only --force-reassign-owners beside it does"
  eq "hint: enforced, an unlabelled image needs both flags" "$(credo_rollback_hint "$h4" aaaaaaaaaaaa 15 3 2 "")" \
     "deploy/deploy.sh --tag aaaaaaaaaaaa --force --force-reassign-owners (it is below the compatibility floor V15, snapshot schema 3, journal schema 2, ownership 1, clearing 0)"
  eq "hint: enforced, an image of ownership 1 needs neither" "$(credo_rollback_hint "$h4" dddddddddddd 15 3 2 1)" "deploy/deploy.sh --tag dddddddddddd"
  printf 'AUTH_ENFORCED=false\n' > "$CREDO_ENV"
  eq "ownership warning: not enforced" "$(credo_ownership_warning "$h4" 0)" \
     "$own It is not true now, so unless it was true earlier every order and connection is participant 1's"
  eq "hint: not enforced, an unlabelled image needs --force alone" "$(credo_rollback_hint "$h4" aaaaaaaaaaaa 15 3 2 "")" \
     "deploy/deploy.sh --tag aaaaaaaaaaaa --force (it is below the compatibility floor V15, snapshot schema 3, journal schema 2, ownership 1, clearing 0)"
  on=""
  for v in true TRUE '"true"' "'true'" 'true # S9' yes false '"false"' 'false # not yet' ''; do
      printf 'AUTH_ENFORCED=%s\n' "$v" > "$CREDO_ENV"; credo_auth_enforced && on="$on 1" || on="$on 0"
  done
  eq "enforced: quotes, case and comments read through, unknown counts as on" "$on" " 1 1 1 1 1 1 0 0 0 0"

  # The same through credo-server.sh itself: docker, stat and flock are stand-ins, so only the preflight is real.
  srv="$tmp/srv"; old=aaaaaaaaaaaa
  mkdir -p "$srv/bin" "$srv/credo/bundles/$old" "$srv/web/releases/$old"
  cat > "$srv/bin/docker" <<'STUB'
#!/usr/bin/env bash
# P24-6: the floor check reads the ledger count through the postgres container.
if [ "$1" = ps ]; then [ "${STUB_PG:-1}" = 1 ] && echo pgcontainer; exit 0; fi
if [ "$1" = exec ]; then
    case "$*" in *"count(*) FROM ledger_entry WHERE kind <> 'CLEARING'"*) ;; *) echo "STUB docker exec $*"; exit 97 ;; esac
    [ -n "${STUB_LEDGER:-}" ] || { echo 'psql: error: connection to server failed' >&2; exit 2; }
    echo "$STUB_LEDGER"; exit 0
fi
[ "$1 $2" = "image inspect" ] || { echo "STUB docker $1"; exit 97; }
case "$*" in
    *credo.sha*) echo aaaaaaaaaaaa0000 ;; *credo.flyway*) echo 15 ;; *credo.snapshot*) echo 3 ;;
    *credo.journal*) echo "${STUB_JOURNAL:-}" ;; *credo.ownership*) echo "${STUB_OWNERSHIP:-}" ;;
    *credo.clearing*) echo "${STUB_CLEARING:-}" ;;
esac
STUB
  printf '#!/usr/bin/env bash\ncase "$2" in %%a) echo 600 ;; *) id -un ;; esac\n' > "$srv/bin/stat"
  printf '#!/usr/bin/env bash\nexit 0\n' > "$srv/bin/flock"
  chmod +x "$srv/bin/"*
  printf 'AUTH_ENFORCED=\nDB_PASSWORD=\n' > "$srv/credo/bundles/$old/credo.env.example"
  attempt() {   # AUTH_ENFORCED value, then flags: what the preflight said, and whether anything was changed
      local v="$1" out said="" ; shift
      printf 'AUTH_ENFORCED=%s\nDB_PASSWORD=PLANTEDSECRET\n' "$v" > "$srv/credo/credo.env"
      cp "$h" "$srv/credo/deploy-history"
      out=$(PATH="$srv/bin:$PATH" CREDO_DIR="$srv/credo" CREDO_WEB_DIR="$srv/web" CREDO_UNIT_DIR="$srv/unit" BENCH_ROOT="$srv/bench" \
          bash deploy/credo-server.sh deploy --tag "$old" --stage "$srv/none" --rollback "$@" 2>&1)
      grep -q 'REFUSED' <<< "$out" && said="refused"
      grep -q 'going ahead because of --force' <<< "$out" && said="$said forced"
      grep -q 'Going ahead because of --force-reassign-owners' <<< "$out" && said="$said reassigning"
      grep -q 'gives every order and trade it replays, whoever owns it, to participant 1' <<< "$out" && said="$said says-what"
      grep -q 'WARN a rollback below journal schema 2' <<< "$out" && said="$said warned"
      grep -q 'does not keep participants apart: it sends every execution to every connection' <<< "$out" && said="$said says-apart"
      grep -q 'WARN a rollback below ownership 1' <<< "$out" && said="$said warned-apart"
      grep -q 'WARN a rollback below clearing 1 clears without the ledger' <<< "$out" && said="$said warned-ledger"
      grep -q 'entries would be left out of every opening it rolls forward' <<< "$out" && said="$said says-ledger"
      grep -q 'Going ahead because of --force-ignore-ledger' <<< "$out" && said="$said ignoring"
      grep -q 'the ledger cannot be read to show it holds no entry' <<< "$out" && said="$said unreadable"
      grep -q 'PLANTEDSECRET' <<< "$out" && said="$said LEAKED"
      if [ "${said#refused}" != "$said" ]; then   # a refusal comes before any change
          { grep -q 'STUB docker' <<< "$out" || ! cmp -s "$h" "$srv/credo/deploy-history"; } && said="$said BUT-CHANGED"
      fi
      echo "$said"
  }
  eq "rollback, not enforced: refused without --force" "$(attempt false)" "refused warned"
  eq "rollback, not enforced: --force goes ahead with the warning" "$(attempt false --force)" " forced warned"
  eq "rollback, enforced: refused" "$(attempt true)" "refused says-what warned"
  eq "rollback, enforced: --force alone is refused" "$(attempt true --force)" "refused says-what warned"
  eq "rollback, enforced in quotes: --force alone is refused" "$(attempt '"true"' --force)" "refused says-what warned"
  eq "rollback, enforced: --force-reassign-owners without --force is refused" "$(attempt true --force-reassign-owners | grep -c '^refused')" 1
  eq "rollback, enforced: both flags go ahead and say what happens" "$(attempt true --force --force-reassign-owners)" " forced reassigning says-what warned"
  # P24-4: the target reads owners (journal 2) but does not keep participants apart, as eab35e080c83.
  h3="$h"; h="$h4"; export STUB_JOURNAL=2
  eq "rollback below ownership, not enforced: refused without --force" "$(attempt false)" "refused warned-apart"
  eq "rollback below ownership, not enforced: --force goes ahead with the warning" "$(attempt false --force)" " forced warned-apart"
  eq "rollback below ownership, enforced: refused" "$(attempt true)" "refused says-apart warned-apart"
  eq "rollback below ownership, enforced: --force alone is refused" "$(attempt true --force)" "refused says-apart warned-apart"
  eq "rollback below ownership, enforced: --force-reassign-owners alone is refused" "$(attempt true --force-reassign-owners | grep -c '^refused')" 1
  eq "rollback below ownership, enforced: both flags go ahead and say what happens" "$(attempt true --force --force-reassign-owners)" \
     " forced reassigning says-apart warned-apart"
  eq "a target of ownership 1 is not refused, enforced" "$(STUB_OWNERSHIP=1 attempt true)" ""
  added=$(HISTORY="$srv/added"; eval "$(sed -n '/^history_add() {/,/^}/p' deploy/credo-server.sh)"
      history_add "$old" attempt 16 3 2 1 1; history_add "$old" ok 16 3 2 "" ""; cut -d' ' -f2- "$HISTORY" | tr '\n' '|')
  eq "history: the ownership and clearing are recorded, and none counts as 0" "$added" \
     "$old attempt flyway=16 snapshot=3 journal=2 ownership=1 clearing=1|$old ok flyway=16 snapshot=3 journal=2 ownership=0 clearing=0|"
  eq "history: each state of a deploy passes the ownership and clearing on" \
     "$(grep -c 'history_add "$tag" .* "$ownership" "$clearing"$' deploy/credo-server.sh)" 3
  export STUB_JOURNAL=
  eq "rollback below both, enforced: says both" "$(attempt true --force)" "refused says-what warned says-apart warned-apart"
  unset STUB_JOURNAL; h="$h3"

  # The clearing floor (P24-6): an image of clearing 0 rolls forward without the ledger, so the ledger is counted.
  h6="$tmp/history6"
  printf '%s\n' "$o journal=2 ownership=1" "t2 eeeeeeeeeeee attempt flyway=17 snapshot=3 journal=2 ownership=1 clearing=1" > "$h6"
  eq "floor: a history from before the clearing field is 0" "$(credo_floor_of "$h4" clearing)" "0 -"
  eq "floor: an attempt sets the clearing floor" "$(credo_floor_of "$h6" clearing)" "1 eeeeeeeeeeee"
  printf 'AUTH_ENFORCED=false\n' > "$CREDO_ENV"
  eq "below clearing: an unlabelled image" "$(credo_below_clearing "$h6" "" && echo y || echo n)" y
  eq "below clearing: an image of clearing 1 is not" "$(credo_below_clearing "$h6" 1 && echo y || echo n)" n
  eq "below clearing: no floor yet, nothing is" "$(credo_below_clearing "$h4" "" && echo y || echo n)" n
  led="WARN a rollback below clearing 1 clears without the ledger: every deposit, withdrawal or other admin entry dated into a date it clears is left out of the next opening for good, silently."
  eq "clearing warning: none for an image of clearing 1" "$(credo_clearing_warning "$h6" 1 3)" ""
  eq "clearing warning: an empty ledger" "$(credo_clearing_warning "$h6" "" 0)" "$led The ledger holds no such entry now, so it rolls forward as this venue would"
  eq "clearing warning: entries" "$(credo_clearing_warning "$h6" "" 3)" \
     "$led The ledger holds 3 such entries now, so such a rollback is refused: --force does not override that, only --force-ignore-ledger beside it does"
  eq "clearing warning: unreadable" "$(credo_clearing_warning "$h6" "" unknown)" "$led The ledger cannot be read now, so such a rollback is refused"
  eq "hint: an empty ledger needs --force alone" "$(credo_rollback_hint "$h6" aaaaaaaaaaaa 17 3 2 1 "" 0)" \
     "deploy/deploy.sh --tag aaaaaaaaaaaa --force (it is below the compatibility floor V17, snapshot schema 3, journal schema 2, ownership 1, clearing 1)"
  eq "hint: entries need --force-ignore-ledger" "$(credo_rollback_hint "$h6" aaaaaaaaaaaa 17 3 2 1 "" 4 | grep -c -e '--tag aaaaaaaaaaaa --force --force-ignore-ledger (')" 1
  eq "hint: an image of clearing 1 needs none" "$(credo_rollback_hint "$h6" eeeeeeeeeeee 17 3 2 1 1 4)" "deploy/deploy.sh --tag eeeeeeeeeeee"
  h3="$h"; h="$h6"; export STUB_JOURNAL=2 STUB_OWNERSHIP=1
  # The stub's labels say flyway 15, so every attempt below is also below V17: --force is needed in any case.
  # The deploy's own report (DEPLOYED and a failed /health) reads the count once for both the hint and the warning:
  # a warning without it says the ledger cannot be read while the hint beside it was built from a count.
  eq "every rollback report gives the warning the count the hint used" \
     "$(grep -c 'rollback_warning "$previous" "$ledger"$' deploy/credo-server.sh) $(grep -cE 'rollback_warning "[$](previous|tag)"$' deploy/credo-server.sh)" "2 0"
  eq "every rollback_cmd call passes the ledger count" \
     "$(grep -cE 'rollback_cmd "[$]previous" "[$]ledger"' deploy/credo-server.sh) $(grep -cE 'rollback_cmd "[$][a-z]+"[)]' deploy/credo-server.sh)" "2 0"
  eq "rollback below clearing, empty ledger: refused without --force" "$(STUB_LEDGER=0 attempt false)" "refused warned-ledger"
  eq "rollback below clearing, empty ledger: --force goes ahead with the warning" "$(STUB_LEDGER=0 attempt false --force)" " forced warned-ledger"
  eq "rollback below clearing, entries: --force alone is refused" "$(STUB_LEDGER=2 attempt false --force)" "refused warned-ledger says-ledger"
  eq "rollback below clearing, entries: --force-ignore-ledger alone is refused" \
     "$(STUB_LEDGER=2 attempt false --force-ignore-ledger | grep -c '^refused')" 1
  eq "rollback below clearing, entries: both flags go ahead and say what happens" "$(STUB_LEDGER=2 attempt true --force --force-ignore-ledger)" \
     " forced warned-ledger says-ledger ignoring"
  eq "rollback below clearing, psql fails: refused even with both flags" "$(attempt false --force --force-ignore-ledger)" \
     "refused warned-ledger unreadable"
  eq "rollback below clearing, no postgres container: refused even with both flags" \
     "$(STUB_PG=0 STUB_LEDGER=0 attempt false --force --force-ignore-ledger)" "refused warned-ledger unreadable"
  eq "rollback below clearing: the refusal says why it cannot read" \
     "$(cp "$h" "$srv/credo/deploy-history"; printf 'AUTH_ENFORCED=false\nDB_PASSWORD=PLANTEDSECRET\n' > "$srv/credo/credo.env"
        PATH="$srv/bin:$PATH" CREDO_DIR="$srv/credo" CREDO_WEB_DIR="$srv/web" CREDO_UNIT_DIR="$srv/unit" BENCH_ROOT="$srv/bench" \
        bash deploy/credo-server.sh deploy --tag "$old" --stage "$srv/none" --rollback --force 2>&1 | grep -c 'psql failed: psql: error: connection to server failed')" 1
  eq "a target of clearing 1 is not asked about the ledger" "$(STUB_CLEARING=1 attempt false --force)" " forced"
  unset STUB_JOURNAL STUB_OWNERSHIP; h="$h3"
  dry=$(bash deploy/deploy.sh --tag "$old" --force --force-ignore-ledger --dry-run 2>&1)
  rm -rf "$(sed -n 's/^deploy.sh: dry run: work folder kept at //p' <<< "$dry")"
  eq "deploy.sh passes --force-ignore-ledger on" "$(grep -c -e '--rollback.*--force --force-ignore-ledger' <<< "$dry")" 1
  dry=$(bash deploy/deploy.sh --tag "$old" --force --force-reassign-owners --dry-run 2>&1)
  rm -rf "$(sed -n 's/^deploy.sh: dry run: work folder kept at //p' <<< "$dry")"
  eq "deploy.sh passes both flags on" "$(grep -c -e '--rollback.*--force --force-reassign-owners' <<< "$dry")" 1
  rm -f "$CREDO_ENV"
  eq "owner warning: no credo.env reads as not enforced" "$(credo_owner_warning "$h" 1 | grep -c 'It is not true now')" 1
  eq "credo_env_get still refuses a secret" "$(credo_env_get DB_PASSWORD 2> /dev/null; echo "rc=$?")" "rc=2"
  eq "the journal schema version deploy.sh reads" "$(grep -o -E 'version="[0-9]+"' app/backend/src/main/resources/sbe/exchange-schema.xml | head -n 1)" 'version="2"'
  eq "deploy.sh labels and records it" "$(grep -c -e 'credo.journal=\$journal' -e 'journal=%s' deploy/deploy.sh)" 2
  eq "deploy.sh stamps the ownership level the floor asks for" "$(sed -n 's/^OWNERSHIP=//p' deploy/deploy.sh)" "$CREDO_OWNERSHIP_SCOPED"
  eq "deploy.sh labels and records the ownership" "$(grep -c -e 'credo.ownership=\$OWNERSHIP' -e 'ownership=%s' deploy/deploy.sh)" 2
  eq "deploy.sh stamps the clearing level the floor asks for" "$(sed -n 's/^CLEARING=//p' deploy/deploy.sh)" "$CREDO_CLEARING_LEDGER"
  eq "deploy.sh labels and records the clearing" "$(grep -c -e 'credo.clearing=\$CLEARING' -e 'clearing=%s' deploy/deploy.sh)" 2

  hj='{"status":"UP","journal":{"inbound":{"recordingId":0,"startPosition":0,"recordedPosition":99,"bytesOnDisk":1},"outbound":{"recordingId":1,"startPosition":1048576,"recordedPosition":5242880,"bytesOnDisk":4194304},"retention":{}},"businessDate":20261125}'
  eq "outbound field: startPosition, not the inbound one" "$(credo_outbound_field "$hj" startPosition)" 1048576
  eq "outbound field: recordedPosition" "$(credo_outbound_field "$hj" recordedPosition)" 5242880
  eq "json num: businessDate" "$(credo_json_num "$hj" businessDate)" 20261125

  # P16-13 helpers.
  h2='{"running":true,"session":"OPEN","businessDate":20261125,"reporter":{"state":"BACKING_OFF","inboundSeq":7,"outboundSeq":9,"outboundLag":12},"clearing":{"state":"IDLE","lastClearedDate":20261124,"pendingDate":null,"heldBy":null},"access":{"connections":{"public":1,"exempt":5,"clients":1,"idleClients":0},"framesDropped":{"channel":452,"client":0,"public":0},"closed1008":1}}'
  eq "obj field: reporter.state (not clearing's)" "$(credo_obj_field "$h2" reporter state)" BACKING_OFF
  eq "obj field: reporter.outboundLag" "$(credo_obj_field "$h2" reporter outboundLag)" 12
  eq "obj field: clearing.state" "$(credo_obj_field "$h2" clearing state)" IDLE
  eq "obj field: clearing.pendingDate null" "$(credo_obj_field "$h2" clearing pendingDate)" null
  eq "obj field: connections.exempt" "$(credo_obj_field "$h2" connections exempt)" 5
  eq "obj field: framesDropped.channel" "$(credo_obj_field "$h2" framesDropped channel)" 452
  eq "obj field: an absent object gives nothing" "$(credo_obj_field "$h2" database state)" ""
  idx='<script type="module" crossorigin src="/assets/index-DMUzTTfU.js"></script>
  <link rel="stylesheet" crossorigin href="/assets/index-Cks-PT2Q.css"><link rel="icon" href="/favicon.svg">'
  eq "index assets: the js and the css, not the icon" "$(credo_index_assets <<< "$idx" | tr '\n' ' ')" "/assets/index-DMUzTTfU.js /assets/index-Cks-PT2Q.css "
  printf '(private) {\n}\nsite {\n\timport public\n}\n' > "$tmp/mode.caddy"
  eq "caddy mode: public" "$(credo_caddy_mode "$tmp/mode.caddy")" public
  eq "caddy mode: the repo copy is private" "$(credo_caddy_mode deploy/Caddyfile)" private
  printf 'site {\n\tbasic_auth {\n\t}\n}\n' > "$tmp/old.caddy"
  eq "caddy mode: the P16-10 layout has none" "$(credo_caddy_mode "$tmp/old.caddy")" ""
  eq "caddy mode: a missing file has none" "$(credo_caddy_mode "$tmp/none.caddy")" ""
  w=""; for t in 0349 0350 0500 0629 0630 2300; do credo_in_quiet_window "$t" && w="$w $t:in" || w="$w $t:out"; done
  eq "quiet window 03:50 to 06:30 UTC" "$w" " 0349:out 0350:in 0500:in 0629:in 0630:out 2300:out"
  mkdir -p "$tmp/credo" "$tmp/scan"
  CREDO_ENV="$tmp/credo/credo.env"
  printf 'ALPACA_KEY_ID=PKTESTKEYID123\nALPACA_SECRET_KEY=\nOTHER=x\n' > "$CREDO_ENV"
  printf 'nothing here\n' > "$tmp/scan/a.js"
  credo_scan_secret_values "$tmp/scan"; eq "secret scan: absent value gives 1" "$?" 1
  printf 'x PKTESTKEYID123 y\n' > "$tmp/scan/b.js"
  out=$(credo_scan_secret_values "$tmp/scan"; echo "rc=$?")
  eq "secret scan: a present value gives 0 and prints nothing" "$out" "rc=0"
  printf 'ALPACA_KEY_ID=\nALPACA_SECRET_KEY=\n' > "$CREDO_ENV"
  credo_scan_secret_values "$tmp/scan"; eq "secret scan: no value set gives 2" "$?" 2
  CREDO_ENV="$tmp/credo/credo.env"

  mkdir -p "$tmp/locks"
  lk="$tmp/locks/l"
  credo_lock_held "$lk" && echo "FAIL  lock: a missing file reads as held" || echo "PASS  lock: a missing file is free"
  if ! command -v flock > /dev/null 2>&1; then
      echo "SKIP  lock probes: flock is not installed here (Git Bash); the live check runs them on Linux"
      exit 0
  fi
  : > "$lk"
  credo_lock_held "$lk" && echo "FAIL  lock: an unheld file reads as held" || echo "PASS  lock: an unheld file is free"
  exec 6> "$lk"; flock -n 6
  ( credo_lock_held "$lk" ) && echo "PASS  lock: a held file reads as held" || echo "FAIL  lock: a held file reads as free"
  exec 6>&-
  credo_lock_held "$lk" && echo "FAIL  lock: still held after release" || echo "PASS  lock: free again after release"
) > "$tmp/lib.out" 2>&1
cat "$tmp/lib.out"
fails=$((fails + $(grep -c '^FAIL' "$tmp/lib.out" || true)))

# P24-7a-2: the env script adds what is missing, keeps what is there, and prints no value.
if [ "$(id -u)" -eq 0 ]; then
  echo "SKIP  set-p24-7a-2-env: it refuses to run as root"
else
  envf="$tmp/p247a2.env"
  printf 'A=1\nALPACA_SECRET_KEY=SECRETVALUE\n  DEMO_START_CASH=777\n' > "$envf"
  out=$(bash "deploy/set-p24-7a-2-env.sh" "$envf" 2>&1); rc=$?
  [ "$rc" -eq 0 ] && [ "$(cat "$envf")" = "$(printf 'A=1\nALPACA_SECRET_KEY=SECRETVALUE\n  DEMO_START_CASH=777\nDEMO_START_POSITION=')" ] \
    && ok "set-p24-7a-2-env adds the missing key and changes no other line" || bad "set-p24-7a-2-env: rc=$rc or wrong file"
  case "$out" in *SECRETVALUE*|*777*) bad "set-p24-7a-2-env prints a value" ;; *) ok "set-p24-7a-2-env prints key names only" ;; esac
  [ "$(ls "$envf".bak-* 2>/dev/null | wc -l)" -eq 1 ] && ok "set-p24-7a-2-env makes one backup" || bad "set-p24-7a-2-env: backup"
  bash "deploy/set-p24-7a-2-env.sh" "$envf" > /dev/null 2>&1
  [ "$(ls "$envf".bak-* 2>/dev/null | wc -l)" -eq 1 ] && ok "set-p24-7a-2-env run again changes nothing" || bad "set-p24-7a-2-env is not idempotent"
fi

echo
[ "$fails" -eq 0 ] && { echo "check-files: all passed"; exit 0; }
echo "check-files: $fails failed"; exit 1
