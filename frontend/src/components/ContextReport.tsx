import type { HarnessCall } from '../api/client';

const names: Record<string, string> = {
  situation: '近况摘要', profile: '长期画像', status: '近期状态', history: '历史消息', recalled: '历史摘要',
  notes: '笔记', pages: '笔记片段', graph: '关联证据组', library: '资料检索',
  web: '网页', attachments: '附件', calendar: '日程', tasks: '任务', rules: '偏好', reviews: '复盘',
};

export function ContextReport({ calls, detail }: { calls?: HarnessCall[]; detail?: string }) {
  const call = calls?.slice().reverse().find(item => item.role === 'node' && item.context?.sources);
  const context = call?.context;
  if (!context && !detail) return null;
  const rows = Object.entries(context?.sources ?? {}).filter(([name, count]) =>
    Object.hasOwn(names, name) && Number.isInteger(count) && count > 0);
  return (
    <details className="context-report">
      <summary>本轮上下文{call && call.tokens_in > 0 && <span> · {call.tokens_in.toLocaleString()} 输入 tokens</span>}</summary>
      {detail && <p>{detail}</p>}
      {context && <>
        <div>{rows.map(([name, count]) => <span key={name}>{names[name]} {count}</span>)}</div>
        {context.observations?.map((item, index) =>
          <p key={index}>近期状态 · {item.date} · {item.source}{item.preliminary && ' · 待确认'}</p>)}
        {context.window && <p>窗口 {context.window.toLocaleString()} · 输入上限 {context.budget.toLocaleString()} tokens</p>}
        {!!context.omitted && <p>受预算限制，省略 {context.omitted} 条较早或相关度较低的记录</p>}
      </>}
    </details>
  );
}
