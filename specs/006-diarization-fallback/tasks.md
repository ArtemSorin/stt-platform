# Задачи изменения аварийной диаризации

**Ветка** — `refactor/report-at-the-end`
**Основание** — [спецификация](spec.md), [план](plan.md), [контракт](contracts/diarization-fallback.md), [приёмка](quickstart.md).

Пути даны от корня репозитория.

## Этап 1. Подготовка

- [ ] T001 Зафиксировать базовую ревизию, настройки и результаты целевых тестов из `specs/006-diarization-fallback/quickstart.md`. Подготовить воспроизводимые записи двух каналов с известными интервалами вне Git и записать условия в `specs/006-diarization-fallback/research.md`.
- [x] T002 Определить ожидаемый результат для каждого пути оценки в `stt-service/src/main/java/ru/sttplatform/gateway/session/Orchestrator.java`. Проследить от исходного кадра до VAD, снимка Vosk, live Whisper и входа архивной финализации.

## Этап 2. Основание

- [x] T003 Зафиксировать типизированный статус доступности в `stt-service/src/main/java/ru/sttplatform/diarization/session/DiarizationSession.java` по `Fallback.reason` из [data-model.md](data-model.md). Согласовать общую проверку причины для приёма звука и опроса в `stt-service/src/main/java/ru/sttplatform/gateway/session/SessionManager.java`.

## Этап 3. US1 — ждать роль (P1)

**Независимая проверка** — задержка 9–40 секунд, затем разные роли в одном ответе и отдельный сценарий истечения буфера.

- [x] T004 [P] [US1] Добавить сценарии задержки, смешанных ролей, пропуска и поступления роли после завершения вопроса в `stt-service/src/test/java/ru/sttplatform/gateway/OrchestratorPipelineTest.java` и `stt-service/src/test/java/ru/sttplatform/gateway/OrchestratorTest.java`. Проверить кадры и текст на входе аналитики.
- [x] T005 [P] [US1] Покрыть попадание посторонних слов в уточнение при отсутствии роли и при позднем решении Whisper в `stt-service/src/test/java/ru/sttplatform/gateway/OrchestratorWhisperPipelineTest.java`.
- [x] T006 [US1] Заменить раннюю выдачу звука ожиданием роли и ограниченным хранением в `stt-service/src/main/java/ru/sttplatform/gateway/session/Orchestrator.java`. Реализовать `PendingAudio.range` и `PendingAudio.disposition` из [data-model.md](data-model.md), исключить повторную выдачу, защитить VAD от ложного сигнала окончания речи при пробеле и оставить запись для финальной обработки.
- [x] T007 [US1] Применить отсев чужих и неподтверждённых интервалов во всех входах оценки и при обновлении текста Vosk/Whisper в `stt-service/src/main/java/ru/sttplatform/gateway/session/Orchestrator.java`. Перепроверить появление подтверждённой роли, смену вопроса, ручные команды и штатный сброс.

## Этап 4. US2 — резерв по подтверждённой причине (P1)

**Независимая проверка** — отказ модели и переполнение дают по одному переходу, посторонние ошибки сохраняют текущий путь завершения.

- [x] T008 [P] [US2] Добавить регрессии подтверждённого отказа, переполнения, одновременного опроса и аудиозапроса, гонки со stop и ошибок захвата в `stt-service/src/test/java/ru/sttplatform/gateway/ChannelAudioTest.java` и `stt-service/src/test/java/ru/sttplatform/diarization/session/DiarizationFallbackTest.java`. Проверить статус, предупреждение, запись обоих каналов и доступность команд.
- [x] T009 [US2] Подключить два разрешённых триггера в `stt-service/src/main/java/ru/sttplatform/diarization/session/DiarizationSession.java` и `stt-service/src/main/java/ru/sttplatform/gateway/session/SessionManager.java` по `Fallback.reason` из [data-model.md](data-model.md). Учитывать момент отказа, уже запрошенную остановку и независимые ошибки публикации. Сохранить остановку и освобождение моделей при завершении.
- [x] T010 [US2] Применить `Fallback.startSample` из [data-model.md](data-model.md) в `stt-service/src/main/java/ru/sttplatform/gateway/session/Orchestrator.java`. Сохранить подтверждённые роли, исходную шкалу, признак неопределённости и звук до начала ответа вне оценки.
- [x] T011 [US2] Проверить финализацию неполного интервью, доступность артефактов и оценивание без надёжной роли в `stt-service/src/test/java/ru/sttplatform/gateway/DeferredFinalizationPipelineTest.java` и `stt-service/src/test/java/ru/sttplatform/gateway/RealAnalyticsFinalizationTest.java`. При необходимости передать признаки неполноты через действующий worker и его тесты в `finalization-worker/src/test/`.

