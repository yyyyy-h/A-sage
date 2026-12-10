import { useLayoutEffect, type RefObject } from 'react';

export function useAnchoredPopover(
  panelRef: RefObject<HTMLElement | null>,
  anchor: HTMLElement | null,
  onDismiss: () => void,
  placement: 'below' | 'beside' = 'below',
) {
  useLayoutEffect(() => {
    const panel = panelRef.current;
    if (!panel || !anchor) return;
    const opener = anchor;
    const element = panel;
    if (element.showPopover && !element.matches(':popover-open')) element.showPopover();

    function position() {
      const gap = 7;
      const gutter = 12;
      const rect = opener.getBoundingClientRect();
      if (rect.bottom < 0 || rect.top > window.innerHeight || rect.right < 0 || rect.left > window.innerWidth) {
        onDismiss();
        return;
      }
      element.style.minWidth = placement === 'below' ? `${Math.min(rect.width, window.innerWidth - gutter * 2)}px` : '';
      const width = element.offsetWidth;
      const naturalHeight = element.scrollHeight + 2;
      const roomBelow = window.innerHeight - rect.bottom - gap - gutter;
      const roomAbove = rect.top - gap - gutter;
      const right = rect.right + gap;
      const left = rect.left - width - gap;
      const beside = placement === 'beside' && (right + width < window.innerWidth - gutter || left > gutter);
      const above = !beside && naturalHeight > roomBelow && roomAbove > roomBelow;
      const heightLimit = beside ? window.innerHeight - gutter * 2 : Math.max(0, above ? roomAbove : roomBelow);
      element.style.maxHeight = `${heightLimit}px`;
      const height = element.offsetHeight;
      const x = beside ? (right + width < window.innerWidth - gutter ? right : left) :
        Math.max(gutter, Math.min(rect.left, window.innerWidth - width - gutter));
      const y = beside ? Math.max(gutter, Math.min(rect.top, window.innerHeight - height - gutter)) :
        above ? rect.top - gap - height : rect.bottom + gap;
      element.style.left = `${x}px`;
      element.style.top = `${y}px`;
      element.dataset.placement = above ? 'above' : 'below';
    }

    function onScroll(event: Event) {
      if (!(event.target instanceof Node) || !element.contains(event.target)) position();
    }

    function dismissOutside(event: PointerEvent) {
      if (event.target instanceof Node && !opener.contains(event.target) && !element.contains(event.target)) onDismiss();
    }

    position();
    window.addEventListener('resize', position);
    window.addEventListener('scroll', onScroll, true);
    document.addEventListener('pointerdown', dismissOutside);
    return () => {
      window.removeEventListener('resize', position);
      window.removeEventListener('scroll', onScroll, true);
      document.removeEventListener('pointerdown', dismissOutside);
    };
  }, [anchor, onDismiss, panelRef, placement]);
}
