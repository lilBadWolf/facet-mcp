#!/usr/bin/env bash
# Installs facet-mcp as a service of this user on Debian, Ubuntu or Raspberry Pi OS (64-bit).
#
#   ./install.sh                  install and start it on port 8282 (from the source: builds it first)
#   ./install.sh --port 8283      on another port
#   ./install.sh --voices         also the voice helper (who is speaking; about 1.5 GB)
#   ./install.sh --jar FILE       use this jar instead of building one
#   ./install.sh --uninstall      remove the service and the program; your data and keys stay
#
# Run it again to update. As your normal user, not root: it uses sudo only for packages that are
# missing and to start the service at boot.
#
#   program   ~/.local/lib/facet-mcp/          settings, keys   ~/.config/facet-mcp/
#   data      ~/.local/share/facet-mcp/        log              journalctl --user -u facet-mcp
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"

PORT="" VOICES=no JAR="" UNINSTALL=no
while [ $# -gt 0 ]; do
  case "$1" in
    --port) PORT="${2:?--port needs a number}"; shift ;;
    --jar) JAR="${2:?--jar needs a file}"; shift ;;
    --voices) VOICES=yes ;;
    --uninstall) UNINSTALL=yes ;;
    -h|--help) sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $1 (try --help)" >&2; exit 2 ;;
  esac
  shift
done

say() { printf '\n== %s\n' "$*"; }
die() { printf '\n%s\n' "$*" >&2; exit 1; }

LIB="$HOME/.local/lib/facet-mcp" CONF="$HOME/.config/facet-mcp" DATA="$HOME/.local/share/facet-mcp"
UNITS="$HOME/.config/systemd/user"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"

[ "$(id -u)" -ne 0 ] || die "Run this as your normal user, not with sudo."
command -v systemctl >/dev/null || die "This needs systemd. Elsewhere: use Docker (docker-compose.yml), or run the jar."

if [ "$UNINSTALL" = yes ]; then
  for u in facet-mcp facet-voiceprint; do systemctl --user disable --now "$u" 2>/dev/null || true; done
  rm -f "$UNITS/facet-mcp.service" "$UNITS/facet-voiceprint.service"
  systemctl --user daemon-reload
  rm -rf "$LIB"
  echo "Removed. Your data is still in $DATA and your keys in $CONF."
  exit 0
fi

