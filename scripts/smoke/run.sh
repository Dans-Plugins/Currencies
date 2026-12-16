#!/usr/bin/env bash
# Live-server smoke test for Currencies.
#
# Boots a real Paper server with Medieval Factions and the Currencies jar under test, drives every
# Currencies command with mineflayer bot players and RCON, restarts the server twice to check that
# currencies, balances, descriptions and retirement persist, and records every exception the server
# logs against the step that caused it.
#
# Usage: scripts/smoke/run.sh [--jar PATH] [--suite smoke|adversarial] [--seed auto|always|never] [--keep]
#
#   --suite NAME   "killloop": adv-setup, then KILLS (default 10) rounds of SIGKILL in a storm of mints and coinpurse moves,
#                  a conservation check after each restart; KILLLOOP_DISKFULL=1 (root) adds a final round with a full disk.
#                  "smoke" (default): every command, two restarts. "adversarial": races, item abuse,
#                  faction events, /stop and SIGKILL with coinpurses open, and a coin conservation
#                  check after every scenario (see adversarial.js). The adversarial suite runs with
#                  currencies.powerCostEnabled off unless SMOKE_POWER_COST=true.
#   --jar PATH     Currencies jar to test (default: ./gradlew shadowJar, then build/libs/*-all.jar)
#   --seed MODE    When /currency create fails on the jar under test, the later command checks have
#                  no currency to work on. "auto" (default) then creates the currency with the
#                  Currencies release in SEED_VERSION, swaps the jar under test back in and carries
#                  on, so every other command is still exercised. "always" seeds even when create
#                  works; "never" skips the seed and lets the dependent checks fail.
#   --keep         Leave the server directory in place afterwards (it is always kept on failure).
#
# Environment (all optional):
#   MC_VERSION=1.21.11  MF_VERSION=11.2.0  SEED_VERSION=3.4.0
#   SMOKE_PORT=25631  SMOKE_RCON_PORT=25632  SMOKE_JAVA=java (must be Java 21+ for 1.21.11)
#   SMOKE_CACHE=~/.cache/currencies-smoke   SMOKE_DIR=build/smoke
#   SMOKE_POWER_COST=false (turn currencies.powerCostEnabled off for every boot)
#   SMOKE_BOOT_TIMEOUT=1200 (seconds to wait for each boot)
#
# Output: $SMOKE_DIR/report.md (pass/fail table and every exception with its step), plus
# results.jsonl and the server logs. Exit status is non-zero when any check failed or any exception
# was logged.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"

MC_VERSION="${MC_VERSION:-1.21.11}"
MF_VERSION="${MF_VERSION:-11.2.0}"
SEED_VERSION="${SEED_VERSION:-3.4.0}"
SMOKE_PORT="${SMOKE_PORT:-25631}"
SMOKE_RCON_PORT="${SMOKE_RCON_PORT:-25632}"
SMOKE_CACHE="${SMOKE_CACHE:-$HOME/.cache/currencies-smoke}"
SMOKE_DIR="${SMOKE_DIR:-$REPO/build/smoke}"
SMOKE_JAVA="${SMOKE_JAVA:-}"
RCON_PASS="smoke-$$"

JAR=""
SUITE="smoke"
SEED="auto"
KEEP=0
while [ $# -gt 0 ]; do
  case "$1" in
    --jar) JAR="$(realpath "$2")"; shift 2 ;;
    --suite) SUITE="$2"; shift 2 ;;
    --seed) SEED="$2"; shift 2 ;;
    --keep) KEEP=1; shift ;;
    -h|--help) sed -n '2,32p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

log() { echo "[smoke] $*"; }
case "$SUITE" in smoke|adversarial|killloop) ;; *) echo "unknown suite: $SUITE" >&2; exit 2 ;; esac
if [ "$SUITE" = adversarial ] || [ "$SUITE" = killloop ]; then SMOKE_POWER_COST="${SMOKE_POWER_COST:-false}"; fi
# A throwaway test server has no business sending usage reports.
export TRACE_USAGE_REPORTING="${TRACE_USAGE_REPORTING:-off}"

