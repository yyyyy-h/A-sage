import { api, ApiRequestError, getToken, readEventStream } from './client';
import { localDayKey, localZone } from './chief-plans';

export type ChiefTurn = {
  id: string; question: string; answer: string; suggestionTitle: string | null; createdAt: string; progress?: string[];
};

const chatUrl = '/api/workspace/chief-chat';

export const chiefChatHistory = () => api<ChiefTurn[]>(chatUrl);

export async function sendChiefMessage(
  message: { id: string; text: string; suggestionId?: string; planDay?: string; proposalId?: string; updatePlan?: boolean; applyPlan?: boolean; attachmentIds?: string[] },
  onDelta: (text: string) => void, onStage: (text: string) => void,
): Promise<ChiefTurn> {
  const today = localDayKey(new Date());
  const headers = new Headers({ Accept: 'text/event-stream', 'Content-Type': 'application/json' });
  const token = getToken();
  if (token !== null) headers.set('Authorization', `Bearer ${token}`);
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
    if (event === 'stage' && typeof payload.text === 'string') onStage(payload.text);
    if (event === 'delta' && typeof payload.text === 'string') onDelta(payload.text);
    if (event === 'done') saved = payload as ChiefTurn;
  });
  if (!saved) throw new Error('回复连接已中断，请重试。');
  return saved;
}
