/**
 * 指针视差：一个全局 pointermove 监听，把指针位置写到需要视差的元素自身。
 *
 * 早期版本把 --pointer-x/y 写在 :root 上靠继承分发，任意一次赋值都会让整页重新计算样式；
 * 随后再调用 elementFromPoint / getBoundingClientRect 又会强制同步样式与布局，
 * 在画像页这类节点多、又有 canvas 持续绘制的页面里，每帧一次全页重算会把星系的帧压下去。
 *
 * 现在改由每个目标元素自己持有变量（motion.css 里用 @property 声明 inherits: false），
 * 每帧只重算这几个元素；悬停卡片的高光坐标（--glow-x/y）靠 pointerover/pointerout
 * 缓存命中的元素和矩形，过程中不做任何命中测试或几何测量。
 *
 * 只用 rAF 合并事件，不触发 React 状态更新，也不碰布局属性。
 * 触摸设备与 prefers-reduced-motion 下自动跳过。
 */
const TARGETS = '[data-tilt], .sage-home h1, .sage-home p, .sage-home .home-input';

export function installPointerParallax() {
  const media = window.matchMedia('(any-hover: hover) and (prefers-reduced-motion: no-preference)');
  let frame = 0;
  let last: { x: number; y: number } | null = null;
  let targets: HTMLElement[] = [];
  let dirty = true;
  let hovered: HTMLElement | null = null;
  let box: DOMRect | null = null;

  // React 路由切换或重渲染会换掉节点：只打脏标记，下一帧再收集。
  const observer = new MutationObserver(() => { dirty = true; });

  function collect() {
    dirty = false;
    targets = Array.from(document.querySelectorAll<HTMLElement>(TARGETS));
  }

  function clearHover() {
    if (hovered) {
      hovered.style.removeProperty('--glow-x');
      hovered.style.removeProperty('--glow-y');
    }
    hovered = null;
    box = null;
  }

  function apply() {
    frame = 0;
    const point = last;
    if (!point) return;
    if (dirty) collect();
    if (hovered && !hovered.isConnected) clearHover();
    const x = ((point.x / (window.innerWidth || 1)) * 2 - 1).toFixed(3);
    const y = ((point.y / (window.innerHeight || 1)) * 2 - 1).toFixed(3);
    for (const element of targets) {
      element.style.setProperty('--pointer-x', x);
      element.style.setProperty('--pointer-y', y);
    }
    if (hovered && box) {
      // 高光层是固定尺寸的柔光片，坐标用像素传入，::after 只做 translate3d。
      hovered.style.setProperty('--glow-x', (point.x - box.left).toFixed(1) + 'px');
      hovered.style.setProperty('--glow-y', (point.y - box.top).toFixed(1) + 'px');
    }
  }

  function move(event: PointerEvent) {
    if (event.pointerType !== 'mouse') return;
    last = { x: event.clientX, y: event.clientY };
    if (frame === 0) frame = requestAnimationFrame(apply);
  }

  function enter(event: PointerEvent) {
    if (event.pointerType !== 'mouse') return;
    const card = (event.target as Element | null)?.closest?.<HTMLElement>('[data-tilt]') ?? null;
    if (!card || card === hovered) return;
    clearHover();
    hovered = card;
    box = card.getBoundingClientRect();
  }

  function leave(event: PointerEvent) {
    if (!hovered || event.pointerType !== 'mouse') return;
    const card = (event.target as Element | null)?.closest?.<HTMLElement>('[data-tilt]') ?? null;
    if (card !== hovered) return;
    const to = event.relatedTarget as Node | null;
    if (to && hovered.contains(to)) return;
    clearHover();
  }

  // 悬停期间页面滚动会让缓存的矩形过期；只在确实有悬停卡片时补测一次。
  function scroll() {
    if (hovered?.isConnected) box = hovered.getBoundingClientRect();
  }

  function reset() {
    if (frame !== 0) {
      cancelAnimationFrame(frame);
      frame = 0;
    }
    for (const element of targets) {
      element.style.removeProperty('--pointer-x');
      element.style.removeProperty('--pointer-y');
    }
    clearHover();
    last = null;
  }

  function sync() {
    window.removeEventListener('pointermove', move);
    window.removeEventListener('pointerover', enter);
    window.removeEventListener('pointerout', leave);
    window.removeEventListener('pointerleave', reset);
    window.removeEventListener('scroll', scroll, true);
    if (media.matches) {
      observer.observe(document.body, { childList: true, subtree: true });
      window.addEventListener('pointermove', move, { passive: true });
      window.addEventListener('pointerover', enter, { passive: true });
      window.addEventListener('pointerout', leave, { passive: true });
      window.addEventListener('pointerleave', reset);
      window.addEventListener('scroll', scroll, { passive: true, capture: true });
      dirty = true;
    } else {
      observer.disconnect();
      reset();
    }
  }

  sync();
  media.addEventListener('change', sync);
  return () => {
    window.removeEventListener('pointermove', move);
    window.removeEventListener('pointerover', enter);
    window.removeEventListener('pointerout', leave);
    window.removeEventListener('pointerleave', reset);
    window.removeEventListener('scroll', scroll, true);
    media.removeEventListener('change', sync);
    observer.disconnect();
    reset();
  };
}
