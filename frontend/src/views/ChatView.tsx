import { ContextReport } from '../components/ContextReport';
import { ThinkingIcon, ProgressTimeline, formatDuration } from '../components/ProgressTimeline';
import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { ArrowUp, Check, FolderOpen, ListTree, Paperclip, Plus } from 'lucide-react';
import {
  appendMessage,
  applyGoal,
  adoptNote,
  ApiRequestError,
  createNoteDraft,
  createConversationNoteDraft,
  createTerm,
  getConversation,
  getSimilar,
  lookupTerm,
  respondToDialogue,
  mergeTerm,
  listMessages,
  updatePlanState,
  confirmMastery,
  enqueueTerm,
  getSession,
  getTerm,
  isDialogueStage,
  isDialogueProgressEvent,
  readDialogueToolResult,
  nextStep,
  proposeGoal,
  restate,
  retryBlocked,
  selfConfirm,
  startSession,
  teachStream,
  uploadLibraryFile,
  readTeachingDiagram,
  type DialogueStage,
  type DialogueProgressEvent,
  type HarnessCall,
  type LibraryFile,
  type LibraryReference,
  type NoteDraft,
  type NoteReference,
  type MindMap,
  type NoteSource,
  type Plan,
  type Session,
  type SimilarTerm,
  type StoredMessage,
  type TeachingDiagram,
  type Term,
  type WebReference,
} from '../api/client';
import HarnessUsage, { readHarnessUsage } from '../components/HarnessUsage';
import Markdown from '../components/Markdown';
import NoteMindMap from '../components/NoteMindMap';
import NodeModelPicker, { readNodeModel } from '../components/NodeModelPicker';
import PlanGraph from '../components/PlanGraph';
import ChatAttachment from '../components/ChatAttachment';
import { filesFromClipboard, filing, useAttachmentStatus } from '../components/chat-attachments';
import VoiceInput from '../components/VoiceInput';
import { LIBRARY_FILE_ACCEPT, LibraryPicker } from './LibraryView';

type Attachment = Pick<LibraryFile, 'id' | 'name'>;

function ComposerIcon({ kind }: { kind: 'attach' | 'library' | 'plan' }) {
  const Icon = { attach: Paperclip, library: FolderOpen, plan: ListTree }[kind];
  return <Icon className="chat-option-icon" size={18} strokeWidth={1.65} aria-hidden="true" />;
}

function restoredAttachments(value: unknown): Attachment[] {
  return Array.isArray(value) ? value.filter((item): item is Attachment =>
    !!item && typeof item.id === 'string' && typeof item.name === 'string') : [];
}

function restoredLibraryReferences(value: unknown): LibraryReference[] {
  return Array.isArray(value) ? value.filter((item): item is LibraryReference =>
    !!item && typeof item.fileId === 'string' && typeof item.name === 'string'
    && Number.isSafeInteger(item.page) && item.page > 0) : [];
}

type Msg =
  | { id: number; kind: 'agent'; text: string; meta?: string; references?: NoteReference[];
      webReferences?: WebReference[]; webStatus?: string; libraryReferences?: LibraryReference[];
      diagram?: TeachingDiagram; lessonTermId?: string; progress?: DialogueProgress; usage?: HarnessCall[] }
  | { id: number; kind: 'user'; text: string; attachments?: Attachment[] }
  | { id: number; kind: 'task'; text: string; messageId: string; state: 'running' | 'failed'; detail: string;
      startedAt?: number; stages?: DialogueProgressEvent[] }
  | { id: number; kind: 'system'; text: string; tone?: 'ok' | 'warn'; pending?: boolean }
  | {
      id: number;
      kind: 'note';
      noteId: string;
      title: string;
      body: string;
      notebookName?: string;
      archiveError?: string;
      mindMap?: MindMap;
      concepts: string[];
      relations: string[];
      state: 'pending' | 'adopted' | 'dismissed';
      usage?: HarnessCall[];
    }
  | {
      id: number;
      kind: 'audit';
      items: { name: string; why: string }[];
    }
  | {
      id: number;
      kind: 'suggest';
      items: { sourceId: string; sourceName: string; targetId: string; targetName: string; similarity: number }[];
      resolved: boolean;
    }
  | {
      id: number;
      kind: 'plan';
      goal: string;
      plan: Plan;
      state: 'pending' | 'done' | 'cancelled';
      messageId?: string;
      usage?: HarnessCall[];
    };

function noteCard(id: number, draft: NoteDraft, usage?: HarnessCall[]): Extract<Msg, { kind: 'note' }> {
  return {
    id, kind: 'note', noteId: draft.noteId, title: draft.title, body: draft.body, mindMap: draft.mindMap,
    notebookName: draft.notebookName,
    concepts: draft.concepts, relations: draft.relations, state: draft.status === 'active' ? 'adopted' : 'pending', usage,
  };
}

type DialogueProgress = { stages: DialogueProgressEvent[]; elapsedMs: number; receivedMs?: number; firstTextMs?: number; approach?: string; reasoning?: string };
const dialogueStages: Record<DialogueStage, { label: string; detail: string }> = {
  planner: { label: '梳理问题与学习目标', detail: '规划 Agent 根据当前对话确定这轮的目标与回应重点。' },
  profile_recall: { label: '查找相关记忆', detail: '从已授权的画像与近期状态中筛选与本轮有关的记录。' },
  node: { label: '组织回答', detail: '等待模型响应。' },
  web_search: { label: '检索网页', detail: '通过 DeepSeek 搜索公开网页，获取与问题相关的资料。' },
  search_notes: { label: '检索笔记', detail: '在当前账户的笔记里查找相关资料。' },
  read_notes: { label: '核对笔记原文', detail: '读取相关笔记中的原文片段。' },
  search_library: { label: '搜索知识库', detail: '查找与问题相关的文件和页码。' },
  read_library: { label: '读取知识库文件', detail: '核对附件、文档原文或页面图片。' },
  search_context: { label: '查找相关记录', detail: '查找已确认的记忆、授权笔记或历史对话。' },
  lookup_prerequisite: { label: '查询前置概念', detail: '在知识图谱里查询当前卡点的前置关系。' },
  compression: { label: '整理早期对话', detail: '整理可以回查原话的对话线索。' },
};

const thinkingLabel = '正在思考';
const draftingLabel = '正在整理笔记和思维导图';
const planningLabel = '正在规划学习路径';

const isToolStage = (stage: DialogueStage) =>
  stage !== 'planner' && stage !== 'profile_recall' && stage !== 'node' && stage !== 'compression';

function DialogueTimeline({ stages, active = false, writing = false }: {
  stages: DialogueProgressEvent[]; active?: boolean; writing?: boolean;
}) {
  const steps: { stage: DialogueStage; label?: string; detail: string; result?: string }[] = [];
  let ranTool = false;
  for (const event of stages) {
    if (isDialogueStage(event)) {
      const detail = event === 'node' && ranTool ? '结合已返回的材料继续回答。' : dialogueStages[event].detail;
      steps.push({ stage: event, detail });
      ranTool ||= isToolStage(event);
      continue;
    }
    if (event.startsWith('context:')) {
      const [, recent, recalled] = event.split(':');
      steps.push({ stage: 'node', label: '已整理对话上下文', detail: Number(recent) || Number(recalled)
        ? `近期消息 ${recent} 条，补充召回 ${recalled} 条。` : '本轮从你的提问开始。' });
      continue;
    }
    if (event.startsWith('approach:')) {
      steps.push({ stage: 'node', label: '本轮回答重点', detail: event.slice('approach:'.length) });
      continue;
    }
    const result = readDialogueToolResult(event);
    if (!result) continue;
    const step = steps.at(-1);
    const detail = toolResultLabel({ tool: result.stage, status: result.status, resultCount: result.count });
    if (step?.stage === result.stage) step.result = detail;
  }
  return <ProgressTimeline active={active} writing={writing} steps={steps.map(({ stage, label, ...step }) => ({
    ...step, label: label ?? dialogueStages[stage].label, tool: isToolStage(stage),
  }))} />;
}

