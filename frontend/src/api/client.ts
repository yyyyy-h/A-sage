export class ApiRequestError extends Error {
  readonly code: string;
  readonly status: number;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

export function notifySessionChange() {
  localStorage.setItem('notes-agent.session-change', String(Date.now()));
}

export function watchSession() {
  const sync = (event: StorageEvent) => {
    if (event.key === 'notes-agent.session-change') window.location.reload();
  };
  window.addEventListener('storage', sync);
  return () => window.removeEventListener('storage', sync);
}

export async function api<T>(path: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers);
  headers.set('Accept', 'application/json');
  if (init.body !== undefined && !(init.body instanceof FormData)) {
    headers.set('Content-Type', 'application/json');
  }
  headers.set('X-Notes-Session', 'cookie');

  const response = await fetch(path, { ...init, headers });

  if (response.status === 204) {
    return undefined as T;
  }

  const text = await response.text();
  const parsed = text === '' ? null : (JSON.parse(text) as unknown);

  if (!response.ok) {
    const body = (parsed ?? {}) as { code?: string; message?: string };
    if (response.status === 401 && body.code === 'AUTH_REQUIRED' && !path.startsWith('/api/auth/')) {
      window.location.reload();
    }
    throw new ApiRequestError(
      response.status,
      body.code ?? 'UNKNOWN',
      body.message ?? `HTTP ${response.status}`,
    );
  }
  return parsed as T;
}

export const isDialogueStage = (value: unknown): value is DialogueStage =>
  value === 'planner' || value === 'profile_recall' || value === 'node' || value === 'compression'
  || value === 'web_search' || value === 'search_notes' || value === 'read_notes' || value === 'search_context' || value === 'lookup_prerequisite'
  || value === 'search_library' || value === 'read_library';
type ModelStage = 'planner' | 'profile_recall' | 'node' | 'compression';
export type DialogueToolStage = 'web_search' | 'search_notes' | 'read_notes' | 'search_context' | 'lookup_prerequisite'
  | 'search_library' | 'read_library';
export type DialogueStage = ModelStage | DialogueToolStage;
type ToolOutcome = 'ok' | 'empty' | 'timeout' | 'error';
export type DialogueProgressEvent = DialogueStage | `approach:${string}` | `context:${number}:${number}` | `${DialogueToolStage}:${ToolOutcome}:${number}`;

const toolResultPattern = /^(web_search|search_notes|read_notes|search_library|read_library|search_context|lookup_prerequisite):(ok|empty|timeout|error):([0-9]{1,5})$/;

export const isDialogueProgressEvent = (value: unknown): value is DialogueProgressEvent =>
  isDialogueStage(value) || (typeof value === 'string' && (toolResultPattern.test(value) || /^approach:.{1,180}$/u.test(value) || /^context:\d{1,5}:\d{1,5}$/.test(value)));

export function readDialogueToolResult(event: DialogueProgressEvent) {
  const match = toolResultPattern.exec(event);
  return match ? { stage: match[1] as DialogueToolStage, status: match[2] as ToolOutcome, count: Number(match[3]) } : undefined;
}
export type StudyAction = 'recite' | 'note_current' | 'note_previous' | 'note_conversation' | 'teach' | 'confirm' | 'advance' | 'retry';
export type LearningPreferences = { structure: string; examples: string; pace: string };
export type LearningPreferenceSuggestion = {
  field: keyof LearningPreferences; text: string; conversations: number; evidence: string[];
};
export const getLearningPreferences = () => api<LearningPreferences>('/api/learning-preferences');
export const getLearningPreferenceSuggestions = () =>
  api<LearningPreferenceSuggestion[]>('/api/learning-preferences/suggestions');
export const saveLearningPreferences = (preferences: LearningPreferences) =>
  api<LearningPreferences>('/api/learning-preferences', { method: 'PUT', body: JSON.stringify(preferences) });

export type HarnessCall = {
  role: ModelStage | 'intent' | 'note' | 'study_plan';
  status?: string;
  elapsed_ms?: number;
  attempt?: number;
  tokens_in: number;
  tokens_out: number;
  cached_tokens?: number | null;
  context?: {
    budget: number;
    system_tokens: number;
    context_tokens: number;
    history_tokens: number;
    history_truncated?: boolean;
    sources?: Record<string, number>;
    window?: number;
    output_reserve?: number;
    omitted?: number;
    observations?: { date: string; source: string; preliminary: boolean }[];
    first_content_ms?: number;
    tool_call?: { tool: string; elapsedMs: number; status?: string; resultCount?: number };
    learning_preferences_applied?: boolean;
    intent_revision?: { version: number };
    node_understanding?: {
      read_version?: number;
      saved_version?: number;
      status?: 'saved' | 'conflict' | 'degraded';
    };
    memory?: {
      status: 'idle' | 'compacted' | 'degraded';
      compacted_messages?: number;
      recalled_message_ids?: string[];
    };
  };
};

