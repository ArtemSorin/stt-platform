const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.join(__dirname, '../../main/resources/static');
const html = fs.readFileSync(path.join(root, 'integrated.html'), 'utf8');
const pageIds = new Set([...html.matchAll(/\bid="([^"]+)"/g)].map(match => match[1]));

test('voice controls stay in the candidate enrollment card, with unnumbered panels', () => {
  const section = html.match(/<section[^>]*aria-label="[^"]+"[^>]*>[\s\S]*?id="enroll"[\s\S]*?<\/section>/)?.[0];
  assert.ok(section, 'missing enrollment card');
  for (const id of ['tts-enabled', 'voice', 'rate', 'tts-state']) {
    assert.ok(section.includes(`id="${id}"`), `missing enrollment control #${id}`);
  }
  assert.doesNotMatch(html, /<h3>\s*0[1-9]\s*[·/]/u);
});

test('question waits out grace and browser TTS owns the handoff to answer mode', async () => {
  const nodes = new Map();
  const makeNode = () => ({textContent:'', disabled:false, hidden:false, value:'1', checked:true, children:[],
    classList:{toggle(){}}, replaceChildren(...children){this.children=children;},
    append(...children){this.children.push(...children);}, prepend(){}, remove(){}});
  const element = id => {
    assert.ok(pageIds.has(id), `integrated-app.js requested missing DOM id #${id}`);
    if (!nodes.has(id)) nodes.set(id, {...makeNode(), hidden:id === 'error'});
    return nodes.get(id);
  };
  const timers = [];
  const source = fs.readFileSync(path.join(root, 'integrated-app.js'), 'utf8');
  const utterances = [];
  const requests = [];
  const tts = {onvoiceschanged:null, getVoices:()=>[
    {name:'Русский A',lang:'ru-RU',voiceURI:'ru-a'},
    {name:'Русский B',lang:'ru-RU',voiceURI:'ru-b'},
    {name:'Русский C',lang:'ru-RU',voiceURI:'ru-c'}
  ], cancel(){}, speak:utterance=>utterances.push(utterance)};
  const context = {document:{getElementById:element, createElement:makeNode, createTextNode:text=>({textContent:text})},
    window:{speechSynthesis:tts}, speechSynthesis:tts, SpeechSynthesisUtterance:function(text){this.text=text;},
    setInterval(){}, setTimeout:(fn,ms)=>{timers.push({fn,ms}); return timers.length;}, clearTimeout(){},
    performance:{now:()=>0}, Date, console, fetch:async(path)=>{ requests.push(path); return {ok:true,json:async()=>({})}; }};
  vm.runInNewContext(source + '\nglobalThis.renderForTest = render; globalThis.setModeForTest = value => mode = value; globalThis.recordTtsForTest = recordTts;', context);
  for (const match of source.matchAll(/\$\('([^']+)'\)/g))
    assert.ok(pageIds.has(match[1]), `integrated-app.js references missing DOM id #${match[1]}`);
  const status = (number, text, wait, retracted=false) => ({phase:'live', audio_seconds:1, integration:{
    question:{number,followUpNumber:text.startsWith('Уточнение')?1:0,text,level:'Стажёр',topic:'Java'},
    question_wait_ms:wait,decision_retracted:retracted}});
  context.setModeForTest('preparing');
  context.renderForTest(status(1, 'Первый вопрос', 0));
  assert.equal(utterances.length, 0);
  context.setModeForTest('live');
  context.renderForTest(status(1, 'Первый вопрос', 0));
  assert.equal(element('question').textContent, 'Первый вопрос');
  assert.equal(element('asked').hidden, true);
  assert.equal(utterances.length, 1);
  assert.equal(utterances[0].text, 'Первый вопрос');
  assert.equal(utterances[0].voice.name, 'Русский A');
  assert.equal(timers.length, 1); // Контроль отсутствия ответа браузерного TTS.
  const awaiting = status(1, 'Первый вопрос', 0);
  awaiting.integration.question_pending = true;
  context.renderForTest(awaiting);
  assert.equal(utterances.length, 1);
  assert.equal(element('skip').disabled, true);
  context.renderForTest(status(1, 'Уточнение', 900));
  assert.equal(element('question').textContent, 'Уточнение');
  assert.equal(element('asked').disabled, true);
  assert.equal(timers.at(-1).ms, 925);
  timers.at(-1).fn();
  assert.equal(utterances.at(-1).voice.name, 'Русский A');
  context.renderForTest(status(1, 'Уточнение', 0, true));
  assert.match(element('tts-state').textContent, /продолжил ответ/);
  assert.equal(element('skip').disabled, true);

  context.renderForTest(status(2, 'Второй вопрос', 0));
  assert.equal(utterances.at(-1).voice.name, 'Русский B');
  context.renderForTest(status(2, 'Уточнение 2', 0));
  assert.equal(utterances.at(-1).voice.name, 'Русский B');
  context.renderForTest(status(3, 'Третий вопрос', 0));
  assert.equal(utterances.at(-1).voice.name, 'Русский C');
  const beforeManualQuestion = utterances.length;
  element('tts-enabled').checked = false;
  context.renderForTest(status(4, 'Четвёртый вопрос', 0));
  assert.equal(utterances.length, beforeManualQuestion);
  assert.equal(element('asked').hidden, false);
  assert.equal(element('asked').disabled, false);

  element('tts-enabled').checked = true;
  context.renderForTest(status(5, 'Пятый вопрос', 0));
  const stuckUtterance = utterances.at(-1);
  const watchdog = timers.at(-1);
  assert.ok(watchdog.ms >= 30000);
  watchdog.fn();
  assert.equal(element('asked').hidden, false);
  context.renderForTest(status(5, 'Пятый вопрос', 0));
  assert.equal(element('asked').hidden, false, 'ручное продолжение сохраняется при опросе');
  await element('asked').onclick();
  const readyCount = requests.filter(path => path === '/api/question/asked').length;
  stuckUtterance.onend(); // Опоздавший callback не должен открывать ответ.
  assert.equal(requests.filter(path => path === '/api/question/asked').length, readyCount);
  context.renderForTest(status(5, 'Пятый вопрос', 0));
  assert.equal(element('asked').disabled, true, 'повторное подтверждение отключено');

  context.renderForTest({phase:'finished', integration:{excel:{file:'interview.xlsx',url:'/api/reports/interview.xlsx'},report:{
    total:7.5, verdict:'Хорошо', answeredQuestions:2, plannedQuestions:2, finishedEarly:false,
    completeness:7, technical:8, terminology:6, speed:9,
    questions:[{number:1, topic:'Java Core', question:'Что такое JVM?', attempts:1,
      coveragePercent:80, completeness:8, technical:7, missing:['JRE']}]
  }}});
  assert.equal(element('final-report').hidden, false);
  assert.equal(element('report-download').hidden, false);
  assert.equal(element('report-download').href, '/api/reports/interview.xlsx');
  assert.equal(element('report-total').textContent, '7,5 / 10');
  assert.equal(element('report-verdict').textContent, 'Хорошо');
  assert.equal(element('report-scores').children[0].children[1].textContent, '7 / 10');
  assert.match(element('report-counts').textContent, /2 из 2 вопросов/);
  context.renderForTest({phase:'finished', integration:{report_transcript_source:'vosk_fallback', report_scoring_incomplete:true, report_transcript_incomplete:true, report_references_missing:true, report:{
    total:7.5, verdict:'Хорошо', answeredQuestions:2, plannedQuestions:2, questions:[]
  }}});
  assert.match(element('report-counts').textContent, /часть результата может быть неполной/i);
  assert.doesNotMatch(element('report-counts').textContent, /Vosk|FRIDA|эталонов для части/);
  const counts = element('report-counts').textContent;
  context.renderForTest({phase:'finished', integration:{report_transcript_source:'vosk_fallback', report_scoring_incomplete:true, report_transcript_incomplete:true, report_references_missing:true, report:{
    total:7.5, verdict:'Хорошо', answeredQuestions:2, plannedQuestions:2, questions:[]
  }}});
  assert.equal(element('report-counts').textContent, counts);
  context.renderForTest({phase:'finished', integration:{excel:{file:'interview.xlsx',url:'/api/reports/interview.xlsx'},report:{
    total:7.5, verdict:'Хорошо', answeredQuestions:2, plannedQuestions:2,
    completeness:7, technical:8, terminology:6, speed:9,
    questions:[{number:1, topic:'Java Core', question:'Что такое JVM?', attempts:1,
      coveragePercent:80, completeness:8, technical:7, missing:['JRE']}]
  }}});
  assert.equal(element('report-questions').children.length, 1);
  assert.match(element('report-questions').children[0].children[0].textContent, /Java Core/);

  context.renderForTest({phase:'live', integration:{
    timeline_words:[{word:'кандидат', role:'Кандидат', role_status:'confirmed', source:'system'}],
    channel_partials:{system:'текст кандидата'},
    candidate_warning:'Роль не подтверждена'
  }});
  const rows = element('transcript').children;
  assert.equal(rows[0].children[0].textContent, 'Кандидат: ');
  assert.match(element('partial').textContent, /текст кандидата/);
  assert.match(element('partial').textContent, /^Не определено ·/);
  assert.doesNotMatch(element('partial').textContent, /Интервьюер/);
  assert.equal(element('error').hidden, true, 'неблокирующее предупреждение не показывается');
  assert.doesNotMatch(html, /Журнал событий|Очередь|queue_depth|output_dir|VOSK|NEMOTRON/);
  assert.doesNotMatch(source, /\$\('(log|queue|output)'\)/);

  context.fetch = async () => { throw new Error('HTTP 503 C:\\private\\path'); };
  context.recordTtsForTest('error', 'Вопрос Java', null);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(element('error').hidden, true, 'ошибка служебной телеметрии не мешает интервью');
  assert.doesNotMatch(element('error').textContent, /503|private/);
});
