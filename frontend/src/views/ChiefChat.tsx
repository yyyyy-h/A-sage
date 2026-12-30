import { ExecutionTrace } from './ExecutionTrace';
import { ContextReport } from '../components/ContextReport';
import { api } from '../api/client';
import type { Report } from './PlanningReview';
import { ThinkingIcon, ProgressTimeline, formatDuration } from '../components/ProgressTimeline';
import { useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { ArrowUp, Undo2, ChevronDown, ChevronUp, Check, Paperclip, Sparkles, X } from 'lucide-react';
import { chiefChatHistory, sendChiefMessage, type ChiefProposal, type ChiefStep, type ChiefTurn } from '../api/chief-chat';
import { localDayKey } from '../api/chief-plans';
import type { TaskSuggestion } from '../api/schedule';
import { LIBRARY_FILE_ACCEPT } from './LibraryView';
import Markdown from '../components/Markdown';
import ChatAttachment from '../components/ChatAttachment';
import { filesFromClipboard, useAttachmentStatus } from '../components/chat-attachments';
import { libraryFileUrl, uploadLibraryFile, type LibraryFile } from '../api/client';
import type { PlanDay } from './ChiefPlanPane';

type PlanProposal = { id: string; partial: boolean; target: PlanDay };

type Draft = { id: string; undoId?: string; text: string; suggestionId?: string; suggestionTitle?: string; planDay?: string; proposalId?: string; updatePlan: boolean; applyPlan: boolean; attachmentIds: string[] };

function latestPlanProposal(turn: ChiefTurn | undefined, topic: PlanDay | null): PlanProposal | undefined {
  if (!turn?.proposal) return;
  const { day } = turn.proposal;
  const now = new Date();
  const today = localDayKey(now);
  const tomorrow = localDayKey(new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1));
  if ((day !== today && day !== tomorrow) || (topic && day !== topic.day)) return;
  return { id: turn.id, partial: !!turn.proposal.patch, target: { day, label: day === today ? '今日' : '明日' } };
}

function confirmsPlan(input: string) {
  const compact = input.replace(/[\s，,。.!！、]/g, '');
  // Only standalone approvals may write. Qualifiers and edits stay in discussion.
  return /^(?:好的?|可以|行|嗯|对|没问题)?(?:那)?(?:就)?(?:(?:按(?:照)?(?:刚才(?:说的|商量的|讨论的)?|这个(?:方案|安排)?|这一?版|上面(?:的方案)?|这样|这个计划)|这样|这么)(?:来|安排|排|执行|定|改|调整|写入日历)|确认(?:写入日历|这版安排|调整|修改|变更)?|采用这版|写入日历)(?:吧|把|了|就行|就好)?$/.test(compact);
}

function ProposalCard({ proposal }: { proposal: ChiefProposal }) {
  const patch = proposal.patch;
  if (patch) {
    const labels = { move: '改期', add: '新增', cancel: '取消' };
    const range = (e: { startsAt: string; endsAt: string }) =>
      [e.startsAt, e.endsAt].map(t => t.startsWith(proposal.day) ? t.slice(11, 16) : t.slice(5, 16).replace('T', ' ')).join('–');
    return <section className="chief-proposal chief-patch" aria-label={proposal.day + ' 局部调整'}>
      <header><strong>{proposal.day}</strong><span>局部调整 · {patch.changes.length} 项</span></header>
      {patch.changes.map((edit, i) => {
        const original = patch.originals.find(e => e.id === edit.eventId);
        return <div key={i} data-action={edit.action}>
          <span>{labels[edit.action]}</span>
          <div><strong>{edit.title}</strong><small>
            {original && range(original)}{original && edit.start && ' → '}
            {edit.start && <b>{edit.start}–{edit.end}</b>}
          </small></div>
        </div>;
      })}
      {patch.conflicts.map(event => <div key={event.id} data-action="cancel">
        <span>覆盖</span><div><strong>{event.title}</strong><small>{range(event)}</small></div>
      </div>)}
    </section>;
  }
  const { blocks, deferred } = proposal.contents;
  return <section className="chief-proposal" aria-label={proposal.day + ' 日程方案'}>
    <header><strong>{proposal.day}</strong><span>日程方案</span></header>
    {blocks.map(block => <div key={block.start} data-buffer={block.kind === 'buffer' || undefined}>
      <time>{block.start}–{block.end}</time>
      <div><strong>{block.kind === 'buffer' && '留白 · '}{block.title}</strong>
        {block.reason && <small>{block.reason}</small>}</div>
    </div>)}
    {!!deferred.length && <details><summary>顺延或等待 · {deferred.length} 项</summary>
      {deferred.map((item, i) => <p key={i}>{item.title} · {item.reason}</p>)}</details>}
  </section>;
}