function ThinkingMessage({ label, stages = [], startedAt, children, reasoning }: {
  label: string; stages?: DialogueProgressEvent[]; startedAt?: number; children?: ReactNode; reasoning?: string;
}) {
  const [mountedAt] = useState(() => performance.now());
  const [now, setNow] = useState(mountedAt);
  useEffect(() => {
    const timer = window.setInterval(() => setNow(performance.now()), 200);
    return () => window.clearInterval(timer);
  }, []);
  const elapsed = Math.max(0, now - (startedAt ?? mountedAt));
  return (
    <div className="msg msg-agent">
      <div className="avatar">A</div>
      <div className="msg-body">
        <details className="thinking-summary thinking-progress" open>
          <summary>
            <ThinkingIcon />
            <span role="status">{label}</span>
            <span className="thinking-elapsed" role="timer" aria-label="本轮已用时间">
              <span aria-hidden="true">· </span>{Math.floor(elapsed / 1000)} 秒
            </span>
          </summary>
          {reasoning && <details className="model-reasoning" open={children === undefined}><summary>模型思考过程</summary><p>{reasoning}</p></details>}
          <DialogueTimeline stages={stages} active writing={children !== undefined} />
        </details>
        {children}
      </div>
    </div>
  );
}

const duration = (value: unknown): value is number =>
  typeof value === 'number' && Number.isFinite(value) && value >= 0;

const toolTimingLabels: Record<string, string> = {
  web_search: '网页检索', search_notes: '笔记检索', read_note_pages: '笔记原文', lookup_prerequisite: '前置概念查询',
  search_context: '相关记录检索', search_library: '知识库检索', read_library: '知识库原文',
};

function toolResultLabel(tool: { tool: string; status?: string; resultCount?: number }) {
  if (tool.status === 'empty') return '未找到可用结果';
  if (tool.status === 'timeout') return '查询超时';
  if (tool.status === 'ok' && duration(tool.resultCount)) {
    if (tool.tool === 'web_search') return `找到 ${tool.resultCount} 个网页`;
    if (tool.tool === 'search_notes') return `找到 ${tool.resultCount} 条笔记`;
    if (tool.tool === 'search_library' || tool.tool === 'read_library') return `返回 ${tool.resultCount} 个资料页面`;
    if (tool.tool === 'read_note_pages' || tool.tool === 'read_notes') return `读取 ${tool.resultCount} 条笔记`;
    return `返回 ${tool.resultCount} 项结果`;
  }
  return tool.status && tool.status !== 'ok' ? '查询未完成' : undefined;
}

function dialogueTimings(calls: HarnessCall[]) {
  const hasTool = calls.some(({ context }) => context?.tool_call !== undefined);
  let toolFinished = false;
  return calls.flatMap(({ role, elapsed_ms, attempt, context }) => {
    const rows: { label: string; ms: number; detail?: string }[] = [];
    if (duration(elapsed_ms) && isDialogueStage(role)) {
      const label = role === 'node'
        ? (hasTool ? (toolFinished ? '根据资料生成回答' : '理解问题与判断检索需求') : '理解问题与生成回答')
        : dialogueStages[role].label;
      const detail = duration(context?.first_content_ms)
        ? `模型首条正文增量 ${formatDuration(context.first_content_ms)}`
        : undefined;
      rows.push({ label: attempt ? `${label}（格式重试）` : label, ms: elapsed_ms, detail });
    }
    const tool = context?.tool_call;
    if (tool) {
      toolFinished = true;
      if (duration(tool.elapsedMs)) rows.push({
        label: Object.hasOwn(toolTimingLabels, tool.tool) ? toolTimingLabels[tool.tool] : '工具调用',
        ms: tool.elapsedMs,
        detail: toolResultLabel(tool),
      });
    }
    return rows;
  });
}

function CompletedProgress({ progress, usage = [] }: { progress: DialogueProgress; usage?: HarnessCall[] }) {
  const timings = dialogueTimings(usage);
  const stages = timings.length ? progress.stages.filter(event => event.startsWith('context:') || event.startsWith('approach:')) : progress.stages;
  return (
    <details className="thinking-summary">
      <summary><Check className="thinking-icon" aria-hidden="true" />已完成处理 · {formatDuration(progress.elapsedMs)}</summary>
      {progress.reasoning && <div className="model-reasoning"><p>{progress.reasoning}</p></div>}
      {progress.approach && !progress.stages.includes(`approach:${progress.approach}`) && <p className="thinking-approach">{progress.approach}</p>}
      {(timings.length > 0 || progress.receivedMs !== undefined || progress.firstTextMs !== undefined) && (
        <dl className="thinking-timings" aria-label="任务耗时">
          {timings.map(({ label, ms, detail }, index) => (
            <div key={index}><dt>{label}{detail && <small>{detail}</small>}</dt><dd>{formatDuration(ms)}</dd></div>
          ))}
          {progress.firstTextMs !== undefined && (
            <div className="thinking-timings-received">
              <dt>首段正文到达</dt><dd>{formatDuration(progress.firstTextMs)}</dd>
            </div>
          )}
          {progress.receivedMs !== undefined && (
            <div className="thinking-timings-received">
              <dt>完整正文到达</dt><dd>{formatDuration(progress.receivedMs)}</dd>
            </div>
          )}
        </dl>
      )}
      {stages.length > 0 && (
        <DialogueTimeline stages={stages} />
      )}
    </details>
  );
}

/** 去掉"问：/复述："这类显式前缀。 */
function stripPrefix(text: string): string {
  return text.replace(/^(问|复述)[：:]\s*/, '').trim();
}

function noteLookupStatus(status: unknown): string | undefined {
  if (status === 'empty') return '未找到相关笔记';
  return typeof status === 'string' && status !== 'ok' ? '本轮笔记检索未完成' : undefined;
}

function webLookupStatus(toolTrace: unknown): string | undefined {
  if (!toolTrace || typeof toolTrace !== 'object' || !('tool' in toolTrace) ||
      toolTrace.tool !== 'web_search' || !('status' in toolTrace)) return undefined;
  if (toolTrace.status === 'empty') return '未找到可用的网页资料';
  return toolTrace.status === 'ok' ? undefined : '本轮网页检索未完成';
}

function readWebReferences(value: unknown): WebReference[] | undefined {
  if (!Array.isArray(value)) return undefined;
  return value.filter((item): item is WebReference => {
    if (typeof item?.title !== 'string' || typeof item?.url !== 'string') return false;
    try {
      const url = new URL(item.url);
      return (url.protocol === 'https:' || url.protocol === 'http:') && !url.username && !url.password;
    } catch {
      return false;
    }
  });
}

const STUDY_STAGE: Record<string, string> = {
  unknown: '未开始',
  queued: '待讲解',
  explained: '待复述',
  judging: '待确认',
  confirmed: '已掌握',
  declared_known: '已了解',
  blocked: '待重试',
  parked: '已搁置',
};

/**
 * 普通对话与已有学习会话。
 *
 * 流程：说"我想学 X" → Agent 排路径 → 你点头 → 自动建图入队 → 逐个讲解/复述/判定。
 * 聊天是外壳；预算、未定义词、强制停滞仍由 Java 内核独立执行。
 */
