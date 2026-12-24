# Раздельный запуск AI-Референта: CPU + GPU

На CPU-хосте работают STT, CAM++, аналитика, FRIDA, финальный воркер, БД и хранилище.
На GPU-хосте работают только два сервиса моделей: Nemotron ASR (HTTP и WebSocket,
TCP 9000) и Nemotron Diarization (TCP 9002). И live, и финальный воркер используют
один удалённый ASR. CPU-режим и односерверный режим AMD остаются отдельно.

## Перед запуском

- Оба хоста должны использовать одну ревизию ветки `refactor/changing-stt-model-to-nemo`.
- GPU-хост: Linux x86_64 с локальным Docker Engine и поддерживаемым Vulkan/RADV.
  Для Linux-VM нужен действующий проброс Radeon: внутри VM должны появиться
  `/dev/dri/renderD*` и соответствующий драйвер `amdgpu`. Наличие Docker Desktop
  на Windows-хосте само по себе этого не обеспечивает.
- Оба хоста подключаются к согласованной сети NetBird. В [политиках NetBird](https://docs.netbird.io/manage/access-control/manage-network-access)
  сетевой администратор разрешает TCP 9000 и 9002 **только CPU-пиру → GPU-пиру**.
  Снимите широкое правило для этого доступа (например, Default с обеими группами All);
  узкое разрешение не отменяет широкое. Никаких публичных портов или проброса на
  роутере. Из третьего, неавторизованного пира команды к портам моделей должны
  завершаться отказом или таймаутом. IP виртуалки и IP CPU-пира не путать с
  адресами Docker и адресом 10.0.30.100 вне маршрута NetBird.
- Текущий запуск проверяет ограничение 4 GiB **на уровне видимой устройству
  полной VRAM**, а не обещает поконтейнерный лимит. Если Radeon выделена VM,
  по согласованию с владельцем можно ограничить её в Linux параметром
  `amdgpu.vramlimit=4096` и после перезагрузки проверить `mem_info_vram_total`.
  [Документация ядра](https://docs.kernel.org/gpu/amdgpu/module-parameters.html#module-parameters).
  Не применять к общей видеокарте: отдельная квота для наших контейнеров не реализована.
  Не отключать проверку ради запуска.

## Проверка и запуск

Перед развёртыванием проверьте `docker compose version` на обоих хостах и
`ip -br -4 addr show wt0` (или указанный оператором интерфейс NetBird). На
GPU-хосте сопоставьте `ls -l /dev/dri/by-path` с адресом Radeon из
`lspci -nnk` и выберите нужный render node. После запуска ASR и диаризации
с CPU-хоста проверьте их готовность и используйте только приватный адрес NetBird.

На GPU-хосте создайте один общий токен командой `openssl rand -hex 32`.
Передайте его на CPU-хост через доверенный канал. Не сохраняйте токен в Git
и не отправляйте в чаты или логи. В обоих блоках используется один и тот же токен.

### GPU-хост (первый запуск)

```bash
(
  set -eu
  cd "$HOME"
  git clone --single-branch -b refactor/changing-stt-model-to-nemo https://github.com/ArtemSorin/stt-platform.git stt-gpu-models
  cd stt-gpu-models
  read -rp 'NetBird IPv4 этой GPU-VM: ' NEMOTRON_GPU_NETBIRD_IP
  read -rp 'Render node Radeon [/dev/dri/renderD128]: ' NEMOTRON_AMD_RENDER_NODE
  read -rsp 'Общий токен диаризации: ' NEMOTRON_DIAR_TOKEN; printf '\n'
  NEMOTRON_AMD_RENDER_NODE="${NEMOTRON_AMD_RENDER_NODE:-/dev/dri/renderD128}"
  export NEMOTRON_GPU_NETBIRD_IP NEMOTRON_AMD_RENDER_NODE NEMOTRON_DIAR_TOKEN
  # Устанавливайте флаг только после настройки и проверки политики доступа.
  export NETBIRD_MODEL_ACL_CONFIRMED=1
  sh scripts/start-gpu-models.sh
)
```

### CPU-хост (первый запуск)

Не создавайте второй стек поверх занятого порта 8080/8083. Блок ниже для
выделенного стенда с незанятыми портами; он не мигрирует данные с другого Compose-проекта.

```bash
(
  set -eu
  cd "$HOME"
  git clone --single-branch -b refactor/changing-stt-model-to-nemo https://github.com/ArtemSorin/stt-platform.git stt-cpu-remote
  cd stt-cpu-remote
  read -rp 'NetBird IPv4 GPU-VM (не адрес CPU-хоста): ' NEMOTRON_GPU_NETBIRD_IP
  read -rsp 'Тот же токен диаризации: ' NEMOTRON_DIAR_TOKEN; printf '\n'
  export NEMOTRON_GPU_NETBIRD_IP NEMOTRON_DIAR_TOKEN
  export NETBIRD_MODEL_ACL_CONFIRMED=1 FINAL_TRANSCRIPTION_MODE=full
  sh scripts/start-pilot.sh --remote-models
)
```

При повторном запуске не клонируйте заново: зайдите в существующий каталог
и повторите часть блока после `cd stt-gpu-models` или `cd stt-cpu-remote`.
Если интерфейс NetBird называется не `wt0`, перед скриптом на соответствующем
хосте задайте `NETBIRD_INTERFACE` с его фактическим именем.
Модели могут загружаться и собираться несколько минут. Web-интерфейс остаётся
на CPU-хосте: для внешней проверки используйте штатный защищённый доступ
к приложению или локальный SSH-туннель `ssh -L 8080:127.0.0.1:8080 USER@CPU_HOST`.


При первом тестовом интервью используйте `FINAL_TRANSCRIPTION_MODE=full`.
Возьмите синтетическое или согласованное тестовое аудио. Проверьте непустой
live-результат, две дорожки WAV, роли, финальный XLSX и отсутствие незаметного
падения в CPU при тесте GPU. Физическая RX 9070 XT, фактическое потребление VRAM,
межхостовые задержки и работа NetBird в вашей сети требуют проверки на целевых
хостах. На CPU-хосте остановка сервиса не должна удалять информацию: не добавляйте
`-v` к `docker compose down`, храните первоначальный `.env` и резервную копию.
