# Задачи очистки интерфейса интервью

**Ветка Git** — `refactor/report-at-the-end`
**Основание** — [спецификация](spec.md), [план](plan.md), [контракт](contracts/ui-presentation.md), [приёмка](quickstart.md).

Метки `[P]` означают независимую работу с разными файлами. Метки `[US1]`–`[US3]` связывают задачи со сценариями спецификации. Пути указаны от корня репозитория.

## Этап 1. Подготовка

- [x] T001 Сверить базовую ревизию и состав страниц в `specs/007-clean-interview-ui/research.md`. Снять исходный вид страниц из `stt-service/src/main/resources/static/` на двух ширинах по `specs/007-clean-interview-ui/quickstart.md` и сохранить снимки вне Git.

## Этап 2. Основание

- [x] T002 Сверить узлы страниц с привязками обработчиков в `stt-service/src/main/resources/static/integrated-app.js`, `stt-service/src/main/resources/static/test-app.js`, `stt-service/src/main/resources/static/archive-view.js` и `stt-service/src/main/resources/static/transcript-view.js`. Уточнить границы между рабочим статусом, подсказкой к действию и готовностью материала по `specs/007-clean-interview-ui/data-model.md`. Зафиксировать ожидаемое поведение при удалении каждого общего узла.

## Этап 3. US1 — провести интервью (P1)

**Независимая проверка** — обычное интервью и смена роли или резервный статус показывают вопрос, реплики и действия без журнала, пути, очереди и внутренних причин.

- [x] T003 [P] [US1] Обновить регрессии в `stt-service/src/test/js/integrated-page.test.cjs` и `stt-service/src/test/js/integrated-audio-setup.test.cjs`. Проверить исчезновение служебного вывода, сохранение чисел оценки, таймера, реплик, подсказок и переходов вопроса.
- [x] T004 [US1] Очистить разметку и вывод в `stt-service/src/main/resources/static/integrated.html` и `stt-service/src/main/resources/static/integrated-app.js`. Удалить карточку журнала и связанные записи, технические счётчики и путь. Сохранить оформление и пользовательские блоки. Заменить причину резерва состоянием интервью и роли согласно `specs/007-clean-interview-ui/contracts/ui-presentation.md`.
- [x] T005 [US1] Упростить подписи предварительной подсказки, решения, частичного текста и ожидания в `stt-service/src/main/resources/static/integrated-app.js`. Сохранить значения показателей, предлагаемое уточнение, разделение оценок, таймеры переходов, озвучку и отправку событий.

## Этап 4. US2 — восстановиться после сбоя (P1)

**Независимая проверка** — запрещённый микрофон, потеря источника и ошибка действия дают понятную подсказку и ожидаемые кнопки без красной плашки.

- [x] T006 [US2] Добавить проверки отказа разрешения, потери звука, успешного повтора и сбоя телеметрии в `stt-service/src/test/js/integrated-audio-setup.test.cjs` и `stt-service/src/test/js/test-page.test.cjs`. Проверить, что исходный текст исключения не попадает на страницу и подсказка очищается при смене состояния.
- [x] T007 [US2] Настроить нейтральные подсказки в `stt-service/src/main/resources/static/integrated-app.js`, `stt-service/src/main/resources/static/test-app.js` и `stt-service/src/main/resources/static/stt.html`. Заменить красные области в `stt-service/src/main/resources/static/integrated.html` и `stt-service/src/main/resources/static/test.html` обычным текстом в существующих блоках. Сохранить очистку ресурсов, повтор, завершение и доступность сообщений для экранных дикторов.

## Этап 5. US3 — открыть результаты (P2)

**Независимая проверка** — готовый или частичный архив сохраняет ссылки и открывается повторно. Вспомогательные страницы сохраняют управление и полезный результат.

- [x] T008 [P] [US3] Обновить `stt-service/src/test/js/archive-view.test.cjs` и `stt-service/src/test/js/transcript-view.test.cjs` для нейтральных статусов, ошибки загрузки, частичной доступности и прежних ссылок.
- [x] T009 [US3] Убрать служебный статус из `stt-service/src/main/resources/static/archive-view.js` и разметки `stt-service/src/main/resources/static/integrated.html` и `stt-service/src/main/resources/static/test.html`. Упростить состояния в `stt-service/src/main/resources/static/transcript-view.js`. Сохранить переключение форматов, содержание транскрипции и ссылки.
- [x] T010 [US3] Убрать дубли и внутренние причины неполноты из вывода отчёта в `stt-service/src/main/resources/static/integrated-app.js`. Сохранить разбивку по вопросам, приоритет готового архива и старые XLSX. Подтвердить прежние значения и скачивание в `stt-service/src/test/js/integrated-page.test.cjs`.
- [x] T011 [US3] Убрать журнал, служебные подписи и отладочные поля вывода результата в `stt-service/src/main/resources/static/test.html`, `stt-service/src/main/resources/static/test-app.js` и `stt-service/src/main/resources/static/stt.html`. Сохранить содержание тестового результата в существующей карточке, элементы управления и навигацию. Скорректировать проверки в `stt-service/src/test/js/test-page.test.cjs`.

## Этап 6. Приёмка и документация

- [x] T012 Удалить мёртвые селекторы из `stt-service/src/main/resources/static/style.css`. Сверить HTML и JS из `stt-service/src/main/resources/static/`, чтобы убедиться в отсутствии обращений к удалённым элементам и в сохранении текущих CSS токенов и оформления остальных блоков.
- [x] T013 Выполнить набор из `stt-service/src/test/js/` и ручные проверки по `specs/007-clean-interview-ui/quickstart.md`. Сравнить экраны с базой, провести интервью от захвата до скачивания отчёта, отдельно проверить повторное открытие и негативные сценарии.
- [x] T014 Обновить `docs/quickstart.md` и внести фактические результаты в `docs/project-journal.md` по `CONTRIBUTING.md`. Сверить FR-001–FR-006 и SC-001–SC-004, отметить выполненные пункты в `specs/007-clean-interview-ui/tasks.md`.

## Зависимости и стратегия

- T001 → T002 → первая проверяемая поставка US1 (T003–T005).
- US2 (T006–T007) использует тот же вывод состояния, поэтому правки общего файла JS выполняются после US1. Подтвердить US2 отдельно через сбой и восстановление.
- US3 (T008–T011) проверяется по готовому архиву и вспомогательным страницам. T008 можно начать одновременно с US1, поскольку он меняет другие тестовые файлы. Общие HTML и JS править последовательно.
- T012–T014 выполняются после трёх сценариев. Для демонстрации пользователю нужно завершить все три, включая ошибки и скачивание.
