const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = path.join(__dirname, '../../main/resources/static');
const html = fs.readFileSync(path.join(root, 'integrated.html'), 'utf8');
const pageIds = new Set([...html.matchAll(/\bid="([^"]+)"/g)].map(match => match[1]));

function harness({rate = 16000, echoCancellation = true} = {}) {
  const calls = {connections: [], requests: [], stopped: [], modules: [], closed: 0};
  const nodes = new Map();
  const makeNode = () => ({textContent:'', hidden:false, disabled:false, value:'1', checked:true, children:[],
    classList:{states:{}, toggle(name, enabled){this.states[name] = enabled;}}, replaceChildren(...children){this.children = children;},
    append(...children){this.children.push(...children);}, prepend(child){this.children.unshift(child);}, remove(){}});
  const element = id => {
    assert.ok(pageIds.has(id), `integrated-app.js requested missing DOM id #${id}`);
    if (!nodes.has(id)) nodes.set(id, {...makeNode(), hidden:id === 'error'});
    return nodes.get(id);
  };
  const track = (name, settings) => ({readyState:'live', getSettings:() => settings,
    stop(){this.readyState = 'ended'; calls.stopped.push(name);}});
  const video = track('video', {displaySurface:'monitor'});
  const system = track('system', {});
  const mic = track('microphone', {echoCancellation});
  const display = {getVideoTracks:() => [video], getAudioTracks:() => [system], getTracks:() => [video, system]};
  const microphoneStream = {getAudioTracks:() => [mic], getTracks:() => [mic]};

  class FakeAudioContext {
    constructor(options) {
      calls.contextOptions = options;
      this.sampleRate = rate;
      this.destination = {};
      this.audioWorklet = {addModule: async url => calls.modules.push(url)};
    }
    createMediaStreamSource(stream) {
      const name = stream === microphoneStream ? 'microphone' : 'system';
      return {connect:(_node, output, input) => calls.connections.push({name, output, input}), disconnect(){}};
    }
    async resume() { calls.resumed = true; }
    close() { calls.closed++; }
  }
  class FakeWorklet {
    constructor(_context, name, options) {
      calls.workletName = name;
      calls.workletOptions = options;
      this.port = {postMessage:message => {
        if (message === 'stop') Promise.resolve().then(() => this.port.onmessage?.({data:{type:'stopped'}}));
      }};
      calls.worklet = this;
    }
    connect() {}
    disconnect() {}
  }
  class FakeMediaStream {
    constructor(tracks) { this.tracks = tracks; }
    getAudioTracks() { return this.tracks; }
  }

  const sandbox = {
    document:{getElementById:element, createElement:makeNode, createTextNode:text => ({textContent:text})},
    window:{}, AudioContext:FakeAudioContext, AudioWorkletNode:FakeWorklet, MediaStream:FakeMediaStream,
    navigator:{mediaDevices:{
      getDisplayMedia:async options => { calls.displayOptions = options; video.readyState = system.readyState = 'live'; return display; },
      getUserMedia:async options => { calls.micOptions = options; mic.readyState = 'live'; return microphoneStream; }
    }},
    fetch:async (url, options) => {
      calls.requests.push({url, options});
      const response = typeof calls.responses === 'function' ? calls.responses(url, options) : calls.responses?.[url];
      return {ok:true, json:async () => response || {}};
    },
    setInterval(fn){ calls.poll = fn; }, setTimeout(){}, clearTimeout(){}, performance:{now:() => 0}, console
  };
  const source = fs.readFileSync(path.join(root, 'integrated-app.js'), 'utf8');
  vm.runInNewContext(source + `
    globalThis.prepareAudioForTest = prepareAudio;
    globalThis.startEnrollmentForTest = startEnrollment;
    globalThis.finishEnrollmentForTest = finishEnrollment;
    globalThis.finishInterviewForTest = finishInterview;
    globalThis.releaseAudioForTest = releaseAudio;
    globalThis.setModeForTest = value => mode = value;
    globalThis.setSessionForTest = value => sessionId = value;
    globalThis.resetSequenceForTest = () => sequence = 0;
    globalThis.pendingForTest = () => pending;
    globalThis.rejectPendingForTest = () => pending = Promise.reject(new Error('audio upload failed'));
    globalThis.modeForTest = () => mode;
    globalThis.renderForTest = render;
    globalThis.showNoticeForTest = message => showNotice(message);
  `, sandbox);
  for (const match of source.matchAll(/\$\('([^']+)'\)/g))
    assert.ok(pageIds.has(match[1]), `integrated-app.js references missing DOM id #${match[1]}`);
  return {sandbox, calls, element, video, system, mic};
}

test('готовый отчёт из архива отображается и не затирается устаревшим live состоянием', async () => {
  const h = harness();
  const id = 'session1';
  h.sandbox.setSessionForTest(id);
  h.sandbox.setModeForTest('done');
  h.calls.responses = {['/api/interviews/' + id + '/artifacts/report_json']: {
    report:{total:8, verdict:'Готово', questions:[]}, transcriptSource:'mixed'
  }};
  await h.sandbox.window.onArchiveResult(id, {reportStatus:'ready',artifacts:['report_json']});
  assert.equal(h.element('report-total').textContent, '8 / 10');
  assert.equal(h.element('report-body').hidden, false);
  h.sandbox.renderForTest({session_id:id, phase:'finished', integration:{report:null,transcript_error:'старая ошибка'}});
  assert.equal(h.element('report-total').textContent, '8 / 10');
  assert.equal(h.element('report-body').hidden, false);
});

test('говорящий и предварительная подсказка показываются в отдельных областях', () => {
  const h = harness();
  h.sandbox.renderForTest({phase:'live', integration:{current_role:'Кандидат'}});
  assert.equal(h.element('role').textContent, 'Кандидат');
  assert.equal((html.match(/id="role"/g) || []).length, 1, 'индикатор роли отображается только один раз');
  assert.match(html, /Предварительная подсказка/);
  assert.match(html, /id="preview"/);
  assert.match(html, /id="decision"/);
});

test('подсказка и решение показываются и подтверждаются один раз', () => {
  const h = harness();
  h.sandbox.setSessionForTest('session');
  const status = {session_id:'session', phase:'live', integration:{
    preview:{event_id:'p1', action:'ASK_FOLLOW_UP', coveragePercent:40, answerWords:3},
    decision:{event_id:'d1', action:'ASK_FOLLOW_UP', coveragePercent:40, answerWords:3}
  }};
  h.sandbox.renderForTest(status);
  h.sandbox.renderForTest(status);
  assert.match(h.element('preview').textContent, /Нужно уточнение/);
  assert.match(h.element('decision').textContent, /Нужно уточнение/);
  assert.equal(h.calls.requests.filter(call => call.url === '/api/ui/seen').length, 2);
  h.sandbox.renderForTest({session_id:'session', phase:'live', integration:{}});
  assert.match(h.element('preview').textContent, /отменена/);
  assert.match(h.element('decision').textContent, /отменено/);
});

test('запоздавшая подсказка предыдущего интервью не показывается в новой сессии', () => {
  const h = harness();
  h.sandbox.setSessionForTest('new-session');
  h.sandbox.renderForTest({session_id:'old-session', phase:'live', integration:{
    preview:{event_id:'old-preview', action:'ASK_FOLLOW_UP', coveragePercent:40, answerWords:3}
  }});
  assert.equal(h.element('preview').textContent, '');
  assert.equal(h.calls.requests.filter(call => call.url === '/api/ui/seen').length, 0);
});

test('после краткого обрыва опроса уточнение не подтверждается повторно', async () => {
  const h = harness();
  h.sandbox.setSessionForTest('session');
  h.sandbox.setModeForTest('live');
  h.element('tts-enabled').checked = false;
  const status = {session_id:'session', phase:'live', integration:{
    question:{number:1, followUp:true, followUpNumber:1, text:'Уточните ответ'},
    decision:{event_id:'d1', action:'ASK_FOLLOW_UP', coveragePercent:40, answerWords:3}
  }};
  let disconnected = false;
  h.calls.responses = url => {
    if (url === '/api/status' && disconnected) throw new Error('Временный обрыв сети');
    return url === '/api/status' ? status : {};
  };
  await h.calls.poll();
  assert.equal(h.element('question').textContent, 'Уточните ответ');
  await h.element('asked').onclick();
  disconnected = true;
  await h.calls.poll();
  disconnected = false;
  await h.calls.poll();
  assert.equal(h.element('question').textContent, 'Уточните ответ');
  assert.equal(h.element('asked').disabled, true);
  assert.equal(h.calls.requests.filter(call => call.url === '/api/question/asked').length, 1);
  assert.equal(h.calls.requests.filter(call => call.url === '/api/ui/seen').length, 1);
});

test('захват запрашивает AEC и подключает оба источника к контексту 16 кГц', async () => {
  const h = harness();
  await h.sandbox.prepareAudioForTest();
  assert.equal(h.calls.micOptions.audio.echoCancellation, true);
  assert.equal(h.calls.micOptions.audio.noiseSuppression, false);
  assert.equal(h.calls.micOptions.audio.autoGainControl, false);
  assert.equal(h.calls.contextOptions.sampleRate, 16000);
  assert.equal(h.calls.modules[0], '/integrated-worklet.js');
  assert.equal(h.calls.workletOptions.numberOfInputs, 2);
  assert.equal(h.calls.connections.find(item => item.name === 'system').input, 0);
  assert.equal(h.calls.connections.find(item => item.name === 'microphone').input, 1);
  assert.equal(h.calls.resumed, true);
  h.sandbox.releaseAudioForTest();
  assert.equal(h.calls.stopped.length, 3);
});

test('перед запуском двух каналов серверу сообщается формат интервью', async () => {
  const h = harness();
  h.calls.responses = {'/api/enrollment/finish':{phase:'live'}};
  await h.sandbox.prepareAudioForTest();
  h.sandbox.setSessionForTest('session');
  h.sandbox.setModeForTest('enroll');
  await h.sandbox.finishEnrollmentForTest();
  const request = h.calls.requests.find(item => item.url === '/api/enrollment/finish');
  assert.equal(request.options.headers['X-Audio-Mode'], 'channels');
  h.sandbox.releaseAudioForTest();
});

test('неподходящая частота останавливает запуск и освобождает устройства', async () => {
  const h = harness({rate:48000});
  await h.sandbox.startEnrollmentForTest();
  assert.match(h.element('error').textContent, /Разрешите микрофон и демонстрацию экрана/);
  assert.doesNotMatch(h.element('error').textContent, /16 кГц/);
  assert.equal(h.calls.requests.length, 0);
  assert.equal(h.calls.closed, 1);
  assert.equal(h.calls.stopped.length, 3);
});

test('служебное состояние эхоподавления не показывается и не останавливает захват', async () => {
  const h = harness({echoCancellation:false});
  await h.sandbox.prepareAudioForTest();
  assert.equal(h.element('error').hidden, true);
  assert.equal(h.calls.resumed, true);
  h.sandbox.releaseAudioForTest();
});

test('три интервью подряд запускаются в одной вкладке, пока отчёт предыдущего ещё готовится', async () => {
  const h = harness();
  const ids = ['interview-1', 'interview-2', 'interview-3'];
  let next = 0;
  let active = '';
  h.calls.responses = (url, options) => {
    if (url === '/api/enrollment/start') {
      active = ids[next++];
      return {session_id:active, phase:'enrolling'};
    }
    if (url === '/api/enrollment/finish') return {session_id:active, phase:'live'};
    if (url === '/api/finish') return {session_id:options.headers['X-Session-Id'], phase:'finished', integration:{report:null}};
    return {};
  };

  for (const id of ids) {
    await h.sandbox.startEnrollmentForTest();
    assert.equal(h.sandbox.modeForTest(), 'enroll');
    await h.sandbox.finishEnrollmentForTest();
    assert.equal(h.sandbox.modeForTest(), 'live');
    await h.sandbox.finishInterviewForTest();
    assert.equal(h.sandbox.modeForTest(), 'done');
    assert.match(h.element('report-state').textContent, /Завершаем обработку/,
      'новая запись не должна ожидать готовности XLSX предыдущего интервью');
    assert.equal(h.calls.requests.filter(call => call.url === '/api/finish').at(-1).options.headers['X-Session-Id'], id);
  }

  assert.equal(next, 3);
  assert.equal(h.calls.requests.filter(call => call.url === '/api/enrollment/start').length, 3);
  assert.equal(h.calls.stopped.length, 9, 'для каждой сессии устройства освобождаются и открываются заново');
});

test('сбой передачи аудиокадра не мешает отправить запрос завершения той же сессии', async () => {
  const h = harness();
  await h.sandbox.prepareAudioForTest();
  h.sandbox.setSessionForTest('session-with-gap');
  h.sandbox.setModeForTest('live');
  h.calls.responses = {'/api/finish':{session_id:'session-with-gap', phase:'finished', integration:{report:null}}};
  h.sandbox.rejectPendingForTest();
  await h.sandbox.finishInterviewForTest();

  const finish = h.calls.requests.find(call => call.url === '/api/finish');
  assert.ok(finish, 'сервер получает команду сохранить принятый материал');
  assert.equal(finish.options.headers['X-Session-Id'], 'session-with-gap');
  assert.match(h.element('error').textContent, /Часть аудиоданных не удалось передать/);
  assert.equal(h.sandbox.modeForTest(), 'done');
});

test('кадры эталона и пара каналов отправляются по порядку', async () => {
  const h = harness();
  await h.sandbox.prepareAudioForTest();
  h.sandbox.setSessionForTest('session');
  h.sandbox.setModeForTest('enroll');
  for (let i = 0; i < 2; i++)
    h.calls.worklet.port.onmessage({data:{type:'audio', buffer:new Uint8Array([i, 0]).buffer}});
  await h.sandbox.pendingForTest();
  h.sandbox.setModeForTest('live');
  h.sandbox.resetSequenceForTest();
  h.calls.worklet.port.onmessage({data:{type:'audio', buffer:new Uint8Array([2, 0, 3, 0]).buffer}});
  await h.sandbox.pendingForTest();
  assert.deepEqual(h.calls.requests.map(request => request.url), ['/api/enrollment/audio', '/api/enrollment/audio', '/api/audio/channels']);
  assert.deepEqual(h.calls.requests.map(request => request.options.headers['X-Sequence']), ['0', '1', '0']);
  assert.ok(h.calls.requests.every(request => request.options.headers['X-Session-Id'] === 'session'));
  h.sandbox.releaseAudioForTest();
});

test('перегрузка live-диаризации оставляет интервью активным и явно показывает неполные роли', () => {
  const h = harness();
  h.sandbox.renderForTest({phase:'degraded', error:'Очередь live-диаризации переполнена', integration:{
    question:{number:1, text:'Тестовый вопрос'}
  }});
  assert.equal(h.element('phase').textContent, 'Интервью идёт');
  assert.match(h.element('error').textContent, /говорящего/i);
  assert.doesNotMatch(h.element('error').textContent, /очеред|диаризац|переполн/i);
  assert.equal(h.element('role').textContent, 'Не определено');
  assert.equal(h.element('light').classList.states.active, true);
  assert.equal(h.element('asked').disabled, false);
  assert.equal(h.element('skip').disabled, false);
  assert.equal(h.element('finish').disabled, false);
  assert.equal(h.element('enroll').disabled, true);
  assert.equal(h.calls.stopped.length, 0);
});

test('ошибка Worklet завершает интервью без ожидания ответа от остановленного процессора', async () => {
  const h = harness();
  await h.sandbox.prepareAudioForTest();
  h.sandbox.setSessionForTest('session');
  h.sandbox.setModeForTest('live');
  await h.calls.worklet.onprocessorerror();
  assert.match(h.element('error').textContent, /Обработка звука остановилась/);
  assert.equal(h.calls.requests.at(-1).url, '/api/finish');
  assert.equal(h.calls.requests.at(-1).options.headers['X-Stop-Reason'], 'capture_error');
  assert.equal(h.calls.stopped.length, 3);
});

test('потеря системного звука завершает интервью, потеря микрофона оставляет кандидата', async () => {
  const mic = harness();
  await mic.sandbox.prepareAudioForTest();
  mic.sandbox.setSessionForTest('session');
  mic.sandbox.setModeForTest('live');
  mic.mic.onended();
  assert.match(mic.element('error').textContent, /Микрофон отключился/);
  assert.equal(mic.calls.requests.length, 1);
  assert.equal(mic.calls.requests[0].url, '/api/audio/microphone-lost');
  assert.equal(mic.calls.stopped.length, 0);

  const system = harness();
  await system.sandbox.prepareAudioForTest();
  system.sandbox.setSessionForTest('session');
  system.sandbox.setModeForTest('live');
  await system.system.onended();
  assert.equal(system.calls.requests.at(-1).url, '/api/finish');
  assert.equal(system.calls.requests.at(-1).options.headers['X-Stop-Reason'], 'system_audio_lost');
  assert.equal(system.calls.stopped.length, 3);
});

test('отказ микрофона не выводит исключение, успешная повторная попытка очищает подсказку', async () => {
  const failed = harness();
  failed.sandbox.navigator.mediaDevices.getUserMedia = async () => { throw new Error('NotAllowedError: private device text'); };
  await failed.sandbox.startEnrollmentForTest();
  assert.match(failed.element('error').textContent, /Разрешите микрофон/);
  assert.doesNotMatch(failed.element('error').textContent, /NotAllowedError|private device text/);

  const recovered = harness();
  recovered.sandbox.showNoticeForTest('Предыдущее сообщение');
  await recovered.sandbox.startEnrollmentForTest();
  assert.equal(recovered.element('error').hidden, true);
  assert.equal(recovered.element('enroll').disabled, false);
  recovered.sandbox.releaseAudioForTest();
});
