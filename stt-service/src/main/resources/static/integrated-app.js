const $ = id => document.getElementById(id);
const enroll = $('enroll'), finish = $('finish');
const ENROLLMENT_DURATION_MS = 10_000;
const AUDIO_SAMPLE_RATE = 16_000;
let stream, display, context, micSource, systemSource, worklet, sessionId;
let mode = 'idle', sequence = 0, closing = false, finishRequested = false, pending = Promise.resolve(), stopResolver, workletFailed = false;
let enrollmentStartedAt = 0, enrollmentTimer, enrollmentFinishing = false;
let startTime = 0, polling = false, currentQuestionKey = '', scheduledQuestionKey = '', questionTimer;
let lastDecision = '', lastPreviewKey = '', lastPreviewId = '', lastReportSignature = '', eventLines = [];
let voices = [], activeQuestion = null, questionBlocked = false, questionRetracted = false;
// Поколение отсеивает запоздавшие события отменённой озвучки и предыдущего интервью.
let ttsGeneration = 0, ttsWatchdog, questionReady = false, ttsInProgress = false, ttsManualRequired = false;
let voiceRotationStartId = '';
let archivedReportSession = '', archivedReport = null, archivedReportLoading = '', legacyReportSession = '';
const questionVoiceAssignments = new Map();

async function request(path, body, headers = {}) {
  const response = await fetch(path, {method: body === undefined ? 'GET' : 'POST', body,
    headers: {...headers, ...(sessionId ? {'X-Session-Id': sessionId} : {})}});
  const data = await response.json();
  if (!response.ok) throw new Error(data.error || `HTTP ${response.status}`);
  return data;
}
function showError(message) { $('error').textContent = String(message).replace(/whisper/gi, 'итоговое распознавание'); $('error').hidden = false; }
function clearError() { $('error').hidden = true; }
function time(seconds) {
  const value = Math.floor(seconds);
  return `${String(Math.floor(value / 60)).padStart(2, '0')}:${String(value % 60).padStart(2, '0')}`;
}
function log(message) {
  const row = document.createElement('div');
  row.textContent = `${new Date().toLocaleTimeString()} · ${message}`;
  $('log').prepend(row); eventLines.unshift(row);
  while (eventLines.length > 35) eventLines.pop()?.remove();
}
function recordTts(event, questionText, voice) {
  request('/api/tts/event', JSON.stringify({event, question:questionText,
    voice:voice?.name || '', voice_lang:voice?.lang || ''}), {'Content-Type':'application/json'})
    .catch(error => showError(error.message));
}
function actionText(action) {
  return ({ASK_FOLLOW_UP:'Нужно уточнение', NEXT_QUESTION:'Ответ достаточный · следующий вопрос',
    FINISH:'Вопросы завершены'})[action] || action || 'Решение';
}
function scoreText(value) {
  if (value == null || value === '') return '—';
  const number = Number(value);
  return Number.isFinite(number) ? number.toLocaleString('ru-RU', {maximumFractionDigits:2}) : String(value);
}
function renderFinalReport(report, excel, phase) {
  const panel = $('final-report'), body = $('report-body');
  const download = $('report-download');
  if (excel?.url) {
    download.href = excel.url;
    download.hidden = false;
    download.textContent = `Скачать XLSX-отчёт${excel.file ? ` · ${excel.file}` : ''}`;
  } else download.hidden = true;
  if (!report) {
    body.hidden = true;
    if (finishRequested || phase === 'stopping') {
      panel.hidden = false;
      $('report-state').textContent = phase === 'error'
        ? 'Итоговый отчёт не получен. Проверьте ошибку обработки и файлы результата.'
        : 'Завершаем обработку аудио и ждём итоговый отчёт.';
    } else panel.hidden = true;
    return;
  }
  panel.hidden = false; body.hidden = false;
  $('report-state').textContent = 'Итоговая оценка готова.';
  const signature = JSON.stringify(report);
  if (signature === lastReportSignature) return;
  lastReportSignature = signature;

  $('report-total').textContent = `${scoreText(report.total ?? report.totalText)} / 10`;
  $('report-verdict').textContent = report.verdict || 'Оценка завершена';
  const answered = report.answeredQuestions ?? '—', planned = report.plannedQuestions ?? '—';
  $('report-counts').textContent = `${report.finishedEarly ? 'Интервью завершено досрочно' : 'Интервью завершено'} · отвечено на ${answered} из ${planned} вопросов.`;

  const dimensions = [
    ['Полнота', 'completeness'], ['Техническая точность', 'technical'],
    ['Терминология', 'terminology'], ['Скорость', 'speed']
  ];
  const scores = $('report-scores'); scores.replaceChildren();
  for (const [label, key] of dimensions) {
    const item = document.createElement('div'); item.className = 'report-score';
    const name = document.createElement('span'); name.textContent = label;
    const value = document.createElement('strong'); value.textContent = `${scoreText(report[key])} / 10`;
    item.append(name, value); scores.append(item);
  }

  const questionList = $('report-questions'); questionList.replaceChildren();
  for (const [index, question] of (Array.isArray(report.questions) ? report.questions : []).entries()) {
    const item = document.createElement('article'); item.className = 'report-question';
    const title = document.createElement('strong');
    title.textContent = `Вопрос ${question.number ?? index + 1} · ${question.topic || question.level || 'Интервью'}`;
    const text = document.createElement('p'); text.textContent = question.question || '';
    const details = document.createElement('p');
    details.textContent = `Покрытие ${question.coveragePercent ?? '—'}% · попыток: ${question.attempts ?? '—'} · полнота ${scoreText(question.completeness)} · техническая точность ${scoreText(question.technical)}`;
    item.append(title, text, details);
    if (Array.isArray(question.missing) && question.missing.length) {
      const missing = document.createElement('p'); missing.textContent = `Не прозвучало: ${question.missing.join(', ')}`;
      item.append(missing);
    }
    questionList.append(item);
  }
}

