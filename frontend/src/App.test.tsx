import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import { localDayKey } from './api/chief-plans';
import ConversationSidebar from './views/ConversationSidebar';

type Handler = [method: string, urlFragment: string, body: unknown, status?: number];

function dialogueStream(response: object) {
  return new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(new TextEncoder().encode(`event:done\ndata:${JSON.stringify(response)}\n\n`));
      controller.close();
    },
  });
}

const SSE_TEACH_DONE =
  'event:done\ndata:{"status":"explained",'
  + '"explanation":"幂等指同一请求重复执行对状态影响相同。",'
  + '"newTerms":["进程"],"newTermCount":1,'
  + '"usage":[{"role":"node","tokens_in":400,"tokens_out":80}],'
  + '"diagram":{"knowledgeMap":"重试 → 幂等","mechanismSteps":['
  + '{"id":"step-1","text":"收到第一次请求。"},{"id":"step-2","text":"重试时检查处理记录。"}],'
  + '"commentary":"幂等指同一请求重复执行对状态影响相同。"}}\n\n';

/** 简易路由式假 fetch：按「方法 + URL 片段」匹配，**最长片段优先**。 */
function mockFetch(handlers: Handler[]) {
  const ordered = [...handlers].sort((a, b) => b[1].length - a[1].length);
  const fn = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = typeof input === 'string' ? input : String(input);
    const method = (init?.method ?? 'GET').toUpperCase();
    for (const [m, fragment, fixture, status = 200] of ordered) {
      if (m === method && url.includes(fragment)) {
        const body = typeof fixture === 'function' ? fixture() : fixture;
        if (body instanceof ReadableStream) {
          return new Response(body, {
            status,
            headers: { 'Content-Type': 'text/event-stream' },
          });
        }
        return new Response(JSON.stringify(body), {
          status,
          headers: { 'Content-Type': 'application/json' },
        });
      }
    }
    return new Response(JSON.stringify({ code: 'NOT_FOUND', message: '未命中' }), {
      status: 404,
      headers: { 'Content-Type': 'application/json' },
    });
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

describe('App（聊天式）', () => {
  it('在标题区显示对话名称，并从右侧导航跳到某条提问', async () => {
    mockFetch([
      ['GET', '/api/conversations/c1/messages', { items: [
        { id: 'one', role: 'you', content: '第一条问题', meta: null },
        { id: 'two', role: 'you', content: '第二条问题', meta: null },
      ] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '回看讨论' }], total: 1 }],
    ]);
    render(<App initialSession />);
    expect(await screen.findByRole('heading', { name: '回看讨论' })).toBeInTheDocument();
    const scroll = screen.getByRole('region', { name: '对话消息' });
    const scrollTo = vi.fn();
    Object.defineProperty(scroll, 'scrollTo', { value: scrollTo });
    const first = await screen.findByRole('button', { name: '第 1 条提问' });
    expect(screen.getByRole('button', { name: '第 2 条提问' })).toHaveAttribute('aria-current', 'location');
    fireEvent.click(first);
    expect(scrollTo).toHaveBeenCalledOnce();
    expect(first).toHaveAttribute('aria-current', 'location');
  });

  beforeEach(() => {
    window.history.replaceState(null, '', '/');
    sessionStorage.clear();
    localStorage.removeItem('notes-agent.conversationSidebarCollapsed');
  });

  afterEach(() => {
    localStorage.removeItem('notes-agent.token');
    cleanup();
    vi.unstubAllGlobals();
  });

  it('从知识库附加文件，将引用保存在消息上并可打开正确页码', async () => {
    const file = { id: 'f1', name: '练习课件.pdf', mime: 'application/pdf', status: 'ready',
      size: 1024, pageCount: 3, createdAt: '2026-12-04T00:00:00Z' };
    const ref = { fileId: file.id, name: file.name, page: 2 };
    const fetchMock = mockFetch([
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['GET', '/api/conversations/c1', { title: '学习资料', currentSessionId: null }],
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '学习资料' }] }],
      ['GET', '/api/library?', { items: [file], hasMore: false }],
      ['GET', '/api/library/f1', file],
      ['GET', '/api/library/f1/pages?page=2', [{ ...ref, text: '第二页原文' }]],
      ['POST', '/api/conversations/c1/messages', { id: 'saved-turn' }],
      ['POST', '/api/conversations/respond/stream', () => dialogueStream({
        action: 'reply', answer: '读到了第二页。', libraryReferences: [ref],
      })],
    ]);
    render(<App initialSession />);
    expect(await screen.findByRole('heading', { name: '学习资料' })).toBeInTheDocument();
    const options = screen.getByRole('button', { name: '对话选项' });
    await waitFor(() => expect(options).toBeEnabled());
    fireEvent.click(options);
    fireEvent.click(screen.getByRole('button', { name: '从知识库选择' }));
    screen.getByLabelText('从知识库选择', { selector: 'dialog' }).setAttribute('open', '');
    fireEvent.click(await screen.findByRole('button', { name: /练习课件.pdf/ }));
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    const reference = await screen.findByRole('button', { name: '练习课件.pdf · 第 2 页' });
    const message = fetchMock.mock.calls.find(([url, init]) => String(url).endsWith('/c1/messages') && init?.method === 'POST');
    expect(JSON.parse(String(message?.[1]?.body)).meta.libraryAttachments).toEqual([{ id: file.id, name: file.name }]);
    fireEvent.click(reference);
    expect(await screen.findByText('第二页原文')).toBeInTheDocument();
    expect(window.location.pathname + window.location.search).toBe('/library/f1?page=2');
  });

  it.each(['files', 'items'] as const)('粘贴文件（%s）后可作为附件发送，纯文本仍能正常粘贴', async (clipboardField) => {
    window.history.replaceState(null, '', '/chat/c1');
    const file = { id: 'f1', name: '学习资料.pdf', mime: 'application/pdf', status: 'ready',
      size: 9, pageCount: 1, createdAt: '2026-12-04T00:00:00Z' };
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '粘贴附件' }] }],
      ['GET', '/api/conversations/c1', { title: '粘贴附件', currentSessionId: null }],
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['POST', '/api/library', file],
      ['POST', '/api/conversations/c1/messages', { id: 'saved-turn' }],
      ['POST', '/api/conversations/respond/stream', () => dialogueStream({ action: 'reply', answer: '已读取附件。' })],
    ]);
    render(<App initialSession />);
    await waitFor(() => expect(screen.getByRole('button', { name: '对话选项' })).toBeEnabled());
    const composer = screen.getByRole('textbox', { name: '消息输入' });
    expect(fireEvent.paste(composer, { clipboardData: { files: [], getData: () => '请总结' } })).toBe(true);
    fireEvent.change(composer, { target: { value: '请总结' } });
    const pasted = new File(['fixture'], file.name, { type: file.mime });
    const clipboardData = clipboardField === 'files' ? { files: [pasted] }
      : { files: [], items: [{ kind: 'file', getAsFile: () => pasted }] };
    expect(fireEvent.paste(composer, { clipboardData })).toBe(false);
    await screen.findByRole('button', { name: '移除附件 学习资料.pdf' });
    expect(composer).toHaveValue('请总结');
    const upload = fetchMock.mock.calls.find(([url, init]) => url === '/api/library' && init?.method === 'POST');
    expect((upload?.[1]?.body as FormData).get('file')).toEqual(pasted);
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText('已读取附件。')).toBeInTheDocument();
    const message = fetchMock.mock.calls.find(([url, init]) => String(url).endsWith('/c1/messages') && init?.method === 'POST');
    expect(JSON.parse(String(message?.[1]?.body)).meta.libraryAttachments).toEqual([{ id: file.id, name: file.name }]);
  });

  it('恢复历史消息的图片附件时使用缩略图，点开留在对话内', async () => {
    window.history.replaceState(null, '', '/chat/c1');
    const revoke = vi.fn();
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL = () => 'blob:attachment-image';
      static revokeObjectURL = revoke;
    });
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '附件预览' }] }],
      ['GET', '/api/conversations/c1', { title: '附件预览', currentSessionId: null }],
      ['GET', '/api/conversations/c1/messages', { items: [{
        id: 'message-1', role: 'you', content: '看一下这个截图',
        meta: JSON.stringify({ libraryAttachments: [{ id: 'f1', name: '截图.PNG' }] }),
      }] }],
      ['GET', '/api/library/f1/file', {}],
    ]);
    const app = render(<App initialSession />);
    const thumbnail = await screen.findByRole('img', { name: '截图.PNG' });
    expect(thumbnail).toHaveAttribute('src', 'blob:attachment-image');
    expect(new Headers(fetchMock.mock.calls.find(([url]) => String(url).endsWith('/f1/file'))?.[1]?.headers)
      .get('X-Notes-Session')).toBe('cookie');
    fireEvent.click(screen.getByRole('button', { name: '查看图片 截图.PNG' }));
    const dialog = screen.getByLabelText('图片预览 截图.PNG', { selector: 'dialog' });
    dialog.setAttribute('open', '');
    expect(dialog.querySelector('img')).toHaveAttribute('src', 'blob:attachment-image');
    fireEvent.click(screen.getByRole('button', { name: '关闭' }));
    expect(screen.queryByLabelText('图片预览 截图.PNG')).toBeNull();
    expect(window.location.pathname).toBe('/chat/c1');
    app.unmount();
    expect(revoke).toHaveBeenCalledWith('blob:attachment-image');
  });

  it('知识库可以浏览子文件夹并把历史文件移到未归类', async () => {
    window.history.replaceState(null, '', '/library?folder=old');
    const folders = [
      { id: 'study', parentId: null, name: '课程' },
      { id: 'old', parentId: 'study', name: '旧材料' },
    ];
    const file = { id: 'f1', name: '历史文件.txt', mime: 'text/plain', size: 10, status: 'ready',
      pageCount: 1, folderId: 'old', createdAt: '2026-12-04T00:00:00Z' };
    let moved = false;
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/library/folders', folders],
      ['GET', '/api/library/f1/pages', [{ text: '正文' }]],
      ['GET', '/api/library/f1', () => ({ ...file, folderId: moved ? null : 'old' })],
      ['GET', 'folderId=old', { items: [file], hasMore: false }],
      ['GET', 'unfiled=true', () => ({ items: moved ? [{ ...file, folderId: null }] : [], hasMore: false })],
      ['PATCH', '/api/library/f1/folder', () => {
        moved = true;
        return { ...file, folderId: null };
      }],
    ]);
    render(<App initialSession />);
    expect(await screen.findByRole('button', { name: '旧材料' })).toHaveAttribute('aria-current', 'page');
    fireEvent.click(await screen.findByRole('button', { name: /历史文件.txt/ }));
    const menuTrigger = await screen.findByRole('button', { name: '所在文件夹' });
    fireEvent.click(menuTrigger);
    expect(screen.getByRole('menuitemradio', { name: '课程 / 旧材料', checked: true })).toBeInTheDocument();
    fireEvent.click(screen.getByRole('menuitemradio', { name: '未归类' }));
    await waitFor(() => expect(window.location.search).toBe('?folder=unfiled'));
    const call = fetchMock.mock.calls.find(([url, init]) => String(url).endsWith('/f1/folder') && init?.method === 'PATCH');
    expect(JSON.parse(String(call?.[1]?.body))).toEqual({ folderId: null });
    expect(await screen.findByRole('button', { name: '未归类' })).toHaveAttribute('aria-current', 'page');
  });

  it('直接打开历史对话地址，前进后退能恢复对话和笔记', async () => {
    window.history.replaceState(null, '', '/chat/older');
    sessionStorage.setItem('notes-agent.activeConversation', 'c1');
    const note = { id: 'n1', title: '实验记录', body: '笔记正文', bodyFormat: 'markdown', status: 'active',
      source: 'user', termId: null, notebookId: null, updatedAt: '2026-12-04T00:00:00Z' };
    mockFetch([
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '最近对话' }] }],
      ['GET', '/api/conversations/older', { id: 'older', title: '较早的对话', currentSessionId: null }],
      ['GET', '/api/conversations/older/messages', { items: [{ id: 'm1', role: 'agent', content: '已看过实验记录。',
        meta: JSON.stringify({ references: [{ noteId: 'n1', title: note.title }] }) }] }],
      ['GET', '/api/notebooks', { items: [], unfiledCount: 0 }],
      ['GET', '/api/notes', { items: [] }],
      ['GET', '/api/notes/n1', note],
    ]);
    const app = render(<App initialSession />);
    expect(await screen.findByRole('heading', { name: '较早的对话' })).toBeInTheDocument();
    expect(window.location.pathname).toBe('/chat/older');
    fireEvent.click(await screen.findByRole('button', { name: note.title }));
    expect(await screen.findByText('笔记正文')).toBeInTheDocument();
    expect(window.location.pathname).toBe('/notes/n1');
    window.history.back();
    expect(await screen.findByRole('heading', { name: '较早的对话' })).toBeInTheDocument();
    window.history.forward();
    expect(await screen.findByText('笔记正文')).toBeInTheDocument();
    expect(window.location.pathname).toBe('/notes/n1');
    app.unmount();
    render(<App initialSession />);
    expect(await screen.findByText('笔记正文')).toBeInTheDocument();
  });

  it('收起对话边栏时保留草稿，并在刷新后记住桌面布局', async () => {
    mockFetch([
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '讨论' }], total: 1 }],
    ]);
    const app = render(<App initialSession />);
    await screen.findByRole('heading', { name: '讨论' });
    const composer = screen.getByRole('textbox', { name: '消息输入' });
    await waitFor(() => expect(composer).toBeEnabled());
    fireEvent.change(composer, { target: { value: '还没有发送的草稿' } });
    fireEvent.click(screen.getByRole('button', { name: '收起对话边栏' }));
    expect(screen.queryByRole('complementary', { name: '学习对话' })).not.toBeInTheDocument();
    expect(screen.getByRole('navigation', { name: '主导航' })).toBeVisible();
    expect(composer).toHaveValue('还没有发送的草稿');
    expect(screen.getByRole('button', { name: '展开对话边栏' })).toHaveFocus();

    app.unmount();
    render(<App initialSession />);
    await screen.findByRole('heading', { name: '讨论' });
    fireEvent.click(screen.getByRole('button', { name: '展开对话边栏' }));
    expect(screen.getByRole('complementary', { name: '学习对话' })).toBeVisible();
    expect(screen.getByRole('button', { name: '收起对话边栏' })).toHaveFocus();
  });

  it('手机端默认折叠对话列表，并可从标题旁打开或收起', async () => {
    vi.stubGlobal('matchMedia', (query: string) => ({
      matches: query === '(max-width: 720px)', addEventListener: vi.fn(), removeEventListener: vi.fn(),
    }));
    mockFetch([
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '讨论' }], total: 1 }],
    ]);
    render(<App initialSession />);
    await screen.findByRole('heading', { name: '讨论' });
    const toggle = screen.getByRole('button', { name: '展开对话边栏' });
    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByRole('complementary', { name: '学习对话' })).toHaveClass('sidebar-open');
    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByRole('complementary', { name: '学习对话' })).not.toBeInTheDocument();
  });

  it('未登录时显示登录表单', () => {
    render(<App initialSession={false} />);
    expect(screen.getByRole('button', { name: '登录' })).toBeInTheDocument();
    expect(screen.getByText(/注册已关闭/)).toBeInTheDocument();
  });

  it('可从聊天顶部修改已保存的跨会话学习偏好', async () => {
    const fetchMock = mockFetch([
      ['GET', '/api/learning-preferences', { structure: '', examples: '', pace: '' }],
      ['GET', '/api/learning-preferences/suggestions', [{
        field: 'structure', text: '先看整体关系', conversations: 2, evidence: ['先看整体让我理解了'],
      }]],
      ['PUT', '/api/learning-preferences', { structure: '先看整体关系', examples: '', pace: '' }],
    ]);
    render(<App initialSession />);
    const dialogPrototype = HTMLDialogElement.prototype;
    const nativeShowModal = Object.getOwnPropertyDescriptor(dialogPrototype, 'showModal');
    if (!nativeShowModal) {
      Object.defineProperty(dialogPrototype, 'showModal', {
        configurable: true,
        value(this: HTMLDialogElement) { this.open = true; },
      });
    }
    try {
      fireEvent.click(screen.getByRole('button', { name: '学习偏好' }));
    } finally {
      if (!nativeShowModal) Reflect.deleteProperty(dialogPrototype, 'showModal');
    }
    fireEvent.click(await screen.findByText(/来自 2 段对话/));
    fireEvent.click(await screen.findByRole('button', { name: '填入偏好' }));
    expect(screen.getByRole('textbox', { name: '讲解结构' })).toHaveValue('先看整体关系');
    expect(fetchMock.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false);
    fireEvent.click(screen.getByRole('button', { name: '保存' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const saved = fetchMock.mock.calls.find(([url, init]) => url === '/api/learning-preferences' && init?.method === 'PUT');
    expect(JSON.parse(String(saved?.[1]?.body)).structure).toBe('先看整体关系');
  });

  it('登录失败时显示后端错误信息', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () =>
        new Response(JSON.stringify({ code: 'INVALID_CREDENTIALS', message: '用户名或密码错误' }), {
          status: 401,
          headers: { 'Content-Type': 'application/json' },
        }),
      ),
    );

    render(<App initialSession={false} />);
    fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'demo' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'wrong-pass' } });
    fireEvent.click(screen.getByRole('button', { name: '登录' }));

    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('用户名或密码错误');
  });

  it('服务重启时等待恢复，不误判为退出', async () => {
    mockFetch([['GET', '/api/auth/me', {}, 503]]);
    render(<App />);
    await act(async () => {});
    expect(screen.getByRole('status')).toHaveTextContent('正在连接服务');
    expect(screen.queryByLabelText('密码')).toBeNull();
  });

  it('没有本地令牌时通过 Cookie 恢复登录', async () => {
    const calls = mockFetch([['GET', '/api/auth/me', { username: 'demo' }]]);
    render(<App />);
    expect(await screen.findByText('今天想聊点什么？')).toBeInTheDocument();
    expect(new Headers(calls.mock.calls[0][1]?.headers).get('X-Notes-Session')).toBe('cookie');
    expect(localStorage.getItem('notes-agent.token')).toBeNull();
  });

  it('登录后主界面是聊天框，并给出引导', async () => {
    mockFetch([['POST', '/api/auth/login', { expiresAt: '2099-01-01T00:00:00Z', user: { id: 'u1', username: 'd' } }]]);

    render(<App initialSession={false} />);
    fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'demo' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'pass-1234' } });
    fireEvent.click(screen.getByRole('button', { name: '登录' }));

    expect(await screen.findByText('今天想聊点什么？')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '发送' })).toBeInTheDocument();
  });

  it('把同一对话的正式学习交接引用传给规划并保存到路径卡', async () => {
    const fetchMock = mockFetch([
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '并发可见性' }], total: 1 }],
      ['POST', '/api/conversations/c1/messages', { id: 'saved' }],
      ['POST', '/api/conversations/respond/stream', () => new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(new TextEncoder().encode(
            'event:done\ndata:{"action":"study","goal":"可见性","studyHandoffId":"h1"}\n\n'));
          controller.close();
        },
      })],
      ['POST', '/api/goals/propose', { goal: '可见性', plan: {
        goal: '可见性', nodes: [{ name: '可见性', status: 'unknown', why: '本次目标' }],
        edges: [], order: ['可见性'], rationale: '', studyHandoffId: 'h1',
      } }],
    ]);
    render(<App initialSession />);
    await screen.findByRole('heading', { name: '并发可见性' });
    await waitFor(() => expect(screen.queryByText('正在恢复对话…')).toBeNull());
    fireEvent.change(screen.getByRole('textbox', { name: '消息输入' }), { target: { value: '我想系统学可见性' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText(/为了学会「可见性」/)).toBeInTheDocument();
    const proposal = fetchMock.mock.calls.find(([url]) => url === '/api/goals/propose');
    expect(JSON.parse(String(proposal?.[1]?.body))).toEqual({
      conversationId: 'c1', goal: '可见性', studyHandoffId: 'h1',
    });
    const saved = fetchMock.mock.calls.filter(([url, init]) => url === '/api/conversations/c1/messages' && init?.method === 'POST');
    expect(JSON.parse(String(saved.at(-1)?.[1]?.body)).meta.plan.studyHandoffId).toBe('h1');
  });

  it('输入「我想学幂等」→ 建术语 → 开会话 → 展示 Agent 讲解', async () => {
    const term = {
      id: 't1',
      status: 'unknown',
      definition: null,
      names: [{ display: '幂等', kind: 'canonical' }],
    };
    const session = {
      sessionId: 's1',
      targetTermId: 't1',
      status: 'active',
      currentTermId: 't1',
      currentTermStatus: 'queued',
    };
    let teaching!: ReadableStreamDefaultController<Uint8Array>;
    const stream = new ReadableStream<Uint8Array>({ start: (controller) => { teaching = controller; } });
    const encoder = new TextEncoder();
    const fetchMock = mockFetch([
      ['POST', '/api/conversations/respond/stream', () => new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(encoder.encode('event:done\ndata:{"action":"study","goal":"幂等"}\n\n'));
          controller.close();
        },
      })],
      ['POST', '/api/goals/propose', {
        goal: '幂等',
        plan: {
          goal: '幂等',
          nodes: [
            { name: '重试', status: 'unknown', why: '幂等用来兜住重试' },
            { name: '幂等', status: 'unknown', why: '本次目标' },
          ],
          edges: [{ from: '重试', to: '幂等', type: 'prerequisite', why: '先懂重试' }],
          order: ['重试', '幂等'],
          rationale: '幂等是重试的前提',
        },
      }],
      ['POST', '/api/goals/apply', {
        goal: '幂等', goalTermId: 't1', createdNodes: 2, createdEdges: 1, order: ['重试', '幂等'],
      }],
      ['POST', '/api/sessions', session],
      ['POST', '/api/terms/t1/teach/stream', stream],
      ['GET', '/api/sessions/s1', session],
      ['GET', '/api/terms/t1', { ...term, status: 'explained' }],
    ]);

    render(<App initialSession />);
    fireEvent.change(screen.getByPlaceholderText(/直接提问/), {
      target: { value: '我想学幂等' },
    });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));

    // ① 先出路径卡，等你点头
    expect(await screen.findByText(/为了学会「幂等」/)).toBeInTheDocument();
    fireEvent.click(screen.getByText('查看路径图'));
    expect(screen.getByRole('figure', { name: '学习路径关系图' })).toBeInTheDocument();
    fireEvent.click(screen.getByText('关系说明'));
    expect(screen.getByRole('list', { name: '节点关系说明' })).toHaveTextContent('重试 —[前置]→ 幂等先懂重试');

    // ② 点头后才落库并开始讲解
    fireEvent.click(screen.getByRole('button', { name: /就这样/ }));
    expect(await screen.findByText('正在准备讲解…')).toBeInTheDocument();
    await act(async () => {
      teaching.enqueue(encoder.encode('event:delta\ndata:{"text":"这是一段未校验的讲解"}\n\n'));
    });
    expect(await screen.findByText('这是一段未校验的讲解')).toBeInTheDocument();
    teaching.enqueue(encoder.encode('event:retry\ndata:{"attempt":1}\n\n'));
    expect(await screen.findByText('正在校订，下面是上一稿预览')).toBeInTheDocument();
    expect(screen.getByText('这是一段未校验的讲解')).toBeInTheDocument();
    await act(async () => {
      teaching.enqueue(encoder.encode('event:delta\ndata:{"text":"第二稿正文"}\n\n'));
    });
    expect(screen.queryByText('第二稿正文')).toBeNull();
    teaching.enqueue(encoder.encode(SSE_TEACH_DONE));
    teaching.close();

    expect(await screen.findByRole('region', { name: '知识地图' })).toBeInTheDocument();
    expect(screen.queryByText('这是一段未校验的讲解')).toBeNull();
    expect(
      await screen.findByText('幂等指同一请求重复执行对状态影响相同。', {}, { timeout: 4000 }),
    ).toBeInTheDocument();
    expect(screen.queryByText('正在调整讲解…')).toBeNull();
    expect(screen.getByLabelText('查看最近模型用量')).toHaveTextContent('480 tok');
    expect(screen.getByLabelText('查看最近模型用量')).not.toHaveAttribute('aria-description');
    expect(screen.getByRole('region', { name: '知识地图' })).toBeInTheDocument();
    expect(screen.getByRole('region', { name: '机制图' })).toHaveTextContent('重试时检查处理记录。');
    expect(screen.queryByRole('button', { name: /追问/ })).toBeNull();
    await waitFor(() =>
      expect(screen.getByText(/本段引入新术语：进程/)).toBeInTheDocument(),
    );
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/note-draft'))).toBe(false);
  });

  it('没有学习节点时，现实问题和后续补充交给对话规划，不自动排课', async () => {
    let stream: ReadableStreamDefaultController<Uint8Array>;
    const fetchMock = mockFetch([
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '讨论' }], total: 1 }],
      ['POST', '/api/conversations/c1/messages', { id: 'saved-turn' }],
      ['POST', '/api/conversations/respond/stream', () => new ReadableStream<Uint8Array>({
        start(controller) { stream = controller; },
      })],
    ]);
    const push = (event: string, value: unknown) => stream.enqueue(
      new TextEncoder().encode(`event:${event}\ndata:${JSON.stringify(value)}\n\n`),
    );
    const finish = (webReferences?: { title: string; url: string }[]) => {
      push('done', { action: 'reply', answer: '先看休息后能从哪里接上。\n\n再决定下一步。', webReferences,
        replyReadyMs: 5400, approach: '先核对公开资料，再给出判断条件。', usage: [
        { role: 'planner', status: 'ok', tokens_in: 1600, tokens_out: 200, cached_tokens: 800, elapsed_ms: 1000,
          context: { budget: 320000, system_tokens: 600, context_tokens: 200, history_tokens: 800 } },
        { role: 'node', status: 'ok', tokens_in: 2000, tokens_out: 100, cached_tokens: 1000, elapsed_ms: 1400,
          context: { budget: 320000, system_tokens: 600, context_tokens: 900, history_tokens: 500,
            tool_call: { tool: 'web_search', elapsedMs: 450, status: 'ok', resultCount: 1 } } },
        { role: 'node', status: 'ok', tokens_in: 4000, tokens_out: 200, cached_tokens: 2000, elapsed_ms: 2300,
          context: { budget: 320000, system_tokens: 600, context_tokens: 900, history_tokens: 2500,
            sources: { status: 1, history: 5 }, observations: [{ source: '对话', date: '2026-12-23', preliminary: true }] } },
      ] });
      stream.close();
    };
    render(<App initialSession />);
    await screen.findByRole('heading', { name: '讨论' });
    await waitFor(() => expect(screen.queryByText('正在恢复对话…')).toBeNull());
    const box = await screen.findByRole('textbox', { name: '消息输入' });
    const send = screen.getByRole('button', { name: '发送' });
    fireEvent.change(box, { target: { value: '怎么判断我是在调整计划还是逃避？' } });
    await waitFor(() => expect(send).toBeEnabled());
    fireEvent.click(send);
    await screen.findByText('正在思考');
    const liveTimer = screen.getByRole('timer', { name: '本轮已用时间' });
    expect(liveTimer).toHaveTextContent(/^· 0 秒$/);
    await waitFor(() => expect(liveTimer).toHaveTextContent(/^· 1 秒$/), { timeout: 2200 });
    await waitFor(() => expect(stream).toBeDefined());
    await act(async () => push('stage', 'planner'));
    expect(await screen.findByText('梳理问题与学习目标')).toHaveAttribute('aria-current', 'step');
    await act(async () => push('stage', 'profile_recall'));
    expect(await screen.findByText('查找相关记忆')).toHaveAttribute('aria-current', 'step');
    await act(async () => push('stage', 'node'));
    expect(await screen.findByText('组织回答')).toHaveAttribute('aria-current', 'step');
    await act(async () => push('reasoning', '先看问题。'));
    await act(async () => push('reasoning', '再核对资料。'));
    expect(await screen.findByText('先看问题。再核对资料。')).toBeVisible();
    await act(async () => push('stage', 'web_search'));
    expect(await screen.findByText('检索网页')).toHaveAttribute('aria-current', 'step');
    const liveSummary = screen.getByText('正在思考').closest('summary')!;
    await act(async () => push('stage', 'web_search:ok:1'));
    expect(await screen.findByText('找到 1 个网页')).toBeVisible();
    fireEvent.click(liveSummary);
    expect(liveSummary.parentElement).not.toHaveAttribute('open');
    await act(async () => push('delta', '先看休息后'));
    expect(await screen.findByText('先看休息后')).toBeInTheDocument();
    expect(liveSummary.parentElement).not.toHaveAttribute('open');
    fireEvent.click(liveSummary);
    expect(screen.getByText('正在输出正文')).toBeVisible();
    await act(async () => finish([
      { title: '公开资料', url: 'https://example.org/article' },
      { title: '无效来源', url: 'javascript:alert(1)' },
    ]));
    expect(screen.getByText('先看休息后能从哪里接上。')).toBeInTheDocument();
    expect(await screen.findByText('再决定下一步。')).toBeInTheDocument();
    expect(screen.queryByText('先看休息后')).toBeNull();
    expect(screen.getByRole('link', { name: '公开资料' })).toHaveAttribute('href', 'https://example.org/article');
    expect(screen.queryByText('无效来源')).toBeNull();
    fireEvent.click(screen.getByText('本轮上下文'));
    expect(screen.getByText('近期状态 · 2026-12-23 · 对话 · 待确认')).toBeVisible();
    fireEvent.click(screen.getByText('已完成处理 · 5.4 秒'));
    expect(screen.getByText('先核对公开资料，再给出判断条件。')).toBeVisible();
    expect(screen.getByText('理解问题与判断检索需求').nextElementSibling).toHaveTextContent('1.4 秒');
    expect(screen.getByText('网页检索').nextElementSibling).toHaveTextContent('450 毫秒');
    expect(screen.getByText('找到 1 个网页')).toBeVisible();
    expect(screen.getByText('根据资料生成回答').nextElementSibling).toHaveTextContent('2.3 秒');
    expect(screen.getByText('首段正文到达')).toBeInTheDocument();
    expect(screen.getByText('完整正文到达')).toBeInTheDocument();
    expect(screen.getByText('缓存命中 50%')).toBeInTheDocument();
    const usage = screen.getByLabelText('查看最近模型用量');
    expect(usage).toHaveAccessibleDescription('预算峰值 1.3%');
    expect(screen.getByTitle('预算峰值 1.3%').firstElementChild)
      .toHaveStyle({ '--usage-progress': '1.25%' });
    fireEvent.click(usage);
    expect(screen.getByText('对话规划 Agent')).toBeInTheDocument();
    expect(screen.getByText('节点 Agent')).toBeInTheDocument();
    fireEvent.change(box, { target: { value: '其实我怕一停就回不来' } });
    await waitFor(() => expect(send).toBeEnabled());
    fireEvent.click(send);
    await waitFor(() => expect(fetchMock.mock.calls.filter(([url]) =>
      String(url).endsWith('/respond/stream'))).toHaveLength(2));
    await act(async () => finish());
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/goals/propose'))).toBe(false);
  });

  it('从加号开启单次规划，取消后不采用路径', async () => {
    const fetchMock = mockFetch([
      ['POST', '/api/goals/propose', {
        goal: '幂等',
        plan: { goal: '幂等', nodes: [{ name: '幂等', status: 'unknown', why: '目标' }], edges: [], order: ['幂等'], rationale: '' },
      }],
    ]);

    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '对话选项' }));
    fireEvent.click(screen.getByRole('button', { name: '开启学习规划' }));
    fireEvent.change(screen.getByPlaceholderText('输入想规划的学习主题'), {
      target: { value: '幂等' },
    });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));

    fireEvent.click(await screen.findByRole('button', { name: '先等等' }));

    await waitFor(() => expect(screen.getByText('未采用。')).toBeInTheDocument());
    // 只有一次 propose 调用，没有 apply
    const calls = fetchMock.mock.calls.map((c) => String(c[0]));
    expect(calls.some((u) => u.includes('/api/goals/apply'))).toBe(false);
    expect(calls.some((u) => u.includes('/api/conversations/respond'))).toBe(false);
    expect(screen.getByPlaceholderText(/直接提问/)).toBeInTheDocument();
  });

  it.each([true, false])('切回后恢复运行中的规划和持久化路径（手动=%s）', async (manual) => {
    let submitted = false;
    let completed = false;
    let finishStream: () => void = () => { throw new Error('Stream missing'); };
    const plan = {
      goal: '可见性', nodes: [{ name: '可见性', status: 'unknown', why: '目标' }],
      edges: [], order: ['可见性'], rationale: '',
    };
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '可见性学习' }, { id: 'c2', title: '另一个话题' }] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations/c2', { currentSessionId: null }],
      ['GET', '/api/conversations/c2/messages', { items: [] }],
      ['GET', '/api/conversations/c1/messages', () => ({
        items: [
          ...(submitted ? [{ id: 'm1', role: 'you', content: '可见性', meta: null }] : []),
          ...(completed ? [{ id: 'p1', role: 'plan', content: '路径：可见性',
            meta: JSON.stringify({ goal: '可见性', plan, state: 'pending', restorable: true }) }] : []),
        ],
        tasks: submitted ? { m1: completed ? { state: 'completed' }
          : { state: 'running', stage: 'plan', elapsedMs: 5000 } } : {},
      })],
      ['POST', '/api/conversations/c1/messages', { id: 'm1' }],
      ['POST', '/api/conversations/respond/stream', () => new ReadableStream<Uint8Array>({
        start(controller) {
          submitted = true;
          controller.enqueue(new TextEncoder().encode('event: stage\ndata: "plan"\n\n'));
          finishStream = () => {
            completed = true;
            const response = { action: 'plan', goal: '可见性', plan, messageId: 'p1' };
            controller.enqueue(new TextEncoder().encode(`event: done\ndata: ${JSON.stringify(response)}\n\n`));
            controller.close();
          };
        },
      })],
    ]);
    render(<App initialSession />);
    await screen.findByRole('heading', { name: '可见性学习' });
    await waitFor(() => expect(screen.queryByText('正在恢复对话…')).toBeNull());
    if (manual) {
      fireEvent.click(screen.getByRole('button', { name: '对话选项' }));
      fireEvent.click(screen.getByRole('button', { name: '开启学习规划' }));
    }
    fireEvent.change(screen.getByRole('textbox', { name: '消息输入' }), { target: { value: '可见性' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    await screen.findByText('正在规划学习路径');
    await waitFor(() => expect(submitted).toBe(true));
    fireEvent.click(screen.getByRole('button', { name: '另一个话题' }));
    await screen.findByText('今天想聊点什么？');
    fireEvent.click(screen.getByRole('button', { name: '可见性学习' }));
    expect(await screen.findByText('正在规划学习路径')).toBeInTheDocument();
    expect(screen.getByRole('timer')).toHaveTextContent('5 秒');
    finishStream();
    expect(await screen.findByText(/为了学会「可见性」/, {}, { timeout: 4000 })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '先等等' })).toBeEnabled();
    const streams = fetchMock.mock.calls.filter(([url]) => String(url).endsWith('/respond/stream'));
    expect(streams).toHaveLength(1);
    const body = JSON.parse(String(streams[0][1]?.body));
    expect(body.sourceMessageId).toBe('m1');
    expect(body.planning ?? false).toBe(manual);
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/goals/propose'))).toBe(false);
  });

  it('自然对话可生成带思维导图的笔记草稿并采用', async () => {
    const fetchMock = mockFetch([
      ['GET', '/api/conversations/c1/messages', { items: [
        { id: 'lesson', role: 'agent', content: '用 Trace 定位请求耗时。', meta: null },
      ] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: 'Trace 讨论' }], total: 1 }],
      ['POST', '/api/conversations/c1/messages', { id: 'saved-request' }],
      ['POST', '/api/conversations/respond/stream', () => dialogueStream({ action: 'note', draft: {
        noteId: 'n1', title: 'Trace 笔记', body: '按阶段定位延迟。', status: 'draft', concepts: [], relations: [],
        mindMap: { topic: 'Trace 排查', branches: [
          { label: '找出慢请求', items: ['比较 P95'] }, { label: '定位慢步骤', items: ['核对 Span 耗时'] },
        ] },
      } })],
      ['POST', '/api/notes/n1/adopt', { status: 'active' }],
    ]);
    render(<App initialSession />);
    await screen.findByText('用 Trace 定位请求耗时。');
    fireEvent.click(screen.getByRole('button', { name: '节点 Agent 模型设置' }));
    fireEvent.click(screen.getByRole('button', { name: '节点 Agent 模型' }));
    fireEvent.click(screen.getByRole('menuitemradio', { name: 'DeepSeek V4 Pro' }));
    fireEvent.click(screen.getByRole('switch', { name: '思考模式' }));
    expect(screen.getByRole('slider', { name: '温度' })).toHaveValue('0.7');
    fireEvent.keyDown(screen.getByRole('slider', { name: '温度' }), { key: 'Escape' });
    fireEvent.change(screen.getByRole('textbox', { name: '消息输入' }), {
      target: { value: '把这次学习整理成笔记，加一张思维导图' },
    });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByRole('figure', { name: '思维导图' })).toHaveTextContent('核对 Span 耗时');
    const turn = fetchMock.mock.calls.find(([url]) => String(url).endsWith('/respond/stream'));
    expect(JSON.parse(String(turn?.[1]?.body))).toMatchObject({
      conversationId: 'c1', sourceMessageId: 'saved-request',
      nodeModel: { model: 'deepseek-v4-pro', thinking: false, temperature: 0.7 },
    });
    localStorage.removeItem('notes-agent.node-model');
    expect(fetchMock.mock.calls.some(([url]) => String(url).endsWith('/conversation-draft'))).toBe(false);
    fireEvent.click(screen.getByRole('button', { name: /采用/ }));
    expect(await screen.findByText(/已采用：/)).toBeInTheDocument();
  });

  it('切换对话后恢复原消息下正在生成的笔记及导图', async () => {
    let submitted = false;
    let completed = false;
    let finishStream: () => void = () => { throw new Error('Stream missing'); };
    const draft = {
      noteId: 'n1', title: 'Trace 笔记', body: '按阶段定位延迟。', status: 'draft', concepts: [], relations: [],
      mindMap: { topic: 'Trace 排查', branches: [{ label: '定位慢步骤', items: ['核对 Span 耗时'] }] },
    };
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: 'Trace 讨论' }, { id: 'c2', title: '另一个话题' }] }],
      ['GET', '/api/conversations/c2/messages', { items: [] }],
      ['GET', '/api/conversations/c1/messages', () => ({
        items: [
          { id: 'lesson', role: 'agent', content: '用 Trace 定位请求耗时。', meta: null },
          ...(submitted ? [{ id: 'm1', role: 'you', content: '整理成笔记', meta: null }] : []),
        ],
        tasks: submitted ? { m1: completed ? { state: 'completed', result: { action: 'note', draft } }
          : { state: 'running', stage: 'note', elapsedMs: 3700,
            stages: ['planner', 'search_notes', 'search_notes:ok:2', 'node'] } } : {},
      })],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations/c2', { currentSessionId: null }],
      ['POST', '/api/conversations/c1/messages', { id: 'm1' }],
      ['POST', '/api/conversations/respond/stream', () => new ReadableStream<Uint8Array>({
        start(controller) {
          submitted = true;
          finishStream = () => {
            completed = true;
            controller.enqueue(new TextEncoder().encode(`event: done\ndata: ${JSON.stringify({ action: 'note', draft })}\n\n`));
            controller.close();
          };
        },
      })],
    ]);
    render(<App initialSession />);
    await screen.findByText('用 Trace 定位请求耗时。');
    fireEvent.change(screen.getByRole('textbox', { name: '消息输入' }), { target: { value: '整理成笔记' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    await waitFor(() => expect(submitted).toBe(true));
    fireEvent.click(screen.getByRole('button', { name: '另一个话题' }));
    await screen.findByText('今天想聊点什么？');
    fireEvent.click(screen.getByRole('button', { name: 'Trace 讨论' }));
    const restoredStatus = await screen.findByText('正在整理笔记和思维导图');
    expect(restoredStatus.closest('.msg-agent')).toContainElement(screen.getByText('组织回答'));
    expect(screen.getByText('找到 2 条笔记')).toBeVisible();
    const restoredTimer = screen.getByRole('timer', { name: '本轮已用时间' });
    expect(restoredTimer).toHaveTextContent(/^· 3 秒$/);
    await waitFor(() => expect(restoredTimer).toHaveTextContent(/^· 4 秒$/));
    expect(screen.getByRole('button', { name: '发送' })).toBeDisabled();
    finishStream();
    expect(await screen.findByRole('figure', { name: '思维导图' }, { timeout: 4000 })).toHaveTextContent('核对 Span 耗时');
    expect(screen.queryByRole('timer')).not.toBeInTheDocument();
    expect(fetchMock.mock.calls.filter(([url]) => String(url).endsWith('/respond/stream'))).toHaveLength(1);
  });

  it('按本地日期分组，并在午夜后更新分组', () => {
    vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout'] });
    try {
      vi.setSystemTime(new Date(2026, 11, 3, 23, 59));
      const conversations = [3, 2, 1, -3, -4].map((day) => ({
        id: String(day), title: `对话 ${day}`, messageCount: 1,
        updatedAt: new Date(2026, 11, day, 23, 58).toISOString(),
      }));
      render(<ConversationSidebar conversations={conversations} currentId="3" visible mobileOpen={false}
        onSelect={vi.fn()} onNew={vi.fn()} onDelete={vi.fn()} busy={false} />);
      const group = (day: number) => screen.getByRole('button', { name: `对话 ${day}` }).closest('section');
      expect(group(3)).toHaveTextContent('今天');
      expect(group(2)).toHaveTextContent('昨天');
      expect(group(1)).toHaveTextContent('7 天内');
      expect(group(-3)).toHaveTextContent('7 天内');
      expect(group(-4)).toHaveTextContent('更早');
      act(() => vi.advanceTimersByTime(60_000));
      expect(screen.queryByRole('heading', { name: '今天' })).not.toBeInTheDocument();
      expect(group(3)).toHaveTextContent('昨天');
      expect(group(-3)).toHaveTextContent('更早');
    } finally {
      cleanup();
      vi.useRealTimers();
    }
  });

  it('从导航打开个人画像，确认候选并回到来源对话', async () => {
    const candidate = {
      id: 'm1', kind: 'interest', content: '喜欢做木工', observedOn: '2026-12-03', state: 'candidate',
      sourceNoteId: null, conversationId: 'c1', evidence: '最近做木工很开心',
    };
    const recent = { ...candidate, id: 'm2', kind: 'recent', content: '最近在准备面试',
      state: 'confirmed', conversationId: null, evidence: null };
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '学习对话测试' }] }],
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/user-memory', { entries: [candidate, recent], notebookIds: [] }],
      ['GET', '/api/notebooks', { items: [] }],
      ['PUT', '/api/user-memory/m1', { entries: [{ ...candidate, state: 'confirmed' }, recent], notebookIds: [] }],
    ]);
    render(<App initialSession />);
    await screen.findByRole('heading', { name: '学习对话测试' });
    fireEvent.click(screen.getByRole('button', { name: '个人画像' }));
    expect(await screen.findByRole('heading', { name: '个人画像' })).toBeInTheDocument();
    expect(window.location.pathname).toBe('/profile');
    expect(screen.getByRole('button', { name: '个人画像' })).toHaveAttribute('aria-current', 'page');
    expect(await screen.findByText('最近做木工很开心')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '类型' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: '手动补充' })).toBeInTheDocument();
    expect(within(screen.getByRole('region', { name: '近期状态' })).getByText(recent.content)).toBeVisible();
    const recentCard = screen.getByRole('button', { name: '近期状态，1 条' });
    fireEvent.click(recentCard);
    expect(recentCard).toHaveAttribute('aria-pressed', 'true');
    expect(screen.queryByText(candidate.content)).not.toBeInTheDocument();
    fireEvent.click(within(screen.getByRole('navigation', { name: '画像分类' })).getByRole('button', { name: /全部记忆/ }));
    fireEvent.click(screen.getByRole('button', { name: '记忆设置' }));
    const memorySettings = await screen.findByRole('dialog', { name: '记忆设置' });
    expect(within(memorySettings).getByText('还没有笔记本。')).toBeVisible();
    fireEvent.click(within(memorySettings).getByRole('button', { name: '关闭' }));
    fireEvent.click(screen.getByRole('button', { name: '确认记忆' }));
    const profile = screen.getByRole('region', { name: '长期画像' });
    expect(await within(profile).findByRole('button', { name: '编辑' })).toBeInTheDocument();
    const call = fetchMock.mock.calls.find(([url, init]) => String(url).endsWith('/m1') && init?.method === 'PUT');
    expect(JSON.parse(String(call?.[1]?.body))).toMatchObject({ kind: 'interest', content: '喜欢做木工' });
    fireEvent.click(within(profile).getByRole('button', { name: '来源对话' }));
    expect(await screen.findByRole('heading', { name: '学习对话测试' })).toBeInTheDocument();
    expect(window.location.pathname).toBe('/chat/c1');
  });

  it('从账户区域打开用户中心，保存密钥后清空输入并可测试已保存配置', async () => {
    const config = { available: true, configured: false, enabled: false, model: 'deepseek-flash', baseUrl: 'https://api.deepseek.com' };
    const fetchMock = mockFetch([
      ['GET', '/api/auth/me', { username: 'learner' }],
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '学习对话测试' }] }],
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/account/deepseek', config],
      ['PUT', '/api/account/deepseek', { ...config, configured: true, enabled: true }],
      ['POST', '/api/account/deepseek/test', { ok: true }],
    ]);
    render(<App initialSession />);
    await screen.findByRole('heading', { name: '学习对话测试' });
    fireEvent.click(screen.getByRole('button', { name: '用户中心' }));
    const panel = within(await screen.findByRole('dialog', { name: '用户中心' }));
    const input = await panel.findByLabelText('API Key');
    expect(input).toHaveAttribute('type', 'password');
    fireEvent.change(input, { target: { value: 'sk-ui-fixture-only' } });
    fireEvent.click(panel.getByRole('checkbox', { name: '启用自带密钥' }));
    fireEvent.click(panel.getByRole('button', { name: '保存设置' }));
    await panel.findByText('已启用自带密钥');
    expect(input).toHaveValue('');
    const request = fetchMock.mock.calls.find(([url, init]) => String(url).endsWith('/api/account/deepseek') && init?.method === 'PUT');
    expect(JSON.parse(String(request?.[1]?.body))).toEqual({ model: 'deepseek-flash', enabled: true, apiKey: 'sk-ui-fixture-only' });
    fireEvent.click(panel.getByRole('button', { name: '测试连接' }));
    expect(await panel.findByText('DeepSeek 已接受保存的密钥。')).toBeInTheDocument();
  });

  it('左侧列出历史对话，点开能读回消息', async () => {
    mockFetch([
      ['GET', '/api/conversations', {
        items: [
          { id: 'c1', title: '线程学习', updatedAt: '2025-01-01', messageCount: 3 },
          { id: 'c2', title: '求导是什么', updatedAt: '2025-01-02', messageCount: 1 },
        ],
        total: 2,
      }],
      ['GET', '/api/conversations/c1', {
        id: 'c1', title: '线程学习', currentSessionId: null, lastRecitationId: null,
      }],
      ['GET', '/api/conversations/c1/messages', { items: [], total: 0 }],
      ['GET', '/api/conversations/c2', {
        id: 'c2', title: '求导是什么', currentSessionId: null, lastRecitationId: null,
      }],
      ['GET', '/api/conversations/c2/messages', {
        items: [
          { id: 'm1', role: 'you', content: '求导是什么', meta: null, createdAt: '' },
        ],
        total: 1,
      }],
    ]);

    render(<App initialSession />);

    // 两个对话都在侧栏
    expect(await screen.findByText('线程学习', { selector: '.conv-title' })).toBeInTheDocument();
    const secondConversation = screen.getByText('求导是什么', { selector: '.conv-title' });
    expect(secondConversation).toBeInTheDocument();

    // 点第二个 → 读回它的消息
    fireEvent.click(secondConversation);
    expect(await screen.findByText('求导是什么', { selector: '.msg-body' })).toBeInTheDocument();
  });

  it('从任务看板进入幕僚长，在工作台里引用建议并继续独立对话', async () => {
    window.history.replaceState(null, '', '/tasks');
    vi.stubGlobal('URL', class extends URL {
      static createObjectURL = () => 'blob:chief-image';
      static revokeObjectURL = vi.fn();
    });
    const suggestion = { id: 'suggest-1', title: '提前彩排', reason: '下周需要做演示。',
      noteId: 'n1', noteTitle: '本周笔记', evidence: '还没有做过彩排。' };
    const turn = { attachments: [{ id: 'attached', name: '安排.png' }], id: 't1', question: '我今天应该怎么安排？', answer: '先留出二十分钟彩排。',
      suggestionTitle: suggestion.title, createdAt: '2026-12-09T00:00:00Z', progress: ['整理对话上下文', { text: '组织回复', detail: '已载入 2 篇笔记', elapsedMs: 350 },
        { text: '本轮上下文', detail: '长期画像 3 条 · 近期状态 1 条', elapsedMs: 0 }] };
    let sent = false;
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    const push = (event: string, data: object) =>
      stream.enqueue(new TextEncoder().encode(`event:${event}\ndata:${JSON.stringify(data)}\n\n`));
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/workspace/tasks', []],
      ['GET', '/api/workspace/task-suggestions', [suggestion]],
      ['GET', '/api/workspace/chief-chat', () => sent ? [turn] : []],
      ['GET', '/api/library/attached/file', {}],
      ['POST', '/api/library', { id: 'attached', name: '安排.png', mime: 'image/png', status: 'ready' }],
      ['POST', '/api/workspace/chief-chat', () => { sent = true; return new ReadableStream({
        start(controller) {
          stream = controller;
          push('stage', { text: '组织回复', detail: '已载入 2 篇笔记' });
        },
      }); }],
    ]);
    render(<App initialSession />);
    fireEvent.click(await screen.findByRole('button', { name: /幕僚长.*1 条待查看/ }));
    expect(window.location.pathname).toBe('/chief-of-staff');
    expect(await screen.findByText(suggestion.reason)).toBeVisible();
    fireEvent.click(screen.getByText(suggestion.title).closest('summary')!);
    fireEvent.click(screen.getByRole('button', { name: '聊聊这件事' }));

    const chat = await screen.findByRole('dialog', { name: '与幕僚长对话' });
    expect(within(chat).getByText(/讨论.*提前彩排/)).toBeVisible();
    const composer = within(chat).getByRole('textbox', { name: '给幕僚长发消息' });
    fireEvent.paste(composer, { clipboardData: { files: [new File(['上午开会'], '安排.png', { type: 'image/png' })] } });
    expect(await within(chat).findByText('安排.png')).toBeVisible();
    fireEvent.change(composer, { target: { value: turn.question } });
    fireEvent.click(within(chat).getByRole('button', { name: '发送给幕僚长' }));
    expect(await within(chat).findByText('已载入 2 篇笔记')).toBeVisible();
    expect(await within(chat).findByAltText('安排.png')).toBeVisible();
    await act(async () => push('stage_end', turn.progress[1] as object));
    expect(within(chat).getAllByText('已载入 2 篇笔记')).toHaveLength(1);
    expect(within(chat).getByText('350 毫秒')).toBeVisible();
    await act(async () => { push('done', turn); stream.close(); });
    expect(await within(chat).findByText(turn.answer)).toBeVisible();
    expect(await screen.findByAltText('安排.png')).toBeVisible();
    expect(window.location.pathname).toBe('/chief-of-staff');
    const request = fetchMock.mock.calls.find(([url, init]) => url === '/api/workspace/chief-chat' && init?.method === 'POST');
    expect(JSON.parse(String(request?.[1]?.body))).toMatchObject({ text: turn.question, suggestionId: suggestion.id, attachmentIds: ['attached'] });
    expect(fetchMock.mock.calls.some(([url, init]) => url === '/api/conversations' && init?.method === 'POST')).toBe(false);

    fireEvent.click(within(chat).getByRole('button', { name: '收起对话' }));
    fireEvent.click(screen.getByRole('button', { name: '任务看板' }));
    fireEvent.click(await screen.findByRole('button', { name: /幕僚长.*1 条待查看/ }));
    fireEvent.click(screen.getByRole('button', { name: '展开对话' }));
    expect(await screen.findByText(turn.answer)).toBeVisible();
    expect(await screen.findByAltText('安排.png')).toBeVisible();
    fireEvent.click(screen.getByText('本轮上下文'));
    expect(screen.getByText('长期画像 3 条 · 近期状态 1 条')).toBeVisible();
    const progress = screen.getByText('已完成处理').closest('details')!;
    expect(progress).not.toHaveAttribute('open');
    fireEvent.click(within(progress).getByText('已完成处理'));
    expect(screen.getByText('组织回复')).toBeVisible();
    expect(within(progress).getByText('已载入 2 篇笔记')).toBeVisible();
    expect(within(progress).getByText('350 毫秒')).toBeVisible();
  });

  it('两日总览的候选入口跳到建议区，默认呈现前三条', async () => {
    window.history.replaceState(null, '', '/chief-of-staff');
    mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/workspace/chief-chat', []],
      ['GET', '/api/workspace/day-plans', { draft: null, calendar: [] }],
      ['GET', '/api/workspace/task-suggestions', [1, 2, 3, 4, 5].map((id) =>
        ({ id: String(id), title: `候选事项 ${id}`, reason: '需要进一步考虑。', evidence: '原文', noteTitle: '笔记', noteId: 'n1' }))],
    ]);
    render(<App initialSession />);
    fireEvent.click(await screen.findByRole('button', { name: '5 条待查看' }));
    expect(screen.getByRole('heading', { name: '可能要解决的事情' })).toHaveFocus();
    expect(screen.getByText('候选事项 3')).toBeVisible();
    expect(screen.queryByText('候选事项 4')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '展开其余 2 条建议' }));
    expect(screen.getByText('候选事项 5')).toBeVisible();
  });

  it('撤销按钮指向原操作，刷新历史后移除按钮', async () => {
    window.history.replaceState(null, '', '/chief-of-staff');
    let undone = false;
    const item = { id: 'op1', question: '提交作业标记完成', answer: '已更新任务' };
    const receipt = { id: 'op2', question: '撤销这次操作', answer: '已恢复任务', createdAt: new Date().toISOString() };
    const calls = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/workspace/task-suggestions', []],
      ['GET', '/api/workspace/day-plans', { draft: null, calendar: [] }],
      ['GET', '/api/workspace/chief-chat', () => undone ? [item, receipt] : [{ ...item, undoable: true }]],
      ['POST', '/api/workspace/chief-chat', () => {
        undone = true;
        return dialogueStream(receipt);
      }],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '展开对话' }));
    fireEvent.click(await screen.findByRole('button', { name: '撤销这次操作' }));
    expect(await screen.findByText('已恢复任务')).toBeVisible();
    await waitFor(() => expect(screen.queryByRole('button', { name: '撤销这次操作' })).toBeNull());
    const call = calls.mock.calls.find(([url, init]) => url === '/api/workspace/chief-chat' && init?.method === 'POST');
    expect(JSON.parse(String(call?.[1]?.body)).undoId).toBe('op1');
  });

  it('确认中带有修改要求时继续讨论，普通时间描述不提供写入按钮', async () => {
    window.history.replaceState(null, '', '/chief-of-staff');
    const day = localDayKey(new Date());
    const question = '就这么定，不过下午推迟半小时';
    const calls = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/workspace/task-suggestions', []],
      ['GET', '/api/workspace/day-plans', { draft: null, calendar: [] }],
      ['GET', '/api/workspace/chief-chat', [{ id: 'p1', question: '今天怎么安排？', answer: '请看这版。',
        proposal: { day, contents: { blocks: [
          { start: '14:00', end: '14:30', kind: 'task', title: '彩排', reason: '' },
        ], deferred: [] } } }]],
      ['POST', '/api/workspace/chief-chat', () => dialogueStream({
        id: 'd1', question, answer: '今天 14:00 和 14:30 哪个更方便？', createdAt: new Date().toISOString(),
      })],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '展开对话' }));
    const chat = within(await screen.findByRole('dialog', { name: '与幕僚长对话' }));
    expect(await chat.findByRole('button', { name: '用这版更新今日日程' })).toBeVisible();
    fireEvent.change(chat.getByRole('textbox', { name: '给幕僚长发消息' }), { target: { value: question } });
    fireEvent.click(chat.getByRole('button', { name: '发送给幕僚长' }));
    expect(await chat.findByText(/哪个更方便/)).toBeVisible();
    expect(chat.queryByRole('button', { name: '用这版更新今日日程' })).toBeNull();
    const request = calls.mock.calls.find(([url, init]) => url === '/api/workspace/chief-chat' && init?.method === 'POST');
    expect(JSON.parse(String(request?.[1]?.body))).toMatchObject({ applyPlan: false, updatePlan: false });
  });

  it('局部调整显示原时间和将被覆盖的日程，点击后只提交方案引用', async () => {
    window.history.replaceState(null, '', '/chief-of-staff');
    const day = localDayKey(new Date());
    const turn = { id: 'edit-1', question: '把彩排推迟半小时', answer: '请核对时间。',
      proposal: { day, contents: null, patch: {
        changes: [{ action: 'move', eventId: 'a', start: '14:30', end: '15:30', title: '彩排' }],
        originals: [{ id: 'a', title: '彩排', startsAt: day + 'T14:00', endsAt: day + 'T15:00' }],
        conflicts: [{ id: 'b', title: '阅读', startsAt: day + 'T15:00', endsAt: day + 'T16:00' }],
      } } };
    const calls = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/workspace/task-suggestions', []],
      ['GET', '/api/workspace/day-plans', { draft: null, calendar: [] }],
      ['GET', '/api/workspace/chief-chat', [turn]],
      ['POST', '/api/workspace/chief-chat', () => dialogueStream({ id: 'ok', answer: '已更新。', question: '确认' })],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '展开对话' }));
    const chat = within(await screen.findByRole('dialog', { name: '与幕僚长对话' }));
    const card = within(await chat.findByRole('region', { name: day + ' 局部调整' }));
    expect(card.getByText(/14:00–15:00/)).toBeVisible();
    expect(card.getByText('14:30–15:30')).toBeVisible();
    expect(card.getByText('覆盖')).toBeVisible();
    expect(card.getByText('阅读')).toBeVisible();
    fireEvent.click(chat.getByRole('button', { name: '确认局部调整' }));
    expect(await chat.findByText('已更新。')).toBeVisible();
    const request = calls.mock.calls.find(([url, init]) => url === '/api/workspace/chief-chat' && init?.method === 'POST');
    expect(JSON.parse(String(request?.[1]?.body))).toMatchObject({ proposalId: turn.id, applyPlan: true, planDay: day });
  });

  it('在普通幕僚长对话确认今日方案后直接刷新正式日程', async () => {
    window.history.replaceState(null, '', '/chief-of-staff');
    const now = new Date();
    const day = localDayKey(now);
    const path = '/api/workspace/day-plans/' + day;
    const proposal = { id: 'today-proposal', question: '今天怎么安排？',
      answer: '建议先练习演示。', proposal: { day, contents: { blocks: [
        { start: '14:00', end: '14:30', kind: 'task', title: '练习演示', reason: '预留彩排时间。' },
      ], deferred: [] } }, createdAt: now.toISOString(), suggestionTitle: null };
    let calendar = [{ id: 'e1', title: '例行会议', startsAt: day + 'T16:00', endsAt: day + 'T17:00', allDay: false }];
    let draft: unknown = { revision: 'old', applied: true, contents: { blocks: [], deferred: [] } };
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/workspace/task-suggestions', []],
      ['GET', '/api/workspace/day-plans', { draft: null, calendar: [] }],
      ['GET', path, () => ({ draft, calendar })],
      ['GET', '/api/workspace/chief-chat', [proposal]],
      ['POST', '/api/workspace/chief-chat', () => {
        calendar = [...calendar, { id: 'e2', title: '练习演示', startsAt: day + 'T14:00', endsAt: day + 'T14:30', allDay: false }];
        draft = { revision: 'new', applied: true, contents: { deferred: [], blocks: [
          { title: '练习演示', start: '14:00', end: '14:30', kind: 'task', taskId: null, reason: '' },
        ] } };
        return dialogueStream({ id: 'confirmed', question: '好，就这样安排把', answer: '已更新今日日程。' });
      }],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '展开对话' }));
    const chat = await screen.findByRole('dialog', { name: '与幕僚长对话' });
    expect(await within(chat).findByRole('button', { name: '用这版更新今日日程' })).toBeVisible();
    expect(within(chat).getByText('14:00–14:30')).toBeVisible();
    fireEvent.change(within(chat).getByRole('textbox', { name: '给幕僚长发消息' }), { target: { value: '好，就这样安排把' } });
    fireEvent.click(within(chat).getByRole('button', { name: '发送给幕僚长' }));
    expect(await within(chat).findByText('已更新今日日程。')).toBeVisible();
    const request = fetchMock.mock.calls.find(([url, init]) => url === '/api/workspace/chief-chat' && init?.method === 'POST');
    expect(JSON.parse(String(request?.[1]?.body))).toMatchObject({ planDay: day, proposalId: proposal.id, applyPlan: true, updatePlan: false });
    const today = screen.getByRole('region', { name: /^今日/ });
    expect(await within(today).findByRole('button', { name: '14:00–14:30 练习演示' })).toHaveAttribute('data-kind', 'calendar');
    expect(within(today).getByText('已写入日历')).toBeVisible();
    expect(within(today).getByRole('button', { name: '16:00–17:00 例行会议' })).toBeVisible();
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/apply'))).toBe(false);
  });

  it('明日草案可以从幕僚长对话调整，保存改动后确认写入', async () => {
    window.history.replaceState(null, '', '/chief-of-staff');
    const now = new Date();
    const day = localDayKey(new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1));
    const path = '/api/workspace/day-plans/' + day;
    const original = { start: '10:00', end: '10:30', title: '面试复盘', kind: 'task', taskId: null, reason: '及时复盘' };
    let discussed = false;
    let plan = { revision: 'r1', applied: false, contents: { blocks: [original], deferred: [] } };
    let calendar: { id: string; title: string; startsAt: string; endsAt: string; allDay: boolean }[] = [];
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/workspace/task-suggestions', []],
      ['GET', '/api/workspace/chief-chat', []],
      ['GET', '/api/workspace/day-plans', { draft: null, calendar: [] }],
      ['GET', path, () => ({ draft: plan, calendar })],
      ['POST', '/api/workspace/chief-chat', () => {
        if (!discussed) {
          discussed = true;
          return dialogueStream({ id: 'discussion', question: '推迟到十一点', answer: '可以推迟到十一点。', suggestionTitle: null });
        }
        plan = { ...plan, revision: 'r2', contents: { ...plan.contents, blocks: [{ ...original, start: '11:00', end: '11:30' }] } };
        return dialogueStream({ id: 't1', question: '推迟到十一点', answer: '已更新规划草案。', suggestionTitle: null });
      }],
      ['PUT', path, () => {
        calendar = [{ id: 'old', title: '旧会议', startsAt: day + 'T11:20', endsAt: day + 'T12:00', allDay: false }];
        plan = { ...plan, revision: 'r3', contents: { ...plan.contents, blocks: [{ ...original, start: '11:15', end: '11:30' }] } };
        return { draft: plan, calendar };
      }],
      ['POST', path + '/apply', () => {
        plan = { ...plan, applied: true };
        calendar = [{ id: 'e1', title: original.title, startsAt: day + 'T11:15', endsAt: day + 'T11:30', allDay: false }];
        return { draft: plan, calendar };
      }],
    ]);
    render(<App initialSession />);
    expect(screen.getByRole('region', { name: /^今日/ })).toBeInTheDocument();
    const pane = screen.getByRole('region', { name: /^明日/ });
    expect(await within(pane).findByRole('button', { name: '10:00–10:30 面试复盘' })).toBeVisible();
    fireEvent.click(within(pane).getByRole('button', { name: '讨论这天的安排' }));
    const chat = await screen.findByRole('dialog', { name: '与幕僚长对话' });
    fireEvent.change(within(chat).getByRole('textbox', { name: '给幕僚长发消息' }), { target: { value: '推迟到十一点' } });
    fireEvent.click(within(chat).getByRole('button', { name: '发送给幕僚长' }));
    expect(await within(chat).findByText('可以推迟到十一点。')).toBeVisible();
    fireEvent.click(within(chat).getByRole('button', { name: '更新草案' }));
    expect(await within(chat).findByText('已更新规划草案。')).toBeVisible();
    const requests = fetchMock.mock.calls.filter(([url, init]) => url === '/api/workspace/chief-chat' && init?.method === 'POST');
    expect(JSON.parse(String(requests[0]?.[1]?.body))).toMatchObject({ planDay: day, updatePlan: false, text: '推迟到十一点' });
    expect(JSON.parse(String(requests[1]?.[1]?.body))).toMatchObject({ planDay: day, updatePlan: true });
    fireEvent.click(within(chat).getByRole('button', { name: '收起对话' }));
    expect(await within(pane).findByText(/本次调整/)).toBeVisible();
    fireEvent.click(within(pane).getByRole('button', { name: '11:00–11:30 面试复盘' }));
    const detail = screen.getByRole('dialog', { name: '面试复盘' });
    expect(within(detail).getByLabelText('面试复盘开始时间')).toHaveValue('11:00');
    fireEvent.change(within(detail).getByLabelText('面试复盘开始时间'), { target: { value: '11:15' } });
    fireEvent.click(within(detail).getByRole('button', { name: '完成' }));
    expect(within(pane).getByRole('button', { name: '确认并写入日历' })).toBeDisabled();
    fireEvent.click(within(pane).getByRole('button', { name: '保存改动' }));
    await waitFor(() => expect(within(pane).getByRole('button', { name: '确认并写入日历' })).toBeEnabled());
    expect(within(pane).getByText('确认后将覆盖「旧会议」')).toBeVisible();
    fireEvent.click(within(pane).getByRole('button', { name: '确认并写入日历' }));
    expect(await within(pane).findByText('已写入日历')).toBeVisible();
    fireEvent.click(within(pane).getByRole('button', { name: '11:15–11:30 面试复盘' }));
    expect(within(screen.getByRole('dialog', { name: '面试复盘' })).getByText(/日历安排/)).toBeVisible();
  });

  it('在侧栏新建笔记本，支持取消、就地报错和创建后切换', async () => {
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/notebooks', { items: [], unfiledCount: 0 }],
      ['GET', '/api/notes', { items: [] }],
      ['POST', '/api/notebooks', { code: 'NOTEBOOK_NAME_TAKEN', message: '已有同名笔记本' }, 409],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '笔记' }));
    fireEvent.click(screen.getByRole('button', { name: /新建笔记本/ }));
    const name = screen.getByRole('textbox', { name: '笔记本名称' });
    expect(name).toHaveFocus();
    const create = screen.getByRole('button', { name: '创建' });
    expect(create).toBeDisabled();

    fireEvent.change(name, { target: { value: ' 阅读笔记 ' } });
    fireEvent.click(create);
    expect(await screen.findByRole('alert')).toHaveTextContent('已有同名笔记本');
    expect(name).toHaveValue(' 阅读笔记 ');
    expect(fetchMock.mock.calls.some(([path, init]) =>
      path === '/api/notebooks' && init?.body === JSON.stringify({ name: '阅读笔记' }))).toBe(true);

    fireEvent.keyDown(name, { key: 'Escape' });
    await waitFor(() => expect(screen.getByRole('button', { name: /新建笔记本/ })).toHaveFocus());

    const notebook = { id: 'b1', name: '学习记录', noteCount: 0 };
    const createFetch = mockFetch([
      ['GET', '/api/notebooks', { items: [notebook], unfiledCount: 0 }],
      ['GET', '/api/notes', { items: [] }],
      ['POST', '/api/notebooks', notebook],
    ]);
    fireEvent.click(screen.getByRole('button', { name: /新建笔记本/ }));
    fireEvent.change(screen.getByRole('textbox', { name: '笔记本名称' }), {
      target: { value: notebook.name },
    });
    fireEvent.click(screen.getByRole('button', { name: '创建' }));
    expect((await screen.findByText(notebook.name, { selector: '.notebook-name' })).closest('.notebook-item')).toHaveClass('active');
    await waitFor(() => expect(createFetch.mock.calls.some(([path]) =>
      String(path) === '/api/notes?notebookId=b1')).toBe(true));
  });

  it('切换笔记本时只让当前笔记列表入场，忽略较早的响应', async () => {
    window.history.replaceState(null, '', '/notes');
    const a = { id: 'a', name: '阅读', noteCount: 1 };
    const b = { id: 'b', name: '日记', noteCount: 1 };
    const note = { body: '正文', bodyFormat: 'markdown', source: 'user', status: 'active', updatedAt: '2026-12-04T00:00:00Z' };
    const noteA = { ...note, id: 'n-a', title: '阅读摘记', notebookId: a.id };
    const noteB = { ...note, id: 'n-b', title: '今日记录', notebookId: b.id };
    const fetchNotes = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/notebooks', { items: [a, b], unfiledCount: 0 }],
      ['GET', '/api/notes?notebookId=b', { items: [noteB] }],
      ['GET', '/api/notes', { items: [noteA, noteB] }],
    ]);
    let completeReading!: (response: Response) => void;
    const readingResponse = new Promise<Response>((resolve) => { completeReading = resolve; });
    vi.stubGlobal('fetch', (path: RequestInfo | URL, init?: RequestInit) =>
      String(path) === '/api/notes?notebookId=a' ? readingResponse : fetchNotes(path, init));

    render(<App initialSession />);
    const pane = screen.getByRole('region', { name: '笔记列表' });
    const allNotes = (await within(pane).findByRole('button', { name: /阅读摘记/ })).closest('ul');
    pane.scrollTop = 160;

    const notebookNav = within(screen.getByRole('complementary', { name: '笔记本导航' }));
    fireEvent.click(notebookNav.getByRole('button', { name: /^阅读/ }));
    expect(pane.scrollTop).toBe(0);
    expect(within(pane).getByRole('status')).toHaveTextContent('正在加载笔记');
    expect(within(pane).queryByRole('button', { name: /阅读摘记/ })).not.toBeInTheDocument();

    const diary = notebookNav.getByRole('button', { name: /^日记/ });
    fireEvent.click(diary);
    const diaryNotes = (await within(pane).findByRole('button', { name: /今日记录/ })).closest('ul');
    expect(diaryNotes).not.toBe(allNotes);
    expect(diaryNotes).toHaveAttribute('data-notebook-arrival');

    await act(async () => {
      completeReading(new Response(JSON.stringify({ items: [noteA] }), {
        headers: { 'Content-Type': 'application/json' },
      }));
    });
    fireEvent.click(diary);
    expect(within(pane).getByRole('list')).toBe(diaryNotes);
    expect(within(pane).queryByRole('button', { name: /阅读摘记/ })).not.toBeInTheDocument();
  });

  it('Agent 笔记单独归类，确认后才删除', async () => {
    const note = {
      id: 'agent-note', title: 'Agent 整理的笔记', body: '机制图补充',
      bodyFormat: 'markdown', source: 'agent', status: 'active',
      createdAt: '2026-11-29T00:00:00Z', updatedAt: '2026-11-29T00:00:00Z', notebookId: null,
    };
    let deleted = false;
    const notes = () => ({ items: deleted ? [] : [note] });
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/notebooks', () => ({ items: [], unfiledCount: 0, agentCount: deleted ? 0 : 1 })],
      ['GET', '/api/notes?agentGenerated=true', notes],
      ['GET', '/api/notes', notes],
      ['DELETE', '/api/notes/agent-note', () => { deleted = true; return { ok: true }; }],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '笔记' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Agent 生成，1 篇' }));
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith('/api/notes?agentGenerated=true', expect.anything()));
    fireEvent.click(await screen.findByRole('button', { name: /Agent 整理的笔记/ }));
    fireEvent.click(screen.getByRole('button', { name: '删除' }));
    expect(deleted).toBe(false);
    fireEvent.click(screen.getByRole('button', { name: '确认删除' }));
    expect(await screen.findByRole('button', { name: 'Agent 生成，0 篇' })).toBeInTheDocument();
    expect(screen.queryByText('Agent 整理的笔记')).not.toBeInTheDocument();
  });

  it('在文本框粘贴同时出现在 files 和 items 的截图时只插入一次', async () => {
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/notebooks', { items: [], unfiledCount: 0 }],
      ['GET', '/api/notes', { items: [] }],
      ['POST', '/api/notes/images', { id: 'i1', url: '/test-image.png' }],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '笔记' }));
    fireEvent.click(screen.getByRole('button', { name: /写笔记/ }));
    const editor = await screen.findByRole('textbox', { name: '笔记正文' });
    fireEvent.click(screen.getByRole('button', { name: '文本框' }));
    fireEvent.click(editor, { clientX: 50, clientY: 80 });
    const textBox = await waitFor(() => {
      const paragraph = editor.querySelector('.note-text-box-content p');
      if (paragraph === null) throw new Error('文本框还未就绪');
      return paragraph;
    });

    const screenshot = new File(['fixture'], 'clipboard.png', { type: 'image/png' });
    const getAsFile = vi.fn(() => screenshot);
    fireEvent.paste(textBox, {
      clipboardData: {
        getData: () => '',
        files: [screenshot],
        items: [{ kind: 'file', type: 'image/png', getAsFile }],
      },
    });

    expect(await screen.findByRole('img', { name: '图片' })).toBeInTheDocument();
    expect(getAsFile).not.toHaveBeenCalled();
    expect(fetchMock.mock.calls.filter(([path, init]) =>
      path === '/api/notes/images' && init?.method === 'POST')).toHaveLength(1);
  });

  it('在缩放且滚动后的画布按粘贴瞬间的鼠标位置插图', async () => {
    mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/notebooks', { items: [], unfiledCount: 0 }],
      ['GET', '/api/notes', { items: [] }],
      ['POST', '/api/notes/images', { id: 'i1', url: '/test-image.png' }],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '笔记' }));
    fireEvent.click(screen.getByRole('button', { name: /写笔记/ }));
    const title = screen.getByRole('textbox', { name: '标题' });
    const editor = await screen.findByRole('textbox', { name: '笔记正文' });
    fireEvent.change(title, { target: { value: '我的笔记' } });
    vi.spyOn(editor, 'getBoundingClientRect').mockReturnValue(new DOMRect(40, -100, 550, 800));
    const originalHitTest = Object.getOwnPropertyDescriptor(document, 'elementFromPoint');
    Object.defineProperty(document, 'elementFromPoint', { configurable: true, value: () => editor });
    try {
      fireEvent.mouseMove(editor, { clientX: 150, clientY: 100 });
      fireEvent.paste(title, {
        clipboardData: { files: [new File(['fixture'], 'clipboard.png', { type: 'image/png' })] },
      });
      fireEvent.mouseMove(editor, { clientX: 200, clientY: 150 });

      const image = await screen.findByRole('img', { name: '图片' });
      const frame = image.closest('[data-free-image="true"]') as HTMLElement;
      expect(frame.style.getPropertyValue('--free-image-x')).toBe('40%');
      expect(frame.style.getPropertyValue('--free-image-y')).toBe('400px');
      expect(title).toHaveValue('我的笔记');
      expect(title).toHaveFocus();
    } finally {
      if (originalHitTest) Object.defineProperty(document, 'elementFromPoint', originalHitTest);
      else Reflect.deleteProperty(document, 'elementFromPoint');
    }
  });

  it('正文行的空白处单击保留光标，双击在当前位置创建文本框', async () => {
    const note = {
      id: 'n1', title: '长笔记', body: '<p>正文</p>'.repeat(60), bodyFormat: 'html',
      source: 'user', notebookId: null,
    };
    mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/notebooks', { items: [], unfiledCount: 1 }],
      ['GET', '/api/notes', { items: [note] }],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '笔记' }));
    fireEvent.click(await screen.findByText(note.title));
    fireEvent.click(screen.getByRole('button', { name: '编辑' }));
    const editor = await screen.findByRole('textbox', { name: '笔记正文' });
    vi.spyOn(editor, 'getBoundingClientRect').mockReturnValue(new DOMRect(40, -1200, 1100, 1800));
    const paragraph = editor.querySelector('p:last-child')!;
    const createRange = document.createRange.bind(document);
    const rangeSpy = vi.spyOn(document, 'createRange').mockImplementation(() =>
      Object.assign(createRange(), { getClientRects: () => [new DOMRect(40, 490, 36, 20)] }),
    );
    try {
      fireEvent.doubleClick(paragraph, { clientX: 53, clientY: 500 });
      expect(editor.querySelector('.node-noteTextBox')).toBeNull();

      const blank = { clientX: 340, clientY: 500 };
      expect(fireEvent.mouseDown(paragraph, blank)).toBe(false);
      expect(editor.querySelector('.node-noteTextBox')).toBeNull();
      fireEvent.doubleClick(paragraph, blank);

      const box = editor.querySelector<HTMLElement>('.node-noteTextBox');
      expect(box?.style.getPropertyValue('--note-text-y')).toBe('1700px');
    } finally {
      rangeSpy.mockRestore();
    }
  });

  it('编辑已有笔记默认全屏，退出全屏保留同一个编辑器和未保存的内容', async () => {
    const note = {
      id: 'n1', title: '已有笔记', body: '<p>原正文</p>', bodyFormat: 'html',
      source: 'agent', notebookId: null, updatedAt: '2026-11-26T00:00:00Z',
      mindMap: { topic: 'Trace 排查', branches: [
        { label: '定位', items: ['核对 Span 耗时'] }, { label: '验证', items: ['复测 P95'] },
      ] },
    };
    const savedNote = { ...note, title: '还未保存的标题' };
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [] }],
      ['GET', '/api/notebooks', { items: [], unfiledCount: 1 }],
      ['GET', '/api/notes', { items: [note] }],
      ['PATCH', '/api/notes/n1', savedNote],
    ]);
    render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '笔记' }));
    fireEvent.click(await screen.findByText(note.title));
    fireEvent.click(screen.getByRole('button', { name: '编辑' }));
    const title = screen.getByRole('textbox', { name: '标题' });
    const editor = await screen.findByRole('textbox', { name: '笔记正文' });
    expect(screen.getByRole('figure', { name: '思维导图' })).toHaveTextContent('Trace 排查');
    expect(title.closest('main')).toHaveClass('notes-fullscreen');
    fireEvent.change(title, { target: { value: '还未保存的标题' } });
    expect(screen.getByRole('textbox', { name: '笔记正文' })).toBe(editor);
    expect(screen.getByRole('navigation', { name: '主导航' })).toBeInTheDocument();

    fireEvent.keyDown(title, { key: 'Escape' });
    expect(title.closest('main')).not.toHaveClass('notes-fullscreen');
    expect(title).toHaveValue('还未保存的标题');
    expect(screen.getByRole('textbox', { name: '笔记正文' })).toBe(editor);
    expect(screen.getByRole('figure', { name: '思维导图' })).toHaveTextContent('核对 Span 耗时');
    fireEvent.click(screen.getByRole('button', { name: '全屏' }));
    expect(title.closest('main')).toHaveClass('notes-fullscreen');
    fireEvent.click(screen.getByRole('button', { name: '保存笔记' }));
    await waitFor(() => expect(screen.queryByRole('textbox', { name: '标题' })).not.toBeInTheDocument());
    expect(screen.getByRole('figure', { name: '思维导图' })).toHaveTextContent('复测 P95');
    const update = fetchMock.mock.calls.find(([url, init]) => String(url).endsWith('/api/notes/n1') && init?.method === 'PATCH');
    expect(JSON.parse(String(update?.[1]?.body))).not.toHaveProperty('mindMap');
  });

  it('从笔记选区创建对话，刷新后继续确认并从讲解打开原笔记', async () => {
    const excerpt = '线程是进程中的执行单元。';
    const note = {
      id: 'n1', title: '并发笔记', body: `<p>导言。</p><p>${excerpt}</p>`,
      bodyFormat: 'html', status: 'active', source: 'manual', termId: null,
      notebookId: null, updatedAt: '2026-11-25T00:00:00Z',
    };
    const conversations = {
      items: [{ id: 'c0', title: '另一个对话', messageCount: 0 },
        { id: 'c1', title: '学习：并发笔记', messageCount: 1 }], total: 2,
    };
    const noteSource = { noteId: 'n1', title: note.title, excerpt };
    const session = { sessionId: 's1', targetTermId: 't1', status: 'active',
      currentTermId: 't1', currentTermStatus: 'judging', pendingRecitationId: 'r1' };
    const handlers: Handler[] = [
      ['GET', '/api/conversations', conversations],
      ['POST', '/api/conversations', { id: 'c1', title: '学习：并发笔记' }],
      ['GET', '/api/conversations/c0/messages', { items: [] }],
      ['GET', '/api/notebooks', { items: [], unfiledCount: 1 }],
      ['GET', '/api/notes', { items: [note] }],
      ['GET', '/api/conversations/c1/messages', { items: [] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null, noteSource }],
    ];
    const first = mockFetch(handlers);
    const view = render(<App initialSession />);
    fireEvent.click(screen.getByRole('button', { name: '笔记' }));
    fireEvent.click(await screen.findByText(note.title));
    const paragraph = await screen.findByText(excerpt);
    const range = document.createRange();
    range.selectNodeContents(paragraph);
    const selection = window.getSelection();
    selection?.removeAllRanges();
    selection?.addRange(range);
    fireEvent(document, new Event('selectionchange'));
    const studySelection = screen.getByRole('button', { name: '学习选中内容' });
    expect(studySelection).toBeEnabled();
    fireEvent.click(studySelection);
    expect(await screen.findByRole('button', { name: '原笔记 · 并发笔记' })).toBeInTheDocument();
    expect(first.mock.calls.some(([, init]) =>
      init?.body === JSON.stringify({ noteId: 'n1', excerpt }))).toBe(true);
    view.unmount();

    const second = mockFetch([
      ...handlers.filter(([, path]) => !path.includes('/c1') && path !== '/api/notes'),
      ['GET', '/api/notes', { items: [] }],
      ['GET', '/api/conversations/c1', { currentSessionId: 's1', noteSource }],
      ['GET', '/api/conversations/c1/messages', { items: [{
        id: 'm1', role: 'agent', content: '线程与进程共享一部分资源。',
        meta: JSON.stringify({ references: [{ noteId: 'n1', title: note.title }], lessonTermId: 't1',
          replyReadyMs: 2550, approach: '用进程资源解释线程之间能共享什么。',
          usage: [{ role: 'node', elapsed_ms: 2450, tokens_in: 300, tokens_out: 70 }],
          diagram: { knowledgeMap: '进程 → 线程', mechanismSteps: [{ id: 'step-1', text: '线程共享进程资源。' }],
            commentary: '线程与进程共享一部分资源。' } }),
      }] }],
      ['GET', '/api/sessions/s1', session],
      ['GET', '/api/terms/t1', { id: 't1', names: [{ display: '线程', kind: 'canonical' }] }],
      ['POST', '/api/conversations/respond/stream', () => dialogueStream({ action: 'workflow', studyAction: 'confirm' })],
      ['POST', '/api/terms/t1/confirm', { status: 'confirmed' }],
      ['POST', '/api/sessions/s1/next', { completed: true }],
      ['GET', '/api/notes/n1', note],
    ]);
    render(<App initialSession />);
    const confirm = await screen.findByRole('button', { name: /判定已通过/ });
    fireEvent.click(screen.getByText('已完成处理 · 2.6 秒'));
    expect(screen.getByText('用进程资源解释线程之间能共享什么。')).toBeVisible();
    expect(screen.getByText('理解问题与生成回答').nextElementSibling).toHaveTextContent('2.5 秒');
    expect(screen.queryByText('完整正文到达')).toBeNull();
    expect(screen.getByRole('region', { name: '机制图' })).toHaveTextContent('线程共享进程资源。');
    expect(confirm).toBeEnabled();
    fireEvent.click(confirm);
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText(/已确认掌握/)).toBeInTheDocument();
    expect(second.mock.calls.some(([, init]) =>
      init?.body === JSON.stringify({ recitationId: 'r1' }))).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: note.title }));
    expect(await screen.findByText(excerpt)).toBeInTheDocument();
  });

  it('刷新后可取消尚未处理的路径卡', async () => {
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', { items: [{ id: 'c1', title: '并发', messageCount: 1 }] }],
      ['GET', '/api/conversations/c1', { currentSessionId: null }],
      ['GET', '/api/conversations/c1/messages', { items: [{
        id: 'm1', role: 'plan', content: '路径：线程',
        meta: JSON.stringify({ goal: '线程', state: 'pending', restorable: true, plan: {
          goal: '线程', nodes: [{ name: '线程', status: 'unknown' }], edges: [], order: ['线程'],
        } }),
      }] }],
      ['PATCH', '/api/conversations/c1/messages/m1/plan-state', null],
    ]);
    render(<App initialSession />);
    fireEvent.click(await screen.findByRole('button', { name: '先等等' }));
    expect(await screen.findByText('未采用。')).toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([url, init]) =>
      String(url).endsWith('/m1/plan-state') && init?.method === 'PATCH')).toBe(true);
  });

  it('学习途中可以追问：答疑不改变进度', async () => {
    let draftAttempts = 0;
    const responses = [
      { action: 'reply', answer: '实体是文本里能指代某样东西的片段。', meta: '已记录节点纠正 v1' },
      { action: 'workflow', studyAction: 'recite' },
      { action: 'reply', answer: '我还不确定你这轮想问什么。' },
      { action: 'workflow', studyAction: 'note_current' },
      { action: 'workflow', studyAction: 'note_current' },
    ];
    const session = {
      sessionId: 's1', targetTermId: 't1', status: 'active',
      currentTermId: 't1', currentTermStatus: 'explained',
    };
    const fetchMock = mockFetch([
      ['GET', '/api/conversations', {
        items: [{ id: 'c1', title: '实体识别', updatedAt: '', messageCount: 2 }], total: 1,
      }],
      ['GET', '/api/conversations/c1', {
        id: 'c1', title: '实体识别', currentSessionId: 's1', lastRecitationId: null,
      }],
      ['GET', '/api/conversations/c1/messages', { items: [], total: 0 }],
      ['GET', '/api/sessions/s1', session],
      ['GET', '/api/terms/t1', {
        id: 't1', status: 'explained', definition: null,
        names: [{ display: '实体识别', kind: 'canonical' }],
      }],
      ['POST', '/api/conversations/respond/stream', () => dialogueStream({ ...responses.shift(), usage: [{
        role: 'node', tokens_in: 100, tokens_out: 10,
        context: { budget: 320000, system_tokens: 40, context_tokens: 30, history_tokens: 30 },
      }] })],
      ['POST', '/api/conversations/c1/messages', { id: 'saved-correction' }],
      ['POST', '/api/terms/t1/self-confirm', { status: 'confirmed' }],
      ['POST', '/api/terms/t1/restatement', { status: 'explained', missingElements: ['边界'] }],
      ['POST', '/api/sessions/s1/next', { completed: true }],
      ['POST', '/api/terms/t1/note-draft', () => {
        draftAttempts += 1;
        if (draftAttempts === 1) throw new TypeError('connection lost');
        return { noteId: 'n1', title: '实体识别草稿', body: '整理已讲过的内容', concepts: [], relations: [],
          usage: [{ role: 'note', tokens_in: 200, tokens_out: 40 }] };
      }],
    ]);

    render(<App initialSession />);
    // 等学习进度恢复完成（占位提示变成"复述"）
    const box = await screen.findByPlaceholderText(/直接提问、复述/);

    fireEvent.change(box, {
      target: { value: '第1步我懂了，我卡的是第2步的边界' },
    });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));

    expect(
      await screen.findByText('实体是文本里能指代某样东西的片段。'),
    ).toBeInTheDocument();
    expect(screen.getByText(/已记录节点纠正 v1/)).toBeInTheDocument();
    const urls = fetchMock.mock.calls.map((c) => String(c[0]));
    expect(urls.some((u) => u.includes('/ask') || u.includes('/study-intent'))).toBe(false);
    expect(urls.some((u) => u.includes('/restatement'))).toBe(false);
    const askCall = fetchMock.mock.calls.find(([url]) => String(url).endsWith('/respond/stream'));
    expect(JSON.parse(String(askCall?.[1]?.body))).toMatchObject({
      text: '第1步我懂了，我卡的是第2步的边界', sessionId: 's1',
    });
    fireEvent.change(box, { target: { value: '第一步标出候选片段，第二步判断这些片段的类型。' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText(/缺 边界/)).toBeInTheDocument();
    fireEvent.change(box, { target: { value: '嗯……' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText(/我还不确定你这轮/)).toBeInTheDocument();
    expect(fetchMock.mock.calls.filter(([url]) => String(url).includes('/restatement'))).toHaveLength(1);
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/note-draft'))).toBe(false);

    fireEvent.change(box, { target: { value: '可以，记入笔记吧' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText(/暂时没能获取笔记草稿/)).toBeInTheDocument();
    const operationId = sessionStorage.getItem('notes-agent.draft-operation:c1:t1');
    expect(operationId).toBeTruthy();
    fireEvent.change(box, { target: { value: '可以，记入笔记吧' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText('笔记草稿：实体识别草稿')).toBeInTheDocument();
    expect(screen.getByLabelText('查看最近模型用量')).toHaveTextContent('350 tok');
    expect(screen.getByText('笔记草稿生成')).toBeInTheDocument();
    const draftCalls = fetchMock.mock.calls.filter(([url]) => String(url).includes('/note-draft'));
    const noteIntents = fetchMock.mock.calls.filter(([url, init]) => String(url).endsWith('/respond/stream')
      && JSON.parse(String(init?.body)).text === '可以，记入笔记吧');
    expect(noteIntents).toHaveLength(2);
    expect(JSON.parse(String(noteIntents[0][1]?.body)).sessionId).toBe('s1');
    expect(draftCalls.map(([, init]) => new Headers(init?.headers).get('Idempotency-Key')))
      .toEqual([operationId, operationId]);
    expect(sessionStorage.getItem('notes-agent.draft-operation:c1:t1')).toBeNull();
    const selfConfirmButton = await screen.findByRole('button', { name: /我确实懂了/ });
    await waitFor(() => expect(selfConfirmButton).toBeEnabled());
    fireEvent.click(selfConfirmButton);
    expect(await screen.findByText(/学习完成。想深入了解/)).toBeInTheDocument();
    expect(fetchMock.mock.calls.filter(([url]) => String(url).includes('/note-draft'))).toHaveLength(2);
  });
});