type DialogueReply = (
  { action: 'reply'; answer: string; materialReferences?: NoteReference[]; webReferences?: WebReference[];
    libraryReferences?: LibraryReference[]; meta?: string; approach?: string; replyReadyMs?: number;
    toolTrace?: { tool: string; status: string } }
  | { action: 'study'; goal: string; studyHandoffId?: string }
  | { action: 'plan'; goal: string; plan: Plan; messageId: string }
  | { action: 'workflow'; studyAction: StudyAction }
  | { action: 'note'; draft?: NoteDraft; noteUsage?: HarnessCall[] }
  | { action: 'processing' }
  | { action: 'failed'; message: string }
) & { usage?: HarnessCall[] };

export type NodeModelSettings = {
  model: 'deepseek-flash' | 'deepseek-v4-pro';
  thinking: boolean;
  temperature: number;
  reasoningEffort: 'low' | 'high' | 'max';
};

export async function respondToDialogue(text: string, conversationId: string | undefined,
                                        onStage: (stage: DialogueProgressEvent | 'note' | 'plan') => void,
                                        sessionId?: string, sourceMessageId?: string,
                                        nodeModel?: NodeModelSettings, planning?: boolean,
                                        onPreview?: (delta: string | null) => void,
                                        onReasoning?: (text: string) => void): Promise<DialogueReply> {
  const headers = new Headers({ Accept: 'text/event-stream', 'Content-Type': 'application/json' });
  headers.set('X-Notes-Session', 'cookie');
  const response = await fetch('/api/conversations/respond/stream', {
    method: 'POST',
    headers,
    body: JSON.stringify({ text, conversationId, sessionId, sourceMessageId, nodeModel, planning,
      timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone }),
  });
  if (!response.ok) {
    const error = await response.json().catch(() => ({})) as { code?: string; message?: string };
    throw new ApiRequestError(response.status, error.code ?? 'DIALOGUE_UNAVAILABLE',
      error.message ?? '对话服务暂时不可用，请稍后重试');
  }
  let reply: DialogueReply | undefined;
  await readEventStream(response, (event, data) => {
    const payload: unknown = JSON.parse(data);
    if (event === 'stage' && (payload === 'note' || payload === 'plan' || isDialogueProgressEvent(payload))) onStage(payload);
    if (event === 'reasoning' && typeof payload === 'string') onReasoning?.(payload);
    if (event === 'delta' && typeof payload === 'string') onPreview?.(payload);
    if (event === 'preview-reset') onPreview?.(null);
    if (event === 'done') reply = payload as DialogueReply;
    if (event === 'error') {
      const error = payload as { code: string; message: string; status?: number };
      throw new ApiRequestError(error.status ?? 503, error.code, error.message);
    }
  });
  if (reply === undefined) throw new Error('对话连接已中断，请重试');
  return reply;
}

// ---------- 类型 ----------

export type TermName = { display: string; kind: string };

export type Term = {
  id: string;
  status: string;
  definition: string | null;
  names: TermName[];
};

export type Session = {
  sessionId: string;
  targetTermId: string;
  status: string;
  currentTermId?: string;
  currentTermStatus?: string;
  pendingRecitationId?: string;
};

export type ActionRequired = 'confirm_mastery' | 'revise';

export type StudyResult = {
  termId: string;
  status: string;
  recitationId?: string;
  userActionRequired?: ActionRequired;
  missingElements?: string[];
};

// ---------- 接口 ----------

export const login = (username: string, password: string) =>
  api<{ expiresAt: string; user: { id: string; username: string } }>('/api/auth/login', {
    method: 'POST',
    body: JSON.stringify({ username, password }),
  });

export const getCurrentUser = () => api<{ username: string }>('/api/auth/me');

export type AccountDeepSeekStatus = {
  available: boolean;
  configured: boolean;
  enabled: boolean;
  model: NodeModelSettings['model'];
  baseUrl: string;
};
const accountDeepSeekPath = '/api/account/deepseek';
export const getAccountDeepSeek = () => api<AccountDeepSeekStatus>(accountDeepSeekPath);
export const saveAccountDeepSeek = (config: { model: AccountDeepSeekStatus['model']; enabled: boolean; apiKey?: string }) =>
  api<AccountDeepSeekStatus>(accountDeepSeekPath, { method: 'PUT', body: JSON.stringify(config) });
