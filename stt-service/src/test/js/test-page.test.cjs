const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../../main/resources/static');
const html = fs.readFileSync(path.join(root, 'test.html'), 'utf8');
const app = fs.readFileSync(path.join(root, 'test-app.js'), 'utf8');
const sttHtml = fs.readFileSync(path.join(root, 'stt.html'), 'utf8');
const pageIds = new Set([...html.matchAll(/\bid="([^"]+)"/g)].map(match => match[1]));

function node() {
  return {textContent:'', disabled:false, hidden:false, checked:true, value:'', children:[],
    classList:{add(){}, remove(){}}, append(...children){this.children.push(...children);},
    replaceChildren(...children){this.children=children;}};
}

test('test page uses the STT HTTP API and explains how interview audio is treated', () => {
  assert.match(html, /без предварительной записи голоса/);
  assert.match(html, /Весь звук микрофона во время ответа считается речью кандидата/);
  assert.match(html, /\/integrated\.html/);
  assert.doesNotMatch(html, /Журнал событий|События|FRIDA|WHISPER|NO DIARIZATION|archive-version|archive-call/);
  assert.doesNotMatch(html, /id="log"/);
  for (const match of app.matchAll(/\$\('([^']+)'\)/g))
    assert.ok(pageIds.has(match[1]), `test-app.js references missing DOM id #${match[1]}`);
  assert.match(app, /\/api\/test\/start/);
  assert.match(app, /\/api\/audio/);
  assert.match(app, /\/api\/question\/asked/);
  assert.match(app, /excel\?\.url/);
  assert.doesNotMatch(app, /\/ws\/interview(?=["'`])/);
});

test('live recognition loads the existing PCM worklet and keeps the microphone controls', () => {
  assert.ok(fs.existsSync(path.join(root, 'stt-pcm-worklet.js')));
  assert.match(sttHtml, /audioWorklet\.addModule\('\/stt-pcm-worklet\.js'\)/);
  assert.doesNotMatch(sttHtml, /audioWorklet\.addModule\(['"](?:\.\/)?pcm-worklet\.js['"]\)/);
  assert.match(sttHtml, /node\.port\.postMessage\('start'\)/);
  assert.match(sttHtml, /id="toggle"/);
  assert.match(sttHtml, /id="clear"/);
  assert.match(sttHtml, /\/ws\/stt/);
});

test('test page resets the question on restart and recovers when TTS fails', async () => {
  const nodes = new Map();
  const element = id => {
    assert.ok(pageIds.has(id), `test-app.js requested missing DOM id #${id}`);
    if (!nodes.has(id)) nodes.set(id, node());
    return nodes.get(id);
  };
  const timers = [], utterances = [], requests = [];
  const synth = {cancel(){}, speak(u){utterances.push(u);}};
  const context = {
    document:{getElementById:element, createElement:node, createTextNode:text=>({textContent:text})},
    window:{speechSynthesis:synth}, speechSynthesis:synth,
    SpeechSynthesisUtterance:function(text){this.text=text;},
    location:{search:''}, URLSearchParams,
    navigator:{}, setInterval(){}, clearTimeout(){},
    setTimeout(fn,ms){timers.push({fn,ms});}, Date, console,
    fetch:async url => { requests.push(url); return {ok:true, json:async()=>({})}; }
  };
  vm.runInNewContext(app + '\n' +
    'globalThis.renderForTest = render; globalThis.startForTest = start; globalThis.liveForTest = () => mode = "live";', context);
  const state = {phase:'live', integration:{question:{number:1, text:'Вопрос', followUpNumber:0}}};
  context.liveForTest(); context.renderForTest(state);
  assert.equal(utterances.length, 1);
  timers.at(-1).fn();
  assert.equal(element('asked').disabled, false);
  const before = requests.filter(url => url === '/api/question/asked').length;
  utterances[0].onend();
  assert.equal(requests.filter(url => url === '/api/question/asked').length, before);
  await context.startForTest(); // Ошибка доступа к микрофону после сброса старого состояния.
  assert.match(element('error').textContent, /Разрешите доступ к микрофону/);
  assert.doesNotMatch(element('error').textContent, /NotAllowedError|HTTP|Ошибка:/);
  context.liveForTest(); context.renderForTest(state);
  assert.equal(utterances.length, 2, 'одинаковый первый вопрос нового интервью озвучивается снова');
  context.renderForTest({phase:'finished', integration:{report:{total:8, verdict:'Хорошо', answeredQuestions:1,
    plannedQuestions:1, completeness:7, technical:8, terminology:9, speed:8,
    questions:[{number:1, topic:'Java', question:'Что такое JVM?', coveragePercent:80, attempts:1,
      completeness:7, technical:8, missing:['сборщик мусора']}]},
    excel:{url:'/api/reports/test.xlsx',file:'server/private/test.xlsx'}}});
  assert.match(element('report').children[0].children[0].textContent, /8 \/ 10/);
  assert.match(element('report').children.at(-2).children[0].children[1].textContent, /Что такое JVM/);
  assert.equal(element('report').children.at(-1).textContent, 'Скачать XLSX-отчёт');
  assert.doesNotMatch(element('report').children.at(-1).textContent, /server\/private|FRIDA|whisper/);
});

test('test page loads the finished archive report and ignores a stale interview response', async () => {
  const nodes = new Map();
  const element = id => {
    assert.ok(pageIds.has(id), `test-app.js requested missing DOM id #${id}`);
    if (!nodes.has(id)) nodes.set(id, node());
    return nodes.get(id);
  };
  const reportValue = {
    report:{total:8, verdict:'Хорошо', answeredQuestions:1, plannedQuestions:6,
      completeness:7, technical:8, terminology:9, speed:8,
      questions:[{number:1, topic:'Java Core', question:'Что такое JVM, JRE и JDK?',
        coveragePercent:80, attempts:1, completeness:7, technical:8, missing:['сборщик мусора']}]},
    transcriptSource:'whisper', scoringIncomplete:false, transcriptIncomplete:true, referencesMissing:false
  };
  const requests = [];
  const context = {
    document:{getElementById:element, createElement:node, createTextNode:text=>({textContent:text})},
    window:{speechSynthesis:{cancel(){}, speak(){}}},
    location:{search:''}, URLSearchParams,
    navigator:{}, setInterval(){}, clearTimeout(){}, setTimeout(){}, Date, console,
    fetch:async url => { requests.push(url); return {ok:true, json:async()=>reportValue}; }
  };
  vm.runInNewContext(app + '\n' +
    'globalThis.setSessionForTest = id => sessionId = id;', context);
  const id = 'a6b0f84f-e846-48de-b0da-d4c9f849e58f';
  context.setSessionForTest(id);
  await context.window.onArchiveResult(id, {reportStatus:'ready', artifacts:['report_json','report_xlsx']});

  assert.equal(requests[0], `/api/interviews/${id}/artifacts/report_json`);
  assert.match(element('report').children[0].children[0].textContent, /8 \/ 10/);
  assert.match(element('report').children.at(-2).children[0].children[1].textContent, /Что такое JVM/);
  assert.match(element('report').children[1].textContent, /результата может быть неполной/);
  assert.equal(element('report').children.at(-1).textContent, 'Скачать XLSX-отчёт');

  const rendered = element('report').children;
  context.setSessionForTest('another-interview');
  await context.window.onArchiveResult(id, {reportStatus:'ready', artifacts:['report_json','report_xlsx']});
  assert.equal(element('report').children, rendered, 'late archive responses must not replace the current interview');
});
