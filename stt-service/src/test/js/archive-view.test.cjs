const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

test('архив не обещает сохранность до подтверждения и открывает результат по ссылке', async () => {
  const root = path.join(__dirname, '../../main/resources/static');
  const source = fs.readFileSync(path.join(root, 'archive-view.js'), 'utf8');
  const html = fs.readFileSync(path.join(root, 'integrated.html'), 'utf8');
  const ids = new Set([...html.matchAll(/\bid="([^"]+)"/g)].map(match => match[1]));
  const nodes = new Map();
  const element = id => {
    assert.ok(ids.has(id), `archive-view.js requested missing DOM id #${id}`);
    if (!nodes.has(id)) nodes.set(id, {hidden:true, textContent:'', href:''});
    return nodes.get(id);
  };
  const id = 'd34150f4-4fa3-495f-9f7d-df696ba46601';
  let state = {catalogVersion:1, callStatus:'finished', audioStatus:'pending', reportStatus:'pending', artifacts:[]};
  let repeat;
  vm.runInNewContext(source, {window:{}, document:{getElementById:element},
    location:{pathname:'/integrated.html',search:'?session=' + id}, URLSearchParams, encodeURIComponent,
    setInterval:callback => {repeat = callback;},
    fetch:async () => ({ok:true,json:async () => state})});
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(element('archive-audio').textContent, 'запись сохраняется');
  assert.equal(element('archive-audio-link').hidden, true);
  assert.equal(element('archive-transcript-link').hidden, true);
  state.reportStatus = 'processing';
  await repeat();
  assert.equal(element('archive-report').textContent, 'подготавливаем отчёт');
  assert.equal(element('archive-report-link').hidden, true);
  assert.equal(element('archive-transcript-link').hidden, true);
  state.reportStatus = 'error';
  await repeat();
  assert.equal(element('archive-report').textContent, 'не удалось подготовить отчёт');
  state = {catalogVersion:1, callStatus:'finished', audioStatus:'saved', reportStatus:'ready', artifacts:['audio_wav','report_xlsx','transcripts_zip']};
  await repeat();
  assert.equal(element('archive-audio').textContent, 'сохранена');
  assert.equal(element('archive-report').textContent, 'готов');
  assert.equal(element('archive-audio-link').href, '/api/interviews/' + id + '/artifacts/audio_wav');
  assert.equal(element('archive-report-link').hidden, false);
  assert.equal(element('archive-transcript-link').hidden, false);
  assert.equal(element('archive-transcript-link').href, '/api/interviews/' + id + '/artifacts/transcripts_zip');
  state = {catalogVersion:1, callStatus:'finished', audioStatus:'unavailable', reportStatus:'unavailable', artifacts:['audio_wav','report_xlsx']};
  await repeat();
  assert.equal(element('archive-audio').textContent, 'запись временно недоступна');
  assert.equal(element('archive-audio-link').hidden, true);
  assert.equal(element('archive-report-link').hidden, true);
  assert.equal(element('archive-transcript-link').hidden, true);
  assert.doesNotMatch(html, /archive-version|archive-call/);
  assert.doesNotMatch(source, /catalogVersion|finalizationStatus|хранилище недоступно/);
});

test('ошибка архива даёт нейтральное сообщение и доступный шаг', async () => {
  const root = path.join(__dirname, '../../main/resources/static');
  const source = fs.readFileSync(path.join(root, 'archive-view.js'), 'utf8');
  const html = fs.readFileSync(path.join(root, 'integrated.html'), 'utf8');
  const ids = new Set([...html.matchAll(/\bid="([^"]+)"/g)].map(match => match[1]));
  const nodes = new Map();
  const element = id => {
    assert.ok(ids.has(id), `archive-view.js requested missing DOM id #${id}`);
    if (!nodes.has(id)) nodes.set(id, {hidden:true, textContent:'', href:''});
    return nodes.get(id);
  };
  const id = 'd34150f4-4fa3-495f-9f7d-df696ba46601';
  let repeat;
  vm.runInNewContext(source, {window:{}, document:{getElementById:element},
    location:{pathname:'/integrated.html',search:'?session=' + id}, URLSearchParams, encodeURIComponent,
    setInterval:callback => {repeat = callback;}, fetch:async () => { throw new Error('HTTP 503 secret path'); }});
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(element('archive-result').hidden, false);
  assert.match(element('archive-report').textContent, /Проверьте подключение и повторите попытку/);
  assert.doesNotMatch(element('archive-report').textContent, /503|secret path/);
  await repeat();
  assert.match(element('archive-report').textContent, /Проверьте подключение/);
});