export const deleteAccountDeepSeek = () => api<AccountDeepSeekStatus>(accountDeepSeekPath, { method: 'DELETE' });
export const testAccountDeepSeek = () => api<{ ok: boolean }>(accountDeepSeekPath + '/test', { method: 'POST' });

export const listTerms = () => api<{ items: Term[]; total: number }>('/api/terms');

export const getTerm = (id: string) => api<Term>(`/api/terms/${id}`);

/** 按名字查术语；没找到返回 null（聊天入口据此决定是否创建）。 */
export async function lookupTerm(name: string): Promise<Term | null> {
  try {
    return await api<Term>(`/api/terms/lookup?name=${encodeURIComponent(name)}`);
  } catch (error) {
    if (error instanceof ApiRequestError && error.status === 404) {
      return null;
    }
    throw error;
  }
}

export const createTerm = (name: string) =>
  api<Term>('/api/terms', { method: 'POST', body: JSON.stringify({ name }) });

export const enqueueTerm = (termId: string) =>
  api<unknown>('/api/queue', { method: 'POST', body: JSON.stringify({ termId }) });

export const startSession = (targetTermId: string) =>
  api<Session>('/api/sessions', { method: 'POST', body: JSON.stringify({ targetTermId }) });

export const getSession = (id: string) => api<Session>(`/api/sessions/${id}`);

export const nextStep = (id: string) =>
  api<{ completed: boolean; currentTermId?: string }>(`/api/sessions/${id}/next`, {
    method: 'POST',
  });

export const explain = (
  termId: string,
  text: string,
  newTerms: { name: string }[],
) =>
  api<{ status: string; newTermCount: number }>(`/api/terms/${termId}/explain`, {
    method: 'POST',
    body: JSON.stringify({ text, newTerms }),
  });

/** 让 Agent 讲解：模型生成 → 内核校验 → 不合格会带原因重试。 */
export const teach = (termId: string) =>
  api<{
    status: string;
    explanation: string;
    newTerms: string[];
    newTermCount: number;
    agentAttempts: number;
  }>(`/api/terms/${termId}/teach`, { method: 'POST' });

export type TeachingDiagram = {
  knowledgeMap: string;
  mechanismSteps: { id: string; text: string }[];
  commentary: string;
  inline?: boolean;
};

export function readTeachingDiagram(value: unknown): TeachingDiagram | undefined {
  if (typeof value !== 'object' || value === null) return undefined;
  const diagram = value as Partial<TeachingDiagram>;
  if (typeof diagram.knowledgeMap !== 'string' || typeof diagram.commentary !== 'string'
      || !Array.isArray(diagram.mechanismSteps) || !diagram.mechanismSteps.length
      || !diagram.mechanismSteps.every((step, index) => step?.id === `step-${index + 1}` && typeof step.text === 'string')) {
    return undefined;
  }
  return diagram as TeachingDiagram;
}

export type TeachStreamHandlers = {
  onStage?: (stage: DialogueProgressEvent) => void;
  onPreview?: (delta: string | null) => void;
  onReasoning?: (text: string) => void;
  /** 上一稿未通过校验，服务端正在重写。 */
  onRetry?: () => void;
  /** 讲解落库后的审计：可能"被引入但没声明"的概念词（只提示） */
  onAudit?: (suspected: { name: string; why: string }[]) => void;
  onDone: (result: {
    status: string;
    explanation: string;
    diagram?: TeachingDiagram;
    newTerms: string[];
    newTermIds?: string[];
    newTermCount: number;
    /** 本次讲解参考了哪些笔记（RAG 命中） */
    materials?: string[];
    materialReferences?: NoteReference[];
    webReferences?: WebReference[];
    libraryReferences?: LibraryReference[];
    toolTrace?: { tool: string; status: string };
    usage?: unknown;
  }) => void;
  onError: (code: string, message: string, reason?: string) => void;
};

/**
 * 流式讲解（SSE）。
 *
 * delta 用于预览，done 提供校验并提交后的正式讲解。
 * 用 fetch 发送带会话标记的 POST 请求。
 */
export async function teachStream(
  termId: string, handlers: TeachStreamHandlers, conversationId?: string, nodeModel?: NodeModelSettings, reteach = false,
): Promise<void> {
  const headers = new Headers({ Accept: 'text/event-stream', 'Content-Type': 'application/json' });
  headers.set('X-Notes-Session', 'cookie');
  const response = await fetch(`/api/terms/${termId}/teach/stream`, {
    method: 'POST',
    headers,
    body: JSON.stringify({ conversationId, nodeModel, reteach, timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone }),
  });

  if (!response.ok || response.body === null) {
    throw new ApiRequestError(response.status, 'STREAM_FAILED', `HTTP ${response.status}`);
  }

  await readEventStream(response, (event, data) => handleTeachEvent(event, data, handlers));
}

