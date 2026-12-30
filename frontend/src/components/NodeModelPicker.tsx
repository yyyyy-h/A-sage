import ChoiceMenu from './ChoiceMenu';
import { getAccountDeepSeek, type AccountDeepSeekStatus } from '../api/client';
import { useEffect, useId, useRef, useState } from 'react';
import { ChevronDown } from 'lucide-react';
import type { NodeModelSettings } from '../api/client';

const storageKey = 'notes-agent.node-model';
const efforts = ['low', 'high', 'max'] as const;
const effortLabels = ['低', '高', '最高'];
const labels = { 'deepseek-flash': 'deepseek-flash', 'deepseek-v4-pro': 'deepseek-v4-pro' } as const;
const defaults: NodeModelSettings = {
  model: 'deepseek-flash', thinking: true, temperature: 0.7, reasoningEffort: 'high',
};

export function readNodeModel(): NodeModelSettings {
  try {
    const data = JSON.parse(localStorage.getItem(storageKey) ?? 'null');
    if (data && Object.hasOwn(labels, data.model) && typeof data.thinking === 'boolean'
      && typeof data.temperature === 'number' && data.temperature >= 0 && data.temperature <= 2
      && efforts.includes(data.reasoningEffort)) return data;
  } catch {
    // Settings still work for the current view when storage is unavailable.
  }
  return defaults;
}

export default function NodeModelPicker({ settings, onChange, disabled }: {
  settings: NodeModelSettings;
  onChange: (settings: NodeModelSettings) => void;
  disabled: boolean;
}) {
  const [open, setOpen] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const panelId = useId();
  const effortIndex = efforts.indexOf(settings.reasoningEffort);

  const [route, setRoute] = useState<AccountDeepSeekStatus>();
  useEffect(() => {
    let current = true;
    const changed = (event: Event) => { current = false; setRoute((event as CustomEvent<AccountDeepSeekStatus>).detail); };
    window.addEventListener('account-route', changed);
    void getAccountDeepSeek().then(value => { if (current) setRoute(value); }).catch(() => {});
    return () => { current = false; window.removeEventListener('account-route', changed); };
  }, []);
  if (route?.enabled && route.baseUrl !== 'https://api.deepseek.com') {
    const level = route.baseUrl === 'http://127.0.0.1:8317/v1' && route.model === 'gpt-6.3-astra' && route.effort === 'light' ? 'low' : route.effort;
    return <span className="node-model-trigger"  title="在用户中心更改模型">{[route.model, level].filter(Boolean).join(' · ')}</span>;
  }

  function update(change: Partial<NodeModelSettings>) {
    const next = { ...settings, ...change };
    onChange(next);
    try {
      localStorage.setItem(storageKey, JSON.stringify(next));
    } catch {
      // Keep the in-memory selection.
    }
  }

  return (
    <div className="node-model-picker"
      onBlur={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget)) setOpen(false);
      }}
      onKeyDown={(event) => {
        if (event.key === 'Escape' && open) {
          setOpen(false);
          trigger.current?.focus();
        }
      }}>
      <button ref={trigger} type="button" className="node-model-trigger"
        aria-label="节点 Agent 模型设置" aria-expanded={open && !disabled} aria-controls={panelId}
        disabled={disabled} onClick={() => setOpen(!open)}>
        {labels[settings.model]}
        <span className="node-model-mode">{settings.thinking ? '思考' : settings.temperature.toFixed(1)}</span>
        <ChevronDown size={14} strokeWidth={1.7} aria-hidden="true" />
      </button>
      {open && !disabled && (
        <section id={panelId} className="node-model-panel" aria-label="节点 Agent 参数">
          <div className="node-model-row">
            <span>节点 Agent 模型</span>
            <ChoiceMenu label="节点 Agent 模型" value={settings.model} onChange={(model) => update({ model })}
              options={[{ value: 'deepseek-flash', label: 'DeepSeek Flash' }, { value: 'deepseek-v4-pro', label: 'DeepSeek V4 Pro' }]} />
          </div>
          <label className="node-model-row">
            <span>思考模式</span>
            <input type="checkbox" role="switch" checked={settings.thinking}
              onChange={(event) => update({ thinking: event.target.checked })} />
          </label>
          {settings.thinking ? (
            <label className="node-model-range">
              <span>思考强度 <output>{effortLabels[effortIndex]}</output></span>
              <input type="range" aria-label="思考强度" aria-valuetext={effortLabels[effortIndex]}
                min={0} max={2} step={1} value={effortIndex}
                onChange={(event) => update({ reasoningEffort: efforts[event.target.valueAsNumber] })} />
              <span className="node-model-scale" aria-hidden="true"><span>低</span><span>高</span><span>最高</span></span>
            </label>
          ) : (
            <label className="node-model-range">
              <span>温度 <output>{settings.temperature.toFixed(1)}</output></span>
              <input type="range" aria-label="温度" min={0} max={2} step={0.1} value={settings.temperature}
                onChange={(event) => update({ temperature: event.target.valueAsNumber })} />
              <span className="node-model-scale" aria-hidden="true"><span>更稳定</span><span>更多变化</span></span>
            </label>
          )}
        </section>
      )}
    </div>
  );
}
