(() => {
  const panel = document.getElementById('archive-result');
  let session = new URLSearchParams(location.search).get('session');
  let current = null;
  async function refresh() {
    if (!session || session === current) return;
    current = session;
    try {
      const requestedSession = session;
      const response = await fetch('/api/interviews/' + encodeURIComponent(requestedSession));
      if (requestedSession !== session) return;
      if (response.status === 404) {
        panel.hidden = false;
        document.getElementById('archive-audio').textContent = '—';
        document.getElementById('archive-report').textContent = 'Интервью не найдено. Проверьте ссылку.';
        for (const id of ['archive-audio-link', 'archive-report-link', 'archive-transcript-link'])
          document.getElementById(id).hidden = true;
        return;
      }
      if (!response.ok) throw new Error('HTTP ' + response.status);
      const data = await response.json();
      if (requestedSession !== session) return;
      window.transcriptView?.archiveUpdate(requestedSession, data);
      window.onArchiveResult?.(requestedSession, data);
      panel.hidden = false;
      document.getElementById('archive-audio').textContent = data.audioStatus === 'saved' ? 'сохранена'
        : data.audioStatus === 'error' ? 'не удалось сохранить запись'
          : data.audioStatus === 'unavailable' ? 'запись временно недоступна' : 'запись сохраняется';
      document.getElementById('archive-report').textContent = data.reportStatus === 'ready' ? 'готов'
        : data.reportStatus === 'unavailable' ? 'отчёт временно недоступен'
          : data.reportStatus === 'processing' ? 'подготавливаем отчёт'
            : data.reportStatus === 'error' ? 'не удалось подготовить отчёт' : 'отчёт готовится';
      const audio = document.getElementById('archive-audio-link');
      const audioKind = data.artifacts.includes('audio_wav') ? 'audio_wav' : 'audio_mono_wav';
      audio.hidden = data.audioStatus !== 'saved';
      audio.href = '/api/interviews/' + encodeURIComponent(session) + '/artifacts/' + audioKind;
      const report = document.getElementById('archive-report-link');
      report.hidden = data.reportStatus !== 'ready';
      report.href = '/api/interviews/' + encodeURIComponent(session) + '/artifacts/report_xlsx';
      const transcript = document.getElementById('archive-transcript-link');
      transcript.hidden = data.reportStatus !== 'ready' || !data.artifacts.includes('transcripts_zip');
      transcript.href = '/api/interviews/' + encodeURIComponent(session) + '/artifacts/transcripts_zip';
      document.getElementById('archive-link').href = location.pathname + '?session=' + encodeURIComponent(session);
    } catch (_) {
      panel.hidden = false;
      document.getElementById('archive-report').textContent = 'Не удалось обновить архив. Проверьте подключение и повторите попытку.';
    } finally { current = null; }
  }
  window.archiveView = {update(id) { if (id) session = id; refresh(); }};
  setInterval(refresh, 5000);
  refresh();
})();