export async function readEventStream(response: Response, onEvent: (event: string, data: string) => void) {
  if (response.body === null) throw new Error('服务没有返回流式响应');
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });

      let boundary = /\r?\n\r?\n/.exec(buffer);
      while (boundary !== null) {
        handleBlock(buffer.slice(0, boundary.index), onEvent);
        buffer = buffer.slice(boundary.index + boundary[0].length);
        boundary = /\r?\n\r?\n/.exec(buffer);
      }
    }
  } finally {
    void reader.cancel().catch(() => undefined);
    reader.releaseLock();
  }
}

function handleBlock(block: string, onEvent: (event: string, data: string) => void): void {
  let event = 'message';
  const dataLines: string[] = [];
  for (const line of block.split(/\r?\n/)) {
    if (line.startsWith('event:')) {
      event = line.slice(6).trim();
    } else if (line.startsWith('data:')) {
      dataLines.push(line.slice(5).trim());
    }
  }
  if (dataLines.length > 0) onEvent(event, dataLines.join('\n'));
}

function handleTeachEvent(event: string, data: string, handlers: TeachStreamHandlers): void {
  try {
    if (event === 'reasoning') {
      const text: unknown = JSON.parse(data).text;
      if (typeof text === 'string') handlers.onReasoning?.(text);
      return;
    }
    if (event === 'delta' || event === 'preview-reset') {
      const delta: unknown = event === 'delta' ? JSON.parse(data).text : null;
      if (delta === null || typeof delta === 'string') handlers.onPreview?.(delta);
      return;
    }
    if (event === 'stage') {
      const stage: unknown = JSON.parse(data).stage;
      if (isDialogueProgressEvent(stage)) handlers.onStage?.(stage);
      return;
    }
    const payload = JSON.parse(data) as Record<string, unknown>;
    if (event === 'audit') {
      const list = (payload.suspected as { name?: string; why?: string }[] | undefined) ?? [];
      handlers.onAudit?.(
        list.map((x) => ({ name: String(x.name ?? ''), why: String(x.why ?? '') }))
          .filter((x) => x.name !== ''),
      );
    } else if (event === 'retry') {
      handlers.onRetry?.();
    } else if (event === 'done') {
      handlers.onDone({
        status: String(payload.status ?? 'explained'),
        explanation: String(payload.explanation ?? ''),
        diagram: readTeachingDiagram(payload.diagram),
        newTerms: (payload.newTerms as string[] | undefined) ?? [],
        newTermIds: (payload.newTermIds as string[] | undefined) ?? [],
        newTermCount: Number(payload.newTermCount ?? 0),
        materials: (payload.materials as string[] | undefined) ?? [],
        materialReferences: payload.materialReferences as NoteReference[] | undefined,
        webReferences: payload.webReferences as WebReference[] | undefined,
        libraryReferences: payload.libraryReferences as LibraryReference[] | undefined,
        toolTrace: payload.toolTrace as { tool: string; status: string } | undefined,
        usage: payload.usage,
      });
    } else if (event === 'error') {
      handlers.onError(String(payload.code ?? 'AGENT_ERROR'), String(payload.message ?? '未知错误'),
        typeof payload.reason === 'string' ? payload.reason : undefined);
    }
  } catch {
    // 单个事件解析失败不影响后续
  }
}

export const restate = (termId: string, text: string, idempotencyKey: string, sessionId?: string) =>
  api<StudyResult>(`/api/terms/${termId}/restatement`, {
    method: 'POST',
    body: JSON.stringify({ text, idempotencyKey, sessionId }),
  });

export const confirmMastery = (termId: string, recitationId: string) =>
  api<StudyResult>(`/api/terms/${termId}/confirm`, {
    method: 'POST',
    body: JSON.stringify({ recitationId }),
  });

/** 给术语登记别名 */
export const addAlias = (termId: string, alias: string) =>
  api<{ termId: string; alias: string; status: string }>(`/api/terms/${termId}/aliases`, {
    method: 'POST',
    body: JSON.stringify({ alias }),
  });

/** 把 sourceTermId 合并进本术语（有依赖/有复述会被拒） */
export const mergeTerm = (targetTermId: string, sourceTermId: string) =>
  api<{ targetTermId: string; targetName: string; mergedFrom: string; status: string }>(
    `/api/terms/${targetTermId}/merge`,
    { method: 'POST', body: JSON.stringify({ sourceTermId }) },
  );

export type SimilarTerm = { termId: string; display: string; similarity: number };

