import type { CSSProperties } from 'react';
import type { HarnessCall } from '../api/client';

const format = new Intl.NumberFormat('en-US', { notation: 'compact', maximumFractionDigits: 1 });
const tokens = (value: number) => format.format(value);
const roleLabels: Record<HarnessCall['role'], string> = {
  planner: '对话规划 Agent', profile_recall: '相关记忆筛选', node: '节点 Agent', compression: '历史压缩',
  intent: '学习意图识别', note: '笔记草稿生成', study_plan: '学习路径规划',
};

export function readHarnessUsage(value: unknown): HarnessCall[] | undefined {
  if (!Array.isArray(value)) return undefined;
  const calls = value.filter((call): call is HarnessCall =>
    typeof call?.role === 'string' && Object.hasOwn(roleLabels, call.role) &&
    [call.tokens_in, call.tokens_out].every((count) => Number.isFinite(count) && count >= 0) &&
    (call.context === undefined || (call.context?.budget > 0 && Number.isFinite(call.context.budget) &&
      [call.context.system_tokens, call.context.context_tokens, call.context.history_tokens]
        .every((count) => Number.isFinite(count) && count >= 0))));
  return calls.length > 0 ? calls : undefined;
}

export default function HarnessUsage({ calls }: { calls: HarnessCall[] }) {
  const input = calls.reduce((sum, call) => sum + call.tokens_in, 0);
  const output = calls.reduce((sum, call) => sum + call.tokens_out, 0);
  const cacheReported = calls.filter((call) => typeof call.cached_tokens === 'number' && call.tokens_in > 0);
  const cacheInput = cacheReported.reduce((sum, call) => sum + call.tokens_in, 0);
  const cacheHits = cacheReported.reduce((sum, call) => sum + (call.cached_tokens ?? 0), 0);
  const latest = new Map(calls.map((call) => [call.role, call]));
  const peak = Math.max(0, ...calls.map(({ tokens_in, context }) => context ? tokens_in / context.budget : 0));
  const percent = (value: number) => value.toLocaleString('zh-CN', { style: 'percent', maximumFractionDigits: 1 });

  return (
    <details className="harness-usage">
      <summary aria-label="查看最近模型用量"
        aria-description={peak > 0 ? `预算峰值 ${percent(peak)}` : undefined}>
        <span>{calls.length} 次调用</span>
        {(input > 0 || output > 0) && <span>{tokens(input + output)} tok</span>}
        {cacheInput > 0 && <span>缓存命中 {percent(cacheHits / cacheInput)}</span>}
        {peak > 0 && (
          <span className="harness-usage-peak" title={`预算峰值 ${percent(peak)}`}>
            <span className="harness-usage-ring" aria-hidden="true"
              style={{ '--usage-progress': `${Math.min(peak, 1) * 100}%` } as CSSProperties} />
            {percent(peak)}
          </span>
        )}
      </summary>
      <div className="harness-usage-panel">
        <strong>最近模型用量</strong>
        <div className="harness-usage-totals">输入 {tokens(input)} · 输出 {tokens(output)} tok</div>
        {[...latest.values()].map(({ role, context, tokens_in, tokens_out }) => {
          if (!context) return (
            <section key={role} className="harness-usage-role harness-usage-row">
              <strong>{roleLabels[role]}</strong>
              <span>输入 {tokens(tokens_in)} · 输出 {tokens(tokens_out)} tok</span>
            </section>
          );
          const parts = [
            { name: '系统提示词', key: 'system', count: context.system_tokens },
            { name: '本轮与共享信息', key: 'context', count: context.context_tokens },
            { name: '对话历史', key: 'history', count: context.history_tokens },
          ];
          return (
            <section key={role} className="harness-usage-role">
              <div className="harness-usage-row">
                <strong>{roleLabels[role]}</strong>
                <span>{tokens_in > 0 ? tokens(tokens_in) : '—'} / {tokens(context.budget)}</span>
              </div>
              <div className="harness-usage-track" aria-hidden="true">
                {parts.map(({ key, count }) => <i key={key} data-part={key}
                  style={{ width: percent(Math.min(1, count / context.budget)) }} />)}
              </div>
              {parts.map(({ name, key, count }) => (
                <div key={key} className="harness-usage-row">
                  <span><i className="harness-usage-dot" data-part={key} />{name}</span>
                  <span>~{tokens(count)}</span>
                </div>
              ))}
              {context.history_truncated && <small>较早历史已按预算裁剪</small>}
              {context.memory?.status === 'compacted' &&
                <div><small>已压缩 {context.memory.compacted_messages} 条早期消息</small></div>}
              {context.memory?.status === 'degraded' &&
                <div><small>记忆服务暂不可用，已使用可用对话</small></div>}
              {context.intent_revision &&
                <div><small>共享学习意图 v{context.intent_revision.version}</small></div>}
              {context.learning_preferences_applied &&
                <div><small>已读取学习偏好</small></div>}
              {!!context.memory?.recalled_message_ids?.length &&
                <div><small>召回 {context.memory.recalled_message_ids.length} 条原话证据</small></div>}
              {context.node_understanding?.read_version &&
                <div><small>已读取节点理解记录 v{context.node_understanding.read_version}</small></div>}
              {context.node_understanding?.saved_version &&
                <div><small>已记录用户纠正 v{context.node_understanding.saved_version}</small></div>}
              {context.node_understanding?.status === 'degraded' &&
                <div><small>节点理解记录暂不可用</small></div>}
              {context.node_understanding?.status === 'conflict' &&
                <div><small>节点理解记录已被其他请求更新</small></div>}
            </section>
          );
        })}
        <small>各项显示最近一次调用。上下文分项为本地估算，圆环按有预算数据的调用计算。</small>
      </div>
    </details>
  );
}
