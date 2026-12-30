import { api, ApiRequestError, readEventStream } from './client';
import { localDayKey, localZone, type PlanContents } from './chief-plans';

export type ChiefStep = { calendarWrite?: boolean; text: string; detail?: string; elapsedMs?: number | null };
type Original = { id: string; title: string; startsAt: string; endsAt: string };
type Patch = {
  changes: { action: 'move' | 'add' | 'cancel'; eventId: string | null; title: string; start: string | null; end: string | null }[];
  originals: Original[];
  conflicts: Original[];
};
export type ChiefProposal = { day: string } & (
  { contents: PlanContents; patch?: null } | { contents: null; patch: Patch }
);
export type ChiefTurn = {
  outcome?: 'ANSWER' | 'QUESTION' | 'PROPOSAL' | 'DRAFT' | 'CONFIRM' | 'APPLIED' | 'UNDONE' | 'UNCHANGED' | 'FAILED' | null;
  undoable?: boolean;
  pending?: boolean;
  proposal?: ChiefProposal | null;
  attachments?: { id: string; name: string }[];
  id: string; question: string; answer: string; suggestionTitle: string | null; createdAt: string; progress?: (ChiefStep | string)[];
};

const chatUrl = '/api/workspace/chief-chat';

export const chiefChatHistory = () => api<ChiefTurn[]>(chatUrl);

export async function sendChiefMessage(
  message: { id: string; undoId?: string; text: string; suggestionId?: string; planDay?: string; proposalId?: string; updatePlan?: boolean; applyPlan?: boolean; attachmentIds?: string[] },
  onDelta: (text: string) => void, onStage: (step: ChiefStep, finished: boolean) => void,
): Promise<ChiefTurn> {
  const today = localDayKey(new Date());
  const headers = new Headers({ Accept: 'text/event-stream', 'Content-Type': 'application/json' });
  headers.set('X-Notes-Session', 'cookie');
  let saved: ChiefTurn | undefined;
  try {
    const response = await fetch(chatUrl, { method: 'POST', signal: AbortSignal.timeout?.(665000), headers, body: JSON.stringify({ ...message, today, zone: localZone() }) });
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw new ApiRequestError(response.status, error.code ?? 'CHIEF_CHAT_FAILED', error.message ?? '暂时无法发送消息');
    }

    await readEventStream(response, (event, data) => {
      if (event === 'ready') return;
      const payload = JSON.parse(data);
      if (event === 'error') throw new ApiRequestError(payload.status ?? 503, payload.code ?? 'CHIEF_FAILED', payload.message ?? '幕僚长暂时无法回复');
      if ((event === 'stage' || event === 'stage_end') && typeof payload.text === 'string') onStage(payload, event === 'stage_end');
      if (event === 'delta' && typeof payload.text === 'string') onDelta(payload.text);
      if (event === 'done') saved = payload as ChiefTurn;
    });
  } catch (error) {
    if (!saved && error instanceof ApiRequestError && error.code !== 'CHIEF_CHAT_BUSY'
      && ![502, 504].includes(error.status)) throw error;
  }
  if (saved) return saved;
  onStage({text: '连接中断，正在找回本轮结果'}, false);
  // The original request can still commit after the stream closes. Never replay a write here.
  const deadline = Date.now() + 665_000;
  let missing = 0;
  let delay = 300;
  while (Date.now() < deadline) {
    try {
      const state = await api<{running: boolean; turn: ChiefTurn | null}>(chatUrl + '/' + message.id,
        {cache: 'no-store', signal: AbortSignal.timeout?.(6000)});
      if (state.turn?.id === message.id) return state.turn;
      if (state.running) missing = 0;
      else if (++missing >= 3) break;
    } catch (cause) {
      if (cause instanceof ApiRequestError && cause.status < 500) throw cause;
    }
    await new Promise(resolve => setTimeout(resolve, delay));
    delay = Math.min(3000, delay * 2);
  }
  throw new Error('尚未找回本轮结果。请检查历史记录，原消息可用同一编号重试。');
}
