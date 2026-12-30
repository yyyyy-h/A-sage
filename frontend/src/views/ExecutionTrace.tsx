import { useEffect, useRef, useState } from 'react';
import { api } from '../api/client';
import './execution-trace.css';

type Budget = { rounds: number; calls: number; reads: number; writes: number; retries: number };
type Step = { seq: number; stage: string; label: string; elapsedMs: number; attempt: number; budget: Budget };
type History = { limits: Budget; events: Step[] };
const names: Record<string, string> = {
  APPLIED: '已提交', REJECTED: '未通过校验', UNDONE: '已撤销', PARTIAL: '部分提交', ROLLED_BACK: '已回滚',
  DUPLICATE: '跳过重复提交', CONFIRM: '等待确认', QUESTION: '等待补充', UNCHANGED: '没有更改', undo: '撤销操作',
  decide: '分析下一步', retry: '重试模型请求', recover: '从检查点恢复', unknown: '响应中断，正在核对回执',
  reconciled: '已查回原操作回执', finish: '完成本轮决策', limit: '本轮额度已用完', timeout: '执行超时',
  duplicate: '已停止重复调用', stalled: '连续查询没有新进展', failed: '操作未完成', empty: '没有新结果',
  taskList: '查询待办', eventList: '查询日程', searchContext: '检索个人资料', ContextSearch: '检索个人资料',
  WebLookup: '搜索网页', LibrarySearch: '检索资料库', LibraryRead: '阅读资料', NoteLookup: '查找笔记',
  NoteReadLookup: '阅读笔记', PrerequisiteLookup: '查找相关概念', read: '读取资料', submit: '提交工作区操作',
  taskAdd: '新增待办', taskEdit: '修改待办', taskDelete: '删除待办', eventAdd: '新增日程',
  eventEdit: '修改日程', eventDelete: '删除日程', tools: '批量提交', createEvents: '批量写入日历',
};

export type TraceProps = {
  kind: 'chief' | 'dialogue'; id?: string; active?: boolean; onContinue?: () => void;
};

export function ExecutionTrace({ kind, id, active, onContinue }: TraceProps) {
  const anchor = useRef<HTMLDivElement>(null);
  const [history, setHistory] = useState<History>();
  const list = useRef<HTMLOListElement>(null);
  const [error, setError] = useState(false);
  useEffect(() => {
    setHistory(undefined);
    setError(false);
    const parent = anchor.current?.closest('details');
    if (!parent || !id || !/^[a-f0-9-]{36}$/i.test(id)) return;
    let timer: number | undefined;
    let controller: AbortController | undefined;
    const stop = () => {
      window.clearTimeout(timer);
      controller?.abort();
    };
    const load = async () => {
      stop();
      if (!parent.open) return;
      const request = new AbortController();
      controller = request;
      try {
        const data = await api<History>('/api/workspace/trace/' + kind + '/' + id,
          { signal: request.signal, cache: 'no-store' });
        if (!request.signal.aborted && Array.isArray(data?.events)) {
          setHistory(data);
          setError(false);
        }
      } catch {
        if (!request.signal.aborted) setError(true);
      }
      if (!request.signal.aborted && active) timer = window.setTimeout(load, 1600);
    };
    parent.addEventListener('toggle', load);
    void load();
    return () => { stop(); parent.removeEventListener('toggle', load); };
  }, [kind, id, active]);

  const events = history?.events ?? [];
  const last = events.at(-1);
  useEffect(() => {
    if (active && list.current) list.current.scrollTop = list.current.scrollHeight;
  }, [active, last?.seq]);
  const paused = last && ['limit', 'timeout', 'stalled'].includes(last.stage);
  const steps = events.filter(e => e.stage !== 'done' && e.stage !== 'empty' && !(e.stage === 'failed' && e.label));
  const counts = last && history && [
    ['决策', history.limits.rounds - last.budget.rounds, history.limits.rounds],
    ['工具', history.limits.calls - last.budget.calls, history.limits.calls],
  ];
  return <div ref={anchor} className="execution-trace">
    {last && counts && <>
      <header><strong>执行轨迹</strong>{counts.map(([label, used, limit]) =>
        <span key={label}>{label} {used} / {limit}</span>)}</header>
      <ol ref={list}>{steps.map((step, i) => {
        const tool = step.stage === 'submit' || step.stage === 'read';
        const next = steps.slice(i + 1).find(e => ['read','submit','decide','finish','recover'].includes(e.stage))?.seq ?? Infinity;
        const end = tool && events.find(e => e.seq > step.seq && e.seq < next && ['done','failed','empty'].includes(e.stage));
        return <li key={step.seq} data-stage={end ? end.stage : step.stage}>
          <span>{(tool && names[step.label]) || names[step.stage] || '处理请求'}</span>
          {end && <small>{(end.label !== step.label && names[end.label]) || (end.stage === 'done' ? '已返回' : names[end.stage])} · {(end.elapsedMs / 1000).toFixed(2)} 秒</small>}
          {step.stage === 'recover' && <small>第 {step.attempt} 次执行</small>}
        </li>;
      })}</ol>
      <footer>剩余 {last.budget.reads} 次读取 · {last.budget.writes} 次提交 · {last.budget.retries} 次重试</footer>
      {paused && !active && onContinue && <button type="button" className="ghost" onClick={onContinue}>预填继续请求</button>}
    </>}
    {error && <small>轨迹暂时不可用，重新展开可重试</small>}
  </div>;
}
