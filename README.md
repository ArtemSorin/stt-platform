# stt-platform

Платформа локального интервью: STT принимает аудио и определяет роли, аналитика ведёт интервью и оценивает ответы, а фоновый обработчик завершает отчёт. В Compose запускаются семь контейнеров; `common` — общая библиотека.

| Компонент | Адрес | Назначение |
|---|---:|---|
| STT и диаризация | `http://127.0.0.1:8080` | Потоковый Nemotron ASR системного канала, Nemotron Diarization/CAM++, браузерное API и страницы интервью. |
| Аналитика | `http://127.0.0.1:8083` | Вопросы, предварительные подсказки, решения, оценки и XLSX. |
| Фоновая финализация | внутренняя сеть Compose | Постоянные задания, повторное распознавание Nemotron ASR, передача ответов аналитике и публикация файлов. |
| Nemotron ASR | внутренняя сеть Compose, порт 9000 | Потоковое и итоговое распознавание одной моделью из общего контейнера. |
| FRIDA helper (опционально) | `http://127.0.0.1:9100` | Семантическая оценка ответов; при недоступности применяются правила. |

## Архитектура

### Быстрый запуск

Установите Docker с Compose V2, включите Linux-контейнеры и подключите компьютер к интернету. Для первого запуска также нужны несколько гигабайт свободного места: Docker скачает образы и модели. Скрипт создаст `.env`, проверит Compose, соберёт семь контейнеров и дождётся готовности STT и `finalization-worker`. При повторном запуске секреты и данные сохраняются.

#### macOS

```sh
git clone -b refactor/add-fisrt-containerization https://github.com/ArtemSorin/stt-platform.git
cd stt-platform
sh ./scripts/start-pilot.sh
```

Для Apple Silicon используется нативный Linux `arm64`; для Mac на Intel — `amd64`. Не задавайте `DOCKER_DEFAULT_PLATFORM=linux/amd64` и не подключайте amd64 override на Apple Silicon.

#### Linux

Установите Docker Engine и Compose V2, затем выполните из терминала:

```sh
git clone -b refactor/add-fisrt-containerization https://github.com/ArtemSorin/stt-platform.git
cd stt-platform
sh ./scripts/start-pilot.sh
```

Скрипт использует архитектуру Docker Engine (`amd64` или `arm64`). Убедитесь, что текущий пользователь может запускать `docker` без интерактивного запроса пароля.

#### Windows

Запустите Docker Desktop в режиме Linux-контейнеров. В Windows PowerShell 5.1 выполните:

```powershell
git clone -b refactor/add-fisrt-containerization https://github.com/ArtemSorin/stt-platform.git
cd stt-platform
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-pilot.ps1
```

Если установлен PowerShell 7, можно использовать `pwsh -NoProfile -File .\scripts\start-pilot.ps1`. Если `pwsh` не найден, используйте встроенный `powershell` из примера выше.

