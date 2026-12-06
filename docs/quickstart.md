# Быстрый запуск на Windows, macOS и Linux

Для каждой системы нужен отдельный короткий набор команд. Windows использует PowerShell, macOS и Linux — один POSIX-скрипт `sh`. Скрипты запускают один и тот же Docker Compose стенд.

## Общие требования

- Git.
- Docker с Compose V2. На Windows и macOS установите и запустите Docker Desktop; на Windows включите Linux-контейнеры. На Linux нужен Docker Engine и Compose plugin.
- Интернет и несколько гигабайт свободного места для первой загрузки образов и моделей.
- На macOS/Linux нужны `openssl` и `curl`; Windows-скрипт использует PowerShell и .NET.

Скрипт проверяет доступ к Docker, создаёт `.env` со случайными секретами при первом запуске, проверяет Compose, собирает образы, запускает семь сервисов и ждёт ответа STT и готовности `finalization-worker`. Первый запуск может занять заметное время: загружаются образы и модели. Не закрывайте терминал до сообщения `Стенд готов`.

## Windows

Откройте Windows PowerShell 5.1. PowerShell 7 тоже поддерживается.

```powershell
git clone -b refactor/add-fisrt-containerization https://github.com/ArtemSorin/stt-platform.git
Set-Location stt-platform
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-pilot.ps1
```

Если PowerShell 7 уже установлен, последнюю команду можно выполнить как `pwsh -NoProfile -File .\scripts\start-pilot.ps1`. Ошибка `pwsh не распознано` означает, что PowerShell 7 отсутствует; используйте `powershell`, установленный вместе с Windows.

## FRIDA на другом Windows-ноутбуке

Оба компьютера должны видеть друг друга в доверенной локальной сети. На втором ноутбуке запустите Docker Desktop с Linux-контейнерами и откройте Windows PowerShell **от имени администратора**. Затем выполните одну команду:

```powershell
irm 'https://raw.githubusercontent.com/ArtemSorin/stt-platform/refactor/add-fisrt-containerization/scripts/start-remote-frida.ps1' | iex
```

Скрипт собирает CPU ONNX-контейнер через Git-контекст Docker, загружает модель в постоянный том, ждёт её прогрева и выводит IPv4-адреса. Git на втором ноутбуке не требуется. Он добавляет правило TCP 9100 только для локальной подсети и частного профиля брандмауэра Windows; если Wi-Fi отмечен как общедоступный, сначала установите ему тип «Частная сеть» только в доверенной сети. Повторный запуск использует существующий контейнер и модель.

На основном ноутбуке из корня проекта укажите IPv4 второго ноутбука и запустите стенд:

```powershell
$env:REMOTE_FRIDA_URL='http://192.168.1.25:9100'; powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-pilot.ps1
```

Замените `192.168.1.25` адресом Wi-Fi второго ноутбука. Скрипт проверит удалённую модель, запустит шесть локальных сервисов без FRIDA и отдельно проверит соединение из аналитики. Для следующего запуска используйте ту же команду с актуальным IP. Без `REMOTE_FRIDA_URL` используется обычная локальная FRIDA; чтобы убрать переменную в текущем PowerShell, выполните `Remove-Item Env:REMOTE_FRIDA_URL`.

Проверка на основном ноутбуке: `Invoke-RestMethod http://127.0.0.1:8083/api/judge/status`. `server.backend` должен быть `onnx-int8` или `torch`, без `server.error`. После тестового ответа счётчик `server.requests` должен увеличиться; в журнале решения поле `engine` покажет `frida` либо `rules`. При недоступности или слишком медленном ответе FRIDA аналитика использует резервные правила. Логи второго ноутбука: `docker logs -f stt-platform-remote-frida`.

Соединение с FRIDA по этому адресу использует HTTP без авторизации и передаёт текст вопросов и ответов. Применяйте режим только в доверенной локальной сети, не пробрасывайте порт в интернет. VPN, клиентская изоляция Wi-Fi и политики брандмауэра могут мешать доступу между ноутбуками. Остановка FRIDA: `docker stop stt-platform-remote-frida`; модель сохранится в томе.

## macOS

Запустите Docker Desktop и откройте Terminal:

```sh
git clone -b refactor/add-fisrt-containerization https://github.com/ArtemSorin/stt-platform.git
cd stt-platform
sh ./scripts/start-pilot.sh
```