const outcomeLabels = {
  ANSWER: '处理记录', QUESTION: '待你补充', PROPOSAL: '已生成方案', DRAFT: '草案已更新',
  CONFIRM: '待确认', APPLIED: '已写入', UNDONE: '已撤销', UNCHANGED: '未改动', FAILED: '未执行',
} satisfies Record<NonNullable<ChiefTurn['outcome']>, string>;

function ChiefProgress({ traceId, onContinue, stages, outcome, active = false, writing = false }: {
  traceId: string; onContinue?: () => void; outcome?: ChiefTurn['outcome'];
  stages: (ChiefStep | string)[]; active?: boolean; writing?: boolean;
}) {
  const [startedAt] = useState(() => performance.now());
  const [elapsed, setElapsed] = useState(0);
  useEffect(() => {
    if (!active) return;
    const timer = window.setInterval(() => setElapsed(Math.floor((performance.now() - startedAt) / 1000)), 500);
    return () => window.clearInterval(timer);
  }, [active, startedAt]);

  const report = stages.find(step => typeof step !== 'string' && step.text === '本轮上下文');
  const steps = stages.filter(step => step !== report).map((step) => typeof step === 'string' ? { label: step, elapsedMs: null }
    : { label: step.text, detail: step.detail, elapsedMs: step.elapsedMs });
  const duration = steps.every(step => step.elapsedMs != null)
    ? formatDuration(steps.reduce((sum, step) => sum + (step.elapsedMs ?? 0), 0)) : null;
  const showWriting = writing && steps.at(-1)?.label !== '输出正文';
  const label = active ? '正在思考' : outcomeLabels[outcome ?? 'ANSWER'];
  return (
    <><details className={`chief-chat-progress thinking-summary${active ? ' thinking-progress' : ''}`}
      open={active} data-active={active}>
      <summary>
        {active ? <ThinkingIcon /> : (outcome === 'APPLIED' || outcome === 'UNDONE') && <Check className="thinking-icon" aria-hidden="true" />}
        <span className="chief-progress-label">{label}</span>
        <span className="thinking-elapsed">· {active ? `${elapsed} 秒` : duration ?? `${stages.length} 步`}</span>
      </summary>
      {active && <span className="chief-progress-announcement" role="status">{steps.at(-1)?.label ?? '正在准备本轮回复'}</span>}
      <ExecutionTrace kind="chief" id={traceId} active={active} onContinue={onContinue} />
      <ProgressTimeline steps={steps} active={active} writing={showWriting} />
    </details>
    {report && typeof report !== 'string' && <ContextReport detail={report.detail} />}</>
  );
}