/** 与某个术语最相近的其他术语（默认阈值 0.70） */
export const getSimilar = (termId: string, k = 1, threshold = 0.7) =>
  api<{ items: SimilarTerm[]; total: number; threshold: number; enabled: boolean }>(
    `/api/terms/${termId}/similar?k=${k}&threshold=${threshold}`,
  );

export type MindMap = { topic: string; branches: { label: string; items: string[] }[] };

export type NoteDraft = {
    noteId: string;
    title: string;
    body: string;
    notebookName?: string;
    concepts: string[];
    relations: string[];
    status: string;
    usage?: unknown;
    mindMap?: MindMap;
};

/** 为术语生成笔记草稿（用最近一次讲解原文） */
export const createNoteDraft = (termId: string, operationId: string) =>
  api<NoteDraft>(`/api/terms/${termId}/note-draft`, {
    method: 'POST',
    headers: { 'Idempotency-Key': operationId },
  });

export const createConversationNoteDraft = (conversationId: string, sourceMessageId: string, operationId: string) =>
  api<NoteDraft>('/api/notes/conversation-draft', {
    method: 'POST',
    headers: { 'Idempotency-Key': operationId },
    body: JSON.stringify({ conversationId, sourceMessageId }),
  });

/** 采用草稿：笔记转正 + 概念/关系入图谱 */
export const adoptNote = (noteId: string) =>
  api<{
    noteId: string;
    notebookName?: string;
    status: string;
    createdTerms?: number;
    createdEdges?: number;
    conflicts?: string[];
    alreadyAdopted?: boolean;
  }>(`/api/notes/${noteId}/adopt`, { method: 'POST' });

/** 追问：答疑不改变学习状态。 */
export const ask = (termId: string, question: string, mode: 'brief' | 'deep' = 'brief', conversationId?: string,
                    sourceMessageId?: string) =>
  api<{
    termId: string;
    status: string;
    answer: string;
    newTerms: string[];
    mode: string;
    warnings?: string[];
    expandedPrerequisite?: string;
    toolTrace?: {
      callId: string; tool: string; version: number; status: string; elapsedMs: number;
    };
    savedReturnPoint?: boolean;
    resumedOriginalLesson?: boolean;
    nodeCorrectionVersion?: number;
    usage?: unknown;
    materials?: string[];
    materialReferences?: NoteReference[];
  }>(
    `/api/terms/${termId}/ask`,
    { method: 'POST', body: JSON.stringify({ question, style: mode, conversationId, sourceMessageId }) },
  );

/** 自认掌握：判定未通过时，用户宣布自己会了（证据标记 self）。 */
export const selfConfirm = (termId: string) =>
  api<StudyResult>(`/api/terms/${termId}/self-confirm`, { method: 'POST' });

export const retryBlocked = (termId: string) =>
  api<StudyResult>(`/api/terms/${termId}/retry`, { method: 'POST' });

// ---------- 目标分解 ----------

export type PlanNode = { name: string; status: string; why: string; focus?: string; nextUse?: string };
export type PlanEdge = { from: string; to: string; type: string; why: string };
export type Plan = {
  goal: string;
  nodes: PlanNode[];
  edges: PlanEdge[];
  order: string[];
  rationale: string;
  studyHandoffId?: string;
};

/** 让 Agent 规划一条学习路径（不落库）。 */
export const proposeGoal = (goal: string, conversationId?: string, studyHandoffId?: string) =>
  api<{ goal: string; plan: Plan; usage?: unknown }>('/api/goals/propose', {
    method: 'POST',
    body: JSON.stringify({ goal, conversationId, studyHandoffId }),
  });

/** 你点头后落库：建节点、建计划边、自动入队。 */
export const applyGoal = (goal: string, plan: Plan) =>
  api<{
    goal: string;
    goalTermId: string;
    createdNodes: number;
    createdEdges: number;
    order: string[];
  }>('/api/goals/apply', {
    method: 'POST',
    body: JSON.stringify({ goal, plan }),
  });


// ---------- 多会话 ----------

export type NoteReference = { noteId: string; title: string };
export type WebReference = { url: string; title: string };
export type NoteSource = NoteReference & { excerpt: string };

export type Conversation = {
  id: string;
  title: string;
  updatedAt: string;
  messageCount: number;
};

export type StoredMessage = {
  id: string;
  role: 'you' | 'agent' | 'system' | 'plan';
  content: string;
  meta: string | null;
  createdAt: string;
};

export type StoredTurn =
  | { state: 'running'; stage: 'thinking' | 'note' | 'plan'; stages?: DialogueProgressEvent[]; elapsedMs?: number }
  | { state: 'completed'; result?: Extract<DialogueReply, { action: 'note' }> }
  | { state: 'failed'; message: string };

