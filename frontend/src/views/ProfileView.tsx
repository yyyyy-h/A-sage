import RecentSituation from './RecentSituation';
import ChoiceMenu from '../components/ChoiceMenu';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import {
  ArrowDownRight, ArrowUpRight, BookOpen, CircleCheck, Clock3, Inbox, List, LogOut,
  MessageSquare, Plus, RefreshCw, Settings2, UserRound, X,
} from 'lucide-react';
import {
  reviewProfile, enableProfileReview, dismissProfilePair, reclassifyProfile, profileHistory, type ProfileHistory, getUserMemory, keepPreviousMemory, listNotebooks, listNotes, removeUserMemory, saveUserMemory, setAutomaticMemoryNotebook, setPersonalNotebook,
  type MemoryEntry, type MemoryInput, type MemoryKind, type Notebook, type NoteItem, type UserMemorySettings,
} from '../api/client';
import './profile.css';
import ProfileGalaxy from './ProfileGalaxy';

function DimensionReview({ count, refresh }: { count: number; refresh: () => void }) {
  const [running, setRunning] = useState(false);
  const [notice, setNotice] = useState('');
  const stop = useRef(false);
  useEffect(() => () => { stop.current = true; }, []);

  async function start() {
    if (running) return;
    setRunning(true);
    stop.current = false;
    let processed = 0;
    let classified = 0;
    setNotice(`正在整理 0 / ${count} 条`);
    try {
      while (processed < count && !stop.current) {
        const batch = await reclassifyProfile();
        if (!batch.processed) break;
        processed += batch.processed;
        classified += batch.classified;
        setNotice(`正在整理 ${processed} / ${count} 条`);
      }
      setNotice(`本次归类 ${classified} 条，依据不足暂留空 ${processed - classified} 条。`);
    } catch (error) {
      setNotice(error instanceof Error ? error.message : '整理中断，已保存的批次会保留。');
    } finally {
      refresh();
      setRunning(false);
    }
  }

  if (!count && !notice) return null;
  return <section className="profile-history">
    <strong>七维画像归类</strong>
    <p>将 {count} 条尚未按语义分类的长期记忆正文和主题交给当前模型，会消耗模型额度。只更新维度标签，关闭窗口后当前批次完成即停。</p>
    {notice && <div role="status">{notice}</div>}
    {count > 0 && <button type="button" className="ghost" disabled={running} onClick={() => void start()}>
      {running ? '正在归类…' : '整理旧画像'}
    </button>}
  </section>;
}

function HistoryReview({ refresh }: { refresh: () => void }) {
  const [status, setStatus] = useState<ProfileHistory>();
  const [issue, setIssue] = useState('');
  const [request, setRequest] = useState({ start: false });
  const [busy, setBusy] = useState(true);
  const running = useRef(false);
  const done = useRef(refresh);
  done.current = refresh;

  useEffect(() => {
    let live = true;
    let timer: ReturnType<typeof setTimeout>;
    async function load(start: boolean) {
      try {
        const next = await profileHistory(start);
        if (!live) return;
        setIssue('');
        setStatus(next);
        if (next.pending) timer = setTimeout(() => void load(false), 5000);
        else if (running.current || start) done.current();
        running.current = next.pending > 0;
      } catch (error) {
        if (live) setIssue(error instanceof Error ? error.message : '暂时无法读取回溯进度');
      } finally {
        if (live) setBusy(false);
      }
    }
    void load(request.start);
    return () => { live = false; clearTimeout(timer); };
  }, [request]);

  return <section className="profile-history">
    <strong>历史对话回溯</strong>
    <p>用当前模型分析今天以前尚未整理的普通对话和幕僚长消息，提取长期规律。会消耗模型额度，关闭窗口后仍会继续。</p>
    <div role="status">
      {issue || (status ? <>
        {status.pending > 0 ? <progress value={status.processed} max={status.processed + status.pending} /> : null}
        {status.processed + status.pending > 0 && <p>累计处理 {status.processed} / {status.processed + status.pending} 条，{status.saved} 条产生记忆或线索{status.failed ? `，${status.failed} 条失败` : ''}</p>}
        {status.pending ? '后台整理中' : status.available ? `${status.available} 条消息可回溯` : status.failed ? '可重试失败的消息' : '暂无待回溯的消息'}
      </> : '正在检查历史消息…')}
    </div>
    {(issue || (status && (status.available > 0 || status.failed > 0) && !status.pending)) ? <button type="button" className="ghost" disabled={busy}
      onClick={() => { setBusy(true); setRequest({ start: !issue }); }}>
      {issue ? '重新检查' : status?.failed ? '继续回溯并重试' : '开始回溯'}
    </button> : null}
  </section>;
}