window.onArchiveResult = async (id, data) => {
  if (data.reportStatus !== 'ready') return;
  if (!data.artifacts.includes('report_json')) {
    legacyReportSession = id;
    if (archivedReportSession !== id && (mode === 'done' || !sessionId)) {
      $('final-report').hidden = false;
      $('report-state').textContent = 'Отчёт готов и доступен для скачивания в архиве.';
    }
    return;
  }
  if (archivedReportSession === id || archivedReportLoading === id) return;
  archivedReportLoading = id;
  try {
    const response = await fetch('/api/interviews/' + encodeURIComponent(id) + '/artifacts/report_json');
    if (!response.ok) throw new Error('HTTP ' + response.status);
    const value = await response.json();
    if ((sessionId && sessionId !== id) || !value.report) return;
    archivedReport = value;
    archivedReportSession = id;
    renderFinalReport(value.report, {url:'/api/interviews/' + encodeURIComponent(id) + '/artifacts/report_xlsx'}, 'finished');
    showArchiveReportWarnings(value);
  } catch (_) {
    $('final-report').hidden = false;
    $('report-state').textContent = 'Не удалось загрузить оценку. Скачайте отчёт из архива.';
  } finally { if (archivedReportLoading === id) archivedReportLoading = ''; }
};
function showArchiveReportWarnings(value) {
  const report = value.report;
  $('report-counts').textContent = `${report.finishedEarly ? 'Интервью завершено досрочно' : 'Интервью завершено'} · отвечено на ${report.answeredQuestions ?? '—'} из ${report.plannedQuestions ?? '—'} вопросов.`;
  const warnings = [];
  if (value.transcriptSource === 'vosk_fallback') warnings.push('Итоговая оценка построена по резервной транскрипции Vosk.');
  if (value.transcriptSource === 'mixed') warnings.push('В итоговой транскрипции есть резервные или нераспознанные участки.');
  if (value.scoringIncomplete) warnings.push('Оценка FRIDA неполная; использованы резервные правила.');
  if (value.transcriptIncomplete) warnings.push('В транскрипции есть спорные участки; проверьте результат.');
  if (value.referencesMissing) warnings.push('Нет эталонов для части уточнений.');
  if (warnings.length) $('report-counts').textContent += ' ' + warnings.join(' ');
}
function questionKey(q) { return [q.number, q.followUpNumber, q.text].join('|'); }
function renderTranscript(integration) {
  const rows = integration.timeline_words || [];
  const target = $('transcript'); target.replaceChildren();
  if (!rows.length) {
    target.textContent = integration.mixed_transcript || '—';
  } else {
    let previous = null, line = null;
    for (const word of rows) {
      const baseRole = word.role || 'Не определено';
      const role = word.role_status === 'preliminary' ? `${baseRole} · предварительно` : baseRole;
      if (role !== previous) {
        if (line) target.append(line, document.createElement('br'));
        line = document.createElement('span');
        const speaker = document.createElement('strong');
        speaker.className = role === 'Не определено' ? 'unknown' : 'speaker';
        speaker.textContent = `${role}: `; line.append(speaker); previous = role;
      }
      line.append(document.createTextNode(`${word.word || ''} `));
    }
    if (line) target.append(line);
  }
  const partials = integration.channel_partials;
  const partialText = partials?.system ? `Кандидат/система · ${partials.system}` : '';
  $('partial').textContent = partialText ? `${partialText} (предварительно)` : integration.mixed_partial
    ? `${integration.current_role || 'Не определено'} · ${integration.mixed_partial} (предварительно)`
    : 'Промежуточный текст Vosk появится во время речи.';
}
function render(status) {
  const phase = status.phase || 'idle', integration = status.integration || {};
  $('phase').textContent = ({idle:'Ожидание', enrolling:'Запись эталона · звук компьютера', preparing:'Создаём эталон',
    retry:'Повторите эталон', live:'Интервью · анализ идёт',
    degraded:'Интервью · live-диаризация остановлена', stopping:'Завершаем анализ',
    finished:'Интервью завершено', error:'Ошибка обработки'})[phase] || phase;
  $('light').classList.toggle('active', phase === 'enrolling' || phase === 'live' || phase === 'degraded');
  $('role').textContent = phase === 'degraded' ? 'Live-роли временно недоступны'
    : phase === 'live' || phase === 'stopping' ? integration.current_role || status.role || 'Ожидаем речь' : '—';
  $('audio-time').textContent = `${(status.audio_seconds || 0).toFixed(1).replace('.', ',')} с`;
  $('queue').textContent = `${status.queue_depth_chunks || 0} кадров`;
  if (status.output_dir) $('output').textContent = status.output_dir;
  if (status.error) showError(status.error);
  if (integration.bridge_error) showError(integration.bridge_error);
  if (integration.candidate_warning) showError(integration.candidate_warning);
  window.transcriptView?.update(phase, integration.transcripts, integration.transcript_error, status.session_id, integration.transcript_progress);
  window.archiveView?.update(status.session_id);
  renderTranscript(integration);
  const archiveValue = archivedReportSession === status.session_id ? archivedReport : null;
  renderFinalReport(archiveValue?.report || integration.report,
    archiveValue ? {url:'/api/interviews/' + encodeURIComponent(status.session_id) + '/artifacts/report_xlsx'} : integration.excel, phase);
  if (!archiveValue && !integration.report && legacyReportSession === status.session_id) {
    $('final-report').hidden = false;
    $('report-state').textContent = 'Отчёт готов и доступен для скачивания в архиве.';
  }
  // При каждом обновлении состояния заново собираем строку, чтобы предупреждения не накапливались.
  if (integration.report) {
    const report = integration.report;
    $('report-counts').textContent = `${report.finishedEarly ? 'Интервью завершено досрочно' : 'Интервью завершено'} · отвечено на ${report.answeredQuestions ?? '—'} из ${report.plannedQuestions ?? '—'} вопросов.`;
  }
  if (integration.report && integration.report_transcript_source === 'vosk_fallback')
    $('report-counts').textContent += ' Итоговая оценка построена по резервной транскрипции Vosk.';
  if (integration.report && integration.report_transcript_source === 'mixed')
    $('report-counts').textContent += ' В итоговой транскрипции есть резервные участки Vosk или нераспознанные фрагменты.';
  if (integration.report && integration.report_scoring_incomplete)
    $('report-counts').textContent += ' Оценка FRIDA неполная; использованы резервные правила.';
  if (integration.report && integration.report_transcript_incomplete)
    $('report-counts').textContent += ' В транскрипции есть спорные или нераспознанные участки; проверьте результат.';
  if (integration.report && integration.report_references_missing)
    $('report-counts').textContent += ' Нет эталонов для части уточнений; их отдельная оценка недоступна.';
  if (archiveValue) showArchiveReportWarnings(archiveValue);

  const question = integration.question;
  if (question) {
    activeQuestion = question;
    const key = questionKey(question), waitMs = integration.question_wait_ms || 0;
    questionRetracted = Boolean(integration.decision_retracted);
    questionBlocked = waitMs > 0 || questionRetracted || Boolean(integration.question_pending);
    if (key !== currentQuestionKey) {
      currentQuestionKey = key; scheduledQuestionKey = '';
      questionReady = false; ttsManualRequired = false;
      clearTimeout(questionTimer);
      $('question').textContent = question.text || '—';
      $('question-meta').textContent = `Вопрос ${question.number || ''} · ${question.level || ''} · ${question.topic || ''}`;
      log(`Поступил вопрос ${question.number || ''}${question.followUp ? ' (уточнение)' : ''}`);
    }
    const ttsOn = $('tts-enabled').checked && 'speechSynthesis' in window;
    $('asked').hidden = ttsOn && !ttsManualRequired;
    const interviewActive = phase === 'live' || phase === 'degraded';
    $('asked').disabled = !interviewActive || questionBlocked || questionReady || ttsInProgress;
    $('skip').disabled = !interviewActive || questionBlocked || ttsInProgress;
    if (integration.question_pending) {
      // Переход подтверждается по обработанному аудио, а не по настенным часам браузера.
      clearTimeout(questionTimer);
      $('asked').disabled = true; $('skip').disabled = true;
      $('tts-state').textContent = 'Проверяем окончание ответа кандидата.';
    } else if (integration.decision_retracted) {
      clearTimeout(questionTimer); scheduledQuestionKey = key;
      $('tts-state').textContent = 'Кандидат продолжил ответ: прежний вопрос остаётся активным, TTS ждёт нового решения.';
      $('asked').disabled = true; $('skip').disabled = true;
    } else {
    if (waitMs > 0 && mode === 'live') {
      $('tts-state').textContent = `Ждём окно отмены ответа: ${(waitMs / 1000).toFixed(1)} с.`;
      $('asked').disabled = true;
      if (scheduledQuestionKey !== key) {
        scheduledQuestionKey = key;
        const expected = key;
        questionTimer = setTimeout(() => {
          if (currentQuestionKey === expected && !questionRetracted) {
            questionBlocked = false;
            scheduledQuestionKey = expected;
            speakQuestion(question, expected);
          }
        }, waitMs + 25);
      }
    } else if (mode === 'live' && !questionReady && scheduledQuestionKey !== key) {
      scheduledQuestionKey = key;
      speakQuestion(question, key);
    }
    }
  }

  const preview = integration.preview;
  if (preview) {
    const previewKey = [preview.recognized, preview.coveragePercent, preview.reason, preview.suggestedFollowUp].join('|');
    $('preview').textContent = `Предварительно · ${actionText(preview.action)} · ${preview.engine === 'frida' ? 'оценка FRIDA' : 'покрытие'} ${preview.coveragePercent}%${preview.engine === 'frida' && preview.lexicalCoveragePercent != null ? ` · совпадение с эталоном ${preview.lexicalCoveragePercent}%` : ''} · ${preview.answerWords} слов · ${preview.reason || ''}`
      + (preview.suggestedFollowUp ? ` · Уточнить: ${preview.suggestedFollowUp}` : '')
      + (preview.end_to_preview_ms != null ? ` · ${preview.end_to_preview_ms} мс` : '');
    if (previewKey !== lastPreviewKey) { lastPreviewKey = previewKey; log(`Предварительная подсказка: ${actionText(preview.action)}, ${preview.coveragePercent}%`); }
    if (preview.event_id && preview.event_id !== lastPreviewId) {
      lastPreviewId = preview.event_id;
      request('/api/ui/seen', new Uint8Array(), {'X-Event-Id':String(preview.event_id)})
        .catch(error => showError(error.message));
    }
  } else if (lastPreviewKey) {
    $('preview').textContent = 'Предварительная подсказка отменена: роль кандидата больше не подтверждается.';
    lastPreviewKey = ''; log('Предварительная подсказка отменена');
  }
  if (integration.decision) {
    const d = integration.decision, t = d.timing || {};
    $('decision').textContent = `${actionText(d.action)} · ${d.reason || ''} · ${d.engine === 'frida' ? 'оценка FRIDA' : 'покрытие'} ${d.coveragePercent ?? '—'}%${d.engine === 'frida' && d.lexicalCoveragePercent != null ? ` · совпадение с эталоном ${d.lexicalCoveragePercent}%` : ''} · ${d.answerWords ?? '—'} слов · решение ${t.serverMs ?? '—'} мс внутри STT-сервиса`
      + (d.end_to_decision_ms != null ? ` · от конца речи ${d.end_to_decision_ms} мс` : '');
    if (d.event_id && d.event_id !== lastDecision) {
      lastDecision = d.event_id;
      log(`Итоговое решение аналитики: ${actionText(d.action)}, покрытие ${d.coveragePercent}%`);
      request('/api/ui/seen', new Uint8Array(), {'X-Event-Id': String(d.event_id)})
        .catch(error => showError(error.message));
    }
  } else if (lastDecision) {
    lastDecision = '';
    $('decision').textContent = 'Решение отменено: кандидат продолжил ответ; текущий вопрос сохранён.';
    log('Решение отменено, интервью продолжено');
  }

  if (phase === 'retry') {
    enroll.disabled = false; enroll.textContent = 'Повторить запись голоса'; finish.disabled = true;
  } else if (phase === 'live' || phase === 'degraded') {
    enroll.disabled = true; finish.disabled = false;
    $('hint').textContent = phase === 'degraded'
      ? 'Диаризация перегружена. Запись продолжается; для оценки используется системный звук, который может содержать другие голоса.'
      : 'Эталон записан из звука компьютера; для live-анализа используется системный звук, оба канала записываются для итоговой транскрипции.';
  } else if (phase === 'finished' || phase === 'error') {
    enroll.disabled = false; enroll.textContent = 'Новое интервью'; finish.disabled = true;
  }
}
function speakQuestion(question, key) {
  if (currentQuestionKey !== key || mode !== 'live' || questionBlocked) return;
  if (!$('tts-enabled').checked || !('speechSynthesis' in window)) {
    ttsInProgress = false; ttsManualRequired = true;
    $('tts-state').textContent = 'Озвучка выключена: задайте вопрос вслух и нажмите кнопку ниже.';
    $('asked').hidden = false; $('asked').disabled = false; $('skip').disabled = false;
    return;
  }
  if (!voices.length) loadVoices();
  $('asked').hidden = true; $('asked').disabled = true; $('skip').disabled = true;
  $('tts-state').textContent = 'Озвучиваю вопрос. После озвучки автоматически начнётся анализ ответа.';
  const utterance = new SpeechSynthesisUtterance(question.spoken || question.text);
  const generation = ++ttsGeneration;
  ttsInProgress = true;
  const selected = voiceForQuestion(question);
  if (selected) { utterance.voice = selected; utterance.lang = selected.lang; }
  else utterance.lang = 'ru-RU';
  utterance.rate = Number($('rate').value);
  const voiceLabel = selected?.name || 'голос браузера по умолчанию';
  let done = false;
  const after = async () => {
    if (done || generation !== ttsGeneration || currentQuestionKey !== key || mode !== 'live') return;
    done = true; clearTimeout(ttsWatchdog);
    try {
      await request('/api/question/asked', new Uint8Array());
      if (generation !== ttsGeneration || currentQuestionKey !== key || mode !== 'live') return;
      ttsInProgress = false; questionReady = true; $('tts-state').textContent = 'Вопрос озвучен · можно отвечать';
      log('TTS завершён, поток ответа открыт');
    } catch (error) {
      if (generation !== ttsGeneration || currentQuestionKey !== key || mode !== 'live') return;
      ttsInProgress = false; showError(error.message); ttsManualRequired = true; $('asked').hidden = false; $('asked').disabled = false;
    }
  };
  const manualRecovery = () => {
    if (done || generation !== ttsGeneration || currentQuestionKey !== key || mode !== 'live') return;
    done = true; clearTimeout(ttsWatchdog); ttsInProgress = false; ttsManualRequired = true;
    // Без события завершения TTS нельзя автоматически считать вопрос заданным.
    speechSynthesis.cancel();
    $('tts-state').textContent = 'Не удалось завершить озвучку. Задайте вопрос и подтвердите вручную.';
    $('asked').hidden = false; $('asked').disabled = false; $('skip').disabled = false;
  };
  utterance.onstart = () => { recordTts('start', question.text, selected); log(`TTS начал вопрос ${question.number || ''} · ${voiceLabel}`); };
  utterance.onend = () => { recordTts('finish', question.text, selected); after(); };
  utterance.onerror = () => { if (generation !== ttsGeneration) return; recordTts('error', question.text, selected); manualRecovery(); };
  speechSynthesis.cancel(); speechSynthesis.speak(utterance);
  ttsWatchdog = setTimeout(manualRecovery, Math.max(30000, (question.spoken || question.text).length * 250));
  $('tts-state').textContent = `Озвучиваю голосом «${voiceLabel}». Уточнения сохраняют голос основного вопроса.`;
  log(`TTS озвучивает вопрос ${question.number || ''} голосом «${voiceLabel}»`);
}
function voiceId(voice) { return voice.voiceURI || `${voice.name}|${voice.lang || ''}`; }
function russianVoices() { return voices.filter(voice => /^ru(?:-|$)/i.test(voice.lang || '')); }
function voiceForQuestion(question) {
  if (!voices.length) loadVoices();
  const russian = russianVoices();
  const pool = russian.length ? russian : voices;
  if (!pool.length) return null;
  const qNumber = Number(question.number);
  const questionId = Number.isFinite(qNumber) && qNumber > 0
    ? String(qNumber) : String(question.questionId || question.text || questionKey(question));
  const assigned = questionVoiceAssignments.get(questionId);
  if (assigned) {
    const existing = voices.find(voice => voiceId(voice) === assigned);
    if (existing) return existing;
    questionVoiceAssignments.delete(questionId);
  }

  if (!voiceRotationStartId) voiceRotationStartId = $('voice').value;
  const firstVoiceId = voiceRotationStartId;
  const firstIndex = Math.max(0, pool.findIndex(voice => voiceId(voice) === firstVoiceId));
  const questionIndex = Number.isFinite(qNumber) && qNumber > 0
    ? qNumber - 1 : questionVoiceAssignments.size;
  const selected = pool[(firstIndex + questionIndex) % pool.length];
  questionVoiceAssignments.set(questionId, voiceId(selected));
  return selected;
}
function loadVoices() {
  if (!('speechSynthesis' in window)) return;
  voices = speechSynthesis.getVoices();
  const russian = russianVoices(), available = russian.length ? russian : voices;
  const select = $('voice'), previous = select.value; select.replaceChildren();
  for (const voice of available) {
    const option = document.createElement('option'); option.value = voiceId(voice);
    option.textContent = `${voice.name}${voice.lang ? ` · ${voice.lang}` : ''}`; select.append(option);
  }
  const preferred = available.find(voice => voiceId(voice) === previous) || available[0];
  if (preferred) select.value = voiceId(preferred);
  const detail = $('voice-state');
  if (detail) detail.textContent = russian.length
    ? `Русских голосов доступно: ${russian.length}. Голоса основных вопросов чередуются по кругу; уточнения сохраняют голос своего вопроса.${russian.length < 6 ? ' Для шести основных вопросов часть голосов повторится.' : ' Для шести вопросов будут разные голоса.'}`
    : 'Русские голоса браузера не найдены. Проверьте установленные голоса; для вопросов будет использован доступный голос браузера.';
}
if ('speechSynthesis' in window) { speechSynthesis.onvoiceschanged = loadVoices; loadVoices(); }
$('rate').oninput = () => $('rate-value').textContent = Number($('rate').value).toFixed(2).replace('.', ',');
$('tts-enabled').onchange = () => {
  ++ttsGeneration; clearTimeout(ttsWatchdog); ttsInProgress = false;
  if (!$('tts-enabled').checked && 'speechSynthesis' in window) {
    if (speechSynthesis.speaking && activeQuestion) recordTts('cancel', activeQuestion.text, voiceForQuestion(activeQuestion));
    speechSynthesis.cancel();
  }
  if (!questionReady) scheduledQuestionKey = '';
  if (activeQuestion && currentQuestionKey && !questionBlocked && !questionReady) {
    scheduledQuestionKey = currentQuestionKey;
    speakQuestion(activeQuestion, currentQuestionKey);
  }
};