export default function ChiefChat({ onReview, discussion, planDiscussion, onClearDiscussion, onPlanUpdated }: {
  discussion: { item: TaskSuggestion } | null;
  planDiscussion: PlanDay | null;
  onClearDiscussion: () => void;
  onReview?: (text: string, saved: () => void) => void;
  onPlanUpdated: (day?: string) => void;
}) {
  const [ask,setAsk] = useState<Report['daily'][number]>();
  const [replyTo,setReplyTo] = useState('');
  const [expanded, setExpanded] = useState(false);
  const [input, setInput] = useState('');
  const [turns, setTurns] = useState<ChiefTurn[]>([]);
  const [pending, setPending] = useState<Draft>();
  const [attachments, setAttachments] = useState<LibraryFile[]>([]);
  const [uploading, setUploading] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);
  const [stages, setStages] = useState<ChiefStep[]>([]);
  useAttachmentStatus(attachments, setAttachments);
  const [preview, setPreview] = useState('');
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const [historyVersion, setHistoryVersion] = useState(0);
  const retry = useRef<Draft | undefined>(undefined);
  const transcript = useRef<HTMLDivElement>(null);
  const expandButton = useRef<HTMLButtonElement>(null);
  const titleId = useId();
  const historyId = useId();

  useEffect(() => {
    let active = true;
    void chiefChatHistory().then((history) => {
      if (active) setTurns(history);
    }).catch(() => {
      if (active) setError('暂时无法读取幕僚长的历史对话。');
    }).finally(() => {
      if (active) setLoading(false);
    });
    return () => { active = false; };
  }, [historyVersion]);

  useEffect(() => {
    if (discussion || planDiscussion) setExpanded(true);
  }, [discussion, planDiscussion]);

  useEffect(() => {
    const element = transcript.current;
    if (expanded && element) element.scrollTop = element.scrollHeight;
  }, [expanded, turns.length, pending, ask?.questionId]);

  function followTranscript() {
    const element = transcript.current;
    if (element && element.scrollHeight - element.scrollTop - element.clientHeight < 80) {
      requestAnimationFrame(() => { element.scrollTop = element.scrollHeight; });
    }
  }

  function collapse() {
    setExpanded(false);
    requestAnimationFrame(() => expandButton.current?.focus());
  }

  async function attach(files: File[]) {
    if (!files.length || uploading || pending) return;
    const remaining = 6 - attachments.length;
    const errors: string[] = files.length > remaining ? ['每条消息最多附加 6 个文件。'] : [];
    setUploading(true);
    setError('');
    try {
      for (const file of files.slice(0, remaining)) {
        try {
          const uploaded = await uploadLibraryFile(file);
          setAttachments((current) => current.some(({ id }) => id === uploaded.id) ? current : [...current, uploaded]);
        } catch (failure) {
          errors.push(`${file.name} · ${failure instanceof Error ? failure.message : '上传失败'}`);
        }
      }
      setError(errors.join(' / '));
    } finally {
      setUploading(false);
    }
  }

  function messageFiles(files?: Pick<LibraryFile, 'id' | 'name'>[]) {
    if (!files?.length) return null;
    return <div className="chat-message-attachments">
      {files.map(file => <ChatAttachment key={file.id} file={file} onOpen={() => void openAttachment(file)} />)}
    </div>;
  }

  async function openAttachment(file: Pick<LibraryFile, 'id' | 'name'>) {
    try {
      const url = await libraryFileUrl(file.id);
      const link = document.createElement('a');
      link.href = url;
      link.download = file.name;
      link.click();
      window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch {
      setError('暂时无法打开附件。');
    }
  }

  useEffect(() => {
    let active=true;
    let timer: ReturnType<typeof setTimeout>;
    let version=0;
    async function check() {
      clearTimeout(timer);
      const id=++version;
      let delay=60000;
      try {
        const data=await api<Report>('/api/workspace/planning-review?day='+localDayKey(new Date()));
        if (!active || id!==version) return;
        const next=data.daily?.find(r=>r.questionId && r.question);
        setAsk(next);
        if (data.daily?.some(r=>r.status==='running')) delay=3000;
      } catch { /* keep the conversation available when the review service is offline */ }
      if (active && id===version) timer=setTimeout(check,delay);
    }
    void check();
    window.addEventListener('review-change',check);
    return ()=>{active=false;clearTimeout(timer);window.removeEventListener('review-change',check);};
  },[]);
  const replying=!!ask?.questionId && replyTo===ask.questionId && !planDiscussion && !discussion;
  const blocked = !!pending || loading || uploading || attachments.some(({ status }) => status !== 'ready');
  const proposal = discussion ? undefined : latestPlanProposal(turns.at(-1), planDiscussion);

  async function send(mode: 'chat' | 'draft' | 'calendar' | 'undo' | 'confirm' = 'chat', undoId?: string, pendingId?: string) {
    const applyPlan = mode === 'calendar' || (mode === 'chat' && !replying && !!proposal && attachments.length === 0 && confirmsPlan(input));
    const updatePlan = mode === 'draft';
    const approved = applyPlan || (updatePlan && !input.trim() && !attachments.length) ? proposal : undefined;
    const typed = pendingId ? "确认执行 " + pendingId.slice(0, 8) : input.trim();
    const text = undoId ? "撤销这次操作" : replying && typed && mode==='chat' ? '【复盘回应 '+replyTo+'】'+typed : typed || (applyPlan ? (proposal?.partial ? '确认局部调整' : '按这版安排更新当天日程。')
      : updatePlan ? '根据我们刚才讨论的安排更新当天草案。'
      : attachments.length ? '请阅读我附上的文件，并概括主要内容。' : '');
    if (!text || blocked) return;
    const suggestion = undoId ? undefined : discussion?.item;
    const planDay = undoId ? undefined : approved?.target.day ?? planDiscussion?.day;
    const attachmentIds = attachments.map(({ id }) => id);
    const previous = retry.current;
    const draft = previous?.text === text && previous.undoId === undoId && previous.suggestionId === suggestion?.id
      && previous.planDay === planDay && previous.proposalId === approved?.id && previous.updatePlan === updatePlan && previous.applyPlan === applyPlan
      && previous.attachmentIds.join(',') === attachmentIds.join(',')
      ? previous : { id: crypto.randomUUID(), undoId, text, suggestionId: suggestion?.id, suggestionTitle: suggestion?.title,
        planDay, proposalId: approved?.id, updatePlan, applyPlan, attachmentIds };
    retry.current = draft;
    setExpanded(true);
    setPending(draft);
    setPreview('');
    setStages([]);
    setError('');
    setInput('');
    try {
      const saved = await sendChiefMessage({ id: draft.id, undoId: draft.undoId, text: draft.text, suggestionId: draft.suggestionId, planDay: draft.planDay,
        proposalId: draft.proposalId, updatePlan: draft.updatePlan, applyPlan: draft.applyPlan, attachmentIds: draft.attachmentIds }, (fragment) => {
        setPreview((current) => current + fragment);
        followTranscript();
      }, (stage, finished) => {
        setStages((current) => [...(finished ? current.slice(0, -1) : current), stage]);
        followTranscript();
      });
      if (replying && typed) {
        setReplyTo('');
        setAsk(undefined);
        window.dispatchEvent(new Event('review-change'));
      }
      setTurns((current) => current.some(({ id }) => saved.id === id) ? current : [...current, saved]);
      if (undoId || saved.progress?.some(step => typeof step !== 'string' && step.calendarWrite && !saved.undoable)) {
        setHistoryVersion(value => value + 1);
      }
      retry.current = undefined;
      setAttachments([]);
      if (saved.progress?.some(step => typeof step !== 'string' && step.calendarWrite)) onPlanUpdated();
      if ((draft.updatePlan || draft.applyPlan) && draft.planDay) onPlanUpdated(draft.planDay);
      if (!draft.planDay) onClearDiscussion();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '幕僚长暂时无法回复。');
      setInput(typed);
    } finally {
      setPending(undefined);
      setPreview('');
    }
  }

  return <>
    <div className="chief-chat-dock-space" aria-hidden="true" />
    <section className={`chief-chat${expanded ? ' chief-chat-expanded' : ''}`}
      role={expanded ? 'dialog' : undefined} aria-labelledby={titleId}
      onKeyDown={(event) => {
        if (expanded && event.key === 'Escape' && !(event.target as HTMLElement).closest('dialog')) {
          event.preventDefault();
          collapse();
        }
      }}>
      <header className="chief-chat-header">
        <h2 id={titleId}><Sparkles size={17} aria-hidden="true" />与幕僚长对话{ask && !expanded && <button className="ghost" type="button" onClick={()=>setExpanded(true)}>有个复盘问题</button>}</h2>
        <button type="button" className="ghost" ref={expandButton}
          aria-expanded={expanded} aria-controls={historyId}
          title={expanded ? '收起对话' : '展开对话'}
          aria-label={expanded ? '收起对话' : '展开对话'}
          onClick={expanded ? collapse : () => setExpanded(true)}>
          {expanded ? <ChevronDown size={18} aria-hidden="true" /> : <ChevronUp size={18} aria-hidden="true" />}
        </button>
      </header>
      <div className="chief-chat-history" id={historyId} inert={!expanded} ref={transcript} aria-label="幕僚长对话记录" role="region">
        <div className="chief-chat-messages">
          {loading && <p className="chief-chat-empty" role="status">正在读取对话记录…</p>}
          {!loading && !error && !turns.length && !pending && !ask && <p className="chief-chat-empty">可以从今天最需要做的取舍聊起。</p>}
          {turns.map((turn) => <article key={turn.id} className="chief-chat-turn">
            <div className="chief-chat-question">
              {turn.suggestionTitle && <small>{turn.suggestionTitle}</small>}
              {messageFiles(turn.attachments)}
              {turn.question}
            </div>
            <div className="chief-chat-answer">
              {!!turn.progress?.length && <ChiefProgress traceId={turn.id} onContinue={blocked || input.trim() || turn.id !== turns.at(-1)?.id ? undefined : () => {
                  setInput('请先核对上一轮已完成的操作，只继续剩余任务。');
                  document.querySelector<HTMLTextAreaElement>('.chief-chat-input textarea')?.focus();
                }} stages={turn.progress}
                outcome={turn.pending && turn.id !== turns.at(-1)?.id ? 'ANSWER' : turn.outcome} />}
              <Markdown text={turn.answer} />
              {turn.pending && turn.id === turns.at(-1)?.id && <button type="button" className="ghost chief-chat-plan-action"
                disabled={blocked || replying || !!input.trim() || attachments.length > 0}
                onClick={() => void send('confirm', undefined, turn.id)}>确认执行</button>}
              {turn.undoable && <button type="button" className="ghost chief-chat-plan-action"
                disabled={blocked || !!input.trim() || attachments.length > 0}
                onClick={() => void send('undo', turn.id)}>
                <Undo2 size={14} aria-hidden="true" /> 撤销这次操作
              </button>}
              {turn.proposal && <ProposalCard proposal={turn.proposal} />}
              {proposal?.id === turn.id && !pending && <>
                <small className="chief-proposal-note">{proposal.partial ? '只调整上方列出的日程，其余安排保持不变。' : '确认后将替换当天尚未开始的幕僚长安排，并覆盖冲突日程。留白不写入日历。'}</small>
                <button type="button" className="ghost chief-chat-plan-action"
                disabled={blocked || !!input.trim() || attachments.length > 0}
                onClick={() => void send('calendar')}>{proposal.partial ? '确认局部调整' : `用这版更新${proposal.target.label}日程`}</button></>}
            </div>
          </article>)}
          {ask && !pending && !discussion && !planDiscussion && <article className="review-ask">
            <small>{ask.day} · 幕僚长想了解</small>
            <p>{ask.question}</p>
            <button className="ghost" type="button" onClick={()=>{
              setReplyTo(replying?'':ask.questionId!);
              document.querySelector<HTMLTextAreaElement>('.chief-chat-input textarea')?.focus();
            }}>{replying?'取消引用':'回答这个问题'}</button>
            <button type="button" className="ghost" onClick={async()=>{
              try {
                await api<void>('/api/workspace/planning-review/questions/'+ask.questionId,{method:'DELETE'});
                setAsk(undefined);setReplyTo('');
              } catch { setError('暂时无法跳过问题'); }
            }}>跳过</button>
          </article>}
          {pending && <article className="chief-chat-turn">
            <div className="chief-chat-question">{messageFiles(attachments)}{pending.text.replace(/^【复盘回应 [^】]+】/,'')}</div>
            <div className="chief-chat-answer">
              <ChiefProgress traceId={pending.id} stages={stages} active writing={!!preview} />
              {preview && <Markdown text={preview} />}
            </div>
          </article>}
        </div>
      </div>
      {error && <div className="chief-chat-error" role="alert">
        {error}
        {!turns.length && !input && <button type="button" className="ghost"
          onClick={() => { setError(''); setLoading(true); setHistoryVersion((n) => n + 1); }}>重新加载</button>}
      </div>}
      <form className="chief-chat-form" onSubmit={(event: FormEvent) => { event.preventDefault(); void send(); }}>
        {onReview && !pending && !attachments.length && /完成|做完|没做|推迟|延期|延后|搞定/.test(input) &&
          <div className="chief-chat-topic"><span>记录今天的执行情况？</span>
            <button type="button" className="ghost" onClick={() => onReview(input, () => setInput(''))}>预填回顾</button>
          </div>}
        {(discussion || planDiscussion) && <div className="chief-chat-topic">
          <span>{planDiscussion ? `讨论 · ${planDiscussion.label}安排` : `讨论 · ${discussion?.item.title}`}</span>
          {planDiscussion && !proposal?.partial && <button type="button" className="ghost" disabled={blocked}
            onClick={() => void send('draft')}>更新草案</button>}
          <button type="button" className="ghost" aria-label={planDiscussion ? '取消规划改稿' : '移除建议引用'} disabled={!!pending}
            onClick={onClearDiscussion}><X size={14} /></button>
        </div>}
        {!pending && !!attachments.length && <div className="chat-document-attachments chief-chat-attachments">
          {attachments.map((file) => <ChatAttachment key={file.id} file={file}
            status={file.status === 'ready' ? undefined : file.status === 'failed' ? '解析失败' : '正在解析'}
            onOpen={() => void openAttachment(file)}
            onRemove={pending ? undefined : () => setAttachments((current) => current.filter(({ id }) => id !== file.id))} />)}
        </div>}
        <input type="file" accept={LIBRARY_FILE_ACCEPT} ref={fileInput} hidden multiple onChange={(event) => {
          void attach(Array.from(event.currentTarget.files ?? []));
          event.currentTarget.value = '';
        }} />
        <div className="chief-chat-input">
          <button type="button" className="ghost" aria-label="添加附件" disabled={!!pending || uploading || attachments.length >= 6}
            onClick={() => fileInput.current?.click()}><Paperclip size={16} aria-hidden="true" /></button>
          <textarea aria-label="给幕僚长发消息" placeholder={replying?'说说你当时是怎么决定的…':'和幕僚长聊聊现在要处理的事…'} rows={expanded ? 2 : 1} maxLength={replying ? 3700 : 4000}
            value={input} disabled={!!pending} onChange={(event) => setInput(event.target.value)}
            onPaste={(event) => {
              const files = filesFromClipboard(event.clipboardData);
              if (!files.length) return;
              event.preventDefault();
              void attach(files);
            }}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
                event.preventDefault();
                event.currentTarget.form?.requestSubmit();
              }
            }} />
          <button className="primary" aria-label="发送给幕僚长" disabled={(!input.trim() && !attachments.length) || blocked}>
            <ArrowUp size={18} aria-hidden="true" />
          </button>
        </div>
        {uploading && <span className="chief-feedback" role="status">正在上传附件…</span>}
      </form>
    </section>
  </>;
}