const kinds: Record<MemoryKind, string> = {
  preference: '偏好', constraint: '现实约束', interest: '兴趣爱好', tendency: '性格与行为倾向', recent: '近期状态',
};

const groups = [
  { id: 'long-term', title: '长期画像', icon: UserRound, description: '偏好、兴趣与行为倾向，标明确认方式', empty: '还没有已确认的长期画像。' },
  { id: 'recent', title: '近期状态', icon: Clock3, description: '有日期的近况、进展与约束', empty: '还没有近期状态。' },
  { id: 'preliminary', title: '初步判断', icon: MessageSquare, description: '来自对话的线索，可随时纠正', empty: '还没有初步判断。' },
  { id: 'candidates', title: '待确认', icon: Inbox, description: 'Agent 整理的记忆，等你确认', empty: '没有待确认的记忆。' },
] as const;
type Filter = 'all' | typeof groups[number]['id'];

function blankMemory(): MemoryInput {
  const date = new Date();
  const observedOn = [date.getFullYear(), date.getMonth() + 1, date.getDate()]
    .map((part) => String(part).padStart(2, '0')).join('-');
  return { kind: 'interest', content: '', observedOn, sourceNoteId: null };
}

function ProfileDialog({ title, busy, onDismiss, children }: {
  title: string;
  busy: boolean;
  onDismiss: () => void;
  children: ReactNode;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const element = dialog.current;
    if (!element || element.open) return;
    if (element.showModal) element.showModal();
    else element.setAttribute('open', '');
    element.querySelector<HTMLElement>('[data-profile-autofocus]')?.focus();
  }, []);
  return (
    <dialog className="profile-dialog" ref={dialog} aria-labelledby="profile-dialog-title"
      onCancel={(event) => { event.preventDefault(); if (!busy) onDismiss(); }}>
      <header className="profile-dialog-header">
        <h2 id="profile-dialog-title">{title}</h2>
        <button type="button" className="ghost profile-icon-action" onClick={onDismiss}
          disabled={busy} aria-label="关闭"><X size={17} /></button>
      </header>
      {children}
    </dialog>
  );
}

