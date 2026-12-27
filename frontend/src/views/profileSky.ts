type Vector = [number, number, number];
type Size = { count: number; depth: number };
const { sin, cos, PI } = Math;
const clamp = (v: number, a: number, b: number) => Math.max(a, Math.min(b, v));
const axes: Vector[] = [-.32, .46, -.44, .22, -.29, .53, .27].map((z, i) => {
  const a = i * 2 * PI / 7, r = Math.sqrt(1 - z * z);
  return [sin(a) * r, -cos(a) * r, z];
});

function cloud(data: Size[]) {
  let seed = 19723;
  const random = () => (seed = seed * 16807 % 2147483647) / 2147483647;
  const noise = () => random() + random() + random() - 1.5;
  const groups = Array.from({ length: 8 }, () => [] as { x:number; y:number; z:number; w:number; opacity:number; phase:number }[]);
  const reach = data.map(d => 105 + 49 * d.depth);
  const high = Math.max(1, ...data.map(d => d.count));
  const add = (i:number, x:number, y:number, z:number, opacity:number) =>
    groups[i].push({ x, y, z, opacity, w: .46 + random() ** 3 * 1.5, phase: random() * 6.28 });
  for (let n = 0; n < 22000; n++) {
    const a = random() * 2 * PI, z = random() * 2 - 1, r = Math.sqrt(1 - z*z);
    const x = sin(a)*r, y = -cos(a)*r;
    let best = -2, i = 0, total = 0, weight = 0;
    axes.forEach(([u,v,w], j) => {
      const dot = u*x + v*y + w*z, f = Math.exp(11*(dot-1));
      if (dot > best) { best = dot; i = j; }
      weight += f;
      total += f * reach[j];
    });
    if (!data[i].count || random() > .1 + .9 * data[i].count/high) continue;
    const surface = total/weight * (.83 + .17*best);
    const d = random() < .63 ? surface + noise()*23 : surface * Math.cbrt(random());
    add(i, x*d, y*d, z*d, .28 + random()*.72);
  }
  // The orbit is decoration and carries no memory count.
  for (let n = 0; n < 4200; n++) {
    const a = random()*2*PI, r = 288 + noise()*(n < 2600 ? 21 : 88);
    add(7, cos(a)*r, sin(a)*r, noise()*(n < 2600 ? 9 : 32), .2 + random()*.58);
  }
  const anchors = axes.map(([u,v,w],i):Vector => {
    const x = u*reach[i], y = v*reach[i], z = w*reach[i];
    for (let n = 0; n < 500 * data[i].count/high; n++)
      add(i, x+noise()*34, y+noise()*34, z+noise()*34, .3+random()*.6);
    return [x,y,z];
  });
  return { groups, anchors };
}

