#!/bin/sh
set -eu

PROJECT_ROOT="$(CDPATH= cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"

# Пилот всегда использует основной Compose-файл и платформу Docker Engine хоста.
unset COMPOSE_FILE COMPOSE_PATH_SEPARATOR DOCKER_DEFAULT_PLATFORM

fail() {
    printf 'Ошибка: %s\n' "$1" >&2
    exit 1
}

command -v docker >/dev/null 2>&1 || fail 'Установите Docker Desktop или Docker Engine.'
command -v openssl >/dev/null 2>&1 || fail 'Для первого запуска нужен openssl, чтобы создать локальные секреты.'
command -v curl >/dev/null 2>&1 || fail 'Для проверки готовности нужен curl.'
docker compose version >/dev/null 2>&1 || fail 'Установите Docker Compose V2.'
docker_os="$(docker info --format '{{.OSType}}' 2>/dev/null)" || fail 'Не удалось подключиться к Docker. Запустите Docker Desktop или Docker Engine.'
[ "$docker_os" = linux ] || fail 'Для проекта нужен Docker с Linux-контейнерами.'

case "${1:-}" in
    '') [ "$#" -eq 0 ] || fail 'Usage: sh scripts/start-pilot.sh [--amd]' ;;
    --amd)
        [ "$#" -eq 1 ] || fail 'Usage: sh scripts/start-pilot.sh [--amd]'
        [ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ] || fail 'AMD needs native Linux x86_64.'
        case "${DOCKER_HOST:-$(docker context inspect --format "{{.Endpoints.docker.Host}}")}" in
            unix://*) ;;
            *) fail 'AMD requires a local Docker Engine on the GPU host.' ;;
        esac
        NEMOTRON_AMD_RENDER_NODE="${NEMOTRON_AMD_RENDER_NODE:-/dev/dri/renderD128}"
        export NEMOTRON_AMD_RENDER_NODE
        sh scripts/check-amd-vram.sh
        NEMOTRON_AMD_RENDER_GID="$(stat -c '%g' -- "$NEMOTRON_AMD_RENDER_NODE")"
        export NEMOTRON_AMD_RENDER_GID
        # Starting values for 22 physical cores; the server benchmark should tune them.
        NEMOTRON_ASR_THREADS="${NEMOTRON_ASR_THREADS:-8}"
        JUDGE_THREADS="${JUDGE_THREADS:-4}"
        DIARIZATION_CAM_THREADS="${DIARIZATION_CAM_THREADS:-4}"
        export NEMOTRON_ASR_THREADS JUDGE_THREADS DIARIZATION_CAM_THREADS
        ;;
    *) fail 'Usage: sh scripts/start-pilot.sh [--amd]' ;;
esac

pilot_compose() {
    if [ "$amd_enabled" = true ]; then
        docker compose -f compose.yaml -f compose.amd.yaml "$@"
    else
        docker compose "$@"
    fi
}
amd_enabled=false
[ "${1:-}" != --amd ] || amd_enabled=true

if [ ! -f .env ]; then
    temp_env="$(mktemp "$PROJECT_ROOT/.env.XXXXXX")"
    trap 'rm -f "${temp_env:-}"' EXIT
    umask 077
    for name in POSTGRES_PASSWORD S3_ACCESS_KEY S3_SECRET_KEY INTERVIEW_EVENTS_TOKEN; do
        secret="$(openssl rand -hex 36)" || fail 'Не удалось создать локальные секреты.'
        printf '%s=%s\n' "$name" "$secret" >> "$temp_env"
    done
    if [ ! -e .env ]; then
        mv "$temp_env" .env
    else
        rm -f "$temp_env"
    fi
    temp_env=
    trap - EXIT
fi

pilot_compose config --quiet || fail 'Проверка compose.yaml завершилась ошибкой.'
if ! pilot_compose up -d --build; then
    pilot_compose ps || true
    pilot_compose logs --tail=100 finalization-worker analytics nemotron-asr stt-service || true
    fail 'Сборка или запуск Compose завершились ошибкой.'
fi
timeout_seconds="${PILOT_STARTUP_TIMEOUT_SECONDS:-1200}"
case "$timeout_seconds" in
    ''|*[!0-9]*) fail 'PILOT_STARTUP_TIMEOUT_SECONDS должен быть целым числом секунд.' ;;
esac
attempts=$(( (timeout_seconds + 4) / 5 ))
attempt=0
ready=false
while [ "$attempt" -lt "$attempts" ]; do
    worker_id="$(pilot_compose ps -q finalization-worker 2>/dev/null || true)"
    worker_health=''
    if [ -n "$worker_id" ]; then
        worker_health="$(docker inspect --format '{{.State.Health.Status}}' "$worker_id" 2>/dev/null || true)"
    fi
    if [ "$worker_health" = healthy ] \
        && curl --fail --silent --show-error --max-time 3 http://127.0.0.1:8080/api/status >/dev/null 2>&1; then
        ready=true
        break
    fi
    sleep 5
    attempt=$((attempt + 1))
done

if [ "$ready" != true ]; then
    pilot_compose ps || true
    pilot_compose logs --tail=100 finalization-worker stt-service analytics nemotron-asr || true
    fail "STT или finalization-worker не стали готовы за ${timeout_seconds} секунд. Проверьте логи выше."
fi

pilot_compose ps
printf '\nСтенд готов: http://127.0.0.1:8080/\n'
if [ "$amd_enabled" = true ]; then
    printf '%s\n' 'Логи: docker compose -f compose.yaml -f compose.amd.yaml logs -f (с теми же NEMOTRON_AMD_RENDER_NODE и NEMOTRON_AMD_RENDER_GID).'
else
    printf '%s\n' 'Логи: docker compose logs -f'
fi