export const listConversations = () =>
  api<{ items: Conversation[]; total: number }>('/api/conversations');

export const createConversation = (title?: string, source?: { noteId: string; excerpt: string }) =>
  api<{ id: string; title: string }>('/api/conversations', {
    method: 'POST',
    body: JSON.stringify({ title, ...source }),
  });

export const listMessages = (conversationId: string) =>
  api<{ items: StoredMessage[]; total: number; tasks?: Record<string, StoredTurn> }>(
    `/api/conversations/${conversationId}/messages`,
  );

/** 从一句话里认出已有术语（确定性，不调模型） */
export async function resolveTerm(text: string): Promise<{ termId: string; display: string; status: string } | null> {
  try {
    return await api<{ termId: string; display: string; status: string }>(
      `/api/terms/resolve?text=${encodeURIComponent(text)}`,
    );
  } catch (error) {
    if (error instanceof ApiRequestError && error.status === 404) {
      return null;
    }
    throw error;
  }
}

export type ConversationDetail = {
  id: string;
  title: string;
  currentSessionId: string | null;
  lastRecitationId: string | null;
  noteSource?: NoteSource | null;
};

export const getConversation = (id: string) =>
  api<ConversationDetail>(`/api/conversations/${id}`);

export const patchStudyState = (
  id: string,
  state: { sessionId?: string; recitationId?: string },
) =>
  api<ConversationDetail>(`/api/conversations/${id}/study-state`, {
    method: 'PATCH',
    body: JSON.stringify(state),
  });

export const updatePlanState = (conversationId: string, messageId: string, sessionId?: string) =>
  api<void>(`/api/conversations/${conversationId}/messages/${messageId}/plan-state`, {
    method: 'PATCH',
    body: JSON.stringify({ sessionId }),
  });

export const appendMessage = (
  conversationId: string,
  role: StoredMessage['role'],
  content: string,
  meta?: Record<string, unknown>,
) =>
  api<{ id: string }>(`/api/conversations/${conversationId}/messages`, {
    method: 'POST',
    body: JSON.stringify({ role, content, meta }),
  });

export const deleteConversation = (conversationId: string) =>
  api<void>(`/api/conversations/${conversationId}`, { method: 'DELETE' });

export type LibraryFile = {
  id: string;
  name: string;
  mime: string;
  size: number;
  status: 'pending' | 'processing' | 'ready' | 'failed';
  pageCount: number;
  warning?: string | null;
  createdAt: string;
  folderId?: string | null;
};
export type LibraryFolder = { id: string; parentId: string | null; name: string };
export type LibraryReference = { fileId: string; name: string; page: number };
export type LibraryPage = LibraryReference & { text: string; mime: string };

export function uploadLibraryFile(file: File, folderId?: string) {
  const body = new FormData();
  body.append('file', file);
  if (folderId) body.append('folderId', folderId);
  return api<LibraryFile>('/api/library', { method: 'POST', body });
}
export function listLibraryFiles(query: string, offset = 0, folder?: string) {
  const queryParams = new URLSearchParams({ query, offset: String(offset) });
  if (folder === 'unfiled') queryParams.set('unfiled', 'true');
  else if (folder && folder !== 'all') queryParams.set('folderId', folder);
  return api<{ items: LibraryFile[]; hasMore: boolean }>(`/api/library?${queryParams}`);
}
export const listLibraryFolders = () => api<LibraryFolder[]>('/api/library/folders');
export const createLibraryFolder = (name: string, parentId: string | null) =>
  api<LibraryFolder>('/api/library/folders', { method: 'POST', body: JSON.stringify({ name, parentId }) });
export const renameLibraryFolder = (id: string, name: string) =>
  api<LibraryFolder>(`/api/library/folders/${id}`, { method: 'PATCH', body: JSON.stringify({ name }) });
export const deleteLibraryFolder = (id: string) => api<void>(`/api/library/folders/${id}`, { method: 'DELETE' });
export const moveLibraryFile = (id: string, folderId: string | null) =>
  api<LibraryFile>(`/api/library/${id}/folder`, { method: 'PATCH', body: JSON.stringify({ folderId }) });
export const getLibraryFile = (id: string) => api<LibraryFile>(`/api/library/${id}`);
export const getLibraryPage = (id: string, page: number) => api<LibraryPage[]>(`/api/library/${id}/pages?page=${page}`);
export const retryLibraryFile = (id: string) => api<void>(`/api/library/${id}/retry`, { method: 'POST' });
export const deleteLibraryFile = (id: string) => api<void>(`/api/library/${id}`, { method: 'DELETE' });

