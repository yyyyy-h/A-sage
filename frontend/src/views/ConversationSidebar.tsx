import { useEffect, useState, type ReactNode, type Ref } from 'react';
import { LogOut, PanelLeftClose, PanelLeftOpen, Plus, Trash2, UserRound } from 'lucide-react';
import type { Conversation } from '../api/client';
import { WorkspaceAppearance, WorkspaceMark } from '../components/AppRail';

export function ConversationSidebarToggle({ expanded, onClick, ref, label: customLabel }: {
  expanded: boolean;
  onClick: () => void;
  ref?: Ref<HTMLButtonElement>;
  label?: string;
}) {
  const label = customLabel ?? (expanded ? '收起对话边栏' : '展开对话边栏');
  return (
    <button type="button" className="conversation-toggle" aria-expanded={expanded}
            aria-controls="conversation-sidebar" aria-label={label} title={label} onClick={onClick} ref={ref}>
      {expanded ? <PanelLeftClose strokeWidth={1.6} aria-hidden="true" /> : <PanelLeftOpen strokeWidth={1.6} aria-hidden="true" />}
    </button>
  );
}

const groupLabels = ['今天', '昨天', '7 天内', '更早'] as const;

function localDay(date: Date) {
  return Date.UTC(date.getFullYear(), date.getMonth(), date.getDate()) / 86_400_000;
}

/** 左侧对话列表按本地日历和最后更新时间分组。 */
export default function ConversationSidebar({
  conversations,
  currentId,
  visible,
  mobileOpen,
  headerAction,
  navigation,
  username,
  onAccount,
  onLogout,
  onSelect,
  onNew,
  onDelete,
  busy,
}: {
  conversations: Conversation[];
  currentId: string | null;
  visible: boolean;
  mobileOpen: boolean;
  headerAction?: ReactNode;
  navigation?: ReactNode;
  username?: string;
  onAccount?: () => void;
  onLogout?: () => void;
  onSelect: (id: string) => void;
  onNew: () => void;
  onDelete: (id: string) => void;
  busy: boolean;
}) {
  const [today, setToday] = useState(() => localDay(new Date()));
  useEffect(() => {
    let timer: number;
    function syncDay() {
      window.clearTimeout(timer);
      const now = new Date();
      setToday(localDay(now));
      const midnight = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
      timer = window.setTimeout(syncDay, midnight.getTime() - now.getTime());
    }
    syncDay();
    document.addEventListener('visibilitychange', syncDay);
    return () => {
      window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', syncDay);
    };
  }, []);

  const groups: Conversation[][] = groupLabels.map(() => []);
  for (const conversation of conversations) {
    const age = today - localDay(new Date(conversation.updatedAt));
    const index = age <= 0 ? 0 : age === 1 ? 1 : age < 7 ? 2 : 3;
    groups[index].push(conversation);
  }

  return (
    <aside id="conversation-sidebar" className={`sidebar${mobileOpen ? ' sidebar-open' : ''}`}
           inert={!visible} aria-hidden={!visible} aria-label="对话导航">
      <div className="sidebar-content">
        <div className="sidebar-heading">
          <div className="flex min-w-0 items-center gap-2.5"><WorkspaceMark /><strong className="text-sm">A-sage</strong></div>
          {headerAction}
        </div>
        <button className="new-chat" disabled={busy} onClick={onNew}>
          <Plus size={17} strokeWidth={1.7} aria-hidden="true" /> 新对话
        </button>

        <div className="workspace-sidebar-scroll">
        {navigation}
        <div className="conv-list">
          <h2>最近对话</h2>
          {conversations.length === 0 && <p className="conv-empty">还没有对话</p>}
          {groups.map((group, index) => group.length > 0 && (
            <section key={groupLabels[index]} className="conv-group">
              <h3>{groupLabels[index]}</h3>
              <ul>
                {group.map((c) => (
                  <li key={c.id} className={c.id === currentId ? 'active' : undefined}>
                    <button className="conv-item" aria-current={c.id === currentId ? 'true' : undefined}
                            onClick={() => onSelect(c.id)} title={c.title}>
                      <span className="conv-title">{c.title}</span>
                    </button>
                    <button className="conv-delete" title="删除这个对话" aria-label={`删除「${c.title}」`} disabled={busy}
                            onClick={() => onDelete(c.id)}>
                      <Trash2 size={14} strokeWidth={1.55} aria-hidden="true" />
                    </button>
                  </li>
                ))}
              </ul>
            </section>
          ))}
        </div>
        </div>
        {onLogout && <div className="workspace-account">
          <button type="button" className="workspace-account-trigger" onClick={onAccount} aria-haspopup="dialog"
            aria-label="用户中心" title="用户中心">
            <span className="workspace-account-avatar" aria-hidden="true">
              {username ? Array.from(username)[0]?.toUpperCase() : <UserRound size={15} strokeWidth={1.6} />}
            </span>
            <span className="min-w-0 truncate text-sm">{username || '账户'}</span>
          </button>
          <WorkspaceAppearance />
          <button type="button" className="workspace-icon-button" title="退出登录" aria-label="退出登录" onClick={onLogout}>
            <LogOut size={16} strokeWidth={1.65} aria-hidden="true" />
          </button>
        </div>}
      </div>
    </aside>
  );
}
