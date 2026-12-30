import { Wrench } from 'lucide-react';

export function ThinkingIcon() {
  return (
    <svg className="thinking-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
         strokeWidth="1.65" aria-hidden="true">
      <ellipse className="thinking-ring" cx="12" cy="12" rx="5.6" ry="10" transform="rotate(45 12 12)" />
      <ellipse className="thinking-ring" cx="12" cy="12" rx="5.6" ry="10" transform="rotate(-45 12 12)" />
      <circle cx="12" cy="12" r="1.35" fill="currentColor" stroke="none" />
    </svg>
  );
}

const seconds = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 1 });
export const formatDuration = (ms: number) => ms < 1000 ? `${Math.round(ms)} 毫秒` : `${seconds.format(ms / 1000)} 秒`;

type Step = { label: string; detail?: string; tool?: boolean; result?: string; elapsedMs?: number | null };

export function ProgressTimeline({ steps, active = false, writing = false }: {
  steps: Step[]; active?: boolean; writing?: boolean;
}) {
  return (
    <ol className="thinking-steps" aria-label="处理步骤">
      {steps.length === 0 && !writing && (
        <li className={active ? 'is-active' : undefined}>
          <span className="thinking-step-title" aria-current={active ? 'step' : undefined}>正在准备本轮任务</span>
        </li>
      )}
      {steps.map(({ label, detail, result, tool, elapsedMs }, index) => {
        const current = active && !writing && elapsedMs == null && !result && index === steps.length - 1;
        return (
          <li key={index} className={current ? 'is-active' : undefined}>
            <span className="thinking-step-title" aria-current={current ? 'step' : undefined}>{label}</span>
            {elapsedMs != null && <small className="thinking-step-time">{formatDuration(elapsedMs)}</small>}
            {detail && <p>{detail}</p>}
            {tool && (
              <span className="thinking-tool-result"><Wrench aria-hidden="true" size={13} />{result ?? (current ? '查询中' : '查询结果未记录')}</span>
            )}
          </li>
        );
      })}
      {writing && <li className="is-active"><span className="thinking-step-title" aria-current="step">正在输出正文</span></li>}
    </ol>
  );
}
