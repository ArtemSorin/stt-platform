#!/bin/sh
set -eu
root="$(CDPATH= cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/bin" "$tmp/scripts"
cp "$root/scripts/start-pilot.sh" "$root/scripts/start-gpu-models.sh"    "$root/scripts/netbird-model-config.sh" "$tmp/scripts/"
cat >"$tmp/bin/docker" <<'MOCK'
#!/bin/sh
echo "$*" >>"$CALLS"
case "$*" in
    context\ inspect\ remote*) echo ssh://unexpected-host ;;
    context\ inspect*) echo unix:///var/run/docker.sock ;;
    info*) echo linux ;;
    *'ps -q finalization-worker') echo worker ;;
    inspect*) echo healthy ;;
esac
MOCK
cat >"$tmp/bin/ip" <<'MOCK'
#!/bin/sh
case "$*" in
    '-4 route get '*) echo "100.90.10.15 dev ${ROUTE_DEVICE:-wt0} src 100.90.10.5" ;;
    '-o -4 addr show dev wt0') echo "8: wt0 inet ${BIND_ADDRESS:-100.90.10.15}/32 scope global wt0" ;;
    *) exit 2 ;;
esac
MOCK
cat >"$tmp/bin/curl" <<'MOCK'
#!/bin/sh
echo "$*" >>"$CALLS"
[ "${UNREADY:-}" != yes ]
MOCK
cat >"$tmp/bin/uname" <<'MOCK'
#!/bin/sh
case "$1" in -s) echo Linux ;; -m) echo x86_64 ;; esac
MOCK
cat >"$tmp/bin/stat" <<'MOCK'
#!/bin/sh
echo 109
MOCK
cat >"$tmp/scripts/check-amd-vram.sh" <<'MOCK'
#!/bin/sh
echo vram-check >>"$CALLS"
[ "${BAD_VRAM:-}" != yes ]
MOCK
chmod +x "$tmp/bin/"*
export PATH="$tmp/bin:$PATH" CALLS="$tmp/calls"
export NEMOTRON_GPU_NETBIRD_IP=100.90.10.15 NEMOTRON_DIAR_TOKEN=0123456789abcdefghijklmnopqrstuvwxyz
unset NETBIRD_INTERFACE DOCKER_HOST DOCKER_CONTEXT
export PILOT_STARTUP_TIMEOUT_SECONDS=5
cd "$tmp"
rejected() {
    if "$@" >/dev/null 2>&1; then
        printf 'Unexpectedly accepted: %s\n' "$*" >&2
        exit 1
    fi
}
export NETBIRD_MODEL_ACL_CONFIRMED=0
rejected sh scripts/start-pilot.sh --remote-models
rejected sh scripts/start-gpu-models.sh
export NETBIRD_MODEL_ACL_CONFIRMED=1
DOCKER_CONTEXT=remote DOCKER_HOST=unix:///var/run/docker.sock rejected sh scripts/start-gpu-models.sh
ROUTE_DEVICE=eth0 rejected sh scripts/start-pilot.sh --remote-models
NEMOTRON_GPU_NETBIRD_IP=192.168.10.15 rejected sh scripts/start-pilot.sh --remote-models
UNREADY=yes rejected sh scripts/start-pilot.sh --remote-models
BIND_ADDRESS=100.90.10.14 rejected sh scripts/start-gpu-models.sh
BAD_VRAM=yes rejected sh scripts/start-gpu-models.sh
if grep -q 'up -d' "$CALLS"; then echo 'Invalid configuration reached Compose up' >&2; exit 1; fi
: >"$CALLS"
COMPOSE_PROFILES='*' sh scripts/start-pilot.sh --remote-models >/dev/null
grep -Fq 'http://100.90.10.15:9000/health' "$CALLS"
grep -Fq 'http://100.90.10.15:9002/ready' "$CALLS"
grep -Eq 'exec -T stt-service curl.*9000/health' "$CALLS"
grep -Eq 'exec -T stt-service curl --config -.*9002/ready' "$CALLS"
if grep -Fq "$NEMOTRON_DIAR_TOKEN" "$CALLS"; then echo 'Token leaked in command arguments' >&2; exit 1; fi
grep -Fxq 'compose -f compose.yaml -f compose.remote-models.yaml up -d --build postgres object-store analytics frida stt-service finalization-worker' "$CALLS"
: >"$CALLS"
sh scripts/start-gpu-models.sh >/dev/null
grep -Fxq 'vram-check' "$CALLS"
grep -Fxq 'compose -p stt-gpu-models -f compose.gpu-models.yaml up -d --build --wait --wait-timeout 1200' "$CALLS"
printf 'Split model launcher preflight and service selection passed.\n'
