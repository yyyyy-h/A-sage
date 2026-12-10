import { useId, useRef, useState } from 'react';
import { CalendarRange, ChevronRight, Columns3, FolderOpen, MessageCircle, Moon, Network, NotebookText, Sparkles, Sun, UserRound, Wrench } from 'lucide-react';
import { readTheme, saveTheme } from '../theme';

export type RailView = 'chat' | 'notes' | 'library' | 'graph' | 'review' | 'terms' | 'profile' | 'tasks' | 'calendar' | 'chief-of-staff';

const entries = {
  chat: { label: '对话', Icon: MessageCircle },
  'chief-of-staff': { label: '幕僚长', Icon: Sparkles },
  tasks: { label: '任务看板', Icon: Columns3 },
  calendar: { label: '日历', Icon: CalendarRange },
  notes: { label: '笔记', Icon: NotebookText },
  library: { label: '知识库', Icon: FolderOpen },
  graph: { label: '图谱', Icon: Network },
  profile: { label: '个人画像', Icon: UserRound },
} as const;

type Props = { view: RailView; onChange: (view: RailView) => void };
const toolPages = ['tasks', 'calendar', 'graph'] as const;
type VisibleRailView = keyof typeof entries;

export function WorkspaceMark() {
  return <img className="workspace-mark" src="/a-sage-icon.png?v=3" alt="" width={28} height={28} />;
}

export function WorkspaceAppearance() {
  const [dark, setDark] = useState(() => readTheme() === 'dark'
    || (readTheme() === null && !!window.matchMedia?.('(prefers-color-scheme: dark)').matches));
  const label = dark ? '切换为浅色' : '切换为深色';
  const Icon = dark ? Sun : Moon;
  return <button type="button" className="workspace-icon-button" aria-label={label} title={label} onClick={() => {
    saveTheme(dark ? 'paper' : 'dark');
    setDark(!dark);
  }}><Icon size={16} strokeWidth={1.65} aria-hidden="true" /></button>;
}

export function WorkspaceLinks({ view, onChange }: Props) {
  function links(pages: readonly VisibleRailView[]) {
    return pages.map((page) => {
      const { label, Icon } = entries[page];
      return <button key={page} type="button" className="workspace-nav-item"
        aria-current={page === view ? 'page' : undefined} onClick={() => onChange(page)}>
        <Icon size={16} strokeWidth={1.7} aria-hidden="true" />{label}
      </button>;
    });
  }
  return (
    <nav aria-label="主导航" className="grid gap-1">
      {links(['chief-of-staff'])}
      <details open>
        <summary className="workspace-nav-group"><ChevronRight size={14} aria-hidden="true" />资料</summary>
        <div className="workspace-nav-children">{links(['library', 'notes'])}</div>
      </details>
      <details open>
        <summary className="workspace-nav-group"><ChevronRight size={14} aria-hidden="true" />工具</summary>
        <div className="workspace-nav-children">{links(toolPages)}</div>
      </details>
      {links(['profile'])}
    </nav>
  );
}

export default function AppRail({ view, onChange, onAccount }: Props & { onAccount: () => void }) {
  const [toolsOpen, setToolsOpen] = useState(false);
  const toolsId = useId();
  const toolsButton = useRef<HTMLButtonElement>(null);
  return (
    <nav className="workspace-compact flex shrink-0 flex-col items-center gap-2 border-r px-2 py-4" aria-label="主导航">
      <WorkspaceMark />
      {(['chat', 'chief-of-staff', 'notes', 'library'] as const).map((key) => {
        const { label, Icon } = entries[key];
        return (
        <button type="button" key={key} className="workspace-icon-button" title={label} aria-label={label}
          aria-current={view === key ? 'page' : undefined} onClick={() => onChange(key)}>
          <Icon size={18} strokeWidth={1.7} aria-hidden="true" />
        </button>
        );
      })}
      <div className="workspace-tools" onBlur={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget)) setToolsOpen(false);
      }} onKeyDown={(event) => {
        if (event.key === 'Escape' && toolsOpen) {
          setToolsOpen(false);
          toolsButton.current?.focus();
        }
      }}>
        <button ref={toolsButton} type="button" className="workspace-icon-button" aria-label="工具" title="工具"
          aria-expanded={toolsOpen} aria-controls={toolsOpen ? toolsId : undefined} data-active={toolPages.some((page) => page === view)}
          onClick={() => setToolsOpen((open) => !open)}><Wrench size={18} strokeWidth={1.7} aria-hidden="true" /></button>
        {toolsOpen && <div id={toolsId} className="workspace-tools-panel" role="group" aria-label="工具">
          {toolPages.map((page) => {
            const { label, Icon } = entries[page];
            return <button key={page} type="button" className="workspace-nav-item"
              aria-current={view === page ? 'page' : undefined} onClick={() => {
                setToolsOpen(false);
                toolsButton.current?.focus();
                onChange(page);
              }}><Icon size={16} aria-hidden="true" />{label}</button>;
          })}
        </div>}
      </div>
      <button type="button" className="workspace-icon-button" title="个人画像" aria-label="个人画像"
        aria-current={view === 'profile' ? 'page' : undefined} onClick={() => onChange('profile')}>
        <UserRound size={18} strokeWidth={1.7} aria-hidden="true" />
      </button>
      <div className="workspace-compact-appearance"><WorkspaceAppearance /></div>
      <button type="button" className="workspace-icon-button" aria-haspopup="dialog" aria-label="用户中心" title="用户中心"
        onClick={onAccount}><UserRound size={18} strokeWidth={1.7} aria-hidden="true" /></button>
    </nav>
  );
}