export function createSky(field: HTMLDivElement, data: Size[]) {
  const canvas = field.querySelector('canvas')!;
  const ctx = canvas.getContext('2d');
  if (!ctx) return;
  const { groups, anchors } = cloud(data);
  const labels = Array.from(field.querySelectorAll<HTMLElement>('.pg-label'));
  const stars = Array.from(field.querySelectorAll<HTMLElement>('.pg-star'));
  const satellites = Array.from(field.querySelectorAll<HTMLElement>('.pg-satellite')).map(el=>{
    const axis=Number(el.dataset.axis),j=Number(el.dataset.slot);
    const [x,y,z]=anchors[axis],a=[.23,-.245,.365][j],r=[.61,.84,.91][j];
    return {el, point:[r*(x*cos(a)-y*sin(a)),r*(y*cos(a)+x*sin(a)),z+[35,-45,-15][j]] as Vector};
  });
  const fade = Array(7).fill(0);
  let yaw=0, pitch=0, zoom=1, speed=0, time=0, last=0, frame=0, hold=performance.now()+1600;
  let active=-1, frozen=false, paused=false, visible=true, dark=true, dragging=false;
  let colors:string[] = [];
  function draw(dt=0) {
    if (!ctx) return;
    const cy=cos(yaw), sy=sin(yaw), cp=cos(pitch), sp=sin(pitch);
    function project(x:number,y:number,z:number) {
      const v=z*cy-x*sy, d=v*cp+y*sp, k=zoom*960/(960-d);
      return { x:496+(x*cy+z*sy)*k, y:400+(y*cp-v*sp)*k, d, k };
    }
    ctx.setTransform(canvas.width/992,0,0,canvas.height/800,0,0);
    ctx.clearRect(0,0,992,800);
    const ct=cos(time*.088), st=sin(time*.088);
    const base=dark?'#d9e7fa':'#1e364a';
    groups.forEach((group,i) => {
      if (!ctx) return;
      const orbit=i===7;
      const aim=active<0?.16:active===i?1:-.7;
      if (!orbit) fade[i]+=(aim-fade[i])*(dt?1-Math.exp(-9*dt):1);
      const f=orbit?0:fade[i];
      ctx.fillStyle=base;
      if(f>0) ctx.fillStyle='color-mix(in srgb, '+colors[i]+' '+(100*f)+'%, '+base+')';
      for(const p of group) {
        let {x,y,z}=p;
        if(orbit){
          const m=x*ct-y*st,n=x*st+y*ct,l=n*.305+z*.952;
          x=m*.919+l*.394; y=-m*.394+l*.919; z=n*.952-z*.305;
        } else {
          const a=.025*sin(time*.81+p.phase)+.028*sin(time*.56+y*.018);
          x+=z*a; z-=p.x*a; y+=3*sin(time*.68+p.phase);
        }
        const v=project(x,y,z), r=Math.sqrt((v.x-496)**2+(v.y-400)**2);
        if(r<46||r>475) continue;
        const size=p.w*v.k*(1.06+v.d*.0016);
        ctx.globalAlpha=Math.min(1,p.opacity*clamp(.66+v.d*.002,.16,1.25)*(.87+.13*sin(p.phase+time*1.8))
          *clamp((r-46)/30,0,1)*clamp((400-Math.abs(v.y-400))/42,0,1)*(orbit&&v.d<0&&r<195*zoom?.22:1)*(1+f*.55));
        ctx.fillRect(v.x,v.y,size,size);
      }
    });
    const bounds=field.clientWidth||900;
    const slots=anchors.map((a,i)=>{
      const {x,y}=project(...a),dx=x-496,dy=y-400,len=Math.hypot(dx,dy)||1;
      return {i,x:496+dx/len*Math.max(58,len),y:400+dy/len*Math.max(58,len),dx,ty:400+dy/len*330,tx:0};
    });
    // Keep labels upright and independently spaced on each side of the sphere.
    for(const sign of [-1,1]){
      const side=slots.filter(p=>(p.dx<0?-1:1)===sign).sort((a,b)=>a.ty-b.ty);
      const gap=Math.min(bounds<600?118:86,670/Math.max(1,side.length-1));
      side.forEach((p,k)=>{
        p.ty=clamp(p.ty,k?side[k-1].ty+gap:57,736-(side.length-1-k)*gap);
        p.tx=496+sign*385*Math.sqrt(Math.max(0,1-((p.ty-400)/330)**2));
      });
    }
    for(const a of slots) for(const b of slots) if(a.dx<0&&b.dx>=0&&Math.abs(a.ty-b.ty)<100) {
      const delta=Math.max(0,(Math.min(230,125*992/bounds)-b.tx+a.tx)/2);
      a.tx-=delta; b.tx+=delta;
    }
    function place(el:HTMLElement,x:number,y:number) {
      el.style.left=x/9.92+'%'; el.style.top=y/8+'%';
    }
    for(const {i,x,y,tx,ty} of slots) {
      place(labels[i],tx,ty); place(stars[i],x,y);
      const len=Math.hypot(tx-x,ty-y)||1;
      const end=clamp(1-52*992/bounds/len,0,1);
      ctx.strokeStyle=active===i?colors[i]:base;
      ctx.globalAlpha=active===i?.7:.19;
      ctx.lineWidth=.9; ctx.beginPath(); ctx.moveTo(x,y); ctx.lineTo(x+(tx-x)*end,y+(ty-y)*end); ctx.stroke();
    }
    for(const {el,point} of satellites){
      const {x,y,d}=project(...point);
      place(el,x,y);
      el.style.visibility=Math.hypot(x-496,y-400)<53?'hidden':'visible';
      el.style.opacity=String(clamp(.78+d*.0014,.45,1));
    }
    ctx.globalAlpha=1;
  }
  function tick(now:number) {
    frame=requestAnimationFrame(tick);
    if(now-last<32)return;
    const dt=Math.min(.05,(now-last)/1000);last=now;time+=dt;
    if(!dragging&&!frozen&&active<0){
      yaw+=speed*dt; speed*=Math.exp(-4*dt);
      if(now>hold)yaw+=dt*.027;
    }
    draw(dt);
  }
  function schedule(){
    cancelAnimationFrame(frame);
    if(visible&&!paused&&!document.hidden)frame=requestAnimationFrame(tick);
  }
  const resize=new ResizeObserver(()=>{
    const w=Math.round(Math.min(1984,field.clientWidth*Math.min(2,window.devicePixelRatio||1)));
    if(w&&canvas.width!==w){canvas.width=w;canvas.height=Math.round(w/1.24);}
    draw();
  });
  resize.observe(field);
  const observer=new IntersectionObserver(([e])=>{ visible=e.isIntersecting;schedule(); });
  observer.observe(field);
  document.addEventListener('visibilitychange',schedule);
  function wheel(e:WheelEvent){
    if(e.ctrlKey||!e.shiftKey)return;
    e.preventDefault();zoom=clamp(zoom*Math.exp(-(e.deltaY||e.deltaX)*.001),.7,1.18);draw();
  }
  field.addEventListener('wheel',wheel,{passive:false});
  return {
    update(index:number,stop:boolean,compare:boolean,night:boolean,palette:string[]){
      active=index;paused=stop;frozen=compare;dark=night;colors=palette;
      draw(paused?0:.02);schedule();
    },
    rotate(dx:number,dy:number){
      dragging=true;yaw+=dx*.008;pitch=clamp(pitch-dy*.007,-1.45,1.45);
      speed=paused?0:clamp(dx*.08,-1.4,1.4);draw();
    },
    release(){dragging=false;hold=performance.now()+3000;},
    reset(){yaw=pitch=speed=0;zoom=1;hold=performance.now()+4000;draw();},
    destroy(){cancelAnimationFrame(frame);resize.disconnect();observer.disconnect();
      document.removeEventListener('visibilitychange',schedule);field.removeEventListener('wheel',wheel);}
  };
}
