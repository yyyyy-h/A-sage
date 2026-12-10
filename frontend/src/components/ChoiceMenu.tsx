import { useCallback, useId, useLayoutEffect, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { Check, ChevronDown } from 'lucide-react';
import { useAnchoredPopover } from './useAnchoredPopover';

type Option<T> = { value: T; label: string; icon?: ReactNode };

export default function ChoiceMenu<T extends string>({ label, value, options, onChange, disabled, compact }: {
  label: string;
  value: T;
  options: readonly Option<T>[];
  onChange: (value: T) => void;
  disabled?: boolean;
  compact?: boolean;
}) {
  const menuId = useId();
  const trigger = useRef<HTMLButtonElement>(null);
  const panel = useRef<HTMLDivElement>(null);
  const [anchor, setAnchor] = useState<HTMLButtonElement | null>(null);
  const firstFocus = useRef(0);
  const selectedIndex = options.findIndex((option) => option.value === value);
  const selected = options[selectedIndex];
  const dismiss = useCallback(() => setAnchor(null), []);
  useAnchoredPopover(panel, anchor, dismiss);

  function focusItem(index: number) {
    panel.current?.querySelectorAll<HTMLButtonElement>('button')[index]?.focus();
  }

  useLayoutEffect(() => {
    if (anchor) focusItem(firstFocus.current);
  }, [anchor]);

  function open(index: number) {
    if (disabled || !options.length) return;
    firstFocus.current = Math.max(0, index);
    setAnchor(trigger.current);
  }

  function close() {
    trigger.current?.focus({ preventScroll: true });
    dismiss();
  }

  function menuKey(event: KeyboardEvent, index: number) {
    const last = options.length - 1;
    if (event.key === 'Escape') {
      event.preventDefault();
      event.stopPropagation();
      close();
      return;
    }
    if (event.key === 'ArrowDown') focusItem(index === last ? 0 : index + 1);
    else if (event.key === 'ArrowUp') focusItem(index === 0 ? last : index - 1);
    else if (event.key === 'Home') focusItem(0);
    else if (event.key === 'End') focusItem(last);
    else if (event.key.length === 1 && event.key !== ' ' && !event.ctrlKey && !event.metaKey && !event.altKey) {
      const key = event.key.toLocaleLowerCase();
      const match = [...options.slice(index + 1), ...options.slice(0, index + 1)]
        .find((option) => option.label.toLocaleLowerCase().startsWith(key));
      if (!match) return;
      focusItem(options.indexOf(match));
    } else return;
    event.preventDefault();
  }

  return (
    <div className="choice-menu" data-compact={compact || undefined}
      onBlur={(event) => { if (!event.currentTarget.contains(event.relatedTarget)) dismiss(); }}>
      <button ref={trigger} type="button" className="choice-trigger" aria-label={label} title={selected?.label}
        aria-disabled={disabled || undefined} aria-haspopup="menu" aria-expanded={anchor !== null}
        aria-controls={anchor ? menuId : undefined} onClick={() => anchor ? close() : open(selectedIndex)}
        onKeyDown={(event) => {
          if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return;
          event.preventDefault();
          open(event.key === 'ArrowUp' ? options.length - 1 : 0);
        }}>
        {selected?.icon}<span className="choice-text">{selected?.label ?? '请选择'}</span>
        <ChevronDown className="choice-chevron" size={14} aria-hidden="true" />
      </button>
      {anchor && <div className="choice-options anchored-popover" ref={panel} id={menuId} popover={typeof HTMLElement.prototype.showPopover === 'function' ? 'manual' : undefined}
        role="menu" aria-label={label}>
        {options.map((option, index) => <button key={option.value} type="button" role="menuitemradio"
          aria-checked={option.value === value} tabIndex={-1} onKeyDown={(event) => menuKey(event, index)}
          onClick={() => {
            close();
            if (!disabled && option.value !== value) onChange(option.value);
          }}>
          {option.icon}<span className="choice-text">{option.label}</span>
          {option.value === value && <Check size={14} aria-hidden="true" />}
        </button>)}
      </div>}
    </div>
  );
}
