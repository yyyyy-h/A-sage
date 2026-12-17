import { render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import Markdown from './Markdown';

/**
 * 笔记里粘贴的图片必须**真的渲染成 <img>**。
 *
 * 这条测试盯住整条链路：markdown 里的 `![图片](/api/notes/images/xxx)`
 * → AuthedImage 用带 Bearer 的 fetch 拉字节
 * → 转成 objectURL
 * → 挂到 <img src> 上。
 */
describe('Markdown 图片渲染', () => {
  const realFetch = globalThis.fetch;
  const realCreate = URL.createObjectURL;
  const realRevoke = URL.revokeObjectURL;

  beforeEach(() => {
    // jsdom 没有 createObjectURL
    URL.createObjectURL = vi.fn(() => 'blob:mock-object-url');
    URL.revokeObjectURL = vi.fn();
  });

  afterEach(() => {
    globalThis.fetch = realFetch;
    URL.createObjectURL = realCreate;
    URL.revokeObjectURL = realRevoke;
  });

  it('受保护的图片会被拉取并渲染出来', async () => {
    const calls: Array<{ url: string; auth: string | null }> = [];
    globalThis.fetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const headers = new Headers(init?.headers);
      calls.push({ url, auth: headers.get('X-Notes-Session') });
      return new Response(new Blob(['fake-png'], { type: 'image/png' }), {
        status: 200,
        headers: { 'Content-Type': 'image/png' },
      });
    }) as unknown as typeof fetch;


    render(
      <Markdown text={'第一段\n\n![图片](/api/notes/images/abc)\n\n第二段'} />,
    );

    const img = await waitFor(() => screen.getByRole('img'));
    expect(img.getAttribute('src')).toBe('blob:mock-object-url');
    expect(img.getAttribute('alt')).toBe('图片');
    expect(calls[0]?.auth).toBe('cookie');
    expect(calls[0]?.url).toContain('/api/notes/images/abc');
  });

  it('外链图片不走鉴权拉取', async () => {
    const fetchSpy = vi.fn();
    globalThis.fetch = fetchSpy as unknown as typeof fetch;

    render(<Markdown text={'![远程](https://example.com/a.png)'} />);

    const img = await waitFor(() => screen.getByRole('img'));
    expect(img.getAttribute('src')).toBe('https://example.com/a.png');
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it('拉取失败时给出可见提示，而不是空白', async () => {
    globalThis.fetch = vi.fn(async () => new Response('', { status: 401 })) as unknown as typeof fetch;

    render(<Markdown text={'![图片](/api/notes/images/missing)'} />);

    await waitFor(() => screen.getByText('[图片加载失败]'));
  });
});

it('用流程图显示有序步骤，并保留普通代码与引用', () => {
  render(<Markdown text={[
    '## 请求重试', '> 先检查上一轮状态。', '```flow', '接收请求', '查询记录', '返回结果', '```',
    '```java', 'return result;', '```',
  ].join('\n')} />);
  expect(screen.getByRole('heading', { name: '请求重试' })).toBeInTheDocument();
  expect(screen.getByText('先检查上一轮状态。').tagName).toBe('BLOCKQUOTE');
  const flow = screen.getByRole('list', { name: '流程步骤' });
  expect(within(flow).getAllByRole('listitem').map((item) => item.textContent))
    .toEqual(['接收请求', '查询记录', '返回结果']);
  expect(screen.getByText('return result;').closest('pre')).not.toBeNull();
});
