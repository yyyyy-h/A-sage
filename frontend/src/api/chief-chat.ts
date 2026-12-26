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
  const response = await fetch(chatUrl, { method: 'POST', headers, body: JSON.stringify({ ...message, today, zone: localZone() }) });
  if (!response.ok) {
    const error = await response.json().catch(() => ({}));
    throw new ApiRequestError(response.status, error.code ?? 'CHIEF_CHAT_FAILED', error.message ?? '暂时无法发送消息');
  }

  let saved: ChiefTurn | undefined;
  await readEventStream(response, (event, data) => {
    if (event === 'ready') return;
    const payload = JSON.parse(data);
    if (event === 'error') throw new Error(payload.message ?? '幕僚长暂时无法回复');
    if ((event === 'stage' || event === 'stage_end') && typeof payload.text === 'string') onStage(payload, event === 'stage_end');
    if (event === 'delta' && typeof payload.text === 'string') onDelta(payload.text);
    if (event === 'done') saved = payload as ChiefTurn;
  });
  if (!saved) throw new Error('回复连接已中断，请重试。');
  return saved;
}