function stopAudio() {
  if (!worklet || workletFailed || (mode !== 'enroll' && mode !== 'live')) return Promise.resolve();
  const ended = new Promise(resolve => { stopResolver = resolve; });
  worklet.port.postMessage('stop'); return ended;
}
function releaseAudio() {
  ++ttsGeneration; clearTimeout(ttsWatchdog); ttsInProgress = false;
  clearTimeout(enrollmentTimer); enrollmentTimer = undefined;
  for (const captured of [stream, display]) captured?.getTracks().forEach(track => {
    track.onended = null; track.stop();
  });
  micSource?.disconnect(); systemSource?.disconnect(); worklet?.disconnect(); context?.close();
  stream = display = context = micSource = systemSource = worklet = undefined;
  workletFailed = false;
  if ('speechSynthesis' in window) speechSynthesis.cancel();
}
function systemAudioAvailable() {
  return display?.getVideoTracks()[0]?.readyState === 'live' && display?.getAudioTracks()[0]?.readyState === 'live';
}
async function sourceLost(reason) {
  if (closing || mode === 'done' || mode === 'idle') return;
  closing = true;
  clearTimeout(enrollmentTimer); enrollmentTimer = undefined;
  showError(({system_audio_lost:'Демонстрация экрана или системный звук прервались.',
    microphone_lost:'Микрофон отключился.', capture_error:'Обработка звука в браузере остановилась.'})[reason]
    + ' Сохраняем обработанную часть интервью.');
  try {
    if (mode === 'enroll' || mode === 'live') await stopAudio();
    mode = 'stopping'; try { await pending; } catch (error) { showError(error.message); }
    if (sessionId) render(await request('/api/finish', new Uint8Array(), {'X-Stop-Reason': reason}));
  } catch (error) { showError(error.message); }
  finally { mode = 'done'; releaseAudio(); enroll.disabled = false; closing = false; }
}
async function prepareAudio() {
  // Запрос демонстрации экрана должен начаться непосредственно по нажатию кнопки.
  display = await navigator.mediaDevices.getDisplayMedia({video: {displaySurface:'monitor'}, audio:true,
    systemAudio:'include', monitorTypeSurfaces:'include'});
  const video = display.getVideoTracks()[0], systemAudio = display.getAudioTracks()[0];
  if (video?.getSettings().displaySurface !== 'monitor')
    throw new Error('Выберите весь экран, не окно или вкладку, и включите передачу системного звука.');
  if (!systemAudio || systemAudio.readyState !== 'live')
    throw new Error('Chrome/Edge не передал системный звук. Повторите выбор всего экрана со звуком.');
  stream = await navigator.mediaDevices.getUserMedia({audio:{channelCount:1, echoCancellation:true, noiseSuppression:false, autoGainControl:false}});
  const microphone = stream.getAudioTracks()[0];
  if (!microphone || microphone.readyState !== 'live') throw new Error('Не удалось получить звук микрофона.');
  const echoCancellation = microphone.getSettings?.().echoCancellation;
  if (echoCancellation === false || echoCancellation == null)
    log('Браузер не подтвердил эхоподавление микрофона. При заметном эхо используйте наушники.');
  try { context = new AudioContext({sampleRate:AUDIO_SAMPLE_RATE}); }
  catch (_) { throw new Error('Браузер не смог создать аудиоконтекст с частотой 16 кГц.'); }
  // Оба входа приводятся браузером к частоте контекста до обработки в Worklet.
  if (context.sampleRate !== AUDIO_SAMPLE_RATE) throw new Error('Браузер не поддерживает аудиоконтекст с частотой 16 кГц.');
  await context.audioWorklet.addModule('/integrated-worklet.js');
  micSource = context.createMediaStreamSource(stream);
  systemSource = context.createMediaStreamSource(new MediaStream([systemAudio]));
  worklet = new AudioWorkletNode(context, 'mono-pcm', {numberOfInputs:2, numberOfOutputs:1, outputChannelCount:[1]});
  micSource.connect(worklet, 0, 1); systemSource.connect(worklet, 0, 0); worklet.connect(context.destination);
  worklet.port.onmessage = event => {
    if (event.data.type === 'stopped') { stopResolver?.(); stopResolver = undefined; return; }
    if (event.data.type !== 'audio') return;
    const path = mode === 'enroll' ? '/api/enrollment/audio' : '/api/audio/channels';
    const number = sequence++;
    pending = pending.then(() => request(path, event.data.buffer, {'X-Sequence':String(number)}));
    pending.catch(error => { showError(error.message); if (mode === 'live') sourceLost('capture_error'); });
  };
  worklet.onprocessorerror = () => {
    // Ошибившийся Worklet больше не ответит на stop; не оставляем завершение интервью в ожидании.
    workletFailed = true;
    stopResolver?.(); stopResolver = undefined;
    if (closing) showError('Обработка звука в браузере остановилась. Сохраняем обработанную часть интервью.');
    else return sourceLost('capture_error');
  };
  video.onended = systemAudio.onended = () => sourceLost('system_audio_lost');
  microphone.onended = () => {
    if (closing || mode === 'idle' || mode === 'done') return;
    // Прекращённая дорожка даёт тишину; системный канал продолжает записываться.
    showError('Микрофон отключился. Речь кандидата продолжает обрабатываться, но речь интервьюера не записывается.');
    log('Микрофон отключился; системный звук остаётся активным.');
    request('/api/audio/microphone-lost', new Uint8Array()).catch(error => showError(error.message));
  };
  await context.resume();
  if (!systemAudioAvailable()) throw new Error('Демонстрация экрана или системный звук прервались до начала.');
}
async function startEnrollment() {
  clearError(); enroll.disabled = true; mode = 'opening'; sessionId = undefined;
  currentQuestionKey = scheduledQuestionKey = ''; lastDecision = ''; lastPreviewKey = lastPreviewId = '';
  questionVoiceAssignments.clear(); voiceRotationStartId = '';
  enrollmentFinishing = false; enrollmentStartedAt = 0;
  finishRequested = false; lastReportSignature = '';
  $('final-report').hidden = true; $('report-body').hidden = true;
  $('report-state').textContent = 'Итоговая оценка появится после завершения интервью.';
  $('log').replaceChildren(); eventLines = [];
  $('question').textContent = 'Появится после записи эталона'; $('preview').textContent = 'Предварительной подсказки пока нет';
  $('decision').textContent = 'Ожидаем ответ кандидата';
  try {
    if (!navigator.mediaDevices?.getDisplayMedia || !navigator.mediaDevices?.getUserMedia)
      throw new Error('Откройте страницу на localhost в Chrome или Edge.');
    await prepareAudio();
    if (!systemAudioAvailable() || mode !== 'opening') throw new Error('Демонстрация экрана прервалась до начала записи.');
    const status = await request('/api/enrollment/start', new Uint8Array());
    sessionId = status.session_id; pending = Promise.resolve(); sequence = 0; mode = 'enroll'; startTime = performance.now();
    enrollmentStartedAt = performance.now();
    worklet.port.postMessage('enroll');
    enroll.disabled = false; enroll.textContent = 'Остановить запись эталона';
    $('hint').textContent = 'Попросите кандидата говорить около 10 секунд. Его голос должен быть слышен из компьютера.';
    enrollmentTimer = setTimeout(() => { if (mode === 'enroll') finishEnrollment(); }, ENROLLMENT_DURATION_MS);
    render(status); log('Началась десятисекундная запись эталона из звука компьютера');
  } catch (error) { showError(error.message); releaseAudio(); mode = 'idle'; enroll.disabled = false; }
}
async function finishEnrollment() {
  if (mode !== 'enroll' || enrollmentFinishing) return;
  enrollmentFinishing = true;
  clearTimeout(enrollmentTimer); enrollmentTimer = undefined;
  enroll.disabled = true;
  try {
    await stopAudio(); mode = 'preparing'; await pending;
    if (!systemAudioAvailable()) { await sourceLost('system_audio_lost'); return; }
    const status = await request('/api/enrollment/finish', new Uint8Array(), {'X-Audio-Mode':'channels'});
    if (status.phase === 'retry') { render(status); mode = 'retry'; releaseAudio(); return; }
    if (status.phase !== 'live') throw new Error(status.error || 'Не удалось начать анализ.');
    pending = Promise.resolve(); sequence = 0; mode = 'live'; startTime = performance.now(); worklet.port.postMessage('live');
    render(status);
    $('hint').textContent = 'Эталон готов. TTS задаст первый вопрос, затем автоматически откроется анализ ответа.';
    enroll.disabled = true; finish.disabled = false; log('Эталон принят, оба источника передаются в STT раздельно');
  } catch (error) {
    showError(error.message);
    if (sessionId) try { await request('/api/finish', new Uint8Array(), {'X-Stop-Reason':'capture_error'}); } catch (_) {}
    releaseAudio(); mode = 'done'; enroll.disabled = false;
  } finally { enrollmentFinishing = false; }
}
async function finishInterview() {
  if (closing || mode !== 'live') return;
  closing = true; finishRequested = true; finish.disabled = true;
  renderFinalReport(null, 'stopping');
  try { await stopAudio(); mode = 'stopping'; await pending; render(await request('/api/finish', new Uint8Array(), {'X-Stop-Reason':'requested'})); }
  catch (error) { showError(error.message); }
  finally { releaseAudio(); closing = false; mode = 'done'; }
}
enroll.onclick = () => {
  if (mode === 'enroll') finishEnrollment();
  else if (mode === 'idle' || mode === 'retry' || mode === 'done') startEnrollment();
};
finish.onclick = finishInterview;
$('asked').onclick = async () => {
  $('asked').disabled = true;
  try { await request('/api/question/asked', new Uint8Array()); questionReady = true; $('tts-state').textContent='Вопрос задан · можно отвечать'; log('Интервьюер отметил вопрос заданным'); }
  catch (error) { showError(error.message); $('asked').disabled = false; }
};
$('skip').onclick = async () => {
  $('skip').disabled = true;
  try { await request('/api/question/skip', new Uint8Array()); log('Вопрос пропущен'); }
  catch (error) { showError(error.message); $('skip').disabled = false; }
};
setInterval(async () => {
  if (mode === 'enroll' && enrollmentStartedAt) {
    $('timer').textContent = time(Math.max(0, ENROLLMENT_DURATION_MS - (performance.now() - enrollmentStartedAt)) / 1000);
  } else if (mode === 'live') $('timer').textContent = time((performance.now() - startTime) / 1000);
  if (polling) return; polling = true;
  try {
    const status = await request('/api/status');
    if (mode !== 'opening' && status.session_id && status.session_id === sessionId) {
      render(status);
      if ((status.phase === 'error' || status.phase === 'finished') && mode === 'live') { mode='stopping'; releaseAudio(); }
      if (status.phase === 'finished' || status.phase === 'error') mode='done';
      if (status.phase === 'retry') mode='retry';
    }
  } catch (error) { showError(error.message); }
  finally { polling = false; }
}, 250);