Подробности для трёх систем, проверка готовности, логи, остановка и решение частых проблем собраны в [руководстве быстрого запуска](docs/quickstart.md). [Запуск FRIDA на другом Windows-ноутбуке](docs/quickstart.md#frida-на-другом-windows-ноутбуке) позволяет разгрузить основной компьютер. После сообщения «Стенд готов» откройте http://127.0.0.1:8080/.

Логи: `docker compose logs -f`; остановка: `docker compose down`. Сохраните `.env` и тома для следующего запуска. `docker compose down -v` удаляет данные интервью. Nemotron ASR и FRIDA сохраняют модели в постоянных томах. FRIDA использует int8 ONNX на CPU (`FRIDA_BACKEND=torch` включает PyTorch), оценку можно выключить через `JUDGE_ENABLED=false`.

Проверьте архитектуру STT командой `docker compose exec stt-service uname -m`: на Apple Silicon ожидается `aarch64`, на Intel/AMD — `x86_64`. При перегрузке live-диаризации новый запуск отключит только определение ролей и продолжит запись обоих каналов и итоговую обработку; роли в отчёте могут быть неполными. Проверьте `docker compose logs -f stt-service` и `summary.json` в `/data/diarization`. Увеличение очереди не ускоряет inference.

#### Обновление уже клонированного проекта

Если `git pull` сообщает, что локальные изменения в `compose.yaml` будут перезаписаны, обновление не произошло. Не запускайте проект до успешного обновления: следующая отдельная команда всё равно может выполниться и поднять старую ревизию. Сначала посмотрите свои изменения, сохраните их в stash, затем обновите ветку. Stash оставьте до проверки новой конфигурации.

В macOS и Linux из корня проекта:

```sh
git status --short
git diff HEAD -- compose.yaml
git stash push -m "local Compose changes before update" -- compose.yaml &&
git pull --ff-only &&
unset COMPOSE_FILE COMPOSE_PATH_SEPARATOR DOCKER_DEFAULT_PLATFORM &&
git log -1 --oneline &&
sh ./scripts/start-pilot.sh
```

В PowerShell 7:

```powershell
git status --short
git diff HEAD -- compose.yaml
git stash push -m "local Compose changes before update" -- compose.yaml
if ($LASTEXITCODE -ne 0) { throw 'Не удалось сохранить локальный compose.yaml.' }
git pull --ff-only
if ($LASTEXITCODE -ne 0) { throw 'Обновление не выполнено; не запускайте стенд.' }
Remove-Item Env:COMPOSE_FILE -ErrorAction SilentlyContinue
Remove-Item Env:COMPOSE_PATH_SEPARATOR -ErrorAction SilentlyContinue
Remove-Item Env:DOCKER_DEFAULT_PLATFORM -ErrorAction SilentlyContinue
git log -1 --oneline
powershell -ExecutionPolicy Bypass -File .\scripts\start-pilot.ps1
```

Локальные правки остаются в stash. Сравните их с обновлённым `compose.yaml` через `git stash show -p` и переносите только настройки, которые по-прежнему нужны. Не возвращайте старое принудительное `linux/amd64` для Apple Silicon: новая сборка STT выбирает `linux/arm64` автоматически.

Пилотный архив: PostgreSQL, SeaweedFS, аналитика, STT, Nemotron ASR, FRIDA и обработчик работают в Compose. Версия банка привязана к интервью; WAV и результаты отправляются через постоянную очередь. После подтверждения задания вкладку можно закрыть; прежняя ссылка отдаёт запись, транскрипцию и готовый XLSX. [Запуск и ограничения архива](docs/archive-pilot.md).

Для Java-интервью итоговый XLSX заполняет предоставленную анкету IT One: в ней расположены все 50 вопросов закреплённого Java-банка, эталоны и оценки, доступные по итоговой расшифровке. Формулы, оформление, порядок и видимость листов остаются свойствами исходной книги. FRIDA оценивает финальный текст; резервная оценка помечается в комментарии к вопросу. Ссылка, локальное скачивание, старые файлы, JSON, транскрипции и записи продолжают работать по прежним маршрутам. Подробнее: [отчёт IT One](docs/it-one-java-report.md).

```mermaid
flowchart LR
    Browser[Браузер на Windows, macOS или Linux] -->|PCM и команды| STT[STT в Compose на Linux amd64 или arm64]
    STT -->|события и реестр| Analytics[Аналитика в Compose]
    Analytics --> DB[(PostgreSQL: версии и реестр)]
    STT -->|аудио и журналы| S3[(Приватное S3)]
    Analytics -->|XLSX| S3
    STT --> Disk[(Рабочий диск и очередь)]
    STT -->|снимок и запрос финализации| Analytics
    Worker[Фоновый обработчик] -->|задания и ответы| Analytics
    Worker -->|читает и публикует файлы| S3
    Worker -->|распознавание| Asr[Nemotron ASR]
    Analytics --> FRIDA[FRIDA: опционально]
```

![C4 Container: stt-platform](docs/diagrams/stt-platform-c4.png)

Диаграмма показывает контейнеры и их связи. S3 доступен только из сети Compose и не занимает порт на хосте. [Исходник PlantUML](docs/diagrams/stt-platform-c4.puml) можно открыть и изменить на [plantuml.online](https://plantuml.online/); PNG для Miro: [C4-схема](docs/diagrams/stt-platform-c4.png). Точные идентификаторы и подтверждённые версии моделей приведены в [реестре моделей](docs/models.md).

## Запуск из IntelliJ на Windows

1. Установите JDK 17 и откройте корневой `pom.xml` как Maven-проект в IntelliJ IDEA.
Отдельный запуск JVM требует доступного контейнера ASR и локальной библиотеки диаризации; отдельный Python-автозапуск распознавания не поддерживается. Предпочтительный запуск для всех ОС описан в [quickstart](docs/quickstart.md).

## Сценарии

- **Основной:** `http://localhost:8080/` или `/integrated.html`. Всегда использует запись эталона и диаризацию.
- **Тест аналитики:** `http://localhost:8080/test.html`. Не запускает диаризацию; всё аудио микрофона во время ответа считается речью кандидата.
- **Прямой STT:** WebSocket `ws://localhost:8080/ws/stt`, бинарные кадры PCM16 mono 16 кГц; команды `flush` и `eof` описаны в [справочнике WebSocket](docs/api/interview-events.md).

## Сборка и тесты

Из корня репозитория:

```powershell
mvn test
mvn package
mvn -pl stt-service,analytics-service,finalization-worker -am package javadoc:javadoc
node --test stt-service/src/test/js/*.test.cjs
python -m unittest discover -s stt-service/nemotron-asr -p 'test_*.py' -v
python -m unittest discover -s analytics-service/judge -p 'test_*.py' -v
```

Проверка контрактов: `npx --yes @redocly/cli@1.34.2 lint docs/api/stt.openapi.yaml docs/api/analytics.openapi.yaml docs/api/nemotron-asr.openapi.yaml docs/api/frida-helper.openapi.yaml`.

Для отдельного контейнерного теста восстановления требуются Docker и `boto3`: `python -m pip install boto3==1.40.67`, затем `python scripts/test-finalization-worker.py --image finalization-worker:ci`. Скрипт запускает изолированные тестовые контейнеры и проверяет восстановление после перезапуска, отказ S3, повтор публикации и контрольные суммы.

Для проверки реальных STT/Nemotron ASR на неперсональной WAV-записи используйте `python scripts/smoke-finalization.py <путь-к-записи.wav>` (PCM16 mono 16 кГц). Сценарий проверяет готовность транскрипции и XLSX по прежнему ID. Полная двухканальная ручная приёмка описана в [инструкции](specs/004-background-finalization/quickstart.md).

## Карта документации

- [Архитектура и поток аудио](docs/architecture.md)
- [Быстрый запуск: Windows, macOS, Linux](docs/quickstart.md)
- [Модели, источники и подтверждённые снимки](docs/models.md)
- [Настройка и запуск Windows](docs/windows-setup.md)
- [HTTP/OpenAPI-контракты](docs/api/README.md)
- [WebSocket-события и последовательности](docs/api/interview-events.md)
- [Архитектурные решения](docs/adr/README.md)
- [Журнал проекта и тематические материалы](docs/project-journal.md)
- [Обновление документации при изменении поведения](CONTRIBUTING.md)

## Данные и безопасность

Модели, аудиозаписи и результаты интервью не хранятся в Git. Выходные файлы создаются под `runs/` и `reports/`; XLSX может содержать ответы и отчётные данные кандидата. Оба Spring Boot сервиса по умолчанию слушают только `127.0.0.1`. Не публикуйте порты сервиса в сеть без отдельной аутентификации и сетевой защиты.

После завершения интервью страницы основного и тестового режимов показывают полную транскрипцию и скачивают ZIP с вариантами с таймкодами и без них. Файлы и ссылка на сессию сохраняются локально в `runs/integrated/<session>/transcripts/`; подробности — в [инструкции Windows](docs/windows-setup.md).
