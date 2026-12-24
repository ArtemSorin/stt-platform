# HTTP API

Контракты сохранены рядом с исходниками и проверяются в CI.

- [STT, браузерное интервью и Nemotron ASR](stt.openapi.yaml) — `127.0.0.1:8080`; диаризацией управляет STT внутри процесса.
- [Аналитика, отчёты и диагностика FRIDA](analytics.openapi.yaml) — `127.0.0.1:8083`.
- Внутренний API в контракте аналитики включает выдачу задания, аренду, фиксацию манифеста и сверку состояния при потере подтверждения; эти маршруты требуют `X-Internal-Token` и не предназначены для браузера.
- [HTTP-сервис Nemotron ASR](nemotron-asr.openapi.yaml) — `nemotron-asr:9000`, внутренняя сеть Compose.
- [HTTP-помощник FRIDA](frida-helper.openapi.yaml) — `127.0.0.1:9100`, локальный Python-процесс.
- [WebSocket-события и сценарии обмена](interview-events.md) — потоковый Nemotron ASR через STT и закрытый поток STT → аналитика.

Локальная проверка той же версией Redocly CLI, что и в CI:

```powershell
npx --yes @redocly/cli@1.34.2 lint .\docs\api\stt.openapi.yaml .\docs\api\analytics.openapi.yaml .\docs\api\nemotron-asr.openapi.yaml .\docs\api\frida-helper.openapi.yaml
```

Для HTTP-аудио используется `application/octet-stream`: PCM16 little-endian, mono, 16 кГц. У браузерных маршрутов сессии идентификатор передаётся заголовком `X-Session-Id`, кадры упорядочиваются через `X-Sequence`. Внутренний канал аналитики требует `X-Internal-Token`; это WebSocket handshake, а не заголовок браузерного API.