export async function libraryFileUrl(id: string): Promise<string> {
  const response = await fetch(`/api/library/${id}/file`, { headers: { 'X-Notes-Session': 'cookie' } });
  if (!response.ok) throw new ApiRequestError(response.status, 'LIBRARY_DOWNLOAD', '无法读取该文件');
  return URL.createObjectURL(await response.blob());
}

// ---------- 笔记图片 ----------

/** 上传一张笔记图片，返回可直接写进 markdown 的地址。 */
export async function uploadNoteImage(file: File): Promise<{ id: string; url: string }> {
  const form = new FormData();
  form.append('file', file);
  const headers = new Headers();
  headers.set('X-Notes-Session', 'cookie');
  const response = await fetch('/api/notes/images', { method: 'POST', headers, body: form });
  const text = await response.text();
  const parsed = text === '' ? null : (JSON.parse(text) as unknown);
  if (!response.ok) {
    const body = (parsed ?? {}) as { code?: string; message?: string };
    throw new ApiRequestError(response.status, body.code ?? 'UNKNOWN', body.message ?? `HTTP ${response.status}`);
  }
  return parsed as { id: string; url: string };
}

/** 带鉴权拉图片字节（不把 token 放进 URL，避免进日志/历史）。 */
export async function fetchNoteImageBlob(url: string): Promise<string> {
  const headers = new Headers();
  headers.set('X-Notes-Session', 'cookie');
  const response = await fetch(url, { headers });
  if (!response.ok) {
    throw new ApiRequestError(response.status, 'IMAGE_FETCH_FAILED', `HTTP ${response.status}`);
  }
  return URL.createObjectURL(await response.blob());
}

// ---------- 笔记 ----------

export type NoteItem = {
  id: string;
  title: string;
  body: string;
  bodyFormat: 'markdown' | 'html';
  personalContext?: boolean | null;
  autoMemoryPaused?: boolean;
  mindMap?: MindMap;
  status: 'draft' | 'active';
  source: 'user' | 'agent';
  termId: string | null;
  notebookId: string | null;
  createdAt: string;
  updatedAt: string;
};

export type Notebook = { id: string; name: string; noteCount: number };

export type NoteSearchHit = Pick<NoteItem, 'id' | 'title' | 'source' | 'updatedAt'> & {
  snippet: string;
  score: number;
};

/** 语义检索自己的笔记 */
export const searchNotes = (q: string, limit = 5, agentOnly = false) =>
  api<{ items: NoteSearchHit[]; total: number }>(
    `/api/notes/search?q=${encodeURIComponent(q)}&limit=${limit}${agentOnly ? '&agentGenerated=true' : ''}`,
  );

export const getNote = (id: string) => api<NoteItem>(`/api/notes/${id}`);

export const deleteNote = (id: string) =>
  api<{ ok: boolean }>(`/api/notes/${id}`, { method: 'DELETE' });

export const listNotes = (filter?: { notebookId?: string; unfiled?: boolean; agentGenerated?: boolean }) => {
  const params = new URLSearchParams();
  if (filter?.notebookId !== undefined) {
    params.set('notebookId', filter.notebookId);
  }
  if (filter?.unfiled === true) {
    params.set('unfiled', 'true');
  }
  if (filter?.agentGenerated === true) {
    params.set('agentGenerated', 'true');
  }
  const qs = params.toString();
  return api<{ items: NoteItem[]; total: number }>(`/api/notes${qs === '' ? '' : `?${qs}`}`);
};

export const listNotebooks = () =>
  api<{ items: Notebook[]; unfiledCount: number; agentCount?: number }>('/api/notebooks');

export type MemoryKind = 'preference' | 'constraint' | 'interest' | 'tendency' | 'recent';
export type MemoryInput = { previous?: string; previousContent?: string; expectedMessage?: string; kind: MemoryKind; content: string; observedOn: string; sourceNoteId: string | null };
export type MemoryEntry = MemoryInput & {
  knowledge?: 'user_confirmed' | 'note_observation' | 'dialogue_observation' | 'inference' | 'clue' | 'legacy';
  id: string; state: 'candidate' | 'confirmed'; sourceNoteTitle: string | null;
  sourceMessageId: string | null; conversationId: string | null; evidence: string | null;
  expiresOn?: string | null; automatic?: boolean; superseded?: boolean;
  profileTopic?: string | null;
  profileSources?: { messageId: string; conversationId: string; createdAt: string; precedingReply?: string | null; quote: string }[] | null;
};
export type ProfileTopic = {
  name: string; confirmed: string[]; pending: string[]; needsCheck: string[];
  sourceCount: number; lastObserved: string;
  understanding: {
    level: 'UNKNOWN' | 'FACT' | 'PATTERN' | 'REASON' | 'BOUNDARY';
    basisId: string | null; repeated: boolean; reason: boolean; boundary: boolean; disputed: boolean;
  };
};
export type ProfileIndex = {
  dimensions: { key: string; label: string; topics: ProfileTopic[] }[];
  unclassified: string[];
};
export type UserMemorySettings = { profileIndex?: ProfileIndex; changes?: Record<string,string>; versions?: Record<string, { id: string; content: string; observedOn: string }[]>; entries: MemoryEntry[]; notebookIds: string[]; automaticNotebookIds?: string[] };
export const getUserMemory = () => api<UserMemorySettings>('/api/user-memory');
export const saveUserMemory = (value: MemoryInput, id?: string) =>
  api<UserMemorySettings>(id ? `/api/user-memory/${id}` : '/api/user-memory', {
    method: id ? 'PUT' : 'POST', body: JSON.stringify(value),
  });
