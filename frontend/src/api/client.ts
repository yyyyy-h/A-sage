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
  | { action: 'workflow'; studyAction: 'note_conversation' }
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
                                        onStage: (stage: DialogueProgressEvent | 'note') => void,
                                        sourceMessageId?: string,
                                        nodeModel?: NodeModelSettings,
                                        onPreview?: (delta: string | null) => void,
                                        onReasoning?: (text: string) => void): Promise<DialogueReply> {
  const headers = new Headers({ Accept: 'text/event-stream', 'Content-Type': 'application/json' });
  headers.set('X-Notes-Session', 'cookie');
  const response = await fetch('/api/conversations/respond/stream', {
    method: 'POST',
    headers,
    body: JSON.stringify({ text, conversationId, sourceMessageId, nodeModel,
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
    if (event === 'stage' && (payload === 'note' || isDialogueProgressEvent(payload))) onStage(payload);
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
  model: string;
  baseUrl: string;
  effort?: string;
  routes?: Array<{ baseUrl: string; model: string; effort: string }>;
};
const accountDeepSeekPath = '/api/account/deepseek';
export const getAccountDeepSeek = () => api<AccountDeepSeekStatus>(accountDeepSeekPath);
export const saveAccountDeepSeek = (config: AccountRouteInput) =>
  api<AccountDeepSeekStatus>(accountDeepSeekPath, { method: 'PUT', body: JSON.stringify(config) });
export const deleteAccountDeepSeek = () => api<AccountDeepSeekStatus>(accountDeepSeekPath, { method: 'DELETE' });
type AccountRouteInput = { model: string; enabled: boolean; apiKey?: string; baseUrl?: string; effort?: string };
export const testAccountDeepSeek = (config?: AccountRouteInput) =>
  api<{ ok: boolean; models?: string[] }>(accountDeepSeekPath + '/test', { method: 'POST', body: JSON.stringify(config) });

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

export async function readEventStream(response: Response, onEvent: (event: string, data: string) => void) {
  if (response.body === null) throw new Error('服务没有返回流式响应');
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) {
        buffer += decoder.decode();
        if (buffer.trim()) handleBlock(buffer, onEvent);
        break;
      }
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
export type ConversationDetail = {
  id: string;
  title: string;
  noteSource?: NoteSource | null;
};

export const getConversation = (id: string) =>
  api<ConversationDetail>(`/api/conversations/${id}`);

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
  knowledge?: 'user_confirmed' | 'note_observation' | 'dialogue_observation' | 'observed_pattern' | 'inference' | 'clue' | 'legacy';
  id: string; state: 'candidate' | 'confirmed'; sourceNoteTitle: string | null;
  sourceMessageId: string | null; conversationId: string | null; evidence: string | null;
  expiresOn?: string | null; automatic?: boolean; superseded?: boolean;
  profileTopic?: string | null;
  profileSources?: { messageId: string; conversationId: string | null; createdAt: string; precedingReply?: string | null; quote: string }[] | null;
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
export const reclassifyProfile = () =>
  api<{ processed: number; classified: number }>('/api/user-memory/dimensions/reclassify', { method: 'POST' });

export const reviewProfile = () => api<UserMemorySettings>('/api/user-memory/reflection', { method: 'POST' });
export const enableProfileReview = (enabled: boolean) =>
  api<UserMemorySettings>('/api/user-memory/reflection', { method: 'PUT', body: JSON.stringify({ enabled }) });
export const dismissProfilePair = (id: string) =>
  api<UserMemorySettings>(`/api/user-memory/reflection/${id}`, { method: 'DELETE' });

export type UserMemorySettings = {
  support?: Array<{ memoryId: string; approved: boolean; source: 'dialogue' | 'chief' | 'note' | 'event' | 'task' | 'reflection'; day: string; excerpt: string; episode: string }>;
  reflection?: { enabled: boolean; checkedAt?: string | null; failed?: boolean };
  comparisons?: { id: string; earlier: string; later: string; kind: 'change' | 'boundary' }[];
   pendingDimensions?: number; profileIndex?: ProfileIndex; changes?: Record<string,string>; versions?: Record<string, { id: string; content: string; observedOn: string }[]>; entries: MemoryEntry[]; notebookIds: string[]; automaticNotebookIds?: string[] };
export type ProfileHistory = { available: number; pending: number; processed: number; saved: number; failed: number };
export const profileHistory = (start = false) =>
  api<ProfileHistory>(`/api/user-memory/history?zone=${encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone)}`,
    { method: start ? 'POST' : 'GET' });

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
