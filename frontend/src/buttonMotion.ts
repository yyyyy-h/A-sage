/** One pointer listener covers dynamically mounted controls, including dialogs. */
export function installButtonMotion() {
  const media = window.matchMedia('(any-hover: hover) and (prefers-reduced-motion: no-preference)');
  let frame = 0;
  function track(event: PointerEvent) {
    if (event.pointerType === 'touch' || !(event.target instanceof Element)) return;
    const button = event.target.closest<HTMLElement>('button');
    if (!button || button.matches(':disabled, [aria-disabled=true], .pg-field *, .workspace-sidebar-scrim, .note-text-box-resize, .note-text-box-move, .notebook-cover, .sage-home button:not(.home-send)')) return;
    cancelAnimationFrame(frame);
    frame = requestAnimationFrame(() => {
      if (!button.isConnected) return;
      const rect = button.getBoundingClientRect();
      button.style.setProperty('--glint-x', Math.round(event.clientX - rect.left) + 'px');
      button.style.setProperty('--glint-y', Math.round(event.clientY - rect.top) + 'px');
    });
  }
  function disconnect() {
    cancelAnimationFrame(frame);
    document.removeEventListener('pointermove', track);
  }
  function sync() {
    disconnect();
    if (media.matches) document.addEventListener('pointermove', track, { passive: true });
  }
  sync();
  media.addEventListener('change', sync);
  return () => {
    disconnect();
    media.removeEventListener('change', sync);
  };
}
