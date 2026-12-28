import ChoiceMenu from '../components/ChoiceMenu';
import { useEffect, useLayoutEffect, useRef, useState, type FormEvent } from 'react';
import { ArrowLeft, BookOpen, FileText, Folder, FolderOpen, Plus, Search, Settings2, SquarePen } from 'lucide-react';
import {
  createNote,
  createNotebook,
  deleteNote,
  deleteNotebook,
  getNote,
  listNotebooks,
  listNotes,
  moveNote,
  renameNotebook,
  searchNotes,
  setPersonalNote,
  setAutomaticMemoryNote,
  updateNote,
  uploadNoteImage,
  type Notebook,
  type NoteItem,
  type NoteSearchHit,
} from '../api/client';
import RichEditor from '../components/RichEditor';
import { toEditorHtml } from '../lib/markdownToHtml';
import NoteMindMap from '../components/NoteMindMap';

const noteDateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'long' });
const noteTimeFormat = new Intl.DateTimeFormat('zh-CN', { timeStyle: 'short', hourCycle: 'h23' });

function NoteTimestamp({ value }: { value: string }) {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return null;
  return (
    <time className="note-timestamp" dateTime={date.toISOString()}>
      <span>{noteDateFormat.format(date)}</span>
      <span>{noteTimeFormat.format(date)}</span>
    </time>
  );
}

/** 当前选中的"柜子"：全部 / 未分类 / 某个笔记本。 */
type Filter = { kind: 'all' } | { kind: 'unfiled' } | { kind: 'agent' } | { kind: 'notebook'; id: string };

