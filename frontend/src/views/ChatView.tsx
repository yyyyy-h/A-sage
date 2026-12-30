import { ExecutionTrace } from './ExecutionTrace';
import { ContextReport } from '../components/ContextReport';
import { ThinkingIcon, ProgressTimeline, formatDuration } from '../components/ProgressTimeline';
import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { ArrowUp, Check, FolderOpen, Paperclip, Plus } from 'lucide-react';
import {
  appendMessage,
  adoptNote,
  ApiRequestError,
  createConversationNoteDraft,
  getConversation,
  respondToDialogue,
  listMessages,
  isDialogueStage,
  isDialogueProgressEvent,
  readDialogueToolResult,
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
  type StoredMessage,
  type TeachingDiagram,
  type WebReference,
} from '../api/client';
import HarnessUsage, { readHarnessUsage } from '../components/HarnessUsage';
import Markdown from '../components/Markdown';
import NoteMindMap from '../components/NoteMindMap';
import NodeModelPicker, { readNodeModel } from '../components/NodeModelPicker';
import ChatAttachment from '../components/ChatAttachment';
import { filesFromClipboard, filing, useAttachmentStatus } from '../components/chat-attachments';
import VoiceInput from '../components/VoiceInput';
import { LIBRARY_FILE_ACCEPT, LibraryPicker } from './LibraryView';

type Attachment = Pick<LibraryFile, 'id' | 'name'>;

