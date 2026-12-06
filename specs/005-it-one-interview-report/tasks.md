# Задачи реализации итоговой анкеты IT One

**Ветка** `refactor/report-at-the-end`

**Основание** [spec.md](spec.md), [plan.md](plan.md), [research.md](research.md), [data-model.md](data-model.md), [контракт](contracts/report-xlsx.md), [quickstart.md](quickstart.md).

Пути указаны относительно корня репозитория.

## Этап 1. Подготовка

- [x] T001 Сверить базовую ревизию и повторить целевые тесты `ExcelReportTest`, `FinalizationScoringControllerTest`, `FridaJudgeTest`, `FridaJudgeResilienceTest`, `DeferredFinalizationPipelineTest`, `RealAnalyticsFinalizationTest`, `ArchiveBrowserControllerTest`, `FinalizationTranscriberTest`. Внести условия и результат в `specs/005-it-one-interview-report/research.md`.
- [x] T002 Инвентаризировать пакет книги и предметное содержимое. Описать `TemplateBaseline.version` из [data-model.md](data-model.md) по фактическому файлу в `specs/005-it-one-interview-report/contracts/report-xlsx.md`. Подготовить локальную проверку оригинала и синтетическую fixture в `ItOneTestBank`; не сохранять сгенерированный отчёт в Git.

## Этап 2. Основание

- [x] T003 Спроектировать и проверить карту `analytics-service/src/main/resources/interview/it-one-report-layout.tsv` по `team-questions.tsv` и `team-followups.tsv`. Применить `RowBinding.questionId`, `RowBinding.address` и `RowBinding.summaryRole` из [data-model.md](data-model.md). Сверить 50 ID, четыре основных итога, пять обязательных адресов, бонусные, профильные, справочные строки, пустые слоты и применимость задач к Java.
- [x] T004 Зафиксировать рубрику 1–5 и контрольные примеры в `specs/005-it-one-interview-report/contracts/report-xlsx.md` для `QuestionResult.assessment` и `QuestionResult.evidenceSource` из [data-model.md](data-model.md). Проверить границы, неполные данные, уточнения и отсутствие источника ручной оценки. Описать вклад по карте и подтвердить решение на контрольных ответах перед сдачей.
- [x] T005 Обеспечить доступ к `ReportInput.bankVersion`, `ReportInput.interviewMetadata` и `ReportInput.items` из [data-model.md](data-model.md) при сборке данных в `analytics-service/src/main/java/ru/sttplatform/analytics/engine/InterviewSession.java` и `analytics-service/src/main/java/ru/sttplatform/analytics/engine/InterviewDetails.java` либо в отдельной проекции рядом с ними. Сохранить чтение существующих снимков, устойчивые ID, привязку каталога, события и текущий JSON.

## Этап 3. US1 — скачать заполненную анкету (P1)

**Независимая проверка** — собрать XLSX с детерминированными итогами и скачать через локальный маршрут. Сверить структуру с исходником.

- [x] T006 [US1] Добавить проверки структуры, формул и разрешённых значений в `analytics-service/src/test/java/ru/sttplatform/analytics/export/ExcelReportTest.java`. Покрыть листы, формулы, стили, фильтры, валидацию, условное форматирование, отношения, VML, печать, кэши, длинные значения и безопасную запись текста.
- [x] T007 [P] [US1] Добавить проверку карты и проекции в `analytics-service/src/test/java/ru/sttplatform/analytics/export/ItOneReportProjectionTest.java`. Покрыть все 50 ID, новую активную редакцию после привязки, устаревшие снимки, незаданные и пропущенные вопросы, конфликты ID, неверные адреса и пустые поля.
- [x] T008 [US1] Реализовать ограниченное заполнение книги и проверку версии шаблона в `analytics-service/src/main/java/ru/sttplatform/analytics/export/InterviewExcelReport.java` или выделенном компоненте в `analytics-service/src/main/java/ru/sttplatform/analytics/export/`. Соблюсти `TemplateBaseline.version`, `RowBinding.address`, `RowBinding.summaryRole` и `ReportInput.interviewMetadata` из [data-model.md](data-model.md). Сохранить прикладные формулы и проверить корректный пересчёт.
- [x] T009 [US1] Подключить единый экспорт в `analytics-service/src/main/java/ru/sttplatform/analytics/web/ExcelReportService.java` и `analytics-service/src/main/java/ru/sttplatform/analytics/web/FinalizationScoringController.java`. Обеспечить настройку утверждённого файла для локального режима и Compose. Сохранить MIME, имена и действующие настройки скачивания.
- [x] T010 [US1] Проверить локальный маршрут и ошибки экспорта в `analytics-service/src/test/java/ru/sttplatform/analytics/export/ReportFilesTest.java` и интеграционной проверке `ExcelReportService`. Сверить скачанный XLSX с эталоном в Excel по `specs/005-it-one-interview-report/quickstart.md`.

## Этап 4. US2 — оценка FRIDA по итоговым ответам (P1)

**Независимая проверка** — изменить финальный текст или детерминированный ответ FRIDA и увидеть ожидаемое изменение в XLSX.

