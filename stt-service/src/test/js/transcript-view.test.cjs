const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const root = path.join(__dirname, '../../main/resources/static');
const html = fs.readFileSync(path.join(root, 'integrated.html'), 'utf8');
const ids = new Set([...html.matchAll(/\bid="([^"]+)"/g)].map(match => match[1]));

function strictElement(nodes, id) {
  assert.ok(ids.has(id), `transcript-view.js requested missing DOM id #${id}`);
  if (!nodes.has(id)) nodes.set(id, {hidden:true, textContent:'', href:''});
  return nodes.get(id);
}

test('result becomes available only after completion and old links load after restart', async () => {
  const source = fs.readFileSync(path.join(root, 'transcript-view.js'), 'utf8');
  const nodes = new Map();
  const element = id => strictElement(nodes, id);
  const id = 'd34150f4-4fa3-495f-9f7d-df696ba46601';
  const make = search => {
    const window = {};
    vm.runInNewContext(source, {window, document:{getElementById:element},
      location:{pathname:'/test.html', search}, URLSearchParams, encodeURIComponent,
      fetch:async url => ({ok:true,text:async()=>url.includes('timed') ? 'время' : 'текст'})});
    return window.transcriptView;
  };
  const view = make('');
  view.update('live', null, null, id);
  assert.equal(element('transcript-result').hidden, true);
  view.update('stopping', null, null, id, {done:2,total:8});
  assert.equal(element('transcript-result').hidden, false);
  assert.equal(element('transcript-actions').hidden, true);
  assert.equal(element('transcript-result-state').textContent, 'Готовим полную транскрипцию после интервью.');
  const base = '/api/interviews/' + id + '/transcripts/';
  view.update('finished', {plain:base+'transcript.md', timed:base+'transcript-timed.md', zip:base+'transcripts.zip'}, null, id);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(element('transcript-full').textContent, 'время');
  assert.equal(element('transcript-zip').href, base+'transcripts.zip');
  element('transcript-show-plain').onclick();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(element('transcript-full').textContent, 'текст');
  make('?session=' + id);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(element('transcript-full').textContent, 'время');
});

test('shows a neutral completeness hint and keeps the transcript download for fallback text', async () => {
  const source = fs.readFileSync(path.join(root, 'transcript-view.js'), 'utf8');
  const nodes = new Map();
  const element = id => strictElement(nodes, id);
  const window = {};
  vm.runInNewContext(source, {window, document:{getElementById:element},
    location:{pathname:'/integrated.html', search:''}, URLSearchParams, encodeURIComponent,
    fetch:async () => ({ok:true,text:async()=> '[00:00:00.000–00:00:01.000] Кандидат (резерв Vosk): ответ'})});
  window.transcriptView.update('finished', {plain:'a', timed:'b', zip:'c'}, null, 'id');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(element('transcript-actions').hidden, false);
  assert.equal(element('transcript-full').textContent, '[00:00:00.000–00:00:01.000] Кандидат (резервное распознавание): ответ');
  assert.doesNotMatch(element('transcript-full').textContent, /Vosk/);
  assert.match(element('transcript-result-state').textContent, /резервом/);
  assert.equal(element('transcript-zip').href, 'c');
});

test('архив заменяет устаревшую ошибку и показывает транскрипцию после финализации', async () => {
  const source = fs.readFileSync(path.join(root, 'transcript-view.js'), 'utf8');
  const nodes = new Map();
  const element = id => strictElement(nodes, id);
  const window = {};
  vm.runInNewContext(source, {window, document:{getElementById:element},
    location:{pathname:'/integrated.html',search:''}, URLSearchParams, encodeURIComponent,
    fetch:async () => ({ok:true,text:async () => 'готовый текст'})});
  const id = 'abc';
  window.transcriptView.update('finished', null, 'старая ошибка', id);
  assert.equal(element('transcript-result-state').textContent, 'Не удалось подготовить транскрипцию. Проверьте архив или повторите попытку позже.');
  window.transcriptView.archiveUpdate(id, {reportStatus:'ready',artifacts:['transcript_md','transcript_timed_md','transcripts_zip']});
  await new Promise(resolve => setImmediate(resolve));
  window.transcriptView.update('finished', null, 'старая ошибка', id);
  assert.equal(element('transcript-full').textContent, 'готовый текст');
  assert.equal(element('transcript-result-state').textContent, 'Транскрипция готова.');
  assert.equal(element('transcript-actions').hidden, false);
});

test('ошибка загрузки скрывает технический ответ и оставляет доступными действия', async () => {
  const source = fs.readFileSync(path.join(root, 'transcript-view.js'), 'utf8');
  const nodes = new Map();
  const element = id => strictElement(nodes, id);
  const window = {};
  vm.runInNewContext(source, {window, document:{getElementById:element},
    location:{pathname:'/integrated.html',search:''}, URLSearchParams, encodeURIComponent,
    fetch:async () => { throw new Error('HTTP 503 C:\\private\\path'); }});
  window.transcriptView.update('finished', {plain:'a', timed:'b', zip:'c'}, null, 'id');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(element('transcript-actions').hidden, false);
  assert.match(element('transcript-result-state').textContent, /Попробуйте другой вариант или скачайте архив/);
  assert.doesNotMatch(element('transcript-result-state').textContent, /HTTP|503|private/);
  assert.equal(element('transcript-zip').href, 'c');
});
