import { useCallback, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { Trash2 } from 'lucide-react';
import { api, watchSession, notifySessionChange, ApiRequestError, type Conversation } from './api/client';
import {
  createConversation,
  deleteConversation,
  getCurrentUser,
  listConversations,
} from './api/client';
import HomeView from './views/HomeView';
import ChatView, { type OpeningMessage } from './views/ChatView';
import ProfileView from './views/ProfileView';
import ScheduleView from './views/ScheduleView';
import ChiefOfStaffView from './views/ChiefOfStaffView';
import AccountCenter from './components/AccountCenter';
import AppRail, { WorkspaceLinks, type RailView } from './components/AppRail';
import ConversationSidebar, { ConversationSidebarToggle } from './views/ConversationSidebar';
import LoginView from './views/LoginView';
import GraphView from './views/GraphView';
import NotesView from './views/NotesView';
import LibraryView from './views/LibraryView';
import { readRoute, routePath, type AppRoute } from './routes';

const ACTIVE_CONVERSATION_KEY = 'notes-agent.activeConversation';
const SIDEBAR_KEY = 'notes-agent.conversationSidebarCollapsed';
const MOBILE_LAYOUT = '(max-width: 720px)';

/**
 * 应用外壳：各工作区共用侧栏和对话记录。
 *
 * 会话存在服务端，换设备/刷新都能读回来（V8）。
 */
export default function App({ initialSession }: { initialSession?: boolean } = {}) {
  const [showAccount, setShowAccount] = useState(false);
  const [loggedIn, setLoggedIn] = useState(initialSession);
  useEffect(() => {
    localStorage.removeItem('notes-agent.token');
    sessionStorage.removeItem('notes-agent.token');
    if (loggedIn !== undefined) return;
    let cancelled = false;
    let timer: number;
    async function restore() {
      try {
        const user = await getCurrentUser();
        if (cancelled) return;
        setUsername(user.username);
        setLoggedIn(true);
      } catch (error) {
        if (cancelled) return;
        if (error instanceof ApiRequestError && error.status === 401) setLoggedIn(false);
        else timer = window.setTimeout(restore, 3000);
      }
    }
    void restore();
    return () => { cancelled = true; window.clearTimeout(timer); };
  }, [loggedIn]);
  useEffect(watchSession, [loggedIn]);
  const [username, setUsername] = useState('');
  const [deleteTarget, setDeleteTarget] = useState<string | null>(null);
  const [deleteError, setDeleteError] = useState('');
  const deleteDialog = useRef<HTMLDialogElement>(null);
  const [route, setRoute] = useState(readRoute);
  const { view, id: routeId } = route;
  const currentId = view === 'chat' ? routeId : null;
  const [conversations, setConversations] = useState<Conversation[]>([]);
  const [conversationsReady, setConversationsReady] = useState(false);
  const [busy, setBusy] = useState(false);
  const [opening, setOpening] = useState<OpeningMessage>();
  const submittedTurns = useRef(new Set<string>());
  const [showConversations, setShowConversations] = useState(false);
  const [mobileLayout, setMobileLayout] = useState(() => window.matchMedia?.(MOBILE_LAYOUT).matches ?? false);
  const [sidebarCollapsed, setSidebarCollapsed] = useState(() => {
    try {
      return localStorage.getItem(SIDEBAR_KEY) === 'true';
    } catch {
      return false;
    }
  });
  const sidebarVisible = mobileLayout ? showConversations : !sidebarCollapsed;
  const sidebarToggle = useRef<HTMLButtonElement>(null);
  const moveToggleFocus = useRef(false);

  useEffect(() => {
    const dialog = deleteDialog.current;
    if (!deleteTarget || !dialog) return;
    if (dialog.showModal) dialog.showModal();
    else dialog.open = true;
    return () => dialog.close?.();
  }, [deleteTarget]);

  const navigate = useCallback((next: AppRoute, replace = false, first?: OpeningMessage) => {
    const path = routePath(next);
    if (window.location.pathname + window.location.search === path) return;
    const commit = () => {
      if (replace) window.history.replaceState(null, '', path);
      else window.history.pushState(null, '', path);
      // 首条消息与路由必须同时提交，转场回调可能延迟到下一帧。
      setOpening(first);
      setRoute(next);
      setShowConversations(false);
    };
    // 用户主动切换路由才做淡入淡出；replace（初始化纠正/删除后回退）直接提交。
    // React 的 setState 是异步批处理，View Transitions 在回调结束时立刻抓新快照——
    // 不同步 flush 的话抓到的还是旧页面，新旧快照一样，视觉上就只剩“闪一下”。
    const transition = document.startViewTransition?.bind(document);
    if (!replace && transition && !window.matchMedia?.('(prefers-reduced-motion: reduce)').matches) {
      transition(() => { flushSync(commit); });
    } else {
      commit();
    }
  }, []);

  useEffect(() => {
    function restoreRoute() {
      const next = readRoute();
      const apply = () => { setOpening(undefined); setRoute(next); setShowConversations(false); };
      const transition = document.startViewTransition?.bind(document);
      if (transition && !window.matchMedia?.('(prefers-reduced-motion: reduce)').matches) {
        transition(() => { flushSync(apply); });
      } else {
        apply();
      }
    }
    window.addEventListener('popstate', restoreRoute);
    return () => window.removeEventListener('popstate', restoreRoute);
  }, []);

  useEffect(() => {
    const media = window.matchMedia?.(MOBILE_LAYOUT);
    if (!media) return;
    const update = () => setMobileLayout(media.matches);
    media.addEventListener('change', update);
    return () => media.removeEventListener('change', update);
  }, []);

  useEffect(() => {
    if (!moveToggleFocus.current) return;
    moveToggleFocus.current = false;
    sidebarToggle.current?.focus();
  }, [sidebarCollapsed]);

  function toggleSidebar() {
    if (mobileLayout) {
      setShowConversations((open) => !open);
      return;
    }
    const collapsed = !sidebarCollapsed;
    moveToggleFocus.current = true;
    setSidebarCollapsed(collapsed);
    try {
      localStorage.setItem(SIDEBAR_KEY, String(collapsed));
    } catch {
      // The toggle still works when browser storage is unavailable.
    }
  }

  const reload = useCallback(async (): Promise<Conversation[]> => {
    const result = await listConversations();
    setConversations(result.items);
    return result.items;
  }, []);

  useEffect(() => {
    if (!loggedIn) return;
    let active = true;
    if (!username) void getCurrentUser().then((user) => { if (active) setUsername(user.username); }).catch(() => undefined);
    void listConversations().then(({ items }) => {
      if (!active) return;
      setConversations(items);
      setConversationsReady(true);
    }).catch(() => undefined);
    return () => { active = false; };
  }, [loggedIn]);

  useEffect(() => {
    if (!loggedIn || !conversationsReady || view !== 'chat' || route.draft || currentId !== null) return;
    const savedId = sessionStorage.getItem(ACTIVE_CONVERSATION_KEY);
    const fallback = conversations.find((item) => item.id === savedId) ?? conversations[0];
    if (fallback) {
      navigate({ view: 'chat', id: fallback.id }, true);
      return;
    }
    navigate({ view: 'chat', id: null, draft: true }, true);
  }, [loggedIn, conversationsReady, view, currentId, conversations, navigate, route.draft]);

  useEffect(() => {
    if (loggedIn && currentId !== null) {
      sessionStorage.setItem(ACTIVE_CONVERSATION_KEY, currentId);
    }
  }, [loggedIn, currentId]);

  async function discussExcerpt(noteId: string, excerpt: string) {
    const created = await createConversation(undefined, { noteId, excerpt });
    const current = readRoute();
    if (current.view === 'notes' && current.id === noteId) navigate({ view: 'chat', id: created.id });
    void reload().catch(() => undefined);
  }

  async function startConversation(text: string, attachments: OpeningMessage['attachments'] = []) {
    const origin = window.location.pathname;
    const created = await createConversation();
    if (window.location.pathname !== origin) return;
    navigate({ view: 'chat', id: created.id }, !!route.draft, { text, attachments });
  }

  function newConversation() {
    setShowConversations(false);
    navigate({ view: 'chat', id: null, draft: true });
  }

  async function removeConversation(id: string) {
    setBusy(true);
    try {
      await deleteConversation(id);
      setDeleteTarget(null);
      const items = await reload();
      if (sessionStorage.getItem(ACTIVE_CONVERSATION_KEY) === id) sessionStorage.removeItem(ACTIVE_CONVERSATION_KEY);
      const current = readRoute();
      if (current.view === 'chat' && current.id === id) navigate({ view: 'chat', id: items[0]?.id ?? null }, true);
    } catch {
      setDeleteError('删除失败，请稍后重试');
    } finally {
      setBusy(false);
    }
  }

  async function logout() {
    try {
      await api('/api/auth/logout', { method: 'POST' });
    } catch {
      window.alert('暂时无法退出，请在服务恢复后重试。');
      return;
    }
    notifySessionChange();
    sessionStorage.removeItem(ACTIVE_CONVERSATION_KEY);
    setConversations([]);
    setConversationsReady(false);
    setShowAccount(false);
    setUsername('');
    setDeleteTarget(null);
    setOpening(undefined);
    submittedTurns.current.clear();
    setLoggedIn(false);
  }

  function selectView(next: RailView) {
    setShowConversations(false);
    if (next === view && !route.draft) return;
    const savedId = next === 'chat' ? sessionStorage.getItem(ACTIVE_CONVERSATION_KEY) : null;
    const lastChat = next === 'chat' ? conversations.find((item) => item.id === savedId) ?? conversations[0] : null;
    navigate({ view: next, id: lastChat?.id ?? null });
  }

  function openNote(id: string | null, replace = false, expectedId?: string | null) {
    const current = readRoute();
    if (expectedId !== undefined && (current.view !== 'notes' || current.id !== expectedId)) return;
    navigate({ view: 'notes', id }, replace);
  }

  if (loggedIn === undefined) return <p role="status">正在连接服务，恢复登录…</p>;
  if (!loggedIn) {
    return <LoginView onLoggedIn={(name) => { setUsername(name); setLoggedIn(true); }} />;
  }

  return (
    <div className="shell workspace-shell flex h-dvh overflow-hidden">
      {showAccount && <AccountCenter username={username} onClose={() => setShowAccount(false)}
        onProfile={() => { setShowAccount(false); selectView('profile'); }} />}
      {!sidebarVisible && <AppRail onExpand={toggleSidebar} view={view} onChange={selectView} onAccount={() => setShowAccount(true)} />}
      {mobileLayout && showConversations && (
        <button type="button" className="workspace-sidebar-scrim" aria-label="关闭侧边栏"
          onClick={() => setShowConversations(false)} />
      )}

      <ConversationSidebar
          conversations={conversations}
          currentId={currentId}
          visible={sidebarVisible}
          mobileOpen={mobileLayout && showConversations}
          headerAction={sidebarVisible && (
            <ConversationSidebarToggle ref={mobileLayout ? undefined : sidebarToggle}
              label={mobileLayout ? '关闭导航面板' : undefined} expanded onClick={toggleSidebar} />
          )}
          navigation={sidebarVisible && <WorkspaceLinks view={view} onChange={selectView} />}
          username={username}
          onAccount={() => setShowAccount(true)}
          onLogout={logout}
          onSelect={(id) => {
            setShowConversations(false);
            navigate({ view: 'chat', id });
          }}
          onNew={newConversation}
          onDelete={(id) => { setDeleteError(''); setDeleteTarget(id); }}
          busy={busy}
        />

      <div className={`main-pane ${view === 'chat' ? '' : 'main-pane-scroll'}`}>
        {view === 'home' ? (
          <HomeView username={username} conversations={conversations} onStart={startConversation}
            onNavigate={selectView} onResume={id => navigate({ view: 'chat', id })} />
        ) : view === 'notes' ? (
          <NotesView onOpenGraph={() => selectView('graph')} selectedId={routeId} onSelectNote={openNote} onDiscussExcerpt={discussExcerpt} onLogout={logout} />
        ) : view === 'library' ? (
          <LibraryView id={routeId} page={route.page ?? 1} folder={route.folder ?? 'all'}
            onSelect={(id, page, folder) => navigate({ view: 'library', id, page, folder })} onLogout={logout} />
        ) : view === 'graph' ? (
          <GraphView />
        ) : view === 'tasks' || view === 'calendar' ? (
          <ScheduleView key={view} view={view} onNavigate={selectView} />
        ) : view === 'chief-of-staff' ? (
          <ChiefOfStaffView onOpenNote={openNote} onOpenBoard={() => selectView('tasks')} />
        ) : view === 'profile' ? (
          <ProfileView onOpenNote={openNote} onOpenConversation={(id) => navigate({ view: 'chat', id })} onLogout={logout} />
        ) : (
          <ChatView
            key={currentId ?? 'none'}
            opening={opening}
            onStart={startConversation}
            onOpeningConsumed={() => setOpening(undefined)}
            conversationId={currentId}
            submittedTurns={submittedTurns.current}
            conversationTitle={conversations.find((item) => item.id === currentId)?.title}
            headerStart={(mobileLayout || !sidebarVisible) && (
              <ConversationSidebarToggle ref={sidebarToggle} expanded={sidebarVisible} onClick={toggleSidebar} />
            )}
            headerActions={(
              <>
                <button type="button" className="workspace-icon-button" aria-label="删除当前对话" title="删除当前对话"
                  disabled={!currentId || busy} onClick={() => { setDeleteError(''); setDeleteTarget(currentId); }}>
                  <Trash2 size={17} strokeWidth={1.6} aria-hidden="true" />
                </button>
                {!sidebarVisible && <button type="button" className="ghost workspace-compact-logout" onClick={logout}>退出登录</button>}
              </>
            )}
            onConversationTouched={() => void reload().catch(() => undefined)}
            onOpenNote={openNote}
            onOpenLibrary={(id, page) => navigate({ view: 'library', id, page })}
          />
        )}
      </div>
      {deleteTarget && (
          <dialog ref={deleteDialog} role="alertdialog" aria-modal="true" aria-labelledby="workspace-delete-title"
            className="workspace-confirm" onCancel={(event) => { event.preventDefault(); if (!busy) setDeleteTarget(null); }}>
            <h2 id="workspace-delete-title">删除对话？</h2>
            <p>{conversations.find((item) => item.id === deleteTarget)?.title ?? '当前对话'}</p>
            {deleteError && <p role="alert">{deleteError}</p>}
            <div className="flex justify-end gap-2">
              <button type="button" className="ghost" autoFocus disabled={busy} onClick={() => setDeleteTarget(null)}>取消</button>
              <button type="button" className="primary" disabled={busy} onClick={() => void removeConversation(deleteTarget)}>删除</button>
            </div>
          </dialog>
      )}
    </div>
  );
}