- [x] T011 [US2] Дополнить `analytics-service/src/test/java/ru/sttplatform/analytics/live/LiveInterviewJudgeTest.java` и `analytics-service/src/test/java/ru/sttplatform/analytics/web/FinalizationScoringControllerTest.java`. Проверить применение окончательного вердикта, связь с уточнением, таймаут, частичный ответ, отсутствие эталона и отклонение устаревшего вердикта.
- [x] T012 [P] [US2] Добавить тесты рубрики и резервов в `analytics-service/src/test/java/ru/sttplatform/analytics/export/ItOneAssessmentTest.java`. Проверить границы 1–5, происхождение оценки, расшифровку с неполным покрытием, отсутствие доказательств, неизвестность и бонусы.
- [x] T013 [US2] Сохранить результаты окончательного scoring и статус по ID в `analytics-service/src/main/java/ru/sttplatform/analytics/live/LiveInterview.java` и `analytics-service/src/main/java/ru/sttplatform/analytics/engine/InterviewSession.java` или прилегающей проекции. Реализовать `QuestionResult.answerState` и `QuestionResult.evidenceSource` из [data-model.md](data-model.md). При необходимости согласовать окно ожидания, таймауты и нагрузку очереди в `analytics-service/src/main/resources/application.yml` без изменения live-поведения.
- [x] T014 [US2] Рассчитать `QuestionResult.assessment` и `QuestionResult.comment` из [data-model.md](data-model.md) при построении отчёта в `analytics-service/src/main/java/ru/sttplatform/analytics/export/`. Проверить детерминизм, русские подписи и отсутствие выдуманных оценок или персональных данных.
- [x] T015 [US2] Дополнить `analytics-service/src/test/java/ru/sttplatform/analytics/judge/FridaRemoteAcceptanceTest.java` или действующую ручную проверку финальной FRIDA по `specs/005-it-one-interview-report/quickstart.md`. Зафиксировать подтверждённое участие реальной модели и измерения.

## Этап 5. US3 — архив и восстановление (P2)

**Независимая проверка** — завершить интервью, перезапустить worker и скачать одну готовую книгу по исходной ссылке.

- [x] T016 [US3] Расширить `stt-service/src/test/java/ru/sttplatform/gateway/RealAnalyticsFinalizationTest.java` и `stt-service/src/test/java/ru/sttplatform/gateway/ArchiveBrowserControllerTest.java`. Проверить реальные байты книги по контракту, совместимость старых файлов, существующие статусы, закрытие страницы и ошибки выгрузки.
- [x] T017 [P] [US3] Расширить `scripts/test-finalization-worker.py` и `scripts/smoke-finalization.py` проверкой готового XLSX, `PublishedReport.artifact` из [data-model.md](data-model.md), восстановления и доступности остальных артефактов. Прогнать архивные проверки PostgreSQL и SeaweedFS по `.github/workflows/ci.yml`.
- [x] T018 [US3] Проверить связь нового экспорта с `finalization-worker/src/main/java/ru/sttplatform/finalization/FinalizationWorker.java` и `stt-service/src/main/java/ru/sttplatform/gateway/api/ArchiveBrowserController.java`. При обнаружении регрессии исправить её в существующем потоке. Пройти сквозной двухканальный сценарий и повтор после остановки worker.

## Этап 6. Общие проверки и документация

- [x] T019 Обновить `README.md`, `docs/archive-pilot.md`, `docs/quickstart.md` и описания выдачи в `docs/api/analytics.openapi.yaml` и `docs/api/stt.openapi.yaml`. Для изменённых границ или потоков обновить `docs/diagrams/stt-platform-c4.puml` и PNG. При изменении модели или эксплуатации FRIDA обновить `docs/models.md` и соответствующий контракт. Проверить русские Javadoc и комментарии по `CONTRIBUTING.md`.
- [x] T020 Выполнить целевые и полные проверки по `specs/005-it-one-interview-report/quickstart.md`, включая Maven, Javadoc, Node, Python, Redocly, архивный и ручной прогоны. Записать результаты и ограничения в `docs/project-journal.md` со ссылкой на тематическое описание, если проводился эксперимент.
- [x] T021 Сверить состояние с `specs/005-it-one-interview-report/spec.md`, отметить завершённые задачи, проверить состав изменений и подготовить коммиты в `refactor/report-at-the-end` для ревью. Сведения о проверках и оставшихся ограничениях приложить к результату.

## Порядок и зависимости

- T001–T002 предшествуют T003–T005. После основания сценарий US1 можно проверить на детерминированных результатах, пока подготавливаются проверки US2.
- T006 и T007 проверяют разные области. T011 и T012 используют отдельные сценарии и файлы. T016 и T017 покрывают отдельные уровни архивной цепочки.
- Завершение US2 и US3 проверяется на общей сборке XLSX после T009 и T014. После сквозной проверки обновляются эксплуатационные документы и журнал.
- Минимальный технический этап показывает книгу через действующий маршрут. Полная поставка включает финальный результат FRIDA, архивный сценарий, проверки и документацию.

## Трассировка требований

| Требования | Задачи |
| --- | --- |
| FR-001, FR-002 | T002, T006, T008–T010, T016 |
| FR-003 | T003, T005, T007, T008 |
| FR-004, FR-005 | T004, T011–T015 |
| FR-006 | T005, T007, T008, T012–T014 |
| FR-007, FR-008, FR-009 | T009, T010, T016–T018 |
| FR-010 | T001, T006–T007, T010–T012, T015–T021 |