export default function ProfileView({ onLogout, onOpenNote, onOpenConversation }: {
  onLogout: () => void;
  onOpenNote: (id: string) => void;
  onOpenConversation: (id: string) => void;
}) {
  const listPanel = useRef<HTMLDivElement>(null);
  const [settings, setSettings] = useState<UserMemorySettings>();
  const [notebooks, setNotebooks] = useState<Notebook[]>([]);
  const [entries, setEntries] = useState<NoteItem[]>([]);
  const [notebook, setNotebook] = useState('');
  const [draft, setDraft] = useState<MemoryInput>();
  const [editing, setEditing] = useState<string>();
  const [filter, setFilter] = useState<Filter>('all');
  const [reviewing, setReviewing] = useState(false);
  const [showSettings, setShowSettings] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    let active = true;
    void Promise.all([getUserMemory(), listNotebooks()]).then(([memory, books]) => {
      if (active) {
        setSettings(memory);
        setNotebooks(books.items);
      }
    }, () => { if (active) setError('暂时无法读取个人画像。'); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [refresh]);

  useEffect(() => {
    if (!notebook) return;
    let active = true;
    void listNotes(notebook === 'unfiled' ? { unfiled: true } : { notebookId: notebook }).then(({ items }) => {
      if (active) setEntries(items.filter((item) => item.status === 'active'));
    }, () => { if (active) setError('暂时无法读取该笔记本。'); });
    return () => { active = false; };
  }, [notebook]);

  function closeEditor() {
    setDraft(undefined);
    setEditing(undefined);
    setNotebook('');
    setEntries([]);
    setError('');
  }

  async function mutate(action: () => Promise<UserMemorySettings>) {
    if (busy || loading) return;
    setBusy(true);
    setError('');
    try {
      setSettings(await action());
      closeEditor();
    } catch {
      setError('保存失败，判断可能已更新。请刷新页面后重试。');
    } finally {
      setBusy(false);
    }
  }

  const memories = settings?.entries ?? [];
  const preliminary = (e: MemoryEntry) => e.state === 'candidate' && !!e.sourceMessageId && (e.kind === 'recent' || !!e.profileTopic);
  const byGroup = {
    preliminary: memories.filter(preliminary).sort((a, b) =>
      Number(!!settings?.changes?.[b.id]) - Number(!!settings?.changes?.[a.id])),
    'long-term': memories.filter((entry) => entry.state === 'confirmed' && entry.kind !== 'recent'),
    recent: memories.filter((entry) => entry.state === 'confirmed' && entry.kind === 'recent'),
    candidates: memories.filter((entry) => entry.state === 'candidate' && !preliminary(entry)),
  };
  const locked = busy || loading || draft !== undefined;
  const visibleGroups = filter === 'all' ? groups.filter(({ id }) => id !== 'candidates' || byGroup[id].length) :
    groups.filter(({ id }) => id === filter);

  function locateMemory(id?: string) {
    setFilter('all');
    requestAnimationFrame(() => {
      const target = id ? document.getElementById(`memory-${id}`) : listPanel.current;
      target?.scrollIntoView?.({ block: id ? 'center' : 'start' });
      if (id) target?.focus({ preventScroll: true });
    });
  }

  async function reflect(enabled?: boolean) {
    setBusy(true);
    setReviewing(enabled === undefined);
    setError('');
    try {
      setSettings(await (enabled === undefined ? reviewProfile() : enableProfileReview(enabled)));
    } catch (e) {
      setError(e instanceof Error ? e.message : '复核未完成，请稍后再试。');
    } finally {
      setReviewing(false);
      setBusy(false);
    }
  }

  const canReview = byGroup['long-term'].length >= 2 || memories.some(m => m.state === 'candidate' && m.kind !== 'recent');
  const sourceNames = { dialogue: '对话', chief: '幕僚长', note: '笔记', event: '日程反馈', task: '任务状态', reflection: '复盘' };

  function renderEntry(entry: MemoryEntry) {
    const { sourceNoteId, conversationId } = entry;
    const previous = memories.find(row => row.id === settings?.changes?.[entry.id]);
    const expectedMessage = previous ? entry.sourceMessageId ?? undefined : undefined;
    const review = previous ? { expectedMessage, previous: previous.id, previousContent: previous.content } : {};
    const crossTopic = previous && previous.profileTopic !== entry.profileTopic;
    const versions = settings?.versions?.[entry.id] ?? [];
    const support = settings?.support?.filter(s => s.memoryId === entry.id) ?? [];
    const episodes = [...new Set(support.map(s => s.episode))];
    const knowledge = entry.knowledge ?? 'legacy';
    const label = {
      user_confirmed: '本人确认', note_observation: '笔记观察', dialogue_observation: '对话记录', observed_pattern: '自主归纳',
      inference: '待验证推断', clue: '待确认线索', legacy: '确认方式未知',
    }[knowledge];
    const showConversationLink = conversationId && !entry.profileTopic;
    const Icon = sourceNoteId ? BookOpen : conversationId ? MessageSquare : entry.kind === 'recent' ? Clock3 : UserRound;
    const source = sourceNoteId ? entry.sourceNoteTitle ?? '来源笔记' : '来源对话';
    return (
      <li className="profile-entry" key={entry.id} id={`memory-${entry.id}`} tabIndex={-1}>
        <span className="profile-entry-icon"><Icon size={16} /></span>
        <div className="profile-entry-body">
          <div className="profile-entry-meta">
            <span>{entry.profileTopic || kinds[entry.kind]}</span>
            <time dateTime={entry.observedOn}>{entry.observedOn}</time>
            <span className="profile-knowledge" data-kind={knowledge}>{label}</span>
            {entry.superseded ? <span>已被后续状态更新</span> :
              entry.expiresOn && <span>有效至 <time dateTime={entry.expiresOn}>{entry.expiresOn}</time></span>}
          </div>
          {previous ? <section className="profile-review" aria-label="核对新旧判断">
            <strong>{crossTopic ? '两个主题里的说法似乎相反，哪条更符合现在的你？' : '这条判断还适用吗？'}</strong>
            <div className="profile-review-pair">
              <div><small>原判断 · {crossTopic && `${previous.profileTopic} · `}{previous.observedOn}</small><p>{previous.content}</p></div>
              <div><small>新线索 · {crossTopic && `${entry.profileTopic} · `}{entry.observedOn}</small><p>{entry.content}</p></div>
            </div>
            <small>{crossTopic && '采用新判断后，原判断会移入历史版本。'}如果只是场景不同，可以在「修改后确认」里写明各自适用的条件。</small>
          </section> : <p>{entry.content}</p>}
          {episodes.length > 0 && <details className="profile-versions">
            <summary>{episodes.length} 次独立经历 · {support[0].approved ? '自主归纳依据' : '仍待验证'}</summary>
            {episodes.map((episode, i) => <blockquote key={episode}>
              <small>经历 {i + 1}</small>
              {support.filter(s => s.episode === episode).map((s, j) => <div key={j}>
                <time dateTime={s.day}>{s.day}</time> · {sourceNames[s.source]} · {s.excerpt}
              </div>)}
            </blockquote>)}
          </details>}
          {versions.length > 0 && <details className="profile-versions">
            <summary>查看过去的 {versions.length} 版判断</summary>
            <small>仅供回看，不参与当前回答</small>
            {versions.map(v => <blockquote key={v.id}><time dateTime={v.observedOn}>{v.observedOn}</time> · {v.content}</blockquote>)}
          </details>}
          {entry.evidence && <blockquote>{entry.sourceMessageId && !conversationId && <small>幕僚长对话</small>}{entry.evidence}</blockquote>}
          {!!entry.profileSources?.length && <details>
            <summary>查看 {entry.profileSources.length} 条对话依据</summary>
            {entry.profileSources.map(({ messageId, conversationId: sourceId, createdAt, quote, precedingReply }) =>
              <blockquote key={messageId}>
                {precedingReply && <small>上一条回复：{precedingReply}</small>}
                <div>用户：{quote}</div>
                {sourceId ? <button type="button" className="ghost profile-source-link" onClick={() => onOpenConversation(sourceId)}>
                  <time dateTime={createdAt}>{new Date(createdAt).toLocaleDateString()}</time><ArrowUpRight size={14} />
                </button> : <small>幕僚长对话 · {new Date(createdAt).toLocaleDateString()}</small>}
              </blockquote>)}
          </details>}
          <div className="profile-entry-actions">
            {previous && expectedMessage && <button type="button" className="ghost" disabled={locked}
              onClick={() => void mutate(() => keepPreviousMemory(entry.id, expectedMessage, previous.id))}>
              沿用原判断</button>}
            {entry.state === 'candidate' && <button type="button" className="primary" disabled={locked}
              onClick={() => void mutate(() => saveUserMemory({
                kind: entry.kind, content: entry.content, observedOn: entry.observedOn, sourceNoteId, ...review,
              }, entry.id))}><CircleCheck size={14} />{previous ? '采用新判断' : '确认记忆'}</button>}
            <button type="button" className="ghost" disabled={locked}
              onClick={() => { setError(''); setEditing(entry.id); setDraft({ ...entry, ...review }); }}>
              {entry.state === 'candidate' ? '修改后确认' : '编辑'}
            </button>
            {!previous && <button type="button" className="ghost" disabled={locked}
              onClick={() => void mutate(() => removeUserMemory(entry.id))}>移除</button>}
          </div>
        </div>
        {(sourceNoteId || showConversationLink) && <div className="profile-entry-sources">
          {sourceNoteId && <button type="button" className="ghost profile-source-link"
            title={source} onClick={() => onOpenNote(sourceNoteId)}><span>{source}</span><ArrowUpRight size={14} /></button>}
          {showConversationLink && <button type="button" className="ghost profile-source-link"
            onClick={() => onOpenConversation(conversationId)}><span>来源对话</span><ArrowUpRight size={14} /></button>}
        </div>}
      </li>
    );
  }

  return (
    <main className="user-profile" aria-labelledby="user-memory-title">
      <header className="profile-topbar">
        <h1 id="user-memory-title"><UserRound size={17} />个人画像</h1>
        <div className="profile-toolbar">
          <button type="button" className="ghost profile-icon-action" disabled={locked} aria-label="刷新" title="刷新"
            onClick={() => { setError(''); setLoading(true); setRefresh((version) => version + 1); }}>
            <RefreshCw size={16} className={loading ? 'profile-refreshing' : undefined} /><span>刷新</span>
          </button>
          <button type="button" className="ghost profile-icon-action" disabled={!settings || locked} aria-label="记忆设置" title="记忆设置"
            onClick={() => { setError(''); setShowSettings(true); }}><Settings2 size={16} /><span>记忆设置</span></button>
          <button type="button" className="primary profile-add" disabled={!settings || locked}
            onClick={() => { setError(''); setDraft(blankMemory()); }}><Plus size={16} />手动补充</button>
          <button type="button" className="ghost profile-icon-action profile-logout" aria-label="退出登录" title="退出登录"
            onClick={onLogout}><LogOut size={16} /></button>
        </div>
      </header>

      {settings?.profileIndex?.dimensions.length === 7 && (
        <ProfileGalaxy index={settings.profileIndex} entries={settings.entries} onLocate={locateMemory} />
      )}
      <div className="profile-content">
        {error && !draft && !showSettings && <p className="profile-feedback" role="alert">{error}</p>}
        {!settings && !error && <p className="profile-feedback" role="status">正在读取个人画像…</p>}
        {settings && (
          <>
            <div className="profile-overview" aria-label="画像概览">
              {groups.map(({ id, title, icon: Icon, description }) => (
                <button type="button" key={id} className="profile-stat" data-tilt aria-pressed={filter === id}
                  aria-label={`${title}，${byGroup[id].length} 条`}
                  onClick={() => { setFilter(id); listPanel.current?.scrollIntoView?.({ block: 'nearest' }); }}>
                  <span className="profile-stat-top"><span className="profile-stat-icon"><Icon size={20} /></span><ArrowDownRight size={17} /></span>
                  <span className="profile-stat-title">{title}</span>
                  <span className="profile-stat-count">{byGroup[id].length}<small>条</small></span>
                  <span className="profile-stat-description">{description}</span>
                </button>
              ))}
            </div>

            {settings.comparisons?.map(pair => {
              const earlier = memories.find(e => e.id === pair.earlier);
              const later = memories.find(e => e.id === pair.later);
              if (!earlier || !later) return null;
              return <section className="profile-comparison" key={pair.id}>
                <strong>{pair.kind === 'change' ? '这个判断还适用吗？' : '这两种做法分别适用于什么情况？'}</strong>
                { [earlier, later].map(entry => <button key={entry.id} type="button" onClick={() => locateMemory(entry.id)}>
                  <time>{entry.observedOn}</time><span>{entry.content}</span><ArrowUpRight size={14} />
                </button>) }
                <button className="ghost" type="button" disabled={locked}
                  onClick={() => void mutate(() => dismissProfilePair(pair.id))}>保留两条，不再提示</button>
              </section>;
            })}
            <RecentSituation revision={settings} />
            <div className="profile-workbench" ref={listPanel}>
              <nav className="profile-filters" aria-label="画像分类">
                <button type="button" aria-pressed={filter === 'all'} onClick={() => setFilter('all')}>
                  <List size={16} /><span>全部记忆</span><small>{memories.length}</small>
                </button>
                {groups.map(({ id, title, icon: Icon }) => (
                  <button type="button" key={id} aria-pressed={filter === id} onClick={() => setFilter(id)}>
                    <Icon size={16} /><span>{title}</span><small>{byGroup[id].length}</small>
                  </button>
                ))}
              </nav>
              <div className="profile-list" aria-busy={loading}>
                {visibleGroups.map(({ id, title, empty }) => (
                  <section className="profile-list-section" key={id} aria-labelledby={`profile-${id}`}>
                    <h2 id={`profile-${id}`}>{title}</h2>
                    {byGroup[id].length > 0 ? <ul>{byGroup[id].map(renderEntry)}</ul> :
                      <p className="profile-empty">{empty}</p>}
                  </section>
                ))}
              </div>
            </div>

            <button type="button" className="profile-settings-row" disabled={locked}
              onClick={() => { setError(''); setShowSettings(true); }}>
              <span className="profile-stat-icon"><BookOpen size={20} /></span>
              <span><strong>笔记授权与自动更新</strong>
                <small>{settings.notebookIds.length} 个笔记本可作上下文 · {settings.automaticNotebookIds?.length ?? 0} 个开启自动更新</small>
              </span>
              <ArrowUpRight size={18} />
            </button>

            {draft && (
              <ProfileDialog title={editing ? '编辑记忆' : '手动补充记忆'} busy={busy} onDismiss={closeEditor}>
                <form className="profile-form" onSubmit={(event) => {
                  event.preventDefault();
                  if (draft.content.trim()) void mutate(() => saveUserMemory(draft, editing));
                }}>
                  {error && <p className="profile-feedback" role="alert">{error}</p>}
                  <label className="profile-form-wide">内容
                    <textarea data-profile-autofocus required rows={4} maxLength={500} value={draft.content}
                      onChange={(event) => setDraft({ ...draft, content: event.target.value })} />
                  </label>
                  <div className="profile-choice">类型
                    <ChoiceMenu label="类型" value={draft.kind}
                      options={Object.entries(kinds).map(([value, label]) => ({ value: value as MemoryKind, label }))}
                      onChange={(kind) => setDraft({ ...draft, kind })} />
                  </div>
                  <label>记录日期
                    <input type="date" required value={draft.observedOn}
                      onChange={(event) => setDraft({ ...draft, observedOn: event.target.value })} />
                  </label>
                  <div className="profile-choice">来源笔记本
                    <ChoiceMenu label="来源笔记本" value={notebook} onChange={(value) => {
                      setEntries([]);
                      setNotebook(value);
                      setDraft({ ...draft, sourceNoteId: null });
                    }} options={[{ value: '', label: '可选' }, { value: 'unfiled', label: '未分类' },
                      ...notebooks.map((book) => ({ value: book.id, label: book.name }))]} />
                  </div>
                  {notebook && <div className="profile-choice">来源笔记
                    <ChoiceMenu label="来源笔记" value={draft.sourceNoteId ?? ''}
                      onChange={(value) => setDraft({ ...draft, sourceNoteId: value || null })}
                      options={[{ value: '', label: '可选' }, ...entries
                        .filter((note) => note.personalContext ?? settings.notebookIds.includes(notebook))
                        .map((note) => ({ value: note.id, label: note.title }))]} />
                  </div>}
                  {draft.sourceNoteId && !notebook && (
                    <button type="button" className="ghost profile-unlink" onClick={() =>
                      setDraft({ ...draft, sourceNoteId: null })}>取消关联来源</button>
                  )}
                  <div className="profile-form-actions profile-form-wide">
                    <button type="button" className="ghost" disabled={busy} onClick={closeEditor}>取消</button>
                    <button type="submit" className="primary" disabled={busy || !draft.content.trim()}>保存记忆</button>
                  </div>
                </form>
              </ProfileDialog>
            )}

            {showSettings && (
              <ProfileDialog title="记忆设置" busy={busy} onDismiss={() => { setError(''); setShowSettings(false); }}>
                {error && <p className="profile-feedback" role="alert">{error}</p>}
                <section className="profile-history">
                  <strong>画像复核</strong>
                  <p>对照近期长期记忆，检查变化与例外。复核候选时会将相关对话、获准笔记、任务状态、日程反馈和复盘发送给模型。通过独立复核的规律会用于后续对话，每次最多调用两次模型。</p>
                  <label><input type="checkbox" disabled={locked} checked={settings?.reflection?.enabled ?? false}
                    onChange={e => void reflect(e.target.checked)} /> 每天检查一次，仅在资料变化时调用模型</label>
                  <div><button type="button" disabled={locked || !canReview} className="ghost"
                    onClick={() => void reflect()}>{reviewing ? '正在对照…' : '立即复核'}</button></div>
                  <p role="status">{settings?.reflection?.failed ? '上次复核未完成，可重试。'
                    : settings?.reflection?.checkedAt ? `上次检查 ${new Date(settings.reflection.checkedAt).toLocaleString()} · ${settings.comparisons?.length ?? 0} 组待核对`
                    : !canReview ? '需要一条长期候选或两条已确认的长期记忆。' : ''}</p>
                </section>
                <DimensionReview count={settings?.pendingDimensions ?? 0} refresh={() => setRefresh(n => n + 1)} />
                <HistoryReview refresh={() => setRefresh(n => n + 1)} />
                <p className="profile-settings-intro">选择 Agent 可以回看的笔记本，或让它在获准的笔记下次保存后更新记忆。</p>
                {notebooks.length === 0 ? <p className="profile-empty">还没有笔记本。</p> : (
                  <table className="profile-settings-table">
                    <thead><tr><th scope="col">笔记本</th><th scope="col">可作上下文</th><th scope="col">自动更新</th></tr></thead>
                    <tbody>{notebooks.map((book) => (
                      <tr key={book.id}>
                        <th scope="row">{book.name}</th>
                        <td><input type="checkbox" aria-label={`${book.name}可作上下文`}
                          checked={settings.notebookIds.includes(book.id)} disabled={locked}
                          onChange={(event) => {
                            const enabled = event.target.checked;
                            void mutate(() => setPersonalNotebook(book.id, enabled));
                          }} /></td>
                        <td><input type="checkbox" aria-label={`${book.name}自动更新`}
                          checked={settings.automaticNotebookIds?.includes(book.id) ?? false} disabled={locked}
                          onChange={(event) => {
                            const enabled = event.target.checked;
                            void mutate(() => setAutomaticMemoryNotebook(book.id, enabled));
                          }} /></td>
                      </tr>
                    ))}</tbody>
                  </table>
                )}
              </ProfileDialog>
            )}
          </>
        )}
      </div>
    </main>
  );
}
