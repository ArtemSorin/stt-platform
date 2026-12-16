# AI-Референт на Windows

Для этой ветки используйте [Docker Desktop с Linux-контейнерами и PowerShell](quickstart.md#windows).
Запуск скачивает необходимые модели в постоянные тома и проверяет готовность сервисов.
Старые шаги установки моделей Vosk/Whisper и их автозапуска больше не действуют.

Для локальной разработки на JVM можно отдельно поднять Nemotron ASR на доступном адресе и задать
`NEMOTRON_ASR_URL`. Для встроенной диаризации Windows нужны совместимые нативная библиотека
`nemo_speech_asr_c.dll`, GGUF Nemotron Diarization и CAM++ ONNX; задайте `NEMOTRON_HOME` и при необходимости
`NEMOTRON_LIB`. Новое развёртывание проще проверять полным Compose-стендом.

Под Windows Docker Desktop используется CPU-профиль. AMD-профиль предназначен для
[нативного Linux и проверяемого лимита VRAM](nemotron-asr.md).