# ---- Java ------------------------------------------------------------------------------------
java_major() { "$1" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1; }
if [ -z "$SMOKE_JAVA" ]; then
  for c in java /usr/lib/jvm/java-21-openjdk-amd64/bin/java /usr/lib/jvm/java-25-openjdk-amd64/bin/java; do
    command -v "$c" >/dev/null 2>&1 || [ -x "$c" ] || continue
    if [ "$(java_major "$c")" -ge 21 ] 2>/dev/null; then SMOKE_JAVA="$c"; break; fi
  done
fi
[ -n "$SMOKE_JAVA" ] || { echo "Java 21+ not found; set SMOKE_JAVA" >&2; exit 2; }
log "java: $SMOKE_JAVA ($(java_major "$SMOKE_JAVA"))"

# ---- Ports -----------------------------------------------------------------------------------
for p in "$SMOKE_PORT" "$SMOKE_RCON_PORT"; do
  if (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then
    echo "port $p is already in use; set SMOKE_PORT / SMOKE_RCON_PORT" >&2; exit 2
  fi
done

# ---- Jars ------------------------------------------------------------------------------------
mkdir -p "$SMOKE_CACHE"
if [ -z "$JAR" ]; then
  log "building Currencies (shadowJar)"
  (cd "$REPO" && ./gradlew shadowJar --console=plain -q)
  JAR="$(ls -t "$REPO"/build/libs/*-all.jar | head -1)"
fi
[ -f "$JAR" ] || { echo "jar not found: $JAR" >&2; exit 2; }
log "jar under test: $JAR"

fetch() { # url dest
  [ -s "$2" ] && return 0
  log "downloading $(basename "$2")"
  curl -fsSL -A 'currencies-smoke-test' -o "$2.part" "$1" && mv "$2.part" "$2"
}
PAPER="$SMOKE_CACHE/paper-$MC_VERSION.jar"
if [ ! -s "$PAPER" ]; then
  url="$(curl -fsSL -A 'currencies-smoke-test' "https://fill.papermc.io/v3/projects/paper/versions/$MC_VERSION/builds/latest" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["downloads"]["server:default"]["url"])')"
  fetch "$url" "$PAPER"
fi
MF_JAR="$SMOKE_CACHE/medieval-factions-$MF_VERSION-all.jar"
fetch "https://github.com/Dans-Plugins/Medieval-Factions/releases/download/v$MF_VERSION/medieval-factions-$MF_VERSION-all.jar" "$MF_JAR"
SEED_JAR="$SMOKE_CACHE/currencies-$SEED_VERSION-all.jar"
if [ "$SEED" != never ]; then
  fetch "https://github.com/Dans-Plugins/Currencies/releases/download/v$SEED_VERSION/currencies-$SEED_VERSION-all.jar" "$SEED_JAR"
fi

# ---- Node dependencies -----------------------------------------------------------------------
if [ ! -d "$HERE/node_modules/mineflayer" ]; then
  log "installing mineflayer"
  (cd "$HERE" && npm ci --silent --no-audit --no-fund)
fi

# ---- Server directory ------------------------------------------------------------------------
SERVER="$SMOKE_DIR/server"
rm -rf "$SMOKE_DIR"
mkdir -p "$SERVER/plugins"
: > "$SMOKE_DIR/results.jsonl"
echo "eula=true" > "$SERVER/eula.txt"
cat > "$SERVER/server.properties" <<EOF
server-port=$SMOKE_PORT
server-ip=127.0.0.1
online-mode=false
enable-rcon=true
rcon.port=$SMOKE_RCON_PORT
rcon.password=$RCON_PASS
level-type=minecraft\:flat
generator-settings={"biome"\:"minecraft\:plains","layers"\:[{"block"\:"minecraft\:bedrock","height"\:1},{"block"\:"minecraft\:dirt","height"\:2},{"block"\:"minecraft\:grass_block","height"\:1}]}
generate-structures=false
spawn-protection=0
difficulty=peaceful
spawn-monsters=false
view-distance=4
simulation-distance=4
max-players=10
enforce-secure-profile=false
motd=Currencies smoke test
EOF
# A slow or busy disk can hold a world save for over a minute; let the watchdog wait rather than
# kill the server in the middle of a run.
printf 'settings:\n  timeout-time: 600\n' > "$SERVER/spigot.yml"
cp "$MF_JAR" "$SERVER/plugins/"
install_currencies() { rm -f "$SERVER"/plugins/currencies-*.jar; cp "$1" "$SERVER/plugins/currencies-under-test.jar"; }
install_currencies "$JAR"
# SMOKE_POWER_COST=false starts every boot with currencies.powerCostEnabled off, so minting skips
# the Medieval Factions power deduction (useful when that path is broken and the coin, coinpurse
# and balance checks still need coins to work with).
if [ "${SMOKE_POWER_COST:-true}" = false ]; then
  mkdir -p "$SERVER/plugins/Currencies"
  unzip -p "$JAR" config.yml | sed 's/^  powerCostEnabled: true/  powerCostEnabled: false/' > "$SERVER/plugins/Currencies/config.yml"
  grep -q '^  powerCostEnabled: false' "$SERVER/plugins/Currencies/config.yml" || { echo "could not turn powerCostEnabled off" >&2; exit 2; }
  log "currencies.powerCostEnabled: false"
fi

SERVER_PID=""
START_N=0
start_server() {
  START_N=$((START_N + 1))
  log "starting server (boot $START_N)"
  (cd "$SERVER" && exec "$SMOKE_JAVA" -Xms1G -Xmx2G -DPaper.IgnoreJavaVersion=true -jar "$PAPER" --nogui \
    < /dev/null > "$SMOKE_DIR/console-$START_N.log" 2>&1) &
  SERVER_PID=$!
  echo "$SERVER_PID" > "$SMOKE_DIR/server.pid"
  local deadline=$((SECONDS + ${SMOKE_BOOT_TIMEOUT:-1200}))
  until grep -q 'Done (' "$SMOKE_DIR/console-$START_N.log" 2>/dev/null; do
    if ! kill -0 "$SERVER_PID" 2>/dev/null; then echo "server exited during boot; see console-$START_N.log" >&2; return 1; fi
    [ $SECONDS -lt $deadline ] || { echo "server did not finish booting" >&2; return 1; }
    sleep 2
  done
  log "server up (pid $SERVER_PID)"
}
stop_server() {
  [ -n "$SERVER_PID" ] || return 0
  if kill -0 "$SERVER_PID" 2>/dev/null; then
    log "stopping server (pid $SERVER_PID)"
    node "$HERE/rcon.js" stop >/dev/null 2>&1 || kill "$SERVER_PID" 2>/dev/null || true
    for _ in $(seq 1 60); do kill -0 "$SERVER_PID" 2>/dev/null || break; sleep 1; done
    kill -0 "$SERVER_PID" 2>/dev/null && kill -9 "$SERVER_PID" 2>/dev/null || true
  fi
  wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""
}
# For phases that bring the server down themselves (/stop, SIGKILL): wait for the process to go.
wait_server_exit() {
  [ -n "$SERVER_PID" ] || return 0
  for _ in $(seq 1 90); do kill -0 "$SERVER_PID" 2>/dev/null || break; sleep 1; done
  kill -0 "$SERVER_PID" 2>/dev/null && { log "server still up after the phase; killing pid $SERVER_PID"; kill -9 "$SERVER_PID" 2>/dev/null || true; }
  wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""
}
trap stop_server EXIT

export SMOKE_PORT SMOKE_RCON_PORT RCON_PASS MC_VERSION
export SMOKE_SERVER="$SERVER" SMOKE_RESULTS="$SMOKE_DIR/results.jsonl"
phase() { log "phase: $1"; SMOKE_BOOT=$START_N node "$HERE/smoke.js" "$1" || true; }
aphase() { log "phase: $*"; SMOKE_BOOT=$START_N node "$HERE/adversarial.js" "$@" || true; }

finish() {
  node "$HERE/report.js" "$SMOKE_DIR" > "$SMOKE_DIR/report.md"
  cat "$SMOKE_DIR/report.md"
  if grep -q '^RESULT: PASS' "$SMOKE_DIR/report.md"; then
    [ "$KEEP" = 1 ] || rm -rf "$SERVER"
    exit 0
  fi
  log "server directory kept at $SERVER"
  exit 1
}

if [ "$SUITE" = killloop ]; then
  start_server
  aphase adv-setup
  for i in $(seq 1 "${KILLS:-10}"); do
    log "kill-loop iteration $i"
    aphase adv-kill-storm;    wait_server_exit
    start_server
    aphase adv-verify after-kill-storm
    echo "{\"id\":\"loop.iteration\",\"n\":$i}" >> "$SMOKE_DIR/results.jsonl"
  done
  if [ "${KILLLOOP_DISKFULL:-0}" = 1 ]; then
    # The player-data folder is put on a small tmpfs, which is filled a few seconds into one more storm.
    stop_server
    PD="$SERVER/world/playerdata"; [ -d "$PD" ] || PD="$SERVER/world/players/data"
    [ -d "$PD" ] || { echo "no player data folder under $SERVER/world" >&2; exit 2; }
    DISKTMP="$SMOKE_DIR/pd-copy"; rm -rf "$DISKTMP"; cp -a "$PD" "$DISKTMP"
    mount -t tmpfs -o size=2m tmpfs "$PD" || { echo "mount failed (needs root)" >&2; exit 2; }
    trap 'stop_server; umount "$PD" 2>/dev/null || true' EXIT
    cp -a "$DISKTMP"/. "$PD"/
    log "full-disk round: $PD is a 2 MB tmpfs"
    start_server
    aphase adv-kill-storm & STORM_PID=$!
    sleep 4
    dd if=/dev/zero of="$PD/filler" bs=64k 2>/dev/null || true
    log "player-data disk full: $(df -k "$PD" | tail -1)"
    wait "$STORM_PID" || true
    wait_server_exit
    rm -f "$PD/filler"
    start_server
    aphase adv-verify after-full-disk-storm
    echo '{"id":"loop.fulldisk"}' >> "$SMOKE_DIR/results.jsonl"
    stop_server
    umount "$PD" 2>/dev/null || true
    trap - EXIT
  fi
  stop_server
  trap - EXIT
  finish
fi

if [ "$SUITE" = adversarial ]; then
  start_server
  aphase adv-setup
  aphase adv-concurrency
  aphase adv-items
  aphase adv-uses
  aphase adv-members
  aphase adv-disconnect
  aphase adv-stop-open;     wait_server_exit
  start_server
  aphase adv-verify after-stop
  aphase adv-kill-deposit;  wait_server_exit
  start_server
  aphase adv-verify after-kill-deposit
  aphase adv-kill-withdraw; wait_server_exit
  start_server
  aphase adv-verify after-kill-withdraw
  aphase adv-kill-open;     wait_server_exit
  start_server
  aphase adv-verify after-kill-open
  aphase adv-kill-storm;    wait_server_exit
  start_server
  aphase adv-verify after-kill-storm
  aphase adv-disband
  aphase adv-creative
  stop_server
  trap - EXIT
  finish
fi

# Boot 1: the jar under test, fresh world.
start_server
phase create

NEED_SEED=0
if [ "$SEED" = always ]; then NEED_SEED=1; fi
created() { node -e 'const ok = require("fs").readFileSync(process.argv[1], "utf8").split("\n").filter(Boolean).map(JSON.parse).some(r => r.id === "create.result.exists" && r.pass); process.exit(ok ? 0 : 1)' "$SMOKE_DIR/results.jsonl"; }
if [ "$SEED" = auto ] && ! created; then NEED_SEED=1; fi
if [ "$NEED_SEED" = 1 ]; then
  log "seeding the currency with Currencies $SEED_VERSION"
  stop_server
  install_currencies "$SEED_JAR"
  start_server
  phase seed
  stop_server
  install_currencies "$JAR"
  start_server
  echo '{"id":"seed.note","phase":"seed","seeded":true}' >> "$SMOKE_DIR/results.jsonl"
fi

phase commands

# Boot N+1: restart, check that everything persisted, then retire.
stop_server
start_server
phase persist

# Boot N+2: restart again, check that retirement persisted.
stop_server
start_server
phase final
stop_server
trap - EXIT
finish
