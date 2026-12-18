#!/usr/bin/env bash
# Reuse the same project and credentials and never start a second copy of Nemotron.
set -euo pipefail
cd "$(dirname "$0")/.."
unset COMPOSE_FILE COMPOSE_PROFILES COMPOSE_PATH_SEPARATOR DOCKER_DEFAULT_PLATFORM
test "$(uname -s)" = Linux
peer=${1:-}
[[ "$peer" =~ ^[A-Za-z0-9._-]+@([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] ||
    { echo 'Usage: bash scripts/start-lan-cpu.sh login@GPU_LAN_IP' >&2; exit 1; }
gpu_ip="${peer#*@}"
test -s .env || { echo 'Restore the original CPU .env before starting; credentials will not be regenerated.' >&2; exit 1; }
export JUDGE_THREADS=12 FINAL_TRANSCRIPTION_MODE=full
read -rsp 'Shared diarization token: ' NEMOTRON_DIAR_TOKEN
printf '\n'
[ "${#NEMOTRON_DIAR_TOKEN}" -ge 32 ] || { echo 'Token must be at least 32 characters.' >&2; exit 1; }
export NEMOTRON_DIAR_TOKEN
docker_local() { docker --context default "$@"; }
network=stt-lan-model-link
if ! docker_local network inspect "$network" >/dev/null 2>&1; then
    docker_local network create --driver bridge --internal "$network" >/dev/null
fi
test "$(docker_local network inspect -f '{{.Driver}} {{.Internal}}' "$network")" = 'bridge true'
gateway=$(docker_local network inspect -f '{{(index .IPAM.Config 0).Gateway}}' "$network")
test -n "$gateway"
export NEMOTRON_GPU_NETBIRD_IP="$gateway"

# Keep a working legacy ASR/diarization tunnel when adding the Whisper port.
# Every occupied port must belong to an SSH process connected to this GPU VM.
forwards=()
for port in 9000 9002 9004; do
    listeners=$(sudo ss -Hltnp "( src $gateway and sport = :$port )")
    if [ -z "$listeners" ]; then
        forwards+=(-L "$gateway:$port:127.0.0.1:$port")
    else
        sockets=$(sudo ss -Htnp state established "( dst $gpu_ip and dport = :22 )")
        if ! read -r pid <<<"$(printf '%s\n' "$listeners" | sed -nE 's/.*"ssh",pid=([0-9]+),.*/\1/p')" ||
           [ -z "$pid" ] || [[ "$listeners" == *$'\n'* ]] ||
           ! grep -Fq "pid=$pid," <<<"$sockets"; then
            echo "Port $port is occupied by an unverified listener. No process was stopped." >&2
            exit 1
        fi
        printf 'Reusing SSH forward for port %s.\n' "$port"
    fi
done
if [ "${#forwards[@]}" -ne 0 ]; then
    ssh -4 -p 22 -fNT -S none -o ConnectTimeout=10 -o ExitOnForwardFailure=yes \
        -o ServerAliveInterval=20 -o ServerAliveCountMax=3 "${forwards[@]}" -- "$peer"
fi

dc() {
    docker_local compose -p stt-cpu-lan -f compose.yaml -f compose.remote-models.yaml -f compose.lan-cpu.yaml "$@"
}
health="http://$gateway:9000/health"
whisper_health="http://$gateway:9004/health"
ready="http://$gateway:9002/ready"
curl --noproxy '*' -fsS --max-time 10 "$health" >/dev/null
curl --noproxy '*' -fsS --max-time 10 "$whisper_health" >/dev/null
printf 'Authorization: Bearer %s\n' "$NEMOTRON_DIAR_TOKEN" |
    curl --noproxy '*' -fsS --max-time 10 -H @- "$ready" >/dev/null
services=$(dc config --services)
if grep -Eq '^nemotron-(asr|diar)$' <<<"$services"; then
    echo 'A local Nemotron model is active in the CPU configuration.' >&2
    exit 1
fi
dc up -d --build --wait --wait-timeout 1200 postgres object-store analytics frida stt-service finalization-worker
dc exec -T stt-service curl -fsS --max-time 10 "$health" >/dev/null
dc exec -T stt-service curl -fsS --max-time 10 "$whisper_health" >/dev/null
printf 'Authorization: Bearer %s\n' "$NEMOTRON_DIAR_TOKEN" |
    dc exec -T stt-service curl -fsS --max-time 10 -H @- "$ready" >/dev/null
curl -fsS --max-time 10 http://127.0.0.1:8080/api/status >/dev/null
printf 'CPU stack ready: http://127.0.0.1:8080/ (FRIDA: %s threads, finalization: Whisper).\n' "$JUDGE_THREADS"