/** 把富文本正文压成一行摘要（列表里显示）。 */
function snippet(body: string, limit = 80): string {
  const text = body
    .replace(/<[^>]*>/g, ' ')
    .replace(/[#*`>|-]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  return text.length <= limit ? text : `${text.slice(0, limit)}…`;
}

/**
 * 笔记库：三栏（笔记本 / 笔记列表 / 正文或编辑器）。
 *
 * 布局参照 NoteFlow：左边选柜子，中间是带摘要的列表，右边是正文。
 * 这样"找笔记"和"读笔记"在同一屏完成，不用来回展开折叠。
 */
export default function NotesView({ selectedId, onSelectNote, onDiscussExcerpt, onOpenGraph, onLogout }: {
  selectedId: string | null;
  onSelectNote: (noteId: string | null, replace?: boolean, expectedId?: string | null) => void;
  onOpenGraph?: () => void;
  onDiscussExcerpt: (noteId: string, excerpt: string) => Promise<void>;
  onLogout?: () => void;
}) {
  const [notebooks, setNotebooks] = useState<Notebook[]>([]);
  const [notebookName, setNotebookName] = useState<string | null>(null);
  const [notebookError, setNotebookError] = useState<string | null>(null);
  const [creatingNotebook, setCreatingNotebook] = useState(false);
  const addNotebookButton = useRef<HTMLButtonElement>(null);
  const [unfiledCount, setUnfiledCount] = useState(0);
  const [agentCount, setAgentCount] = useState(0);
  const [reloadVersion, setReloadVersion] = useState(0);
  const [deleteTarget, setDeleteTarget] = useState<NoteItem | null>(null);
  const [deleting, setDeleting] = useState(false);
  const deletedNotes = useRef(new Set<string>());
  const listPane = useRef<HTMLElement>(null);
  const [notes, setNotes] = useState<NoteItem[]>([]);
  const [filter, setFilter] = useState<Filter>({ kind: 'all' });
  const [listStatus, setListStatus] = useState<{ filter: Filter; error?: string }>();
  const filterKey = filter.kind === 'notebook' ? `notebook:${filter.id}` : filter.kind;
  const loadingList = listStatus?.filter !== filter;
  const listError = loadingList ? undefined : listStatus?.error;
  const [openedNote, setOpenedNote] = useState<NoteItem | null>(null);
  const [excerpt, setExcerpt] = useState<{ noteId: string; text: string } | null>(null);
  const [openingChat, setOpeningChat] = useState(false);
  const readingPane = useRef<HTMLDivElement>(null);
  const libraryHeader = useRef<HTMLElement>(null);
  const [error, setError] = useState<string | null>(null);

  const [query, setQuery] = useState('');
  const [results, setResults] = useState<NoteSearchHit[]>([]);
  const [searching, setSearching] = useState(false);

  const [editing, setEditing] = useState<{
    id: string | null;
    title: string;
    body: string;
    bodyFormat: 'markdown' | 'html';
    notebookId: string | null;
    timestamp: string;
    mindMap?: NoteItem['mindMap'];
  } | null>(null);
  const [fullscreen, setFullscreen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [pendingUploads, setPendingUploads] = useState(0);
  const [savingPersonalAccess, setSavingPersonalAccess] = useState(false);

  async function changePersonalAccess(id: string, value: string) {
    const enabled = value === 'inherit' ? null : value === 'allow';
    setSavingPersonalAccess(true);
    try {
      await setPersonalNote(id, enabled);
      setNotes((current) => current.map((note) => note.id === id ? { ...note, personalContext: enabled } : note));
      setOpenedNote((note) => note?.id === id ? { ...note, personalContext: enabled } : note);
    } catch {
      setError('暂时无法保存笔记的 Agent 上下文授权。');
    } finally {
      setSavingPersonalAccess(false);
    }
  }

  async function changeAutomaticMemory(id: string, enabled: boolean) {
    setSavingPersonalAccess(true);
    try {
      await setAutomaticMemoryNote(id, enabled);
      const patch = { autoMemoryPaused: !enabled };
      setNotes((current) => current.map((note) => note.id === id ? { ...note, ...patch } : note));
      setOpenedNote((note) => note?.id === id ? { ...note, ...patch } : note);
    } catch {
      setError('暂时无法更改该笔记的自动记忆设置。');
    } finally {
      setSavingPersonalAccess(false);
    }
  }
  const uploading = pendingUploads > 0;
  const showContent = selectedId !== null || editing !== null;
  const fullscreenEditing = editing !== null && fullscreen;

  function closeEditor() {
    setFullscreen(false);
    setEditing(null);
  }

  useEffect(() => {
    setEditing(null);
    setFullscreen(false);
    setDeleteTarget(null);
    setError(null);
  }, [selectedId]);

  useEffect(() => {
    if (window.matchMedia?.('(max-width: 950px)').matches) {
      libraryHeader.current?.scrollIntoView({ block: 'start' });
    }
  }, [showContent]);

  useLayoutEffect(() => {
    if (listPane.current) listPane.current.scrollTop = 0;
  }, [filterKey]);

  useEffect(() => {
    let active = true;
    const listFilter = filter.kind === 'notebook' ? { notebookId: filter.id }
      : filter.kind === 'unfiled' ? { unfiled: true }
      : filter.kind === 'agent' ? { agentGenerated: true }
      : undefined;

    void Promise.all([listNotebooks(), listNotes(listFilter)]).then(([nb, list]) => {
      if (!active) return;
      setNotebooks(nb.items);
      setUnfiledCount(nb.unfiledCount);
      setAgentCount(nb.agentCount ?? 0);
      setNotes(list.items.filter((note) => !deletedNotes.current.has(note.id)));
      setListStatus({ filter });
    }).catch((cause: unknown) => {
      if (!active) return;
      setListStatus({ filter, error: cause instanceof Error ? cause.message : String(cause) });
    });
    return () => { active = false; };
  }, [filter, reloadVersion]);

  function selectFilter(next: Filter) {
    setFilter((current) => {
      if (current.kind === 'notebook' && next.kind === 'notebook') return current.id === next.id ? current : next;
      return current.kind === next.kind ? current : next;
    });
  }

  // 语义搜索（和 RAG 用同一套向量）
  useEffect(() => {
    if (query.trim() === '') {
      setResults([]);
      setSearching(false);
      return;
    }
    let active = true;
    setSearching(true);
    setResults([]);
    const timer = window.setTimeout(() => {
      void (async () => {
        try {
          const result = await searchNotes(query.trim(), 8, filter.kind === 'agent');
          if (active) setResults(result.items.filter((note) => !deletedNotes.current.has(note.id)));
        } catch (cause) {
          if (active) setError(cause instanceof Error ? cause.message : String(cause));
        } finally {
          if (active) setSearching(false);
        }
      })();
    }, 300);
    return () => {
      active = false;
      window.clearTimeout(timer);
    };
  }, [query, filter.kind]);

  const selected = notes.find((n) => n.id === selectedId)
    ?? (openedNote !== null && openedNote.id === selectedId ? openedNote : null);

  useEffect(() => {
    if (selectedId === null || selected !== null) {
      return;
    }
    let active = true;
    void getNote(selectedId).then((note) => {
      if (active) setOpenedNote(note);
    }).catch((cause: unknown) => {
      if (active) setError(cause instanceof Error ? cause.message : String(cause));
    });
    return () => { active = false; };
  }, [selectedId, selected]);

  useEffect(() => {
    function readSelection() {
      const selection = window.getSelection();
      const pane = readingPane.current;
      if (pane === null || selection === null || selection.rangeCount === 0 || selectedId === null) {
        setExcerpt(null);
        return;
      }
      const range = selection.getRangeAt(0);
      setExcerpt(pane.contains(range.startContainer) && pane.contains(range.endContainer)
        ? { noteId: selectedId, text: selection.toString().trim() }
        : null);
    }
    document.addEventListener('selectionchange', readSelection);
    return () => document.removeEventListener('selectionchange', readSelection);
  }, [selectedId]);

  const selectedText = excerpt !== null && excerpt.noteId === selected?.id ? excerpt.text : '';

  async function discussSelection() {
    if (selected === null || selectedText === '' || openingChat) return;
    if (selectedText.length > 4000) {
      setError('请选取不超过 4,000 字符的笔记段落。');
      return;
    }
    setOpeningChat(true);
    setError(null);
    try {
      await onDiscussExcerpt(selected.id, selectedText);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setOpeningChat(false);
    }
  }
  const total = notebooks.reduce((sum, n) => sum + n.noteCount, 0) + unfiledCount + agentCount;

  async function removeSelectedNote() {
    if (deleteTarget === null || deleting) return;
    const { id } = deleteTarget;
    setDeleting(true);
    setError(null);
    try {
      await deleteNote(id);
      deletedNotes.current.add(id);
      setNotes((items) => items.filter((note) => note.id !== id));
      setResults((items) => items.filter((note) => note.id !== id));
      onSelectNote(null, true, id);
      setOpenedNote((current) => current?.id === id ? null : current);
      setDeleteTarget(null);
      setReloadVersion((version) => version + 1);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setDeleting(false);
    }
  }

  function startNew() {
    if (filter.kind === 'agent') setFilter({ kind: 'all' });
    setEditing({
      id: null,
      title: '',
      body: '',
      bodyFormat: 'html',
      notebookId: filter.kind === 'notebook' ? filter.id : null,
      timestamp: new Date().toISOString(),
    });
  }

  function startEdit(note: NoteItem) {
    setFullscreen(true);
    setEditing({
      id: note.id,
      title: note.title,
      body: toEditorHtml(note.body, note.bodyFormat),
      bodyFormat: 'html',
      notebookId: note.notebookId ?? null,
      timestamp: note.createdAt || note.updatedAt,
      mindMap: note.mindMap,
    });
  }

  async function save() {
    if (editing === null) {
      return;
    }
    if (editing.title.trim() === '') {
      setError('标题不能为空');
      return;
    }
    setSaving(true);
    setError(null);
    try {
      const saved =
        editing.id === null
          ? await createNote(
              editing.title.trim(), editing.body, editing.notebookId, editing.bodyFormat)
          : await updateNote(editing.id, editing.title.trim(), editing.body, editing.bodyFormat);
      closeEditor();
      setOpenedNote(saved);
      onSelectNote(saved.id, false, selectedId);
      setReloadVersion((version) => version + 1);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setSaving(false);
    }
  }

  function closeNotebookForm() {
    setNotebookName(null);
    setNotebookError(null);
    requestAnimationFrame(() => addNotebookButton.current?.focus());
  }

  async function newNotebook(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const name = notebookName?.trim();
    if (!name || creatingNotebook) return;

    setCreatingNotebook(true);
    setNotebookError(null);
    try {
      const created = await createNotebook(name);
      setNotebooks((items) => items.some((item) => item.id === created.id) ? items : [...items, created]);
      setQuery('');
      setFilter({ kind: 'notebook', id: created.id });
      closeNotebookForm();
    } catch (cause) {
      setNotebookError(cause instanceof Error ? cause.message : String(cause));
    } finally {
      setCreatingNotebook(false);
    }
  }

  async function rename(id: string, oldName: string) {
    const name = window.prompt('改名', oldName);
    if (name === null || name.trim() === '' || name.trim() === oldName) {
      return;
    }
    try {
      await renameNotebook(id, name.trim());
      setReloadVersion((version) => version + 1);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    }
  }

  async function removeNotebook(id: string, name: string) {
    if (!window.confirm(`删除笔记本「${name}」？里面的笔记会移到「未分类」，不会删除。`)) {
      return;
    }
    try {
      await deleteNotebook(id);
      setOpenedNote((note) => note?.notebookId === id ? { ...note, notebookId: null } : note);
      selectFilter({ kind: 'all' });
      setReloadVersion((version) => version + 1);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    }
  }

  async function moveTo(id: string, notebookId: string | null) {
    try {
      await moveNote(id, notebookId);
      setOpenedNote((note) => note?.id === id ? { ...note, notebookId } : note);
      setReloadVersion((version) => version + 1);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
    }
  }

  const showingSearch = query.trim() !== '';
  const listRows = showingSearch
    ? results.map((hit) => ({ ...hit, body: hit.snippet }))
    : loadingList || listError !== undefined ? [] : notes;

  return (
    <main className={`app wide notes-page library-page collection-workbench${fullscreenEditing ? ' notes-fullscreen' : ''}`}
          onKeyDown={(event) => {
            if (fullscreenEditing && event.key === 'Escape'
                && !event.nativeEvent.isComposing && !event.defaultPrevented) {
              event.preventDefault();
              setFullscreen(false);
            }
          }}>
      <header ref={libraryHeader} className="collection-header library-header">
        <h1>笔记 <span className="library-count">{total} 篇</span></h1>
        <div className="collection-inline">
          {onOpenGraph && <button className="ghost collection-action" onClick={onOpenGraph}>知识图谱</button>}
          <button className="primary collection-action" onClick={startNew}><SquarePen size={15} aria-hidden="true" />写笔记</button>
          {onLogout && <button type="button" className="ghost" onClick={onLogout}>退出登录</button>}
        </div>
      </header>

      {error !== null && (
        <p className="error" role="alert">
          {error}
        </p>
      )}

      <div className={`notes-3col collection-grid${showContent ? ' notes-show-content collection-show-detail' : ''}`}>
        {/* ① 笔记本 */}
        <aside className="notebook-rail collection-nav" aria-label="笔记本导航">
          <button
            className={`notebook-item ${filter.kind === 'all' ? 'active' : ''}`}
            aria-pressed={filter.kind === 'all'}
            onClick={() => selectFilter({ kind: 'all' })}
          >
            <span className="collection-inline"><BookOpen size={15} aria-hidden="true" />全部笔记</span>
            <span className="notebook-count">{total}</span>
          </button>
          <button
            className={`notebook-item ${filter.kind === 'unfiled' ? 'active' : ''}`}
            aria-pressed={filter.kind === 'unfiled'}
            onClick={() => selectFilter({ kind: 'unfiled' })}
          >
            <span className="collection-inline"><FileText size={15} aria-hidden="true" />未分类</span>
            <span className="notebook-count">{unfiledCount}</span>
          </button>

          <div className="notebook-sep">笔记本</div>
          <button type="button" className={`notebook-item notebook-cover ${filter.kind === 'agent' ? 'active' : ''}`}
                  aria-label={`Agent 生成，${agentCount} 篇`}
                  aria-pressed={filter.kind === 'agent'} onClick={() => selectFilter({ kind: 'agent' })}>
            <span className="notebook-name">Agent 生成</span>
            <span className="notebook-count">{agentCount}</span>
          </button>
          {notebooks.map((n) => (
            <div
              key={n.id}
              className={`notebook-item notebook-cover ${
                filter.kind === 'notebook' && filter.id === n.id ? 'active' : ''
              }`}
            >
              <button type="button" className="collection-notebook-name"
                aria-pressed={filter.kind === 'notebook' && filter.id === n.id}
                onClick={() => selectFilter({ kind: 'notebook', id: n.id })}>
                {filter.kind === 'notebook' && filter.id === n.id
                  ? <FolderOpen size={15} aria-hidden="true" />
                  : <Folder size={15} aria-hidden="true" />}
                <span className="notebook-name">{n.name}</span>
                <span className="notebook-count">{n.noteCount}</span>
              </button>
              <button type="button"
                className="notebook-actions"
                aria-label={`重命名 ${n.name}`}
                onClick={(e) => {
                  e.stopPropagation();
                  void rename(n.id, n.name);
                }}
              >
                改名
              </button>
              <button type="button"
                className="notebook-actions danger"
                aria-label={`删除笔记本 ${n.name}`}
                onClick={(e) => {
                  e.stopPropagation();
                  void removeNotebook(n.id, n.name);
                }}
              >
                删
              </button>
            </div>
          ))}
          {notebookName === null ? (
            <button className="notebook-add" ref={addNotebookButton} onClick={() => setNotebookName('')}>
              <Plus size={15} aria-hidden="true" /> 新建笔记本
            </button>
          ) : (
            <form className="notebook-create" onSubmit={(event) => void newNotebook(event)}
                  onKeyDown={(event) => {
                    if (event.key === 'Escape' && !event.nativeEvent.isComposing && !creatingNotebook) {
                      event.preventDefault();
                      closeNotebookForm();
                    }
                  }}>
              <label htmlFor="new-notebook-name">笔记本名称</label>
              <input id="new-notebook-name" autoFocus autoComplete="off" maxLength={60}
                     placeholder="例如：阅读笔记" value={notebookName} disabled={creatingNotebook}
                     aria-invalid={notebookError !== null}
                     aria-describedby={notebookError !== null ? 'notebook-create-error' : undefined}
                     onChange={(event) => {
                       setNotebookName(event.target.value);
                       setNotebookError(null);
                     }} />
              {notebookError !== null && (
                <p className="error" id="notebook-create-error" role="alert">{notebookError}</p>
              )}
              <div className="notebook-create-actions">
                <button type="button" className="ghost" onClick={closeNotebookForm} disabled={creatingNotebook}>
                  取消
                </button>
                <button type="submit" className="primary"
                        disabled={creatingNotebook || notebookName.trim() === ''}>
                  {creatingNotebook ? '创建中…' : '创建'}
                </button>
              </div>
            </form>
          )}
        </aside>

        {/* ② 列表 + 搜索 */}
        <section className="note-list-pane collection-list" aria-label="笔记列表" ref={listPane}>
          <h2 key={'heading-' + filterKey} className="collection-list-title">
            {filter.kind === 'notebook' ? notebooks.find((item) => item.id === filter.id)?.name ?? '笔记本'
              : filter.kind === 'agent' ? 'Agent 生成' : filter.kind === 'unfiled' ? '未分类' : '全部笔记'}
          </h2>
          <label className="collection-search">
          <Search size={15} aria-hidden="true" /><input
            className="note-search-input"
            aria-label="搜索笔记"
            placeholder="搜索笔记…"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
          /></label>
          {searching && <p className="muted">搜索中…</p>}
          {query.trim() !== '' && !searching && results.length === 0 && (
            <p className="muted">没有相关笔记</p>
          )}

          {!showingSearch && loadingList && <p className="note-list-loading muted" role="status">正在加载笔记…</p>}
          {!showingSearch && listError !== undefined && (
            <div className="note-list-empty">
              <p className="error" role="alert">{listError}</p>
              <button type="button" className="ghost" onClick={() => {
                setListStatus(undefined);
                setReloadVersion((version) => version + 1);
              }}>重试</button>
            </div>
          )}
          <ul key={'notes-' + filterKey} className="note-rows" data-notebook-arrival={!showingSearch && !loadingList ? '' : undefined}
              aria-busy={showingSearch ? searching : loadingList}>
            {listRows.map((n) => (
              <li key={n.id}>
                <button className={`note-row ${selectedId === n.id ? 'active' : ''}`}
                        aria-current={selectedId === n.id ? 'true' : undefined}
                        onClick={() => {
                          onSelectNote(n.id);
                          closeEditor();
                        }}>
                  <span className="note-row-title">{n.title}</span>
                  <span className="note-row-snippet">{snippet(n.body)}</span>
                  <span className="note-row-meta">
                    {n.updatedAt && <time dateTime={n.updatedAt}>{n.updatedAt.slice(0, 10)}</time>}
                    {n.source === 'agent' || n.source === 'user' ? (
                      <span className={n.source === 'agent' ? 'note-row-source-agent' : undefined}>
                        {n.source === 'agent' ? 'Agent 生成' : '手写'}
                      </span>
                    ) : null}
                  </span>
                </button>
              </li>
            ))}
          </ul>
          {!showingSearch && !loadingList && listError === undefined && notes.length === 0 && (
            <p className="note-list-empty muted">
              {filter.kind === 'all' ? '还没有笔记，点「+ 写笔记」开始。' : '这个笔记本还是空的。'}
            </p>
          )}
        </section>

        {/* ③ 正文 / 编辑器 */}
        <section className="note-content-pane collection-content">
          {editing === null && (
            <button className="ghost notes-back" onClick={() => onSelectNote(null)}>
              <ArrowLeft size={15} aria-hidden="true" /> 返回笔记列表
            </button>
          )}
          {editing !== null ? (
            <>
              <div className="note-heading">
                <input className="note-title-input" aria-label="标题" placeholder="标题"
                       autoFocus value={editing.title}
                       onChange={(event) => {
                         const title = event.currentTarget.value;
                         setEditing((draft) => draft === null ? null : { ...draft, title });
                       }} />
                <NoteTimestamp value={editing.timestamp} />
              </div>
              <RichEditor
                key={editing.id ?? 'new'}
                value={editing.body}
                beforeContent={editing.mindMap && <NoteMindMap map={editing.mindMap} />}
                onChange={(body) => setEditing((draft) => draft === null ? null : { ...draft, body })}
                toolbarActions={(
                  <>
                    {uploading && <span className="muted" role="status">上传中…</span>}
                    <button type="button" className="ghost" title={fullscreenEditing ? '退出全屏（Esc）' : '全屏编辑'}
                            onClick={() => setFullscreen((active) => !active)}>
                      {fullscreenEditing ? '退出全屏' : '全屏'}
                    </button>
                    <button className="ghost" onClick={closeEditor} disabled={saving || uploading}>
                      取消
                    </button>
                    <button className="primary" onClick={() => void save()} disabled={saving || uploading}>
                      {saving ? '保存中…' : '保存笔记'}
                    </button>
                  </>
                )}
                onUploadImage={async (file) => {
                  setPendingUploads((count) => count + 1);
                  try {
                    return (await uploadNoteImage(file)).url;
                  } catch (cause) {
                    setError(cause instanceof Error ? cause.message : String(cause));
                    return null;
                  } finally {
                    setPendingUploads((count) => count - 1);
                  }
                }}
              />

            </>
          ) : selected !== null ? (
            <>
              <div key={selected.id} className="row space-between note-content-head">
                <div className="note-heading">
                  <h2>{selected.title}</h2>
                  <NoteTimestamp value={selected.createdAt || selected.updatedAt} />
                </div>
                <div className="row note-content-actions collection-toolbar">
                  <details key={selected.id} className="collection-properties">
                    <summary><Settings2 size={15} aria-hidden="true" />笔记设置</summary>
                    <div className="collection-properties-panel">
                      {selected.source !== 'agent' && <ChoiceMenu label="移动到笔记本" value={selected.notebookId ?? ''}
                        options={[{ value: '', label: '未分类' }, ...notebooks.map((nb) => ({ value: nb.id, label: nb.name }))]}
                        onChange={(id) => void moveTo(selected.id, id || null)} />}
                      {selected.status === 'active' && <ChoiceMenu label="作为 Agent 上下文" disabled={savingPersonalAccess}
                        value={selected.personalContext == null ? 'inherit' : selected.personalContext ? 'allow' : 'deny'}
                        options={[
                          { value: 'inherit', label: 'Agent 上下文 · 跟随笔记本' },
                          { value: 'allow', label: 'Agent 上下文 · 允许' },
                          { value: 'deny', label: 'Agent 上下文 · 不使用' },
                        ]} onChange={(value) => void changePersonalAccess(selected.id, value)} />}
                      {selected.status === 'active' && selected.notebookId && <ChoiceMenu label="自动更新记忆" disabled={savingPersonalAccess}
                        value={selected.autoMemoryPaused ? 'pause' : 'inherit'} options={[
                          { value: 'inherit', label: '自动更新记忆 · 跟随笔记本' },
                          { value: 'pause', label: '自动更新记忆 · 此篇停用' },
                        ]} onChange={(value) => void changeAutomaticMemory(selected.id, value === 'inherit')} />}
                    </div>
                  </details>
                  <button className={selectedText === '' ? 'ghost' : 'primary'}
                          disabled={selectedText === '' || openingChat}
                          onMouseDown={(event) => event.preventDefault()}
                          onClick={() => void discussSelection()}>
                    {openingChat ? '正在打开对话…' : '讨论选中内容'}
                  </button>
                  <button className="ghost" onClick={() => startEdit(selected)}>
                    编辑
                  </button>
                  <button type="button" className="ghost note-delete" onClick={() => setDeleteTarget(selected)}>
                    删除
                  </button>
                </div>
              </div>
              {deleteTarget?.id === selected.id && (
                <div className="note-delete-confirm" role="group" aria-label="确认删除笔记">
                  <p>删除「{deleteTarget.title}」？</p>
                  <button type="button" className="ghost" disabled={deleting} onClick={() => setDeleteTarget(null)}>取消</button>
                  <button type="button" className="ghost note-delete" disabled={deleting}
                          onClick={() => void removeSelectedNote()}>{deleting ? '删除中…' : '确认删除'}</button>
                </div>
              )}
              <div key={selected.id + '-body'} ref={readingPane} className="note-reading-pane">
                <RichEditor
                  beforeContent={selected.mindMap && <NoteMindMap map={selected.mindMap} />}
                  value={
                    selected.bodyFormat === 'html'
                      ? selected.body
                      : toEditorHtml(selected.body, selected.bodyFormat)
                  }
                  editable={false}
                />
              </div>
            </>
          ) : (
            <div className="collection-empty"><FileText size={24} strokeWidth={1.4} aria-hidden="true" /><p>选择一篇笔记</p></div>
          )}
        </section>
      </div>
    </main>
  );
}
