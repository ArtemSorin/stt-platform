#!/usr/bin/env bash
# Keep the model endpoints private: the CPU host reaches them via SSH.
set -euo pipefail
cd "$(dirname "$0")/.."
unset COMPOSE_FILE COMPOSE_PROFILES COMPOSE_PATH_SEPARATOR DOCKER_DEFAULT_PLATFORM
test "$(uname -s)/$(uname -m)" = Linux/x86_64
sudo -v
version=$(sudo docker --context default version --format '{{.Server.Version}}')
[ "${version%%.*}" -ge 28 ] || { echo 'Docker Engine 28+ is required for loopback isolation.' >&2; exit 1; }
export NEMOTRON_AMD_RENDER_NODE="${NEMOTRON_AMD_RENDER_NODE:-/dev/dri/renderD128}"
NEMOTRON_AMD_ALLOW_UNCAPPED=1 sh scripts/check-amd-vram.sh
render="${NEMOTRON_AMD_RENDER_NODE##*/}"
total=$(cat "/sys/class/drm/$render/device/mem_info_vram_total")
if [ "$total" -le 4294967296 ]; then
    echo 'Radeon still sees at most 4 GiB. Remove the guest kernel VRAM cap and reboot the GPU VM.' >&2
    exit 1
fi
NEMOTRON_AMD_RENDER_GID="$(stat -c '%g' -- "$NEMOTRON_AMD_RENDER_NODE")"
export NEMOTRON_AMD_RENDER_GID NEMOTRON_GPU_NETBIRD_IP=127.0.0.1
read -rsp 'Shared diarization token: ' NEMOTRON_DIAR_TOKEN
printf '\n'
[ "${#NEMOTRON_DIAR_TOKEN}" -ge 32 ] || { echo 'Token must be at least 32 characters.' >&2; exit 1; }
export NEMOTRON_DIAR_TOKEN
dc() {
    sudo --preserve-env=NEMOTRON_AMD_RENDER_NODE,NEMOTRON_AMD_RENDER_GID,NEMOTRON_DIAR_TOKEN,NEMOTRON_GPU_NETBIRD_IP \
        docker --context default compose -p stt-gpu-lan -f compose.gpu-models.yaml -f compose.lan-gpu.yaml "$@"
}
dc config --quiet
dc up -d --build --wait --wait-timeout 2400 nemotron-asr nemotron-diar whisper-final
curl --noproxy '*' -fsS --max-time 10 http://127.0.0.1:9000/health >/dev/null
printf 'Authorization: Bearer %s\n' "$NEMOTRON_DIAR_TOKEN" |
    curl --noproxy '*' -fsS --max-time 10 -H @- http://127.0.0.1:9002/ready >/dev/null
curl --noproxy '*' -fsS --max-time 10 http://127.0.0.1:9004/health >/dev/null
printf 'GPU models are ready: Nemotron ASR, Nemotron Diarization, Whisper final.\n'
