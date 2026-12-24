#!/bin/sh
# Shared validation for the private two-host deployment.
require_netbird_model_config() {
    [ "${NETBIRD_MODEL_ACL_CONFIRMED:-}" = 1 ] ||
        { echo 'Restrict GPU ports 9000/9002 to the CPU peer in NetBird, then set NETBIRD_MODEL_ACL_CONFIRMED=1.' >&2; return 1; }
    printf '%s\n' "${NEMOTRON_GPU_NETBIRD_IP:-}" | awk -F. '
        NR != 1 || NF != 4 || $1 != 100 || $2 < 64 || $2 > 127 {exit 1}
        {for (i=1; i<=4; i++) if ($i !~ /^(0|[1-9][0-9]*)$/ || $i > 255) exit 1}' ||
        { echo 'Set NEMOTRON_GPU_NETBIRD_IP to the private NetBird IPv4 address (100.64.0.0/10).' >&2; return 1; }
    case "${NEMOTRON_DIAR_TOKEN:-}" in
        ''|*[!a-zA-Z0-9._~-]*) echo 'Set a random, URL-safe NEMOTRON_DIAR_TOKEN on both hosts.' >&2; return 1 ;;
    esac
    [ "${#NEMOTRON_DIAR_TOKEN}" -ge 32 ] ||
        { echo 'NEMOTRON_DIAR_TOKEN must contain at least 32 characters.' >&2; return 1; }
    NETBIRD_INTERFACE="${NETBIRD_INTERFACE:-wt0}"
    command -v ip >/dev/null 2>&1 || { echo 'Linux iproute2 is required.' >&2; return 1; }
    export NEMOTRON_GPU_NETBIRD_IP NEMOTRON_DIAR_TOKEN NETBIRD_INTERFACE NETBIRD_MODEL_ACL_CONFIRMED
}


netbird_local_docker() {
    # DOCKER_CONTEXT takes precedence over DOCKER_HOST in the Docker CLI.
    if [ -n "${DOCKER_CONTEXT:-}" ]; then
        endpoint="$(docker context inspect "$DOCKER_CONTEXT" --format '{{.Endpoints.docker.Host}}')" || return 1
    elif [ -n "${DOCKER_HOST:-}" ]; then
        endpoint="$DOCKER_HOST"
    else
        endpoint="$(docker context inspect --format '{{.Endpoints.docker.Host}}')" || return 1
    fi
    case "$endpoint" in unix://*) return 0 ;; *) return 1 ;; esac
}
