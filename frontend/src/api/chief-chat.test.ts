// @vitest-environment node
import { afterEach, expect, it, vi } from 'vitest';
import { sendChiefMessage } from './chief-chat';

afterEach(() => { vi.unstubAllGlobals(); });
const send = () => sendChiefMessage({ id: 'turn', text: '确认', applyPlan: true }, vi.fn(), vi.fn());
const turn = { id: 'turn', outcome: 'APPLIED' };

it('recovers a committed turn after stream loss without repeating the POST', async () => {
  const fetcher = vi.fn().mockResolvedValueOnce(new Response('event: ready\ndata: {}\n\n'))
    .mockResolvedValueOnce(Response.json({running:true}))
    .mockResolvedValueOnce(Response.json({turn}));
  vi.stubGlobal('fetch', fetcher);
  expect(await send()).toEqual(turn);
  expect(fetcher.mock.calls.map(([, init]) => init.method ?? 'GET')).toEqual(['POST','GET','GET']);
  expect(fetcher.mock.calls[2][0]).toBe('/api/workspace/chief-chat/turn');
});

it('accepts a final complete event at EOF', async () => {
  const fetcher = vi.fn().mockResolvedValueOnce(new Response('event: done\ndata: ' + JSON.stringify(turn)));
  vi.stubGlobal('fetch', fetcher);
  expect(await send()).toEqual(turn);
  expect(fetcher).toHaveBeenCalledTimes(1);
});

it('surfaces explicit rejection immediately', async () => {
  const fetcher = vi.fn().mockResolvedValueOnce(new Response('event: error\ndata: {"status":403}\n\n'));
  vi.stubGlobal('fetch', fetcher);
  await expect(send()).rejects.toMatchObject({status:403});
  expect(fetcher).toHaveBeenCalledTimes(1);
});

it('stops recovery on access denial', async () => {
  const fetcher = vi.fn().mockRejectedValueOnce(new TypeError('offline'))
    .mockResolvedValueOnce(Response.json({}, {status:403}));
  vi.stubGlobal('fetch', fetcher);
  await expect(send()).rejects.toMatchObject({status:403});
  expect(fetcher).toHaveBeenCalledTimes(2);
});