export default function ChatView({
  conversationId,
  submittedTurns,
  conversationTitle,
  headerStart,
  headerActions,
  onConversationTouched,
  onOpenNote,
  onOpenLibrary,
}: {
  conversationId: string | null;
  submittedTurns: Set<string>;
  conversationTitle?: string;
  headerStart?: ReactNode;
  headerActions: ReactNode;
  onConversationTouched: () => void;
  onOpenNote: (id: string) => void;
  onOpenLibrary: (id: string, page?: number) => void;
}) {
  const [msgs, setMsgs] = useState<Msg[]>([]);
  const [input, setInput] = useState('');
  const [nodeModel, setNodeModel] = useState(readNodeModel);
  const [composerOptionsOpen, setComposerOptionsOpen] = useState(false);
  const [attachmentPicker, setAttachmentPicker] = useState(false);
  const [attachments, setAttachments] = useState<LibraryFile[]>([]);
  const [uploadingAttachments, setUploadingAttachments] = useState(false);
  const [attachmentError, setAttachmentError] = useState('');
  const attachmentInput = useRef<HTMLInputElement>(null);
  const [planNextMessage, setPlanNextMessage] = useState(false);
  const [session, setSession] = useState<Session | null>(null);
  const [term, setTerm] = useState<Term | null>(null);
  const [recitationId, setRecitationId] = useState<string | null>(null);
  const [noteSource, setNoteSource] = useState<NoteSource | null>(null);
  const [restoredTitle, setRestoredTitle] = useState<string>();
  const [restoring, setRestoring] = useState(conversationId !== null);
  const [restoreError, setRestoreError] = useState<string | null>(null);
  const [restoreRevision, setRestoreRevision] = useState(0);
  const [sending, setBusy] = useState(false);
  const recoveringTurn = msgs.some((message) => message.kind === 'task' && message.state === 'running')
    || (conversationId !== null && submittedTurns.has(conversationId));
  const busy = sending || recoveringTurn;
  const [busyLabel, setBusyLabel] = useState<string>();
  const [liveStages, setLiveStages] = useState<DialogueProgressEvent[]>([]);
  const [reasoning, setReasoning] = useState('');
  const reasoningText = useRef('');
  function updateReasoning(fragment: string) {
    reasoningText.current += fragment;
    setReasoning(reasoningText.current);
  }
  const [preview, setPreview] = useState('');
  const [revisingPreview, setRevisingPreview] = useState(false);
  const previewText = useRef('');
  const heldPreview = useRef(false);
  const previewFrame = useRef<number | null>(null);
  useEffect(() => () => {
    if (previewFrame.current !== null) cancelAnimationFrame(previewFrame.current);
  }, []);
  const [finished, setFinished] = useState(false);
  const lastTermRef = useRef<string | null>(null);
  const seq = useRef(0);
  const scrollRef = useRef<HTMLDivElement>(null);
  const composerRef = useRef<HTMLTextAreaElement>(null);
  const followLatest = useRef(true);
  const [activeTurn, setActiveTurn] = useState<number | null>(null);
  const [recentUsage, setRecentUsage] = useState<HarnessCall[]>();
  const turnUsage = useRef<HarnessCall[]>([]);
  const latestUsage = recentUsage ?? msgs.slice().reverse().flatMap((message) =>
    (message.kind === 'agent' || message.kind === 'plan' || message.kind === 'note') && message.usage
      ? [message.usage] : [])[0];
  const turns = msgs.filter((message) => message.kind === 'user');

  function recordUsage(value: unknown) {
    const calls = readHarnessUsage(value);
    if (calls) {
      turnUsage.current = [...turnUsage.current, ...calls];
      setRecentUsage(turnUsage.current);
    }
    return turnUsage.current.length ? turnUsage.current : undefined;
  }

  const nextId = useCallback(() => {
    // id 必须在进入更新函数之前算好：React 会批量执行更新函数，
    // 若在函数体里自增，两次更新会拿到同一个 id。
    seq.current += 1;
    return seq.current;
  }, []);

  /** 消息落库（失败不阻塞聊天，但要能看见）。 */
  const persist = useCallback(
    (role: StoredMessage['role'], content: string, meta?: Record<string, unknown>) => {
      if (conversationId === null) {
        return;
      }
      return appendMessage(conversationId, role, content, meta)
        .then((saved) => {
          onConversationTouched();
          return saved;
        })
        .catch(() => undefined);
    },
    [conversationId, onConversationTouched],
  );

  /** 从服务端载入历史消息（切换对话时）。 */
  useEffect(() => {
    if (conversationId === null) {
      setMsgs([]);
      return;
    }
    let active = true;
    let timer: number | undefined;
    const taskClocks = new Map<string, number>();
    async function restore(id: string, initial: boolean) {
      let keepWatching = submittedTurns.has(id);
      try {
        const [result, detail] = await Promise.all([listMessages(id),
          initial || !keepWatching ? getConversation(id).catch(() => null) : Promise.resolve(undefined)]);
        if (!active) return;
        const restoredAt = performance.now();
        const source = detail?.noteSource ?? sourceForRestore;
        sourceForRestore = source;
        if (initial) {
          setNoteSource(source);
          setRestoredTitle(detail?.title);
        }
        let n = 0;
        const restored: Msg[] = [];
        for (const row of result.items) {
          n += 1;
          let meta: Record<string, unknown> | null = null;
          try {
            meta = row.meta === null ? null : (JSON.parse(row.meta) as Record<string, unknown>);
          } catch {
            meta = null;
          }
          if (row.role === 'you') {
            if (source === null || meta?.sourceNoteId !== source.noteId) {
              restored.push({ id: n, kind: 'user', text: row.content, attachments: restoredAttachments(meta?.libraryAttachments) });
            }
            const task = result.tasks?.[row.id];
            if (task?.state !== 'running') {
              taskClocks.delete(row.id);
            } else if (duration(task.elapsedMs) && !taskClocks.has(row.id)) {
              taskClocks.set(row.id, restoredAt - task.elapsedMs);
            }
            if (task?.state === 'running' || task?.state === 'failed') {
              keepWatching ||= task.state === 'running';
              restored.push({ id: ++n, kind: 'task', messageId: row.id, text: row.content, state: task.state,
                detail: task.state === 'failed' ? task.message
                  : task.stage === 'note' ? draftingLabel : task.stage === 'plan' ? planningLabel : thinkingLabel,
                startedAt: taskClocks.get(row.id),
                stages: task.state === 'running' ? task.stages?.filter(isDialogueProgressEvent) : undefined });
            } else if (task?.state === 'completed' && task.result?.draft) {
              restored.push(noteCard(++n, task.result.draft,
                [...(task.result.usage ?? []), ...(task.result.noteUsage ?? [])]));
            }
          } else if (row.role === 'agent') {
            const stages = Array.isArray(meta?.progressStages)
              ? meta.progressStages.filter(isDialogueProgressEvent)
              : [];
            const elapsedMs = meta?.replyReadyMs ?? meta?.progressMs;
            restored.push({
              id: n,
              kind: 'agent',
              text: row.content,
              meta: typeof meta?.meta === 'string' ? meta.meta
                : (meta?.toolTrace as { tool?: unknown; status?: unknown } | undefined)?.tool === 'search_notes'
                  ? noteLookupStatus((meta?.toolTrace as { status?: unknown }).status) : undefined,
              references: Array.isArray(meta?.references) ? meta.references as NoteReference[] : undefined,
              webReferences: readWebReferences(meta?.webReferences),
              libraryReferences: restoredLibraryReferences(meta?.libraryReferences),
              webStatus: webLookupStatus(meta?.toolTrace),
              diagram: readTeachingDiagram(meta?.diagram),
              lessonTermId: typeof meta?.lessonTermId === 'string' ? meta.lessonTermId : undefined,
              usage: readHarnessUsage(meta?.usage),
              progress: duration(elapsedMs) ? {
                stages, elapsedMs, firstTextMs: duration(meta?.firstTextMs) ? meta.firstTextMs : undefined,
                approach: typeof meta?.approach === 'string' ? meta.approach : undefined,
              } : undefined,
            });
          } else if (row.role === 'system') {
            restored.push({
              id: n,
              kind: 'system',
              text: row.content,
              tone: meta?.tone === 'ok' || meta?.tone === 'warn' ? meta.tone : undefined,
            });
          } else if (row.role === 'plan' && meta !== null) {
            restored.push({
              id: n,
              kind: 'plan',
              goal: String(meta.goal ?? ''),
              plan: meta.plan as Plan,
              usage: readHarnessUsage(meta.usage),
              state: meta.state === 'cancelled' ? 'cancelled'
                : meta.state === 'pending' && meta.restorable === true ? 'pending' : 'done',
              messageId: row.id,
            });
          }
        }
        seq.current = Math.max(seq.current, n);
        setMsgs(restored);
        setRestoreError(null);

        if (detail?.currentSessionId) {
          const savedSession = await refresh(detail.currentSessionId);
          if (active) setFinished(savedSession.status === 'completed');
        } else if (initial && source !== null && !restored.some((message) => message.kind === 'plan')) {
          setInput('我想学这段笔记里的核心概念');
        }
      } catch (cause) {
        if (active) setRestoreError(cause instanceof Error ? cause.message : String(cause));
        keepWatching ||= !initial;
      } finally {
        if (active) {
          setRestoring(false);
          if (keepWatching) timer = window.setTimeout(() => void restore(id, false), 1200);
        }
      }
    }
    let sourceForRestore: NoteSource | null = null;
    void restore(conversationId, true);
    return () => { active = false; window.clearTimeout(timer); };
  }, [conversationId, restoreRevision, submittedTurns]);

  const say = useCallback(
    (kind: 'agent' | 'user' | 'system', text: string, tone?: 'ok' | 'warn') => {
      const id = nextId();
      setMsgs((prev) => [...prev, { id, kind, text, tone } as Msg]);
      return persist(kind === 'user' ? 'you' : kind, text, tone === undefined ? undefined : { tone });
    },
    [nextId, persist],
  );

  const sayPlan = useCallback(
    async (goal: string, plan: Plan, usage?: HarnessCall[]) => {
      const saved = conversationId === null ? undefined
        : await appendMessage(conversationId, 'plan', `路径：${goal}`, {
            goal, plan, state: 'pending', restorable: true, usage,
          });
      const id = nextId();
      setMsgs((prev) => [...prev, { id, kind: 'plan', goal, plan, state: 'pending', messageId: saved?.id, usage }]);
      if (saved !== undefined) onConversationTouched();
    },
    [conversationId, nextId, onConversationTouched],
  );

  const patch = useCallback((id: number, update: (m: Msg) => Msg) => {
    setMsgs((prev) => prev.map((m) => (m.id === id ? update(m) : m)));
  }, []);

  function updateScrollPosition() {
    const scroll = scrollRef.current;
    if (scroll === null) return;
    const atBottom = scroll.scrollHeight - scroll.clientHeight - scroll.scrollTop <= 24;
    followLatest.current = atBottom;
    const edge = scroll.getBoundingClientRect().top + scroll.clientHeight * 0.30;
    let current: number | null = null;
    for (const turn of turns) {
      const message = scroll.querySelector(`[data-chat-turn="${turn.id}"]`);
      if (current === null || (message !== null && message.getBoundingClientRect().top <= edge)) current = turn.id;
      else break;
    }
    setActiveTurn(atBottom ? (turns.at(-1)?.id ?? null) : current);
  }

  function jumpToTurn(id: number) {
    const scroll = scrollRef.current;
    const target = scroll?.querySelector(`[data-chat-turn="${id}"]`);
    if (!scroll || !target) return;
    followLatest.current = false;
    setActiveTurn(id);
    const top = scroll.scrollTop + target.getBoundingClientRect().top - scroll.getBoundingClientRect().top;
    scroll.scrollTo({ top: top - 14, behavior: 'auto' });
  }

  useLayoutEffect(() => {
    const scroll = scrollRef.current;
    if (scroll !== null && followLatest.current) {
      scroll.scrollTop = scroll.scrollHeight;
    }
    updateScrollPosition();
  }, [msgs, busy, liveStages, preview]);

  useLayoutEffect(() => {
    const textarea = composerRef.current;
    if (textarea === null) return;
    textarea.style.height = 'auto';
    textarea.style.height = `${textarea.scrollHeight}px`;
  }, [input]);

  const refresh = useCallback(async (sessionId: string) => {
    const s = await getSession(sessionId);
    setSession(s);
    setRecitationId(s.pendingRecitationId ?? null);
    if (s.currentTermId !== undefined) {
      lastTermRef.current = s.currentTermId;
    }
    setTerm(s.currentTermId !== undefined ? await getTerm(s.currentTermId) : null);
    return s;
  }, []);

  const status = session?.currentTermStatus ?? term?.status ?? 'idle';

  useAttachmentStatus(attachments, setAttachments);

  function attach(file: LibraryFile) {
    setPlanNextMessage(false);
    setAttachments((files) => files.some((item) => item.id === file.id) || files.length >= 6 ? files : [...files, file]);
  }

  async function attachUploads(files: File[]) {
    if (uploadingAttachments) {
      setAttachmentError('请等当前文件上传完成后再添加。');
      return;
    }
    if (!conversationId || restoring || busy) {
      setAttachmentError('请等对话准备好后再添加文件。');
      return;
    }
    const available = 6 - attachments.length;
    const errors = files.length > available ? ['每条消息最多附加 6 个文件。'] : [];
    if (available <= 0) {
      setAttachmentError(errors.join('\n'));
      return;
    }
    setUploadingAttachments(true);
    setAttachmentError('');
    for (const file of files.slice(0, available)) {
      try { attach(await uploadLibraryFile(file)); }
      catch (cause) { errors.push(`${file.name} · ${cause instanceof Error ? cause.message : '上传失败'}`); }
    }
    setAttachmentError(errors.join('\n'));
    setUploadingAttachments(false);
  }

  function finishPreview() {
    reasoningText.current = '';
    setReasoning('');
    if (previewFrame.current !== null) cancelAnimationFrame(previewFrame.current);
    previewFrame.current = null;
    previewText.current = '';
    heldPreview.current = false;
    setPreview('');
    setRevisingPreview(false);
  }

  function holdPreview() {
    if (!previewText.current.trim()) {
      finishPreview();
      return;
    }
    heldPreview.current = true;
    setRevisingPreview(true);
  }

  function updatePreview(delta: string | null) {
    if (delta === null) return holdPreview();
    if (heldPreview.current) return;
    previewText.current += delta;
    if (previewFrame.current === null) {
      previewFrame.current = requestAnimationFrame(() => {
        previewFrame.current = null;
        setPreview(previewText.current);
      });
    }
  }

  async function doTeach(termId: string, reteach = false) {
    const id = nextId();
    const ownsTracking = conversationId !== null && !submittedTurns.has(conversationId);
    if (ownsTracking) submittedTurns.add(conversationId);
    setMsgs((prev) => [...prev, { id, kind: 'system', text: '正在准备讲解…', pending: true }]);
    let settled = false;
    let savedExplanation: ReturnType<typeof persist>;
    const startedAt = performance.now();
    const stages: DialogueProgressEvent[] = [];
    let firstTextMs: number | undefined;

    function replaceProgress(message: Msg) {
      patch(id, (current) => current.kind === 'system' && current.pending ? message : current);
    }

    function showFailure(text: string) {
      settled = true;
      finishPreview();
      replaceProgress({ id, kind: 'system', text, tone: 'warn' });
      void persist('system', text, { tone: 'warn' });
    }

    try {
      await teachStream(termId, {
        onStage: (stage) => {
          stages.push(stage);
          setLiveStages([...stages]);
        },
        onReasoning: updateReasoning,
        onPreview: (delta) => {
          if (settled) return;
          if (delta?.trim()) firstTextMs ??= performance.now() - startedAt;
          updatePreview(delta);
        },
        onRetry: () => {
          holdPreview();
          if (!settled) replaceProgress({ id, kind: 'system', text: '正在调整讲解…', pending: true });
        },
        onDone: (result) => {
          if (settled) return;
          settled = true;
          const thinking = reasoningText.current;
          finishPreview();
          const meta = result.newTerms.length > 0
            ? `本段引入新术语：${result.newTerms.join('、')}（已入队）`
            : undefined;
          const references = result.materialReferences;
          const diagram = result.diagram;
          const lessonTermId = termId;
          const usage = recordUsage(result.usage);
          const webReferences = readWebReferences(result.webReferences);
          const libraryReferences = restoredLibraryReferences(result.libraryReferences);
          const webStatus = webLookupStatus(result.toolTrace);
          const elapsedMs = performance.now() - startedAt;
          const progress = { stages, elapsedMs, firstTextMs, receivedMs: elapsedMs, reasoning: thinking };
          replaceProgress({
            id, kind: 'agent', text: result.explanation, meta, references, webReferences, webStatus, diagram, lessonTermId, usage,
            progress, libraryReferences,
          });
          savedExplanation = persist('agent', result.explanation,
            { meta, references, webReferences, libraryReferences, toolTrace: result.toolTrace, diagram, lessonTermId, usage,
              progressStages: stages, progressMs: elapsedMs, firstTextMs });
          void suggestMerges(result.newTerms, result.newTermIds ?? [], termId);
          if (references === undefined && (result.materials ?? []).length > 0) {
            say('system', `参考了你的笔记：${result.materials?.join('、')}`, 'ok');
          }
        },
        onAudit: (suspected) => {
          const auditId = nextId();
          setMsgs((prev) => [...prev, { id: auditId, kind: 'audit', items: suspected }]);
        },
        onError: (code, message, reason) => {
          if (settled) return;
          if (reason === 'TERM_UNDEFINED_USED') {
            showFailure(reteach ? '这次讲解用了路径中还没讲过的术语，可以再次点击「重新讲解」。'
              : '这次讲解反复用了路径中还没讲过的术语。输入「讲」可重试当前节点。');
          } else if (code === 'AGENT_TEACH_UNAVAILABLE') {
            showFailure(reteach ? '教学服务暂时不可用，稍后可重新讲解。' : '教学服务暂时不可用。输入「讲」可重试当前节点。');
          } else if (code === 'STUDY_STATE_CHANGED') {
            showFailure(message);
          } else {
            showFailure('这次没能生成通过检查的讲解，请重试。');
          }
        },
      }, conversationId ?? undefined, nodeModel, reteach);
    } catch {
      if (!settled) showFailure('讲解连接中断，请重试。');
    }
    if (!settled) showFailure('讲解连接中断，请重试。');
    setLiveStages([]);
    await savedExplanation;
    if (ownsTracking) submittedTurns.delete(conversationId);
  }

  /**
   * 讲解引入了新词后，看看它和已有术语是不是同一个（同语言变体，阈值 0.70）。
   * 只提示，绝不自动合并。
   */
  async function suggestMerges(names: string[], ids: string[], selfTermId: string) {
    const found: {
      sourceId: string; sourceName: string; targetId: string; targetName: string; similarity: number;
    }[] = [];
    for (let i = 0; i < ids.length; i++) {
      try {
        const result = await getSimilar(ids[i], 1, 0.7);
        const hit: SimilarTerm | undefined = result.items[0];
        if (hit !== undefined && hit.termId !== selfTermId) {
          found.push({
            sourceId: ids[i],
            sourceName: names[i] ?? hit.display,
            targetId: hit.termId,
            targetName: hit.display,
            similarity: hit.similarity,
          });
        }
      } catch {
        // 相似度不可用（未启用/服务异常）就跳过，不影响学习
      }
    }
    if (found.length === 0) {
      return;
    }
    const id = nextId();
    setMsgs((prev) => [...prev, { id, kind: 'suggest', items: found, resolved: false }]);
  }

  /** 根据用户在对话里的请求生成笔记草稿。 */
  async function draftNote(source: { termId: string } | { conversationId: string; messageId: string }) {
    const scope = 'termId' in source ? source.termId : 'conversation';
    const key = `notes-agent.draft-operation:${conversationId ?? 'current'}:${scope}`;
    try {
      const operationId = sessionStorage.getItem(key) ?? crypto.randomUUID();
      sessionStorage.setItem(key, operationId);
      const draft = 'termId' in source ? await createNoteDraft(source.termId, operationId)
        : await createConversationNoteDraft(source.conversationId, source.messageId, operationId);
      recordUsage(draft.usage);
      const id = nextId();
      setMsgs((prev) => [...prev, {
        id, kind: 'note', noteId: draft.noteId, title: draft.title, body: draft.body, mindMap: draft.mindMap,
        concepts: draft.concepts, relations: draft.relations, state: draft.status === 'active' ? 'adopted' : 'pending',
      } as Msg]);
      sessionStorage.removeItem(key);
    } catch (cause) {
      if (cause instanceof ApiRequestError && cause.code === 'NOTE_DRAFT_REMOVED') {
        sessionStorage.removeItem(key);
        say('system', cause.message, 'warn');
        return;
      }
      const message = cause instanceof ApiRequestError && cause.status < 500
        ? cause.message : '暂时没能获取笔记草稿';
      say('system', `${message}。稍后可以再发一次同样的整理请求。`, 'warn');
    }
  }

  async function adoptDraft(msgId: number, noteId: string) {
    try {
      const result = await adoptNote(noteId);
      patch(msgId, (m) => (m.kind === 'note' ? {
        ...m, state: 'adopted', notebookName: result.notebookName ?? m.notebookName, archiveError: undefined,
      } : m));
      const conflicts = result.conflicts?.length ?? 0;
      say('system',
        `已采用：新建 ${result.createdTerms ?? 0} 个概念、${result.createdEdges ?? 0} 条关系`
          + (conflicts > 0 ? `；${conflicts} 条与已有关系冲突已跳过` : ''), 'ok');
    } catch (cause) {
      const message = cause instanceof ApiRequestError ? cause.message : '暂时无法保存，请重试。';
      patch(msgId, (m) => (m.kind === 'note' ? { ...m, archiveError: `草稿已保留，归档失败。${message}` } : m));
    }
  }

  /** 审计建议的词：登记进待解释队列（存在则复用）。 */
  async function adoptSuspected(name: string) {
    try {
      const existing = await lookupTerm(name);
      const id = existing?.id ?? (await createTerm(name)).id;
      await enqueueTerm(id);
      say('system', `已把「${name}」加入待解释队列。`, 'ok');
    } catch (cause) {
      say('system', `登记失败：${cause instanceof Error ? cause.message : String(cause)}`, 'warn');
    }
  }

  async function doMerge(targetId: string, sourceId: string, msgId: number) {
    try {
      await mergeTerm(targetId, sourceId);
      say('system', '已合并：新词变成了旧词的别名，不再单独学习。', 'ok');
      patch(msgId, (m) => (m.kind === 'suggest' ? { ...m, resolved: true } : m));
    } catch (cause) {
      say('system', `合并失败：${cause instanceof Error ? cause.message : String(cause)}`, 'warn');
    }
  }

  /** 按节点状态决定"要不要讲"——已讲过的不再调 teach（会撞状态机）。 */
  async function enterCurrent(sessionId: string) {
    const { currentTermId } = await refresh(sessionId);
    if (currentTermId === undefined) {
      setFinished(true);
      say('system', '这个目标的全部前置都已确认，学习完成。想深入了解，可以说「展开讲讲…」。', 'ok');
      return;
    }

    let s = (await refresh(sessionId)).currentTermStatus ?? 'queued';
    if (s === 'unknown') {
      await enqueueTerm(currentTermId);
      s = (await refresh(sessionId)).currentTermStatus ?? 'queued';
    }

    if (s === 'queued') {
      await doTeach(currentTermId);
      await refresh(sessionId);
    } else if (s === 'explained') {
      say('system', '这个节点已经讲解过，可以直接复述。', 'warn');
    } else if (s === 'judging') {
      say('system', '上次复述已通过判定，回一句「会了」即可确认。', 'warn');
    } else if (s === 'confirmed') {
      say('system', '这个节点已掌握，回一句「下一个」继续。');
    }
  }

  async function askPlan(goal: string, studyHandoffId?: string) {
    setBusyLabel(planningLabel);
    setLiveStages([]);
    const planConversation = studyHandoffId !== undefined || noteSource !== null
      ? conversationId ?? undefined : undefined;
    const result = await proposeGoal(goal, planConversation, studyHandoffId);
    await sayPlan(goal, result.plan, recordUsage(result.usage));
  }

  async function acceptPlan(id: number, goal: string, plan: Plan, messageId?: string) {
    turnUsage.current = [];
    setBusy(true);
    try {
      const applied = await applyGoal(goal, plan);
      const started = await startSession(applied.goalTermId);
      if (conversationId !== null && messageId !== undefined) {
        await updatePlanState(conversationId, messageId, started.sessionId);
      }
      patch(id, (m) => (m.kind === 'plan' ? { ...m, state: 'done' } : m));
      say(
        'system',
        `已加入图谱（新建 ${applied.createdNodes} 个节点、${applied.createdEdges} 条关系），按顺序开始。`,
        'ok',
      );
      setFinished(false);
      await enterCurrent(started.sessionId);
    } catch (cause) {
      say('system', `应用路径失败：${cause instanceof Error ? cause.message : String(cause)}`, 'warn');
    } finally {
      setBusy(false);
    }
  }

  async function cancelPlan(id: number, messageId?: string) {
    setBusy(true);
    try {
      if (conversationId !== null && messageId !== undefined) {
        await updatePlanState(conversationId, messageId);
      }
      patch(id, (m) => (m.kind === 'plan' ? { ...m, state: 'cancelled' } : m));
      say('system', '好，那就先不排路径。随时说「我想学…」。');
      setFinished(true);
    } catch (cause) {
      say('system', cause instanceof Error ? cause.message : String(cause), 'warn');
    } finally {
      setBusy(false);
    }
  }

  /** 掌握之后自动进入下一个节点（不用再手动输入"下一个"）。 */
  async function advance(sessionId: string) {
    const result = await nextStep(sessionId);
    if (result.completed) {
      setFinished(true);
      say('system', '这个目标的全部前置都已确认，学习完成。想深入了解，可以说「展开讲讲…」。', 'ok');
      return;
    }
    await enterCurrent(sessionId);
  }

  /** 自认掌握（R27）：判定未过时你说了算，但证据标记为 self。 */
  async function doSelfConfirm() {
    if (session?.currentTermId === undefined) {
      return;
    }
    turnUsage.current = [];
    setBusy(true);
    try {
      await selfConfirm(session.currentTermId);
      say('system', '已标记为掌握（自认，无判定证据）。', 'ok');
      await refresh(session.sessionId);
      await advance(session.sessionId);
    } catch (cause) {
      say('system', `自认掌握失败：${cause instanceof Error ? cause.message : String(cause)}`, 'warn');
    } finally {
      setBusy(false);
    }
  }

  async function reteachCurrent() {
    const currentTermId = session?.currentTermId;
    if (busy || restoring || currentTermId === undefined) return;
    turnUsage.current = [];
    setBusy(true);
    try {
      await doTeach(currentTermId, true);
    } finally {
      setBusy(false);
    }
  }

  async function send() {
    const text = input.trim() || (attachments.length ? '请阅读我附上的文件，并概括主要内容。' : '');
    if (text === '' || busy || restoring || uploadingAttachments
        || attachments.some((file) => file.status !== 'ready') || (attachments.length && !conversationId)) {
      return;
    }
    const sentAt = performance.now();
    followLatest.current = true;
    turnUsage.current = [];
    setInput('');
    setAttachments([]);
    setAttachmentError('');
    setPlanNextMessage(false);
    setComposerOptionsOpen(false);
    const tracked = conversationId !== null;
    if (tracked) submittedTurns.add(conversationId);
    const userId = nextId();
    const libraryAttachments = attachments.map(({ id, name }) => ({ id, name }));
    setMsgs((prev) => [...prev, { id: userId, kind: 'user', text, attachments: libraryAttachments }]);
    const savedUserTurn = persist('you', text, libraryAttachments.length ? { libraryAttachments } : undefined);
    setBusy(true);
    let sourceMessageId: string | undefined;
    try {
      if (planNextMessage && conversationId === null) {
        await askPlan(text);
        return;
      }
      const saved = await savedUserTurn;
      sourceMessageId = saved?.id;
      if (libraryAttachments.length && sourceMessageId === undefined) {
        setMsgs((previous) => previous.filter((message) => message.id !== userId));
        setInput(input);
        setAttachments(attachments);
        setAttachmentError('带附件的消息没有保存，请重试');
        return;
      }
      if (planNextMessage && sourceMessageId === undefined) {
        say('system', '这条消息没有保存。请重新开启规划并发送。', 'warn');
        return;
      }

      let recentLessonTerm: string | undefined;
      let previousLessonTerm: string | undefined;
      const currentTerm = session?.currentTermId ?? lastTermRef.current;
      for (let i = msgs.length - 1; i >= 0; i--) {
        const message = msgs[i];
        if (message.kind === 'agent' && message.lessonTermId !== undefined) {
          recentLessonTerm ??= message.lessonTermId;
          if (message.lessonTermId !== (currentTerm ?? recentLessonTerm)) {
            previousLessonTerm = message.lessonTermId;
            break;
          }
        }
      }
      const contextTerm = currentTerm ?? recentLessonTerm;
      const startedAt = performance.now();
      const stages: DialogueProgressEvent[] = [];
      let firstTextMs: number | undefined;
      setBusyLabel(planNextMessage ? planningLabel : thinkingLabel);
      const result = await respondToDialogue(text, conversationId ?? undefined, (stage) => {
        if (stage === 'note') {
          setBusyLabel(draftingLabel);
        } else if (stage === 'plan') {
          setBusyLabel(planningLabel);
        } else {
          stages.push(stage);
          setLiveStages([...stages]);
        }
      }, session?.sessionId, sourceMessageId, planNextMessage ? undefined : nodeModel, planNextMessage || undefined, (delta) => {
        if (delta?.trim()) firstTextMs ??= performance.now() - sentAt;
        updatePreview(delta);
      }, updateReasoning);
      const thinking = reasoningText.current;
      finishPreview();
      if (tracked) submittedTurns.delete(conversationId);
      const receivedAt = performance.now();
      const usage = recordUsage(result.usage);
      setLiveStages([]);
      if (result.action === 'plan') {
        const id = nextId();
        setMsgs((prev) => [...prev, { id, kind: 'plan', state: 'pending', goal: result.goal,
          plan: result.plan, messageId: result.messageId, usage }]);
        if (conversationId !== null) onConversationTouched();
        return;
      }
      if (result.action === 'note') {
        const noteUsage = recordUsage(result.noteUsage) ?? usage;
        if (result.draft) {
          const card = noteCard(nextId(), result.draft, noteUsage);
          setMsgs((prev) => [...prev, card]);
        }
        return;
      }
      if (result.action === 'processing' || result.action === 'failed') {
        setRestoring(true);
        setRestoreRevision((value) => value + 1);
        return;
      }
      if (result.action === 'study') {
        await askPlan(result.goal, result.studyHandoffId);
        return;
      }
      if (result.action === 'reply') {
        const id = nextId();
        const progress = {
          stages, elapsedMs: result.replyReadyMs ?? receivedAt - startedAt, receivedMs: receivedAt - sentAt,
          approach: result.approach, reasoning: thinking, firstTextMs,
        };
        const meta = result.meta ?? (result.toolTrace?.tool === 'search_notes'
          ? noteLookupStatus(result.toolTrace.status) : undefined);
        setMsgs((prev) => [...prev, {
          id, kind: 'agent', text: result.answer, progress, usage, references: result.materialReferences, meta,
          libraryReferences: result.libraryReferences,
          webReferences: readWebReferences(result.webReferences), webStatus: webLookupStatus(result.toolTrace),
        }]);
        if (conversationId !== null) onConversationTouched();
        return;
      }
      const intent = result.studyAction;

      if (intent === 'note_conversation') {
        if (conversationId !== null && saved?.id) {
          setBusyLabel('正在整理笔记和思维导图');
          await draftNote({ conversationId, messageId: saved.id });
        } else {
          say('system', '这条请求没有保存，请重新发送以整理对话笔记。', 'warn');
        }
        return;
      }

      if (intent === 'note_current' || intent === 'note_previous') {
        const source = intent === 'note_previous' ? previousLessonTerm
          : status === 'queued' || status === 'unknown' ? undefined : contextTerm;
        if (source === undefined) {
          say('system', '这段对话还没有可以整理的讲解。学完一个节点后，可以说「帮我把刚才的讲解整理成笔记」。');
        } else {
          setBusyLabel(draftingLabel);
          await draftNote({ termId: source });
        }
        return;
      }

      if (session?.status !== 'active' || session.currentTermId === undefined) {
        say('system', '这个操作需要一个正在学习的节点。');
      } else if (status === 'queued' && intent === 'teach') {
        if (session.currentTermId !== undefined) {
          await doTeach(session.currentTermId);
          await refresh(session.sessionId);
        }
      } else if (status === 'explained' && intent === 'recite') {
        const currentId = session.currentTermId as string;
        setBusyLabel('正在检查复述');
        const result = await restate(currentId, stripPrefix(text), `${currentId}-${Date.now()}`, session.sessionId);
        if (result.status === 'judging') {
          say('system', '判定通过。觉得讲清楚了，就回一句「会了」确认掌握。', 'ok');
        } else if (result.status === 'blocked') {
          say('system', '判定服务不可用，已阻塞（不会假装通过）。', 'warn');
        } else {
          const missing = result.missingElements?.join('、') ?? '';
          say(
            'system',
            `没讲到位${missing === '' ? '' : `：缺 ${missing}`}。只指出缺什么，不补新内容——再试一次。`,
            'warn',
          );
        }
        await refresh(session.sessionId);
      } else if (status === 'judging' && intent === 'confirm') {
        if (recitationId === null) {
          say('system', '暂时找不到通过判定的复述记录，请重新打开此对话。', 'warn');
        } else {
          await confirmMastery(session.currentTermId as string, recitationId);
          setRecitationId(null);
          say('system', '已确认掌握（有复述与判定证据）。', 'ok');
          await refresh(session.sessionId);
          await advance(session.sessionId);
        }
      } else if (status === 'confirmed' && intent === 'advance') {
        const result = await nextStep(session.sessionId);
        if (result.completed) {
          setFinished(true);
          say('system', '这个目标的全部前置都已确认，学习完成。想深入了解，可以说「展开讲讲…」。', 'ok');
        } else {
          await enterCurrent(session.sessionId);
        }
      } else if (status === 'blocked' && intent === 'retry') {
        await retryBlocked(session.currentTermId as string);
        say('system', '已回到待复述，可以再试一次。');
        await refresh(session.sessionId);
      } else {
        say('system', '这个操作现在无法执行。你可以继续提问，或说明你想做什么。');
      }
    } catch (cause) {
      if (sourceMessageId !== undefined && !(cause instanceof ApiRequestError)) {
        setRestoring(true);
        setRestoreRevision((value) => value + 1);
      } else {
        say('system', `出错了：${cause instanceof Error ? cause.message : String(cause)}`, 'warn');
      }
    } finally {
      if (tracked) submittedTurns.delete(conversationId);
      setBusy(false);
      setBusyLabel(undefined);
      setLiveStages([]);
      finishPreview();
    }
  }

  async function retryTurn(message: Extract<Msg, { kind: 'task' }>) {
    if (conversationId === null || busy || restoring) return;
    submittedTurns.add(conversationId);
    setBusy(true);
    const startedAt = performance.now();
    patch(message.id, () => ({ ...message, state: 'running', detail: thinkingLabel, startedAt, stages: [] }));
    try {
      await respondToDialogue(message.text, conversationId, (stage) => {
        patch(message.id, (current) => current.kind !== 'task' ? current
          : stage === 'note' ? { ...current, detail: draftingLabel }
            : stage === 'plan' ? { ...current, detail: planningLabel }
            : { ...current, stages: [...(current.stages ?? []), stage] });
      }, session?.sessionId, message.messageId, undefined, undefined, updatePreview, updateReasoning);
    } catch {
      // Reconcile against the server even if the stream ended before the task.
    } finally {
      submittedTurns.delete(conversationId);
      finishPreview();
      setBusy(false);
      setRestoring(true);
      setRestoreRevision((value) => value + 1);
    }
  }

  const placeholder =
    finished || session === null
      ? '说说你的想法，或直接提问'
      : status === 'explained'
        ? '直接提问、复述，或说「帮我记笔记」'
        : status === 'judging'
          ? '输入「会了」确认掌握'
          : status === 'confirmed'
            ? '输入「下一个」继续'
            : status === 'blocked'
              ? '输入「重试」重新开始判定，或继续提问'
              : '输入「讲」让 Agent 开始讲解';

  const title = term?.names.find((name) => name.kind === 'canonical')?.display
    ?? conversationTitle ?? restoredTitle ?? '新对话';
  const streamingReply = preview.trim() ? (
    <>
      {revisingPreview && <p className="msg-meta" role="status">正在校订，下面是上一稿预览</p>}
      <div aria-busy="true"><Markdown text={preview} /></div>
    </>
  ) : undefined;
  const hasPendingMessage = msgs.some((m) => (m.kind === 'system' && m.pending)
    || (m.kind === 'task' && m.state === 'running'));

  return (
    <div className="chat-page">
      <header className="chat-header">
        <div className="chat-heading">
          {headerStart}
          <h1 className="chat-title" title={title}>{title}</h1>
          {session?.status === 'completed' || (finished && status === 'confirmed')
            ? <span className="badge status-confirmed">学习完成</span>
            : term !== null && STUDY_STAGE[status] && (
              <span className={`badge status-${status}`}>{STUDY_STAGE[status]}</span>
            )}
        </div>
        <div className="chat-header-actions">{headerActions}</div>
      </header>

      <div className="chat-scroll" ref={scrollRef} onScroll={updateScrollPosition}
           tabIndex={0} aria-label="对话消息" role="region">
        {restoring && <p className="muted">正在恢复对话…</p>}
        {restoreError !== null && <p className="error" role="alert">{restoreError}</p>}
        {noteSource !== null && (
          <div className="msg msg-source">
            <div className="msg-body note-source">
              <button className="chip" onClick={() => onOpenNote(noteSource.noteId)}>
                原笔记 · {noteSource.title}
              </button>
              <blockquote>{noteSource.excerpt}</blockquote>
            </div>
          </div>
        )}
        {!restoring && msgs.length === 0 && noteSource === null && (
          <div className="chat-intro">
            <h2>今天想聊点什么？</h2>
            <p>
              聊聊最近发生的事，或者一起理清一个想法。
            </p>
          </div>
        )}

        {msgs.map((m) => {
          if (m.kind === 'task') {
            if (m.state === 'running') {
              return <ThinkingMessage reasoning={reasoning} key={m.id} label={m.detail} startedAt={m.startedAt} stages={m.stages}>
                {streamingReply}
              </ThinkingMessage>;
            }
            return (
              <div key={m.id} className="msg msg-agent">
                <div className="avatar">A</div>
                <div className="thinking-progress">
                  <span role="status">{m.detail}</span>
                  <button className="chip thinking-retry" disabled={busy || restoring} onClick={() => void retryTurn(m)}>
                    重试这条消息
                  </button>
                </div>
              </div>
            );
          }
          if (m.kind === 'note') {
            return (
              <div key={m.id} className="msg msg-agent">
                <div className="avatar">A</div>
                <div className="msg-body plan-card">
                  <div className="plan-head">笔记草稿：{m.title}</div>
                  {m.notebookName && m.state === 'pending' && <p className="muted">目标笔记本 · {m.notebookName}</p>}
                  {m.archiveError && m.state === 'pending' && <p role="alert" className="tone-warn">{m.archiveError}</p>}
                  <Markdown text={m.body} />
                  {m.mindMap && <NoteMindMap map={m.mindMap} />}
                  {m.concepts.length > 0 && (
                    <div className="muted">涉及概念：{m.concepts.join('、')}</div>
                  )}
                  {m.relations.length > 0 && (
                    <div className="muted">关系：{m.relations.join('；')}</div>
                  )}
                  {m.state === 'pending' && (
                    <div className="plan-actions">
                      <button className="primary" disabled={busy}
                              onClick={() => void adoptDraft(m.id, m.noteId)}>
                        采用（存入笔记并加入图谱）
                      </button>
                      <button className="ghost" disabled={busy}
                              onClick={() => patch(m.id, (x) => (x.kind === 'note' ? { ...x, state: 'dismissed' } : x))}>
                        丢弃
                      </button>
                    </div>
                  )}
                  {m.state === 'adopted' && <p className="ok">{m.notebookName ? `已存入「${m.notebookName}」，并加入知识图谱。` : '已存入笔记，并加入知识图谱。'}</p>}
                  {m.state === 'dismissed' && <p className="muted">已丢弃。</p>}
                </div>
              </div>
            );
          }
          if (m.kind === 'audit') {
            return (
              <div key={m.id} className="msg msg-agent">
                <div className="avatar">A</div>
                <div className="msg-body plan-card">
                  <div className="plan-head">这段讲解里可能还引入了这些概念</div>
                  {m.items.map((it) => (
                    <div key={it.name} className="suggest-row">
                      <span>
                        「{it.name}」
                        {it.why !== '' && <span className="muted">　{it.why}</span>}
                      </span>
                      <button
                        className="chip"
                        disabled={busy}
                        onClick={() => void adoptSuspected(it.name)}
                      >
                        + 入队
                      </button>
                    </div>
                  ))}
                  <div className="muted">不处理也没关系——它们只是提示。</div>
                </div>
              </div>
            );
          }
          if (m.kind === 'suggest') {
            return (
              <div key={m.id} className="msg msg-agent">
                <div className="avatar">A</div>
                <div className="msg-body plan-card">
                  <div className="plan-head">这两个可能是同一个概念</div>
                  {m.items.map((it) => (
                    <div key={it.sourceId} className="suggest-row">
                      <span>
                        「{it.sourceName}」和已有的「{it.targetName}」很像（
                        {it.similarity.toFixed(2)}）
                      </span>
                      {!m.resolved && (
                        <button
                          className="chip"
                          disabled={busy}
                          onClick={() => void doMerge(it.targetId, it.sourceId, m.id)}
                        >
                          合并为别名
                        </button>
                      )}
                    </div>
                  ))}
                  <div className="muted">
                    {m.resolved ? '已合并。' : '「分开」就什么都不用做——它们会各自学习。'}
                  </div>
                </div>
              </div>
            );
          }
          if (m.kind === 'plan') {
            return (
              <div key={m.id} className="msg msg-agent">
                <div className="avatar">A</div>
                <div className="msg-body plan-card learning-plan">
                  <h2 className="plan-head">为了学会「{m.plan.goal || m.goal}」</h2>
                  <ol className="plan-order">
                    {m.plan.order.map((name, i) => {
                      const node = m.plan.nodes.find((n) => n.name === name);
                      return (
                        <li key={name}>
                          <span className="plan-index">{i + 1}</span>
                          <strong>{name}</strong>
                          {node?.why ? <span className="plan-why">{node.why}</span> : null}
                          {node?.focus ? <span className="plan-why">重点 · {node.focus}</span> : null}
                          {node?.nextUse ? <span className="plan-why">后续用途 · {node.nextUse}</span> : null}
                        </li>
                      );
                    })}
                  </ol>
                  <details className="plan-details">
                    <summary>查看路径图</summary>
                    <PlanGraph plan={m.plan} />
                  </details>
                  {m.state === 'pending' && (
                    <div className="plan-actions">
                      <button
                        className="primary"
                        disabled={busy}
                        onClick={() => void acceptPlan(m.id, m.goal, m.plan, m.messageId)}
                      >
                        就这样，开始
                      </button>
                      <button className="ghost" disabled={busy} onClick={() => void cancelPlan(m.id, m.messageId)}>
                        先等等
                      </button>
                    </div>
                  )}
                  {m.state === 'done' && <p className="ok">已加入图谱。</p>}
                  {m.state === 'cancelled' && <p className="muted">未采用。</p>}
                </div>
              </div>
            );
          }

          if (m.kind === 'system' && m.pending) {
            return <ThinkingMessage reasoning={reasoning} key={m.id} label={m.text} stages={liveStages}>
              {streamingReply}
            </ThinkingMessage>;
          }
          return (
            <div key={m.id} className={`msg msg-${m.kind}`} data-chat-turn={m.kind === 'user' ? m.id : undefined}>
              {m.kind !== 'system' && (
                <div className="avatar">{m.kind === 'agent' ? 'A' : '你'}</div>
              )}
              <div className={`msg-body ${m.kind === 'system' && m.tone !== undefined ? `tone-${m.tone}` : ''}`}>
                {m.kind === 'agent' && m.progress !== undefined && <CompletedProgress progress={m.progress} usage={m.usage} />}
                {m.kind === 'agent' && <ContextReport calls={m.usage} />}
                {m.kind === 'system' ? (
                  <div className="msg-system">{m.text}</div>
                ) : m.kind === 'agent' ? (
                  m.diagram && !m.diagram.inline ? (
                    <>
                      <section className="teaching-diagram" aria-label="知识地图">
                        <h3>知识地图</h3>
                        <Markdown text={m.diagram.knowledgeMap} />
                      </section>
                      <section className="teaching-diagram" aria-label="机制图">
                        <h3>机制图</h3>
                        <ol>
                          {m.diagram.mechanismSteps.map((step) => (
                            <li key={step.id} data-teaching-step={step.id}>
                              <Markdown text={step.text} />
                            </li>
                          ))}
                        </ol>
                      </section>
                      <Markdown text={m.diagram.commentary} />
                    </>
                  ) : <Markdown text={m.text} />
                ) : (
                  <>
                    {!!m.attachments?.length && (
                      <div className="chat-message-attachments">
                        {m.attachments.map((file) => <ChatAttachment key={file.id} file={file}
                          onOpen={() => onOpenLibrary(file.id)} />)}
                      </div>
                    )}
                    {m.text}
                  </>
                )}
                {m.kind === 'agent' && (m.references?.length ?? 0) > 0 && (
                  <div className="msg-meta note-references">
                    <span>参考笔记</span>
                    {m.references?.map((ref) => (
                      <button key={ref.noteId} className="chip" onClick={() => onOpenNote(ref.noteId)}>
                        {ref.title}
                      </button>
                    ))}
                  </div>
                )}
                {m.kind === 'agent' && !!m.libraryReferences?.length && (
                  <div className="msg-meta note-references">
                    <span>读取资料</span>
                    {m.libraryReferences.map((ref) => <button type="button" className="chip" key={`${ref.fileId}:${ref.page}`}
                      onClick={() => onOpenLibrary(ref.fileId, ref.page)}>{ref.name} · 第 {ref.page} 页</button>)}
                  </div>
                )}
                {m.kind === 'agent' && m.meta !== undefined && (
                  <div className="msg-meta">{m.meta}</div>
                )}
                {m.kind === 'agent' && (m.webReferences?.length ?? 0) > 0 && (
                  <div className="msg-meta note-references web-references">
                    <span>网页检索来源</span>
                    {m.webReferences?.map((ref) => (
                      <a key={ref.url} className="chip" href={ref.url} target="_blank" rel="noopener noreferrer">
                        {ref.title}
                      </a>
                    ))}
                  </div>
                )}
                {m.kind === 'agent' && m.webStatus && <div className="msg-meta">{m.webStatus}</div>}
              </div>
            </div>
          );
        })}
        {(sending || streamingReply) && !hasPendingMessage && (
          <ThinkingMessage reasoning={reasoning} label={busyLabel ?? thinkingLabel} stages={liveStages}>{streamingReply}</ThinkingMessage>
        )}
      </div>

      {turns.length > 1 && (
        <nav className="chat-turns" aria-label="消息导航">
          {turns.map(({ id, text }, index) => (
            <button key={id} type="button" className="chat-turn"
                    aria-label={`第 ${index + 1} 条提问`}
                    aria-current={id === activeTurn ? 'location' : undefined}
                    title={text.replace(/\s+/g, ' ').slice(0, 72)}
                    onClick={() => jumpToTurn(id)} />
          ))}
        </nav>
      )}

      <div className="chat-footer">
        {attachmentPicker && <LibraryPicker onPick={(file) => { attach(file); setAttachmentPicker(false); }}
          onClose={() => setAttachmentPicker(false)} />}
        <input type="file" hidden multiple ref={attachmentInput} accept={LIBRARY_FILE_ACCEPT} onChange={(event) => {
          const files = Array.from(event.currentTarget.files ?? []);
          event.currentTarget.value = '';
          if (files.length) void attachUploads(files);
        }} />
        <div className="quick-actions">
          {(status === 'explained' || status === 'blocked') && (
            <button className="chip" disabled={busy} onClick={() => void doSelfConfirm()}>
              我确实懂了（自认掌握）
            </button>
          )}
          {status === 'explained' && session?.currentTermId && (
            <button className="chip" disabled={busy || restoring} onClick={() => void reteachCurrent()}>
              重新讲解
            </button>
          )}
          {status === 'judging' && (
            <button className="chip stage-action" disabled={busy || recitationId === null}
                    onClick={() => setInput('会了')}>
              判定已通过 → 回「会了」确认
            </button>
          )}
          {(status === 'queued' || status === 'explained') && (
            <button className="chip" disabled={busy} onClick={() => setFinished(true)}>
              先不学了
            </button>
          )}
        </div>

        <div className={`chat-input${attachments.length || uploadingAttachments || attachmentError ? ' chat-input-with-files' : ''}`}>
          {(attachments.length > 0 || uploadingAttachments || attachmentError) && <div className="chat-document-attachments">
            {attachments.map((file) => <ChatAttachment key={file.id} file={file}
              status={filing(file) ? '解析中' : file.status === 'failed' ? '解析失败' : undefined}
              onOpen={() => onOpenLibrary(file.id)}
              onRemove={() => setAttachments((files) => files.filter((item) => item.id !== file.id))} />)}
            {uploadingAttachments && <span role="status" className="muted">正在上传…</span>}
            {attachmentError && <span role="alert" className="tone-warn">{attachmentError}</span>}
          </div>}
          <div className="chat-input-options"
               onBlur={(event) => {
                 if (!event.currentTarget.contains(event.relatedTarget)) setComposerOptionsOpen(false);
               }}
               onKeyDown={(event) => {
                 if (event.key === 'Escape' && composerOptionsOpen) {
                   setComposerOptionsOpen(false);
                   event.currentTarget.querySelector('button')?.focus();
                 }
               }}>
            <button type="button" className="chat-options-toggle" aria-label="对话选项"
                    aria-expanded={composerOptionsOpen} disabled={restoring || busy}
                    onClick={() => setComposerOptionsOpen((open) => !open)}>
              <Plus size={18} strokeWidth={1.7} aria-hidden="true" />{planNextMessage && <span>规划</span>}
            </button>
            {composerOptionsOpen && (
              <div className="chat-options-panel" role="group" aria-label="对话操作">
                <button type="button" disabled={!conversationId || uploadingAttachments || attachments.length >= 6}
                  onClick={() => { setComposerOptionsOpen(false); attachmentInput.current?.click(); }}>
                  <ComposerIcon kind="attach" />上传并附加文件
                </button>
                <button type="button" disabled={!conversationId || uploadingAttachments || attachments.length >= 6}
                  onClick={() => { setComposerOptionsOpen(false); setAttachmentPicker(true); }}>
                  <ComposerIcon kind="library" />从知识库选择
                </button>
                <button type="button" disabled={attachments.length > 0} onClick={() => {
                  setPlanNextMessage((active) => !active);
                  setComposerOptionsOpen(false);
                  composerRef.current?.focus();
                }}><ComposerIcon kind="plan" />{planNextMessage ? '取消规划模式' : '开启学习规划'}</button>
              </div>
            )}
          </div>
          <textarea
            ref={composerRef}
            rows={1}
            aria-label="消息输入"
            value={input}
            placeholder={planNextMessage ? '输入想规划的学习主题' : placeholder}
            onChange={(e) => setInput(e.target.value)}
            onPaste={(event) => {
              const files = filesFromClipboard(event.clipboardData);
              if (!files.length) return;
              event.preventDefault();
              void attachUploads(files);
            }}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                e.preventDefault();
                void send();
              }
            }}
          />
          <NodeModelPicker settings={nodeModel} onChange={setNodeModel} disabled={restoring || busy} />
          <VoiceInput disabled={restoring || busy}
            onText={(text) => setInput((draft) => draft ? `${draft.trimEnd()} ${text}` : text)} />
          <button className="primary chat-send" aria-label="发送" title="发送"
                  disabled={restoring || busy || uploadingAttachments || attachments.some((file) => file.status !== 'ready')
                    || (!input.trim() && attachments.length === 0)} onClick={() => void send()}>
            <ArrowUp size={19} strokeWidth={1.9} aria-hidden="true" />
          </button>
        </div>
        {latestUsage && <HarnessUsage calls={latestUsage} />}
      </div>
    </div>
  );
}
