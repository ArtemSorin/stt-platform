(() => {
  const el = id => document.getElementById(id);
  const panel = el('transcript-result'), actions = el('transcript-actions');
  let urls, loadedKey = '', requestNumber = 0, archiveSession = '';
  async function show(kind) {
    const number = ++requestNumber;
    try {
      const response = await fetch(urls[kind]);
      if (!response.ok) throw new Error('HTTP ' + response.status);
      const value = await response.text();
      if (number === requestNumber) {
        el('transcript-full').textContent = (value || 'Речь не распознана.')
          .replace(/\(резерв (?:Vosk|Nemotron)\)/gi, '(резервное распознавание)');
        actions.hidden = false;
        el('transcript-result-state').textContent = /\(резерв (?:Vosk|Nemotron)\)/i.test(value) || value.includes('[Аудио этого участка не распознано]')
          ? 'Транскрипция готова с резервом или нераспознанными участками. Проверьте отмеченные фрагменты.'
          : 'Транскрипция готова.';
      }
    } catch (error) {
      if (number === requestNumber) {
        loadedKey = '';
        actions.hidden = false;
        el('transcript-result-state').textContent = 'Не удалось загрузить транскрипцию. Попробуйте другой вариант или скачайте архив.';
      }
    }
  }
  function ready(id, value) {
    const key = id + ':' + value.zip;
    if (key === loadedKey) return;
    loadedKey = key; urls = value; panel.hidden = false; actions.hidden = true;
    el('transcript-result-state').textContent = 'Загружаем транскрипцию.';
    el('transcript-zip').href = value.zip;
    el('transcript-link').href = location.pathname + '?session=' + encodeURIComponent(id);
    show('timed');
  }
  el('transcript-show-timed').onclick = () => show('timed');
  el('transcript-show-plain').onclick = () => show('plain');
  window.transcriptView = {
    archiveUpdate(id, data) {
      if (data.reportStatus === 'ready' && data.artifacts.includes('transcript_timed_md')
          && data.artifacts.includes('transcript_md') && data.artifacts.includes('transcripts_zip')) {
        archiveSession = id;
        const base = '/api/interviews/' + encodeURIComponent(id) + '/artifacts/';
        ready(id, {plain:base+'transcript_md', timed:base+'transcript_timed_md', zip:base+'transcripts_zip'});
      }
    },
    update(phase, value, error, id, progress) {
      if (archiveSession && archiveSession === id && !['live','degraded','enrolling','preparing'].includes(phase)) return;
      if (archiveSession && archiveSession !== id) archiveSession = '';
      if (value && id) ready(id, value);
      else if (error) { panel.hidden = false; actions.hidden = true; el('transcript-result-state').textContent = 'Не удалось подготовить транскрипцию. Проверьте архив или повторите попытку позже.'; }
      else if (phase === 'stopping') {
        panel.hidden = false; actions.hidden = true;
        el('transcript-result-state').textContent = 'Готовим полную транскрипцию после интервью.';
      }
      else if (phase === 'live' || phase === 'degraded' || phase === 'enrolling' || phase === 'preparing') {
        ++requestNumber; loadedKey = ''; panel.hidden = true; actions.hidden = true;
      }
    }
  };
  const id = new URLSearchParams(location.search).get('session');
  if (id && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(id)) {
    const base = '/api/interviews/' + id + '/transcripts/';
    ready(id, {plain:base+'transcript.md', timed:base+'transcript-timed.md', zip:base+'transcripts.zip'});
  }
})();