function ComposerIcon({ kind }: { kind: 'attach' | 'library' }) {
  const Icon = { attach: Paperclip, library: FolderOpen }[kind];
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
  | { id: number; kind: 'agent'; text: string; traceId?: string; meta?: string; references?: NoteReference[];
      webReferences?: WebReference[]; webStatus?: string; libraryReferences?: LibraryReference[];
      diagram?: TeachingDiagram; progress?: DialogueProgress; usage?: HarnessCall[] }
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
  planner: { label: '梳理问题', detail: '结合当前对话确定回应重点。' },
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

function ThinkingMessage({ traceId, label, stages = [], startedAt, children, reasoning }: {
  traceId?: string; label: string; stages?: DialogueProgressEvent[]; startedAt?: number; children?: ReactNode; reasoning?: string;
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
          <ExecutionTrace kind="dialogue" id={traceId} active />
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

function CompletedProgress({ traceId, onContinue, progress, usage = [] }: { traceId?: string; onContinue?: () => void; progress: DialogueProgress; usage?: HarnessCall[] }) {
  const timings = dialogueTimings(usage);
  const stages = timings.length ? progress.stages.filter(event => event.startsWith('context:') || event.startsWith('approach:')) : progress.stages;
  return (
    <details className="thinking-summary">
      <summary><Check className="thinking-icon" aria-hidden="true" />已完成处理 · {formatDuration(progress.elapsedMs)}</summary>
      <ExecutionTrace kind="dialogue" id={traceId} onContinue={onContinue} />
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

export type OpeningMessage = { text: string; attachments: LibraryFile[] };

export default function ChatView({
  onStart,
  opening, onOpeningConsumed,
  conversationId,
  submittedTurns,
  conversationTitle,
  headerStart,
  headerActions,
  onConversationTouched,
  onOpenNote,
  onOpenLibrary,
}: {
  opening?: OpeningMessage;
  onStart: (text: string, attachments: LibraryFile[]) => Promise<void>;
  onOpeningConsumed?: () => void;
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
  const [input, setInput] = useState(opening?.text ?? '');
  const pendingOpening = useRef(opening);
  const [nodeModel, setNodeModel] = useState(readNodeModel);
  const [composerOptionsOpen, setComposerOptionsOpen] = useState(false);
  const [attachmentPicker, setAttachmentPicker] = useState(false);
  const [attachments, setAttachments] = useState<LibraryFile[]>(opening?.attachments ?? []);
  const [uploadingAttachments, setUploadingAttachments] = useState(false);
  const [attachmentError, setAttachmentError] = useState('');
  const attachmentInput = useRef<HTMLInputElement>(null);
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
  const [traceId, setTraceId] = useState<string>();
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
  const seq = useRef(0);
  const scrollRef = useRef<HTMLDivElement>(null);
  const composerRef = useRef<HTMLTextAreaElement>(null);
  const followLatest = useRef(true);
  const [activeTurn, setActiveTurn] = useState<number | null>(null);
  const [recentUsage, setRecentUsage] = useState<HarnessCall[]>();
  const turnUsage = useRef<HarnessCall[]>([]);
  const latestUsage = recentUsage ?? msgs.slice().reverse().flatMap((message) =>
    (message.kind === 'agent' || message.kind === 'note') && message.usage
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
    let restoreFailures = 0;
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
                  : task.stage === 'note' ? draftingLabel : thinkingLabel,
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
              traceId: typeof meta?.traceId === 'string' ? meta.traceId : undefined,
              text: row.content,
              meta: typeof meta?.meta === 'string' ? meta.meta
                : (meta?.toolTrace as { tool?: unknown; status?: unknown } | undefined)?.tool === 'search_notes'
                  ? noteLookupStatus((meta?.toolTrace as { status?: unknown }).status) : undefined,
              references: Array.isArray(meta?.references) ? meta.references as NoteReference[] : undefined,
              webReferences: readWebReferences(meta?.webReferences),
              libraryReferences: restoredLibraryReferences(meta?.libraryReferences),
              webStatus: webLookupStatus(meta?.toolTrace),
              diagram: readTeachingDiagram(meta?.diagram),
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
            restored.push({ id: n, kind: 'system', text: row.content });
          }
        }
        seq.current = Math.max(seq.current, n);
        restoreFailures = 0;
        setMsgs(restored);
        setRestoreError(null);

      } catch (cause) {
        if (active) setRestoreError(cause instanceof Error ? cause.message : String(cause));
        restoreFailures++;
        keepWatching = restoreFailures <= 5 && (!(cause instanceof ApiRequestError)
          || cause.status >= 500 || cause.status === 408);
      } finally {
        if (active) {
          setRestoring(false);
          if (keepWatching) timer = window.setTimeout(() => void restore(id, initial && restoreFailures > 0),
            Math.min(9600, 1200 * 2 ** Math.max(0, restoreFailures - 1)));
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

  useAttachmentStatus(attachments, setAttachments);

  function attach(file: LibraryFile) {
    setAttachments((files) => files.some((item) => item.id === file.id) || files.length >= 6 ? files : [...files, file]);
  }

  async function attachUploads(files: File[]) {
    if (uploadingAttachments) {
      setAttachmentError('请等当前文件上传完成后再添加。');
      return;
    }
    if (restoring || busy) {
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

  async function draftNote(source: { conversationId: string; messageId: string }) {
    const scope = 'conversation';
    const key = `notes-agent.draft-operation:${conversationId ?? 'current'}:${scope}`;
    try {
      const operationId = sessionStorage.getItem(key) ?? crypto.randomUUID();
      sessionStorage.setItem(key, operationId);
      const draft = await createConversationNoteDraft(source.conversationId, source.messageId, operationId);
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

  useEffect(() => {
    if (!pendingOpening.current || restoring) return;
    const { text } = pendingOpening.current;
    pendingOpening.current = undefined;
    onOpeningConsumed?.();
    if (!restoreError && !msgs.length && input === text) void send();
  }, [restoring, restoreError, msgs, input, onOpeningConsumed]);

  async function send() {
    const text = input.trim() || (attachments.length ? '请阅读我附上的文件，并概括主要内容。' : '');
    if (text === '' || busy || restoring || uploadingAttachments
        || attachments.some((file) => file.status !== 'ready')) {
      return;
    }
    if (!conversationId) {
      setBusy(true);
      setAttachmentError('');
      try {
        await onStart(text, attachments);
      } catch {
        setAttachmentError('暂时无法创建对话，请重试。');
      } finally {
        setBusy(false);
      }
      return;
    }
    const sentAt = performance.now();
    followLatest.current = true;
    turnUsage.current = [];
    setInput('');
    setAttachments([]);
    setAttachmentError('');
    setComposerOptionsOpen(false);
    submittedTurns.add(conversationId);
    const userId = nextId();
    const libraryAttachments = attachments.map(({ id, name }) => ({ id, name }));
    setMsgs((prev) => [...prev, { id: userId, kind: 'user', text, attachments: libraryAttachments }]);
    const savedUserTurn = persist('you', text, libraryAttachments.length ? { libraryAttachments } : undefined);
    setBusy(true);
    let sourceMessageId: string | undefined;
    try {
      const saved = await savedUserTurn;
      sourceMessageId = saved?.id;
      setTraceId(sourceMessageId);
      if (libraryAttachments.length && sourceMessageId === undefined) {
        setMsgs((previous) => previous.filter((message) => message.id !== userId));
        setInput(input);
        setAttachments(attachments);
        setAttachmentError('带附件的消息没有保存，请重试');
        return;
      }
      const startedAt = performance.now();
      const stages: DialogueProgressEvent[] = [];
      let firstTextMs: number | undefined;
      setBusyLabel(thinkingLabel);
      const result = await respondToDialogue(text, conversationId ?? undefined, (stage) => {
        if (stage === 'note') {
          setBusyLabel(draftingLabel);
        } else {
          stages.push(stage);
          setLiveStages([...stages]);
        }
      }, sourceMessageId, nodeModel, (delta) => {
        if (delta?.trim()) firstTextMs ??= performance.now() - sentAt;
        updatePreview(delta);
      }, updateReasoning);
      const thinking = reasoningText.current;
      finishPreview();
      setTraceId(undefined);
      submittedTurns.delete(conversationId);
      const receivedAt = performance.now();
      const usage = recordUsage(result.usage);
      setLiveStages([]);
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
      if (result.action === 'reply') {
        const id = nextId();
        const progress = {
          stages, elapsedMs: result.replyReadyMs ?? receivedAt - startedAt, receivedMs: receivedAt - sentAt,
          approach: result.approach, reasoning: thinking, firstTextMs,
        };
        const meta = result.meta ?? (result.toolTrace?.tool === 'search_notes'
          ? noteLookupStatus(result.toolTrace.status) : undefined);
        setMsgs((prev) => [...prev, {
          id, kind: 'agent', traceId: sourceMessageId, text: result.answer, progress, usage, references: result.materialReferences, meta,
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

    } catch (cause) {
      if (sourceMessageId !== undefined && !(cause instanceof ApiRequestError)) {
        setRestoring(true);
        setRestoreRevision((value) => value + 1);
      } else {
        say('system', `出错了：${cause instanceof Error ? cause.message : String(cause)}`, 'warn');
      }
    } finally {
      setTraceId(undefined);
      submittedTurns.delete(conversationId);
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
            : { ...current, stages: [...(current.stages ?? []), stage] });
      }, message.messageId, undefined, updatePreview, updateReasoning);
    } catch {
      // Reconcile against the server even if the stream ended before the task.
    } finally {
      setTraceId(undefined);
      submittedTurns.delete(conversationId);
      finishPreview();
      setBusy(false);
      setRestoring(true);
      setRestoreRevision((value) => value + 1);
    }
  }

  const placeholder = '说说你的想法，或直接提问';
  const title = conversationTitle ?? restoredTitle ?? '新对话';
  const streamingReply = preview.trim() ? (
    <>
      {revisingPreview && <p className="msg-meta" role="status">正在校订，下面是上一稿预览</p>}
      <div className="streaming-reply" aria-busy="true"><Markdown text={preview} /></div>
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
              return <ThinkingMessage traceId={m.messageId} reasoning={reasoning} key={m.id} label={m.detail} startedAt={m.startedAt} stages={m.stages}>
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
          if (m.kind === 'system' && m.pending) {
            return <ThinkingMessage traceId={traceId} reasoning={reasoning} key={m.id} label={m.text} stages={liveStages}>
              {streamingReply}
            </ThinkingMessage>;
          }
          return (
            <div key={m.id} className={`msg msg-${m.kind}`} data-chat-turn={m.kind === 'user' ? m.id : undefined}>
              {m.kind !== 'system' && (
                <div className="avatar">{m.kind === 'agent' ? 'A' : '你'}</div>
              )}
              <div className={`msg-body ${m.kind === 'system' && m.tone !== undefined ? `tone-${m.tone}` : ''}`}>
                {m.kind === 'agent' && m.progress !== undefined && <CompletedProgress traceId={m.traceId} onContinue={busy || input.trim() || m !== msgs.at(-1) ? undefined : () => {
                  setInput('请结合上一轮的进度，继续完成剩余任务。');
                  composerRef.current?.focus();
                }} progress={m.progress} usage={m.usage} />}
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
          <ThinkingMessage traceId={traceId} reasoning={reasoning} label={busyLabel ?? thinkingLabel} stages={liveStages}>{streamingReply}</ThinkingMessage>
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
              <Plus size={18} strokeWidth={1.7} aria-hidden="true" />
            </button>
            {composerOptionsOpen && (
              <div className="chat-options-panel" role="group" aria-label="对话操作">
                <button type="button" disabled={restoring || uploadingAttachments || attachments.length >= 6}
                  onClick={() => { setComposerOptionsOpen(false); attachmentInput.current?.click(); }}>
                  <ComposerIcon kind="attach" />上传并附加文件
                </button>
                <button type="button" disabled={restoring || uploadingAttachments || attachments.length >= 6}
                  onClick={() => { setComposerOptionsOpen(false); setAttachmentPicker(true); }}>
                  <ComposerIcon kind="library" />从知识库选择
                </button>
              </div>
            )}
          </div>
          <textarea
            ref={composerRef}
            rows={1}
            aria-label="消息输入"
            value={input}
            placeholder={placeholder}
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