export const keepPreviousMemory = (id: string, message: string, previous: string) =>
  api<UserMemorySettings>(`/api/user-memory/${id}/keep-previous?message=${message}&previous=${previous}`, { method: 'POST' });
export const removeUserMemory = (id: string) =>
  api<UserMemorySettings>(`/api/user-memory/${id}`, { method: 'DELETE' });
export const setPersonalNotebook = (id: string, enabled: boolean) =>
  api<UserMemorySettings>(`/api/user-memory/notebooks/${id}`, {
    method: 'PUT', body: JSON.stringify({ enabled }),
  });
export const setPersonalNote = (id: string, enabled: boolean | null) =>
  api<{ ok: boolean }>(`/api/user-memory/notes/${id}`, {
    method: 'PUT', body: JSON.stringify({ enabled }),
  });
export const setAutomaticMemoryNotebook = (id: string, enabled: boolean) =>
  api<UserMemorySettings>(`/api/user-memory/notebooks/${id}/automatic`, {
    method: 'PUT', body: JSON.stringify({ enabled }),
  });
export const setAutomaticMemoryNote = (id: string, enabled: boolean) =>
  api<{ ok: boolean }>(`/api/user-memory/notes/${id}/automatic`, {
    method: 'PUT', body: JSON.stringify({ enabled }),
  });

export const createNotebook = (name: string) =>
  api<Notebook>('/api/notebooks', { method: 'POST', body: JSON.stringify({ name }) });

export const renameNotebook = (id: string, name: string) =>
  api<Notebook>(`/api/notebooks/${id}`, { method: 'PATCH', body: JSON.stringify({ name }) });

export const deleteNotebook = (id: string) =>
  api<{ deleted: boolean }>(`/api/notebooks/${id}`, { method: 'DELETE' });

export const moveNote = (id: string, notebookId: string | null) =>
  api<{ id: string; notebookId: string }>(`/api/notes/${id}/notebook`, {
    method: 'PATCH',
    body: JSON.stringify({ notebookId: notebookId ?? '' }),
  });

/** 手写笔记：新建 / 修改。 */
export const createNote = (
  title: string,
  body: string,
  notebookId?: string | null,
  bodyFormat: 'markdown' | 'html' = 'markdown',
) =>
  api<NoteItem>('/api/notes', {
    method: 'POST',
    headers: { 'X-Note-Time-Zone': Intl.DateTimeFormat().resolvedOptions().timeZone },
    body: JSON.stringify({ title, body, notebookId: notebookId ?? null, bodyFormat }),
  });

export const updateNote = (
  id: string,
  title: string,
  body: string,
  bodyFormat: 'markdown' | 'html' = 'markdown',
) =>
  api<NoteItem>(`/api/notes/${id}`, {
    method: 'PATCH',
    headers: { 'X-Note-Time-Zone': Intl.DateTimeFormat().resolvedOptions().timeZone },
    body: JSON.stringify({ title, body, bodyFormat }),
  });


// ---------- 知识图谱 ----------

export type GraphNode = { id: string; name: string; status: string; x?: number; y?: number };
export type GraphEdge = { from: string; to: string; type: string; layer: 'plan' | 'knowledge' };

export const listGraph = () =>
  api<{ nodes: GraphNode[]; edges: GraphEdge[]; layout?: string }>('/api/graph');


// ---------- 复盘周报 ----------

export type WeeklyReview = {
  since: string;
  days: number;
  newTerms: string[];
  masteredThisWeek: string[];
  masteredTotal: number;
  stuck: string[];
  nextUp: string[];
  stats: {
    explanations: number;
    restatements: number;
    judgements: number;
    judgementsPassed: number;
    notesAdded: number;
  };
  headline: string;
};

export const weeklyReview = () => api<WeeklyReview>('/api/review/weekly');
