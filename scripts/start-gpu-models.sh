#!/bin/sh
set -eu
cd "$(CDPATH= cd "$(dirname "$0")/.." && pwd)"
unset COMPOSE_FILE COMPOSE_PATH_SEPARATOR DOCKER_DEFAULT_PLATFORM COMPOSE_PROFILES
. ./scripts/netbird-model-config.sh
[ "$#" -eq 0 ] || { echo 'Usage: sh scripts/start-gpu-models.sh' >&2; exit 1; }
[ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ] ||
    { echo 'The GPU host needs native Linux x86_64.' >&2; exit 1; }
require_netbird_model_config
ip -o -4 addr show dev "$NETBIRD_INTERFACE" | awk -v expected="$NEMOTRON_GPU_NETBIRD_IP" '
    $3 == "inet" {split($4, address, "/"); if (address[1] == expected) found=1} END {exit !found}' ||
    { echo 'The requested address is not assigned to the local NetBird interface.' >&2; exit 1; }
netbird_local_docker || { echo 'The GPU host needs a local Docker Engine.' >&2; exit 1; }
docker compose version >/dev/null
NEMOTRON_AMD_RENDER_NODE="${NEMOTRON_AMD_RENDER_NODE:-/dev/dri/renderD128}"
export NEMOTRON_AMD_RENDER_NODE
sh scripts/check-amd-vram.sh
NEMOTRON_AMD_RENDER_GID="$(stat -c '%g' -- "$NEMOTRON_AMD_RENDER_NODE")"
export NEMOTRON_AMD_RENDER_GID
docker compose -p stt-gpu-models -f compose.gpu-models.yaml config --quiet
docker compose -p stt-gpu-models -f compose.gpu-models.yaml up -d --build --wait --wait-timeout 1200
printf 'Nemotron endpoints ready on NetBird: %s:9000 and %s:9002\n' "$NEMOTRON_GPU_NETBIRD_IP" "$NEMOTRON_GPU_NETBIRD_IP"
