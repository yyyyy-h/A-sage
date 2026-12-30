// Run only against a fresh disposable Compose project on loopback.
// Requires Playwright, Edge, a new loopqa account and QA_PASSWORD / QA_MODEL_KEY.
const assert = require('node:assert/strict');
const { chromium } = require('playwright');

async function verify() {
  const { QA_PASSWORD: password, QA_MODEL_KEY: apiKey } = process.env;
  assert(password && apiKey, 'Missing temporary QA credentials');
  const browser = await chromium.launch({ channel: 'msedge' });
  try {
    const context = await browser.newContext({
      baseURL: 'http://127.0.0.1:18087',
      timezoneId: 'Asia/Shanghai',
      extraHTTPHeaders: { 'X-Notes-Session': 'cookie' },
    });
    const page = await context.newPage();
    const api = context.request;
    const chat = '/api/workspace/chief-chat';
    const settings = '/api/account/deepseek';
    async function get(path) {
      const response = await api.get(path);
      assert.equal(response.status(), 200);
      return response.json();
    }
    assert.equal((await api.post('/api/auth/login', {data:{username:process.env.QA_USER || 'loopqa', password}})).status(), 200);
    assert.deepEqual(await get(chat), [], 'Use a fresh QA account');
    const day = await page.evaluate(() => {
      const date = new Date();
      date.setDate(date.getDate() + 1);
      return date.toLocaleDateString('sv-SE');
    });
    const end = new Date(Date.parse(day) + 86400000).toISOString().slice(0, 10);
    const calendar = () => get('/api/workspace/events?from=' + day + '&to=' + end);
    assert.deepEqual(await calendar(), [], 'Test calendar must be empty');
    const state = await get(settings);
    assert(!state.enabled && !state.configured, 'Use a fresh account without credentials');
    try {
      const setup = await api.put(settings, {data:{model:'deepseek-flash', enabled:true, apiKey}});
      assert.equal(setup.status(), 200);
      // Both production entries must complete against the same Agent service.
      const conversations = '/api/conversations';
      const created = await api.post(conversations, {data:{title:'Harness QA'}});
      assert(created.ok());
      const conversationId = (await created.json()).id;
      const messages = conversations + '/' + conversationId + '/messages';
      const text = '请用一句中文介绍如何整理会议笔记。';
      const appended = await api.post(messages, {data:{role:'you',content:text}});
      assert(appended.ok());
      const sourceMessageId = (await appended.json()).id;
      const submitted = api.post(conversations + '/respond/stream', {
        headers:{Accept:'text/event-stream'}, timeout:180000,
        data:{conversationId,sourceMessageId,text,timeZone:'Asia/Shanghai'},
      }).catch(() => null);
      if (process.env.QA_CRASH !== '1') {
        const reply = await submitted;
        assert(reply.ok());
        const stream = await reply.text();
        assert(/event:\s*done/.test(stream) && !/event:\s*error/.test(stream), 'Conversation failed');
        assert.equal((await get(messages)).tasks[sourceMessageId].state, 'completed');
        const history = await get('/api/workspace/trace/dialogue/' + sourceMessageId);
        assert(history.events.some(step => step.stage === 'decide'));
        console.log('Conversation stream and stored result verified');
      }
      if (process.env.QA_CRASH === '1') {
        // Restricted to disposable loopback containers, never the user's deployment.
        const { execFileSync } = require('node:child_process');
        const docker = (...args) => execFileSync('docker', args, {encoding:'utf8'}).trim();
        const target = 'orbitloopqa-backend';
        assert.equal(docker('inspect','-f','{{index .Config.Labels "com.docker.compose.project"}}',target), 'orbitloopqa');
        const wait = ms => new Promise(resolve => setTimeout(resolve,ms));
        let state;
        for (let n=0; n<80; n++) {
          state = (await get(messages)).tasks?.[sourceMessageId]?.state;
          if (state === 'running') break;
          await wait(50);
        }
        assert.equal(state,'running');
        docker('kill',target);
        docker('start',target);
        await submitted;
        let recovered;
        for (let n=0; n<300; n++) {
          await wait(1000);
          try { recovered = await get(messages); } catch { continue; }
          if (recovered.tasks?.[sourceMessageId]?.state === 'completed') break;
        }
        assert.equal(recovered?.tasks?.[sourceMessageId]?.state,'completed');
        assert.equal(recovered.items.length,2);
        console.log('Conversation recovered after restart with one reply');
        const id = require('node:crypto').randomUUID();
        const today = await page.evaluate(() => new Date().toLocaleDateString('sv-SE'));
        const tasks = '/api/workspace/tasks';
        assert.deepEqual(await get(tasks), []);
        const text = '请严格按顺序执行。第一步新增待办任务Essay。第二步重新查询任务列表核对Essay的待办状态。第三步将Essay改为已完成。三个步骤分开执行。';
        const pending = api.post(chat, {data:{id,text,today,zone:'Asia/Shanghai'},timeout:180000}).catch(() => null);
        for (let n=0; n<700 && !(await get(tasks)).length; n++) await wait(120);
        assert.equal((await get(tasks))[0]?.status, 'todo');
        docker('kill',target);
        docker('start',target);
        console.log('Interrupted after task creation and restarted QA backend');
        await pending;
        let saved;
        for (let i=0; i<300; i++) {
          await wait(1000);
          try {
            const state = await get(chat+'/'+id);
            if (!state.running && state.turn) { saved = state.turn; break; }
          } catch { /* backend still starting */ }
        }
        assert(saved);
        console.log(saved.outcome, saved.progress.map(step=>step.text).join(' -> '));
        assert(saved.progress.some(step=>step.text==='恢复中断的执行'));
        const rows = await get(tasks);
        assert.equal(rows.length,1);
        assert.equal(rows[0].status,'done');
        const undo = await api.post(chat,{data:{id:require('node:crypto').randomUUID(),text:'撤销',undoId:id,today,zone:'Asia/Shanghai'}});
        assert(undo.ok());
        assert.deepEqual(await get(tasks),[]);
        console.log('Resumed exactly one task and undid both changes');
        return;
      }
      await page.goto('/chief-of-staff');
      await page.getByLabel('给幕僚长发消息').fill('请用三句话解释如何整理会议笔记，只讨论方法，不要操作日程或任务。');
      const prose = await send('发送给幕僚长', true);
      assert.equal(prose.outcome, 'ANSWER');
      const history = await get('/api/workspace/trace/chief/' + prose.id);
      assert(history.events.some(step => step.stage === 'decide'));
      const progress = page.locator('.chief-chat-progress[data-active="false"]').last();
      await progress.locator('summary').click();
      await progress.locator('.execution-trace header').waitFor({state:'visible'});
      async function send(name, expectStream = false) {
        const done = page.waitForResponse(r => new URL(r.url()).pathname === chat &&
          r.request().method() === 'POST', {timeout: 180000});
        await page.getByRole('button', {name, exact:true}).click();
        const response = await done;
        assert.equal(response.status(), 200);
        await response.finished();
        if (expectStream) {
          const stream = await response.text();
          const fragments = (stream.match(/^event:\s*delta/gm) || []).length;
          assert(fragments > 1, 'Expected incremental chief prose');
          console.log('SSE text fragments', fragments);
        }
        const last = (await get(chat)).at(-1);
        assert(last && !/<schedule>|DSML/i.test(last.answer));
        console.log(last.outcome);
        return last;
      }
      await page.getByLabel('给幕僚长发消息').fill('给我安排明天。明天只有上午九点到十点有空，安排六十分钟整理报告，先给我可确认的草案。');
      const draft = await send('发送给幕僚长');
      assert.equal(draft.outcome, 'PROPOSAL');
      assert.equal(draft.proposal.day, day);
      assert.deepEqual(await calendar(), []);
      let intercepted = 0;
      await page.route('**/api/workspace/chief-chat', async route => {
        if (route.request().method() !== 'POST') return route.continue();
        intercepted++;
        const result = await route.fetch({timeout: 180000});
        assert(result.ok());
        await route.fulfill({status: 200, contentType: 'text/event-stream', body: 'event: ready\ndata: {}\n\n'});
      });
      const applied = await send('用这版更新明日日程');
      assert.equal(applied.outcome, 'APPLIED');
      await page.getByRole('button', {name:'撤销这次操作', exact:true}).waitFor();
      assert.equal(intercepted, 1);
      await page.unroute('**/api/workspace/chief-chat');
      assert(applied.undoable);
      const rows = await calendar();
      assert.equal(rows.length, 1);
      assert.match(rows[0].title, /整理报告/);
      assert.equal(rows[0].startsAt, day + 'T09:00:00');
      assert.equal(rows[0].endsAt, day + 'T10:00:00');
      assert.equal((await send('撤销这次操作')).outcome, 'UNDONE');
      await page.reload();
      await page.getByRole('button', {name:'展开对话'}).click();
      await page.getByText('已撤销', {exact:true}).waitFor();
      assert.deepEqual(await calendar(), []);
      assert.equal((await get(chat)).find(turn => turn.id === applied.id).undoable, false);
      await page.getByLabel('给幕僚长发消息').fill('请帮我新增任务Essay，然后重新查询任务列表核对该任务是否存在。');
      const written = await send('发送给幕僚长');
      assert.equal(written.outcome, 'APPLIED');
      const stages = written.progress.map(step => step.text);
      console.log(stages.join(' -> '));
      const write = stages.indexOf('执行并核对操作');
      assert(write >= 0 && stages.lastIndexOf('查询任务') > write, 'Expected read after submission');
      assert.equal((await send('撤销这次操作')).outcome, 'UNDONE');
      await page.getByLabel('给幕僚长发消息').fill('请严格按顺序执行。第一步新增待办任务Essay。第二步重新查询任务列表核对Essay的待办状态。第三步将Essay改为已完成。三个步骤分开执行。');
      const chain = await send('发送给幕僚长');
      const trace = chain.progress.map(step => step.text);
      console.log(trace.join(' -> '));
      assert.equal(chain.outcome, 'APPLIED');
      const first = trace.indexOf('执行并核对操作');
      const check = trace.indexOf('查询任务', first + 1);
      assert(first >= 0 && check > first && trace.lastIndexOf('执行并核对操作') > check);
      assert.equal((await get('/api/workspace/tasks'))[0].status, 'done');
      assert.equal((await send('撤销这次操作')).outcome, 'UNDONE');
      assert.deepEqual(await get('/api/workspace/tasks'), []);
    } finally {
      assert((await api.delete(settings)).ok(), 'Remove QA credentials');
    }
  } finally {
    await browser.close();
  }
}
verify().catch(error => { console.error(error.name, error.message.slice(0, 200)); process.exitCode = 1; });