## Этап 5. US3 — подобрать очередь (P2)

**Независимая проверка** — при 39,2 с контролируемой задержки очередь выдерживает поток и освобождается, при устойчивой перегрузке достигает предела с одним переходом.

- [x] T012 [P] [US3] Воспроизвести краткий пик, восстановление и реальный отказ вставки после заполнения в `stt-service/src/test/java/ru/sttplatform/diarization/session/DiarizationAudioQueueTest.java`. Использовать детерминированное продвижение времени и согласованные размеры кадров.
- [x] T013 [US3] Внести стартовую ёмкость из `QueueMetrics.capacityFrames` в [data-model.md](data-model.md) в `stt-service/src/main/resources/application.yml` и `stt-service/src/main/java/ru/sttplatform/diarization/config/DiarizationProperties.java`. Проверить настройку по умолчанию и переопределение.
- [x] T014 [US3] Вывести `QueueMetrics.peakDepthFrames`, `QueueMetrics.oldestAgeMs` и `QueueMetrics.droppedFrames` из [data-model.md](data-model.md) через `stt-service/src/main/java/ru/sttplatform/diarization/session/DiarizationAudioQueue.java`, `stt-service/src/main/java/ru/sttplatform/diarization/session/DiarizationSession.java` и `stt-service/src/main/java/ru/sttplatform/diarization/session/LiveSession.java`. Сохранить имеющиеся счётчики и отделить возраст кадра от задержки подтверждения роли.
- [x] T015 [US3] Подтвердить или скорректировать ёмкость по нагрузке на целевой конфигурации с реальными моделями. Сопоставить результаты с критерием 80%, базовой ревизией и устойчивым отставанием в `specs/006-diarization-fallback/research.md`.

## Этап 6. Приёмка и документация

- [x] T016 Описать рабочие условия, настройку ёмкости и статусы в `docs/quickstart.md`, `docs/api/stt.openapi.yaml` и `docs/api/interview-events.md` в части затронутых полей или поведения. Сверить Javadoc и объясняющие комментарии на русском по `CONTRIBUTING.md`.
- [x] T017 Выполнить целевые и полные проверки из `specs/006-diarization-fallback/quickstart.md`. Провести двухканальный прогон с реальными моделями, проверить архив и приложить измерения и ограничения в `docs/project-journal.md` со ссылкой на исследование.
- [x] T018 Сверить покрытие всех требований, отметить выполненные задачи в `specs/006-diarization-fallback/tasks.md` и закоммитить изменения в `refactor/report-at-the-end`.

**Открытый подпункт T001** — базовая ревизия, настройки и результаты целевых прогонов сохранены в `research.md`, но отдельной записи с вручную подтверждёнными интервалами трёх ролей нет. Реальная нагрузочная запись повторяла контрольную речь, а второй канал был сформирован инверсией тех же PCM-сэмплов; этот материал не выдаётся за разметку акустической точности.

## Зависимости и стратегия

- T001–T003 предшествуют подключению переходов. Минимальный полезный результат — US1 и её независимая проверка.
- T004 и T005 можно готовить независимо. T008 и T012 затрагивают другие файлы и тоже могут выполняться независимо после согласования исходных сценариев.
- US2 опирается на согласованные причины и правила выпуска аудио US1. US3 можно проверить на очереди отдельно, а окончательный выбор подтвердить после US1 и US2 в полном тракте.
- T016–T018 завершаются после реализации и прогонов. T017 включает проверку контракта, а T018 сверяет FR-001–FR-006 и SC-001–SC-004.
