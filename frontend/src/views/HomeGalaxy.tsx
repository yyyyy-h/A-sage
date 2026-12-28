import { useEffect, useRef } from 'react';
import { WorkspaceMark } from '../components/AppRail';

const tau = Math.PI * 2;

// Give the spiral arms a stable shape across resizes and theme changes.
function starField() {
  let seed = 491;
  const random = () => ((seed = Math.imul(seed, 1664525) + 1013904223 >>> 0) / 4294967296);
  const scatter = () => random() + random() + random() - 1.5;
  return Array.from({ length: 5500 }, (_, i) => {
    const haze = i % 4 === 0;
    const r = 38 + random() ** 1.35 * (haze ? 264 : 229);
    return {
      r, phase: haze ? random() * tau : (i % 3) * tau / 3 + 4.6 * Math.log(r / 75) + scatter() * .42,
      height: scatter() * (haze ? 70 : 17), size: .5 + random() ** 4 * 1.55,
      alpha: (.21 + random() * .65) * (haze ? .52 : 1) * Math.min(1, (302 - r) / 90),
      tint: i % 17 === 0 ? 2 : i % 5 === 0 ? 1 : 0,
    };
  }).sort((a,b) => a.tint - b.tint);
}

export default function HomeGalaxy() {
  const ref = useRef<HTMLCanvasElement>(null);
  useEffect(() => {
    const canvas = ref.current;
    if (!canvas || !window.CanvasRenderingContext2D) return;
    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    const stars = starField();
    const reduced = matchMedia('(prefers-reduced-motion: reduce)');
    const night = matchMedia('(prefers-color-scheme: dark)');
    let frame = 0, last = 0, t = 0, visible = true;
    let x = 0, y = 0, targetX = 0, targetY = 0;
    let colors: string[] = [];
    function draw() {
      if (!ctx || !canvas) return;
      ctx.clearRect(-340, -150, 680, 300);
      ctx.save();
      ctx.rotate(-.185 + x * .075 + .022 * Math.sin(t * .39));
      const tilt = .30 + y * .075 + .025 * Math.cos(t * .5);
      const spin = t * .205;
      for (const s of stars) {
        const angle = s.phase + spin;
        const depth = Math.sin(angle);
        const px = Math.cos(angle) * s.r;
        const py = depth * s.r * tilt + s.height;
        const radius = s.size * (1 + depth * .25);
        ctx.globalAlpha = s.alpha * Math.min(1, (px * px + py * py) / 2900);
        ctx.fillStyle = colors[s.tint];
        ctx.fillRect(px, py, radius, radius);
      }
      ctx.globalAlpha = 1;
      for (let i = 0; i < 3; i++) {
        const r = 144 + i * 53;
        const angle = t * (.64 - i * .14) + 2.55 * i + .6;
        ctx.save();
        ctx.rotate((i - 1) * .098);
        ctx.strokeStyle = colors[i];
        ctx.fillStyle = colors[i];
        ctx.beginPath();
        ctx.ellipse(0, 0, r, r * tilt, 0, 0, tau);
        ctx.lineWidth = .65;
        ctx.globalAlpha = .34;
        ctx.stroke();
        for (let k = 0; k < 32; k++) {
          ctx.globalAlpha = (1 - k / 32) ** 2;
          ctx.lineWidth = 1.65 - k * .035;
          ctx.beginPath();
          ctx.ellipse(0, 0, r, r * tilt, 0, angle - (k + 1) * .04, angle - k * .04 + .002);
          ctx.stroke();
        }
        ctx.translate(Math.cos(angle) * r, Math.sin(angle) * r * tilt);
        ctx.globalAlpha = 1;
        ctx.shadowBlur = 11;
        ctx.shadowColor = colors[i];
        const size = 6 + Math.sin(t * 2 + i) * 2;
        ctx.beginPath();
        ctx.moveTo(0, -size);
        for (let k = 0; k < 4; k++) {
          ctx.quadraticCurveTo(.6, -.6, size, 0);
          ctx.rotate(Math.PI / 2);
        }
        ctx.fill();
        ctx.restore();
      }
      ctx.restore();
    }
    function animate(now: number) {
      if (now - last >= 32) {
        t += Math.min(65, now - last) / 1000;
        last = now;
        x += (targetX - x) * .075;
        y += (targetY - y) * .075;
        draw();
      }
      frame = requestAnimationFrame(animate);
    }
    function sync() {
      cancelAnimationFrame(frame);
      const theme = document.documentElement.dataset.theme;
      colors = theme === 'dark' || (!theme && night.matches)
        ? ['#91caff', '#ceb8ff', '#ffc982'] : ['#386ba2', '#815bb7', '#bc792e'];
      draw();
      if (visible && !document.hidden && !reduced.matches) frame = requestAnimationFrame(animate);
    }
    const resize = new ResizeObserver(() => {
      const scale = Math.min(devicePixelRatio, 2) * canvas.clientWidth / 680;
      canvas.width = Math.round(680 * scale);
      canvas.height = Math.round(300 * scale);
      ctx.setTransform(scale, 0, 0, scale, canvas.width / 2, canvas.height / 2);
      draw();
    });
    const observer = new IntersectionObserver(([entry]) => { visible = entry.isIntersecting; sync(); });
    const theme = new MutationObserver(sync);
    function point(event: PointerEvent) {
      if (!canvas || event.pointerType !== 'mouse') return;
      targetX = 2 * event.offsetX / canvas.clientWidth - 1;
      targetY = 2 * event.offsetY / canvas.clientHeight - 1;
    }
    function reset() { targetX = targetY = 0; }
    canvas.addEventListener('pointermove', point);
    canvas.addEventListener('pointerleave', reset);
    theme.observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
    reduced.addEventListener('change', sync);
    night.addEventListener('change', sync);
    document.addEventListener('visibilitychange', sync);
    sync();
    resize.observe(canvas);
    observer.observe(canvas);
    return () => {
      cancelAnimationFrame(frame);
      theme.disconnect();
      resize.disconnect();
      observer.disconnect();
      reduced.removeEventListener('change', sync);
      night.removeEventListener('change', sync);
      document.removeEventListener('visibilitychange', sync);
      canvas.removeEventListener('pointermove', point);
      canvas.removeEventListener('pointerleave', reset);
    };
  }, []);
  return <div className="home-orbit" aria-hidden="true"><canvas ref={ref} /><WorkspaceMark /></div>;
}