На Apple Silicon STT автоматически собирается для `arm64`; на Mac с Intel — для `amd64`. Не задавайте `DOCKER_DEFAULT_PLATFORM=linux/amd64` и не подключайте старый amd64 override на Apple Silicon.

## Linux

Убедитесь, что Docker Engine запущен и текущий пользователь может выполнять `docker` из своего терминала:

```sh
git clone -b refactor/add-fisrt-containerization https://github.com/ArtemSorin/stt-platform.git
cd stt-platform
sh ./scripts/start-pilot.sh
```

Скрипт использует архитектуру Docker Engine: `amd64` или `arm64`.

## После запуска

Откройте http://127.0.0.1:8080/.

После завершения интервью страница ожидает фоновую обработку и загружает готовый отчёт и полную транскрипцию из архива. По кнопке «Ссылка на интервью» результат можно открыть повторно. Для старых интервью, сохранённых до появления JSON-отчёта, оценки доступны в скачиваемом XLSX; текст транскрипции загружается на страницу при наличии файлов.

Для Java-банка скачиваемый XLSX использует шаблон IT One с теми же шестью листами и расчётными формулами. Он содержит все 50 основных вопросов, даже если конкретный пункт не был задан; такие строки остаются без оценки. После окончания интервью итоговая транскрипция передаётся FRIDA для оценки, а резервное происхождение явно видно в комментарии. Полный состав и ручные проверки описаны в [документе отчёта IT One](it-one-java-report.md).

```sh
docker compose ps
docker compose logs -f
```

На Windows эти же команды выполняются в PowerShell. Проверить архитектуру STT можно так:

```sh
docker compose exec stt-service uname -m
```

На Apple Silicon ожидается `aarch64`, на Intel/AMD — `x86_64`. Остановить сервисы, сохранив данные, можно командой `docker compose down`. Не используйте `docker compose down -v`, если нужно сохранить интервью: `-v` удаляет тома с данными.

Секреты находятся в локальном `.env`; он исключён из Git и нужен для последующих запусков. Не удаляйте его вместе с томами.

## Частые ошибки

- **Сборка прервалась при скачивании модели (curl: (56), unexpected eof while reading):** повторите ту же команду быстрого запуска. Загрузчик повторяет сетевые запросы, продолжает частичный файл и сохраняет проверенные артефакты в BuildKit-кэше. Не очищайте Docker build cache: это заставит скачивать модели заново. Команда docker compose down -v не исправляет сетевой сбой и удалит данные интервью.

- **Docker не запущен или недоступен:** запустите Docker Desktop либо Docker Engine и проверьте `docker info`.
- **`pwsh` не найден на Windows:** выполните команду через Windows PowerShell 5.1: `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-pilot.ps1`.
- **Порт занят:** стенд использует `127.0.0.1:8080` и `127.0.0.1:8083`. Освободите соответствующий порт и повторите запуск. Порт S3 `8333` наружу не публикуется.
- **`git pull` остановился из-за локального `compose.yaml`:** обновление не произошло. Сначала проверьте свои изменения и сохраните нужные в stash, затем выполните `git pull --ff-only`. Запускайте стенд только после успешного обновления.
- **Очередь live-диаризации переполнена во время интервью:** запись обоих каналов продолжается, а для live-оценки используется системный звук без подтверждения роли. В оценку могут попасть другие голоса; итоговые роли могут быть неполными. Проверьте архитектуру контейнера (`docker compose exec stt-service uname -m`), логи и метрики последнего `summary.json`: `docker compose exec stt-service find /data/diarization -name summary.json -type f -print`. Сравните `chunk_processing_ms` с длительностью модельного блока 0,64 с и проверьте `queue_wait_seconds`/`max_queue_depth_chunks`. Очередь в 128 входных фрагментов по умолчанию сглаживает пики, но не ускоряет модель.
- **Долго не переключается вопрос:** если подтверждение роли задерживает звук более чем на 8 секунд, задержанные неподтверждённые фрагменты временно идут в live-анализ из системного канала; диаризация продолжает работу и при подтверждении роли обычная фильтрация возобновляется. Другие голоса в таких фрагментах могут повлиять на оценку; оба канала продолжают записываться. Проверьте `unconfirmed_audio_ranges` и `end_to_candidate_gate_ms` в `integration-summary.json` соответствующего прогона.

При сбое запуска скрипт показывает состояние контейнеров и последние логи ключевых сервисов. Их можно запросить отдельно: `docker compose logs --tail=200 stt-service analytics whisper finalization-worker`.
