const $ = id => document.getElementById(id);
let stream, context, source, worklet;
let sessionId = new URLSearchParams(location.search).get('session') || undefined;
let mode = 'idle', captureEnabled = false, sequence = 0, pending = Promise.resolve();
let polling = false, questionKey = '', scheduledQuestion = '', questionTimer, finishRequested = false, stopResolver;
let archiveReportSession = '', archiveReportLoading = '';
// Позднее событие старой озвучки не должно открывать новую попытку ответа.
let ttsGeneration = 0, ttsWatchdog;

async function request(path, body, headers = {}) {
  const response = await fetch(path, {method: body === undefined ? 'GET' : 'POST', body,
    headers: {...headers, ...(sessionId ? {'X-Session-Id': sessionId} : {})}});
  const data = await response.json();
  if (!response.ok) throw new Error(data.error || `HTTP ${response.status}`);
  return data;
}
function showNotice(message = 'Не удалось выполнить действие. Проверьте подключение и попробуйте ещё раз.') {
  $('error').textContent = message;
  $('error').classList.remove('hidden');
}
function clearNotice() { $('error').textContent = ''; $('error').classList.add('hidden'); }
function actionText(action) {
  return ({ASK_FOLLOW_UP:'Нужно уточнение', NEXT_QUESTION:'Ответ достаточный · следующий вопрос',
    FINISH:'Вопросы завершены'})[action] || 'Решение принято';
}
function scoreText(value) {
  if (value == null || value === '') return '—';
  const number = Number(value);
  return Number.isFinite(number) ? number.toLocaleString('ru-RU', {maximumFractionDigits:2}) : String(value);
}
function renderReport(report, excel, integration) {
  const panel = $('report');
  panel.replaceChildren();

  const total = document.createElement('div'); total.className = 'report-overall';
  const score = document.createElement('strong'); score.textContent = `${scoreText(report.total ?? report.totalText)} / 10`;
  const verdict = document.createElement('span'); verdict.textContent = report.verdict || 'Оценка завершена';
  total.append(score, verdict); panel.append(total);

  const summary = document.createElement('p'); summary.className = 'hint';
  summary.textContent = `${report.finishedEarly ? 'Интервью завершено досрочно' : 'Интервью завершено'} · отвечено на ${report.answeredQuestions ?? '—'} из ${report.plannedQuestions ?? '—'} вопросов.`;
  if (['nemotron_stream_fallback', 'vosk_fallback'].includes(integration.report_transcript_source) || integration.report_transcript_source === 'mixed'
      || integration.report_scoring_incomplete || integration.report_transcript_incomplete || integration.report_references_missing)
    summary.textContent += ' Часть результата может быть неполной; проверьте транскрипцию.';
  panel.append(summary);

  const scores = document.createElement('div'); scores.className = 'report-scores';
  for (const [label, key] of [['Полнота','completeness'], ['Техническая точность','technical'],
    ['Терминология','terminology'], ['Скорость','speed']]) {
    const item = document.createElement('div'); item.className = 'report-score';
    const name = document.createElement('span'); name.textContent = label;
    const value = document.createElement('strong'); value.textContent = `${scoreText(report[key])} / 10`;
    item.append(name, value); scores.append(item);
  }
  panel.append(scores);

  const heading = document.createElement('h2'); heading.className = 'report-heading'; heading.textContent = 'По вопросам';
  panel.append(heading);
  const questionList = document.createElement('div'); questionList.className = 'report-questions';
  for (const [index, question] of (Array.isArray(report.questions) ? report.questions : []).entries()) {
    const item = document.createElement('article'); item.className = 'report-question';
    const title = document.createElement('strong'); title.textContent = `Вопрос ${question.number ?? index + 1} · ${question.topic || question.level || 'Интервью'}`;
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
  panel.append(questionList);
  if (excel?.url) {
    const link = document.createElement('a'); link.href = excel.url; link.textContent = 'Скачать XLSX-отчёт';
    panel.append(link);
  }
  panel.classList.remove('hidden');
}
window.onArchiveResult = async (id, data) => {
  if (!sessionId || id !== sessionId || data.reportStatus !== 'ready'
      || !Array.isArray(data.artifacts) || !data.artifacts.includes('report_json')
      || archiveReportSession === id || archiveReportLoading === id) return;
  archiveReportLoading = id;
  try {
    const response = await fetch('/api/interviews/' + encodeURIComponent(id) + '/artifacts/report_json');
    if (!response.ok) throw new Error('report unavailable');
    const value = await response.json();
    if (sessionId !== id || !value.report) return;
    archiveReportSession = id;
    renderReport(value.report, {url:'/api/interviews/' + encodeURIComponent(id) + '/artifacts/report_xlsx'}, {
      report_transcript_source:value.transcriptSource,
      report_scoring_incomplete:value.scoringIncomplete,
      report_transcript_incomplete:value.transcriptIncomplete,
      report_references_missing:value.referencesMissing
    });
  } catch (_) {
    if (sessionId === id) showNotice('Не удалось загрузить итоговую оценку. Скачайте XLSX-отчёт из архива.');
  } finally { if (archiveReportLoading === id) archiveReportLoading = ''; }
};
function questionId(question) { return `${question.number}|${question.followUpNumber}|${question.text}`; }
function cleanup() {
  ++ttsGeneration; clearTimeout(ttsWatchdog);
  captureEnabled = false;
  clearTimeout(questionTimer);
  stream?.getTracks().forEach(track => { track.onended = null; track.stop(); });
  source?.disconnect(); worklet?.disconnect();
  if (context && context.state !== 'closed') context.close();
  if ('speechSynthesis' in window) speechSynthesis.cancel();
  stream = context = source = worklet = undefined;
}
async function start() {
  questionKey = ''; scheduledQuestion = ''; clearTimeout(questionTimer);
  sessionId = undefined; archiveReportSession = ''; archiveReportLoading = '';
  $('report').replaceChildren(); $('report').classList.add('hidden');
  $('start').disabled = true;
  clearNotice();
  try {
    if (!navigator.mediaDevices?.getUserMedia) throw new Error('Откройте страницу на localhost в Chrome или Edge.');
    stream = await navigator.mediaDevices.getUserMedia({audio:{channelCount:1,echoCancellation:true,noiseSuppression:true,autoGainControl:true}});
    context = new AudioContext();
    await context.audioWorklet.addModule('/stt-pcm-worklet.js');
    source = context.createMediaStreamSource(stream);
    worklet = new AudioWorkletNode(context, 'pcm-processor');
    worklet.port.onmessage = event => {
      if (event.data?.type === 'stopped') { stopResolver?.(); stopResolver = undefined; return; }
      if (mode !== 'live' && mode !== 'stopping') return;
      const number = sequence++;
      const candidateEnabled = captureEnabled;
      pending = pending.then(() => request('/api/audio', event.data, {'X-Sequence':String(number), 'X-Candidate-Enabled':String(candidateEnabled)}));
      pending.catch(() => { showNotice('Передача записи прервалась. Завершаем интервью и сохраняем обработанную часть.'); finish('capture_error'); });
    };
    const mute = context.createGain(); mute.gain.value = 0;
    source.connect(worklet).connect(mute).connect(context.destination);
    await context.resume();
    const state = await request('/api/test/start', JSON.stringify({candidate:$('candidate').value.trim(),
      nemotronAsrEnabled:$('whisper').checked}), {'Content-Type':'application/json'});
    sessionId = state.session_id; sequence = 0; mode = 'live'; finishRequested = false;
    worklet.port.postMessage('start');
    $('setup').classList.add('hidden'); $('controls').classList.remove('hidden');
    $('interview').classList.remove('hidden'); $('finish').disabled = false;
    stream.getAudioTracks()[0].onended = () => {
      showNotice('Микрофон отключился. Завершаем интервью; подключите его перед новым запуском.');
      finish('microphone_lost');
    };
  } catch (error) {
    showNotice('Не удалось начать тест. Разрешите доступ к микрофону и проверьте подключение.');
    cleanup(); mode = 'idle'; $('start').disabled = false;
  }
}
async function askQuestion(question) {
  if (mode !== 'live' || !question || scheduledQuestion === questionKey) return;
  scheduledQuestion = questionKey;
  captureEnabled = false;
  $('skip').disabled = true; $('asked').disabled = true;
  if (!$('tts').checked || !('speechSynthesis' in window)) {
    $('asked').classList.remove('hidden'); $('asked').disabled = false;
    $('status').textContent = 'Задайте вопрос вслух и нажмите кнопку, чтобы начать ответ.';
    return;
  }
  $('asked').classList.add('hidden'); captureEnabled = false;
  $('status').textContent = 'Озвучивается вопрос';
  const utterance = new SpeechSynthesisUtterance(question.spoken || question.text);
  const expectedKey = questionKey, generation = ++ttsGeneration;
  let completed = false;
  utterance.lang = 'ru-RU';
  utterance.onstart = () => request('/api/tts/event', JSON.stringify({event:'start',question:question.text}),
    {'Content-Type':'application/json'}).catch(() => {});
  const ready = async event => {
    if (completed || generation !== ttsGeneration || expectedKey !== questionKey || mode !== 'live') return;
    completed = true; clearTimeout(ttsWatchdog);
    request('/api/tts/event', JSON.stringify({event,question:question.text}), {'Content-Type':'application/json'})
      .catch(() => {});
    try {
      await pending;
      await request('/api/question/asked', new Uint8Array());
      captureEnabled = true; $('status').textContent = 'Слушаю ответ'; $('skip').disabled = false;
    } catch (error) {
      showNotice('Не удалось подтвердить вопрос. Повторите действие или подтвердите его вручную.');
      $('asked').classList.remove('hidden'); $('asked').disabled = false;
    }
  };
  const manualRecovery = () => {
    if (completed || generation !== ttsGeneration || expectedKey !== questionKey || mode !== 'live') return;
    completed = true; clearTimeout(ttsWatchdog);
    speechSynthesis.cancel();
    $('asked').classList.remove('hidden'); $('asked').disabled = false; $('skip').disabled = false;
    $('status').textContent = 'Задайте вопрос и подтвердите вручную.';
  };
  utterance.onend = () => ready('finish');
  utterance.onerror = manualRecovery;
  speechSynthesis.cancel(); speechSynthesis.speak(utterance);
  ttsWatchdog = setTimeout(manualRecovery, Math.max(30000, (question.spoken || question.text).length * 250));
}
function render(state) {
  const phase = state.phase || 'idle', integration = state.integration || {};
  window.transcriptView?.update(phase, integration.transcripts, integration.transcript_error, state.session_id, integration.transcript_progress);
  window.archiveView?.update(state.session_id);
  $('status').textContent = ({live:'Интервью идёт',stopping:'Формируем отчёт',finished:'Интервью завершено',error:'Не удалось завершить интервью'})[phase] || 'Подготовка интервью';
  if (phase === 'error') showNotice('Не удалось завершить обработку. Проверьте доступные материалы в архиве.');
  $('partial').textContent = integration.mixed_partial || 'Ожидание речи';
  $('preview').textContent = integration.preview
    ? `${actionText(integration.preview.action)} · покрытие ответа ${integration.preview.coveragePercent ?? '—'}%`
    : 'Пока нет предварительной подсказки';
  $('decision').textContent = integration.decision
    ? `${actionText(integration.decision.action)} · ${integration.decision.recognized || ''}`
    : integration.decision_retracted ? 'Решение отменено: ответ продолжается.' : 'Ожидание ответа';
  const transcriptState = String(integration.whisper_state || '');
  $('whisper-state').textContent = integration.refined?.text
    ? `Текст транскрипции: ${integration.refined.text}`
    : transcriptState === 'обработка' ? 'Создаём полную транскрипцию'
      : transcriptState === 'готов' || transcriptState === 'получен' ? 'Полная транскрипция готова'
        : transcriptState.startsWith('ошибка') ? 'Не удалось подготовить полную транскрипцию. Доступные материалы можно открыть в архиве.'
          : transcriptState === 'выключен' ? 'Создание полной транскрипции отключено' : 'Ожидание полной транскрипции';
  const question = integration.question;
  if (question) {
    const key = questionId(question);
    $('question-meta').textContent = `Вопрос ${question.number || ''} · ${question.level || ''} · ${question.topic || ''}`;
    $('question').textContent = question.text || '';
    if (key !== questionKey) {
      questionKey = key; scheduledQuestion = ''; clearTimeout(questionTimer);
    }
    const wait = integration.question_wait_ms || 0;
    if (integration.question_pending) {
      clearTimeout(questionTimer); $('asked').disabled = true; $('skip').disabled = true;
      $('status').textContent = 'Проверяем окончание ответа кандидата.';
    } else if (integration.decision_retracted) {
      clearTimeout(questionTimer); scheduledQuestion = key; captureEnabled = true;
      $('status').textContent = 'Ответ продолжается; решение отменено.';
    } else if (wait > 0 && scheduledQuestion !== key) {
      $('status').textContent = 'Проверяем, не продолжается ли ответ кандидата.';
      scheduledQuestion = key;
      questionTimer = setTimeout(() => { scheduledQuestion = ''; askQuestion(question); }, wait + 30);
    } else if (wait === 0 && scheduledQuestion !== key) askQuestion(question);
  }
  if (phase === 'finished' || phase === 'error') {
    cleanup(); mode = 'done'; $('finish').disabled = true; $('skip').disabled = true;
    if (integration.report) {
      renderReport(integration.report, integration.excel, integration);
    }
    $('start').disabled = false;
  }
}
async function poll() {
  if (polling || !sessionId || mode === 'idle' || mode === 'done') return;
  polling = true;
  try {
    const state = await request('/api/status');
    if (state.session_id === sessionId) render(state);
  } catch (_) { $('status').textContent = 'Связь с интервью временно недоступна. Проверьте подключение.'; }
  finally { polling = false; }
}
async function finish(reason = 'requested') {
  if (mode !== 'live' || finishRequested) return;
  finishRequested = true; mode = 'stopping';
  $('finish').disabled = true; $('status').textContent = 'Завершение и ожидание отчёта';
  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => { stopResolver = undefined; reject(new Error('Не удалось завершить захват микрофона.')); }, 2000);
      stopResolver = () => { clearTimeout(timer); resolve(); };
      worklet.port.postMessage('stop');
    });
    captureEnabled = false;
    await pending;
    await request('/api/finish', new Uint8Array(), {'X-Stop-Reason':reason});
    cleanup(); mode = 'stopping';
  } catch (error) {
    showNotice('Не удалось завершить запись. Проверьте подключение и доступные материалы в архиве.');
    try { await request('/api/finish', new Uint8Array(), {'X-Stop-Reason':'capture_error'}); } catch (_) {}
    cleanup(); mode = 'done'; $('start').disabled = false;
  }
}
$('start').onclick = start;
$('finish').onclick = () => finish();
$('asked').onclick = async () => {
  $('asked').disabled = true;
  try { await pending; await request('/api/question/asked', new Uint8Array()); captureEnabled = true;
    clearNotice(); $('asked').classList.add('hidden'); $('skip').disabled = false; $('status').textContent = 'Слушаю ответ'; }
  catch (error) { showNotice(); $('asked').disabled = false; }
};
$('skip').onclick = async () => {
  captureEnabled = false; $('skip').disabled = true;
  try { await pending; await request('/api/question/skip', new Uint8Array()); clearNotice(); }
  catch (error) { showNotice(); }
};
setInterval(poll, 250);