packages() {   # installs the ones named that are missing
  local need=()
  for p in "$@"; do dpkg-query -W -f='${Status}' "$p" 2>/dev/null | grep -q 'ok installed' || need+=("$p"); done
  [ ${#need[@]} -eq 0 ] && return
  say "Installing ${need[*]} (asks for your password)"
  sudo apt-get update -q && sudo apt-get install -y --no-install-recommends "${need[@]}"
}
major() { "$1" -version 2>&1 | grep -oE '[0-9]+' | head -1; }

# A release has the built server beside this script; the source doesn't.
[ -n "$JAR" ] || [ ! -f facet-mcp.jar ] || JAR=facet-mcp.jar

# --- what it needs
command -v apt-get >/dev/null || die "This installer knows Debian, Ubuntu and Raspberry Pi OS. Elsewhere: use Docker."
command -v curl >/dev/null || packages curl
command -v ffmpeg >/dev/null || packages ffmpeg
if [ -z "$JAR" ]; then
  if ! command -v javac >/dev/null || [ "$(major javac)" -lt 21 ]; then packages openjdk-21-jdk-headless; fi
elif ! command -v java >/dev/null || [ "$(major java)" -lt 21 ]; then
  packages openjdk-21-jre-headless
fi
[ "$(major java)" -ge 21 ] || die "The default java is older than 21. Choose a newer one: sudo update-alternatives --config java"

# --- the program
if [ -z "$JAR" ]; then
  JAR=target/facet-mcp.jar
  if [ ! -f "$JAR" ] || [ -n "$(find pom.xml src/main -newer "$JAR" -print -quit)" ]; then
    say "Building (a few minutes the first time)"
    sh ./mvnw -q -B package -DskipTests
  fi
fi
[ -f "$JAR" ] || die "No such file: $JAR"

# --- its port: the one asked for, else the one it had, else 8282
OLD="$(sed -n 's/.*--server\.port=\([0-9]*\).*/\1/p' "$UNITS/facet-mcp.service" 2>/dev/null || true)"
PORT="${PORT:-${OLD:-8282}}"
[[ "$PORT" =~ ^[0-9]+$ ]] || die "Not a port: $PORT"
if ! systemctl --user is-active -q facet-mcp || [ "$PORT" != "$OLD" ]; then
  if ss -ltnH "sport = :$PORT" | grep -q .; then
    die "Something else is using port $PORT. Stop it, or choose another: ./install.sh --port 8283"
  fi
fi

say "Installing on port $PORT"
mkdir -p "$LIB" "$CONF" "$DATA" "$UNITS"
chmod 700 "$CONF" "$DATA"
[ -f "$CONF/application.yml" ] || cp config/application.example.yml "$CONF/application.yml"
cp "$JAR" "$LIB/facet-mcp.jar.new" && mv "$LIB/facet-mcp.jar.new" "$LIB/facet-mcp.jar"

# Some routers announce IPv6 without giving an address that works: Java's connections to sites that
# have IPv6 addresses then hang until they time out. IPv4 only on such a machine.
NET=""
[ -n "$(ip -6 addr show scope global 2>/dev/null)" ] || NET="-Djava.net.preferIPv4Stack=true "

cat > "$UNITS/facet-mcp.service" <<UNIT
[Unit]
Description=facet-mcp: the MCP tool server for Facet, on :$PORT
After=network-online.target

[Service]
WorkingDirectory=%h/.local/lib/facet-mcp
ExecStart=$(command -v java) -XX:MaxRAMPercentage=25 ${NET}-jar %h/.local/lib/facet-mcp/facet-mcp.jar --server.port=$PORT --spring.config.additional-location=optional:file:%h/.config/facet-mcp/
Restart=on-failure
RestartSec=5
# The JVM exits with 143 on SIGTERM, which is a clean stop. Open streams make it slow to stop.
SuccessExitStatus=143
TimeoutStopSec=60

[Install]
WantedBy=default.target
UNIT

# --- who is speaking
if [ "$VOICES" = yes ]; then
  packages python3-venv
  say "Installing the voice helper (about 1.5 GB)"
  mkdir -p "$LIB/voiceprint"
  cp voiceprint/voiceprint_server.py voiceprint/requirements.txt "$LIB/voiceprint/"
  [ -x "$LIB/voiceprint/.venv/bin/python" ] || python3 -m venv "$LIB/voiceprint/.venv"
  "$LIB/voiceprint/.venv/bin/pip" install -q torch torchaudio --index-url https://download.pytorch.org/whl/cpu
  "$LIB/voiceprint/.venv/bin/pip" install -q -r voiceprint/requirements.txt
  cat > "$UNITS/facet-voiceprint.service" <<'UNIT'
[Unit]
Description=Voice fingerprints for facet-mcp, on 127.0.0.1:8291

[Service]
WorkingDirectory=%h/.local/lib/facet-mcp/voiceprint
ExecStart=%h/.local/lib/facet-mcp/voiceprint/.venv/bin/python voiceprint_server.py --port 8291
Restart=on-failure
RestartSec=5
Nice=5

[Install]
WantedBy=default.target
UNIT
fi

# --- start it, now and at boot
systemctl --user daemon-reload
systemctl --user enable -q facet-mcp
systemctl --user restart facet-mcp
if [ "$VOICES" = yes ]; then
  systemctl --user enable -q facet-voiceprint
  systemctl --user restart facet-voiceprint
fi
if [ "$(loginctl show-user "$USER" -p Linger --value 2>/dev/null)" != yes ]; then
  loginctl enable-linger 2>/dev/null || sudo loginctl enable-linger "$USER"
fi

say "Waiting for it to answer"
for _ in $(seq 60); do
  if curl -fs -m 2 "http://127.0.0.1:$PORT/actuator/health" >/dev/null; then
    cat <<DONE

facet-mcp is running.

  In Facet, Settings, Tool servers, add:   http://$(hostname).local:$PORT/voice/sse
  Its dashboard (is everything working?):  http://$(hostname).local:$PORT/
  The admin key, for that and the People page, is in:   $CONF/admin-key
  Your settings:   $CONF/application.yml   (then: systemctl --user restart facet-mcp)

It's fetching the face models in the background the first time (about 50 MB).
DONE
    exit 0
  fi
  sleep 1
done
journalctl --user -u facet-mcp -n 30 --no-pager || true
die "It isn't answering on port $PORT. The end of its log is above."
