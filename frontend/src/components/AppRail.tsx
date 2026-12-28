import { useState } from 'react';
import { CalendarRange, House, Columns3, FolderOpen, MessageCircle, Moon, ScanFace, NotebookText, Sparkles, Sun, UserRound, PanelLeftOpen } from 'lucide-react';
import { readTheme, saveTheme } from '../theme';

export type RailView = 'chat' | 'notes' | 'library' | 'graph' | 'home' | 'profile' | 'tasks' | 'calendar' | 'chief-of-staff';

const entries = {
  home: { label: '首页', Icon: House },
  chat: { label: '对话', Icon: MessageCircle },
  'chief-of-staff': { label: '幕僚长', Icon: Sparkles },
  tasks: { label: '任务', Icon: Columns3 },
  calendar: { label: '日历', Icon: CalendarRange },
  notes: { label: '笔记', Icon: NotebookText },
  library: { label: '资料库', Icon: FolderOpen },
  profile: { label: '个人画像', Icon: ScanFace },
} as const;

type Props = { view: RailView; onChange: (view: RailView) => void };
const sections = [['home', 'chat', 'chief-of-staff'], ['calendar', 'tasks', 'notes', 'library'], ['profile']] as const;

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

function Destinations({ view, onChange, compact }: Props & { compact?: boolean }) {
  return sections.map(group => (
    <div className="sage-nav-group" key={group[0]}>
      {group.map(page => {
        const { label, Icon } = entries[page];
        const active = page === view || (view === 'graph' && page === 'notes');
        return <button type="button" key={page} data-page={page}
          className={compact ? 'workspace-icon-button' : 'workspace-nav-item'}
          title={compact ? label : undefined} aria-label={label} aria-current={active ? 'page' : undefined}
          onClick={() => onChange(page)}>
          <Icon size={compact ? 18 : 17} strokeWidth={1.65} aria-hidden="true" />{!compact && label}
        </button>;
      })}
    </div>
  ));
}

export function WorkspaceLinks(props: Props) {
  return <nav aria-label="主导航"><Destinations {...props} /></nav>;
}

export default function AppRail({ view, onChange, onAccount, onExpand }: Props & {
  onAccount: () => void; onExpand: () => void;
}) {
  return (
    <nav className="workspace-compact flex shrink-0 flex-col items-center gap-2 border-r px-2 py-4" aria-label="主导航">
      <button className="workspace-icon-button sage-expand" aria-label="展开导航" title="展开导航" onClick={onExpand}>
        <WorkspaceMark /><PanelLeftOpen size={18} />
      </button>
      <Destinations view={view} onChange={onChange} compact />
      <div className="workspace-compact-appearance"><WorkspaceAppearance /></div>
      <button type="button" className="workspace-icon-button" aria-haspopup="dialog" aria-label="用户中心" title="用户中心"
        onClick={onAccount}><UserRound size={18} strokeWidth={1.7} aria-hidden="true" /></button>
    </nav>
  );
}
