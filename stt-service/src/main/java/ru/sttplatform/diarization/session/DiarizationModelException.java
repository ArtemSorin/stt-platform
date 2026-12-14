package ru.sttplatform.diarization.session;

/**
 * Явный отказ Nemotron/CAM++, который допускает переход интервью в резерв диаризации.
 *
 * @version 1.0.0
 */
public final class DiarizationModelException extends RuntimeException {
    /**
     * Создаёт отказ с причиной, чтобы не переводить транспортные ошибки в резерв модели.
     *
     * @param operation операция модели
     * @param cause исходный отказ модели
     */
    public DiarizationModelException(String operation, Throwable cause) {
        super("Отказ модели диаризации во время операции «" + operation + "».", cause);
    }
}
