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
  const groups = Array.from({ length: 10 }, () => [] as { x:number; y:number; z:number; w:number; opacity:number }[]);
  const reach = data.map(d => 105 + 49 * d.depth);
  const high = Math.max(1, ...data.map(d => d.count));
  const add = (i:number, x:number, y:number, z:number, opacity:number) =>
    groups[i].push({ x, y, z, opacity, w: .46 + random() ** 3 * 1.5 });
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
  // A thin spherical rim remains visible even when some dimensions are empty.
  for (let n=0;n<5100;n++) {
    const a=random()*2*PI, z=random()*2-1, r=Math.sqrt(1-z*z);
    const radius=223+noise()*6;
    add(7,cos(a)*r*radius,sin(a)*r*radius,z*radius,.32+random()*.64);
  }
  // Keep a soft silver-blue band inside the broader, more transparent dust belt.
  for (let n=0;n<10600;n++) {
    const a=random()*2*PI, band=random();
    const ridge=band<.60;
    const r=ridge ? 464+noise()*40 : band<.8 ? 486+noise()*90 : 551+noise()*166;
    const thickness=ridge ? 14 : band<.8 ? 25 : 42;
    add(ridge?9:8,cos(a)*r,sin(a)*r,noise()*thickness,
      ridge ? .68+random()*.32 : .27+random()*.56);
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
    return {el, axis, slot:j, point:[r*(x*cos(a)-y*sin(a)),r*(y*cos(a)+x*sin(a)),z+[35,-45,-15][j]] as Vector};
  });
  const fade = Array(7).fill(0);
  let yaw=0, pitch=0, zoom=1, speed=0, time=0, last=0, frame=0, hold=performance.now()+1600;
  let active=-1, frozen=false, paused=false, visible=true, dark=true, dragging=false;
  let colors:string[] = [];
  let focused = -1;
  const lens = new Float32Array(7);
  let pixels: ImageData;
  let bounds = 900;
  function draw(dt=0) {
    if (!ctx || !pixels || !colors.length) return;
    const cy=cos(yaw), sy=sin(yaw), cp=cos(pitch), sp=sin(pitch);
    function project(x:number,y:number,z:number, focal=960) {
      const v=z*cy-x*sy, d=v*cp+y*sp, k=zoom*focal/(focal-d);
      return { x:496+(x*cy+z*sy)*k, y:400+(y*cp-v*sp)*k, d, k };
    }
    ctx.setTransform(canvas.height/800,0,0,canvas.height/800,canvas.width/2-496*canvas.height/800,0);
    // Composite all dust into a reusable buffer, then upload once per frame.
    const rgba = pixels.data, width = pixels.width, height = pixels.height;
    const ratio = height / 800;
    rgba.fill(0);
    const ct=cos(time*.088), st=sin(time*.088);
    const base=dark?'#d9e7fa':'#1e364a';
    // The selected cloud moves toward the viewer around its own projected centre.
    // Apply the same camera to its topic stars. Keep the other label axes stable.
    const ease = paused || (!last && !dt) ? 1 : 1-Math.exp(-7*dt);
    const cameras = anchors.map((anchor,i) => {
      lens[i] += ((focused === i ? 1 : 0) - lens[i]) * ease;
      const point = project(...anchor);
      const dx = point.x - 496, dy = point.y - 400;
      const length = Math.hypot(dx,dy);
      const direction = length < 1 ? 2*PI*i/7 : Math.atan2(dx,-dy);
      const distance = Math.max(58,length) * (1-lens[i]) + 155*lens[i];
      const x = 496+sin(direction)*distance, y = 400-cos(direction)*distance;
      const scale = 1 + lens[i] * 1.55;
      const shift = lens[i];
      return { x, y, scale, ox:(x-point.x)*shift + point.x*(1-scale),
        oy:(y-point.y)*shift + point.y*(1-scale) };
    });
    const focusAmount = Math.max(...lens);
    groups.forEach((group,i) => {
      if (!ctx) return;
      const orbit=i>=8, ridge=i===9, decor=i>=7;
      const camera=cameras[i];
      const aim=active<0 || frozen ? .16 : active===i ? 1 : -.7;
      if (!decor) fade[i]+=(aim-fade[i])*ease;
      const f=decor?0:fade[i];
      const strength = decor ? 1-focusAmount*.83 : 1-(focusAmount-lens[i])*.89;
      const tint = decor ? 1 : Math.max(f,lens[i]);
      const silver=dark ? '#d9e7fa' : '#88aaca';
      const ringColor=dark ? '#c3d4f4' : ridge ? '#6482ad' : '#929fc1';
      const rgb=parseInt((orbit ? ringColor : decor ? silver : colors[i]).slice(1),16);
      const channel = (shift:number, neutral:number) =>
        Math.round(neutral*(1-tint)+((rgb>>shift)&255)*tint);
      const red=channel(16,dark?217:94), green=channel(8,dark?231:151), blue=channel(0,dark?250:211);
      // Distribute a subpixel point between four neighbours to avoid jitter on slow rotations.
      let luminous=false;
      function blend(at:number, alpha:number) {
        const old = rgba[at+3]*(1-alpha);
        const combined = 255*alpha+old;
        if (combined<1) return;
        const mix=255*alpha/combined;
        rgba[at]+= ((luminous?255:red)-rgba[at])*mix;
        rgba[at+1]+= ((luminous?255:green)-rgba[at+1])*mix;
        rgba[at+2]+= ((luminous?255:blue)-rgba[at+2])*mix;
        rgba[at+3]=combined;
      }
      for(const p of group) {
        let {x,y,z}=p;
        if(orbit){
          const m=x*ct-y*st,n=x*st+y*ct,l=n*.305+z*.952;
          x=m*.919+l*.394; y=-m*.394+l*.919; z=n*.952-z*.305;
        }
        // Use a longer focal length for the outer belt so it stays clear of the near plane.
        const v=project(x,y,z,orbit?2100:960);
        if (!decor) {
          v.x = v.x*camera.scale + camera.ox;
          v.y = v.y*camera.scale + camera.oy;
          v.k *= 1 + .92*lens[i];
        }
        const r=Math.sqrt((v.x-496)**2+(v.y-400)**2);
        if(r<46 || (orbit && v.d<0 && r<226*zoom)) continue;
        const px=(v.x-496)*ratio+width/2, py=v.y*ratio, ix=Math.floor(px), iy=Math.floor(py);
        const edge=clamp(Math.min(px,width-px)/(width*.13),0,1);
        const light=clamp(.5-(v.x-496)*.0012-(v.y-400)*.0017,0,1);
        const depth=clamp(v.d*(orbit?.00145:.003),-.65,.9);
        luminous = !dark && !orbit && p.w>1.46;
        const size=p.w*v.k*(1.16+depth*.54)*ratio*(dark?1:orbit?1.68:1.38);
        const alpha=Math.min(1,strength*p.opacity*(orbit ? .93+light*.27+depth*.23 : .42+light*.84+depth*.28)
          *edge*clamp((r-46)/30,0,1)*clamp((400-Math.abs(v.y-400))/64,0,1)*(1+f*.55));
        if(ix<0||iy<0||ix+1>=width||iy+1>=height) continue;
        const at=(iy*width+ix)*4;
        const fx=px-ix, fy=py-iy;
        const opacity=alpha*size*size;
        blend(at,Math.min(alpha,(1-fx)*(1-fy)*opacity));
        blend(at+4,Math.min(alpha,fx*(1-fy)*opacity));
        blend(at+4*width,Math.min(alpha,(1-fx)*fy*opacity));
        blend(at+4*width+4,Math.min(alpha,fx*fy*opacity));
      }
    });
    ctx.putImageData(pixels,0,0);
    const slots=cameras.map(({x,y},i)=>{
      const dx=x-496,dy=y-400,len=Math.hypot(dx,dy)||1;
      return {i,x,y,dx,ty:400+dy/len*330,tx:0};
    });
    // Keep labels upright and independently spaced on each side of the sphere.
    for(const sign of [-1,1]){
      const side=slots.filter(p=>(p.dx<0?-1:1)===sign).sort((a,b)=>a.ty-b.ty);
      const gap=Math.min(bounds<600?118:86,670/Math.max(1,side.length-1));
      side.forEach((p,k)=>{
        p.ty=clamp(p.ty,k?side[k-1].ty+gap:57,736-(side.length-1-k)*gap);
        p.tx=496+sign*Math.min(385,496-40*992/bounds)*Math.sqrt(Math.max(0,1-((p.ty-400)/330)**2));
      });
    }
    for(const a of slots) for(const b of slots) if(a.dx<0&&b.dx>=0&&Math.abs(a.ty-b.ty)<100) {
      const delta=Math.max(0,(Math.min(230,125*992/bounds)-b.tx+a.tx)/2);
      a.tx-=delta; b.tx+=delta;
    }
    function place(el:HTMLElement,x:number,y:number) {
      const left=(x/9.92).toFixed(3)+'%', top=(y/8).toFixed(3)+'%';
      if(el.style.left!==left)el.style.left=left;
      if(el.style.top!==top)el.style.top=top;
    }
    for(const {i,x,y,tx,ty} of slots) {
      place(labels[i],tx,ty); place(stars[i],x,y);
      const len=Math.hypot(tx-x,ty-y)||1;
      const end=clamp(1-52*992/bounds/len,0,1);
      ctx.strokeStyle=active===i?colors[i]:base;
      ctx.globalAlpha=active===i?.7:.19;
      ctx.lineWidth=.9; ctx.beginPath(); ctx.moveTo(x,y); ctx.lineTo(x+(tx-x)*end,y+(ty-y)*end); ctx.stroke();
    }
    for(const {el,point,axis,slot} of satellites){
      const v=project(...point), camera=cameras[axis];
      // Fan the three interactive topics out from the selected star, clear of the core.
      const f=lens[axis], angle=Math.atan2(camera.y-400,camera.x-496);
      const offset=angle + [1.6,-1.6,PI][slot];
      const radius=slot===2 ? 87 : 122;
      const x=v.x*(1-f)+(camera.x+cos(offset)*radius)*f;
      const y=v.y*(1-f)+(camera.y+sin(offset)*radius)*f;
      place(el,x,y);
      el.style.visibility=Math.hypot(x-496,y-400)<53 || x<12 || x>980 || y<12 || y>788 ? 'hidden':'visible';
      el.style.opacity=String((1-(focusAmount-f)*.86)*clamp(.78+v.d*.0014,.45,1));
    }
    ctx.globalAlpha=1;
  }
  function tick(now:number) {
    frame=requestAnimationFrame(tick);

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
    bounds=field.clientWidth||900;
    const w=Math.round(Math.min(1920,Math.max(1200,bounds*1.6*(window.devicePixelRatio||1))));
    if(!pixels || canvas.width!==w){
      canvas.width=w;canvas.height=Math.round(w/1.984);
      pixels=ctx.createImageData(w,canvas.height);
    }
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
    update(index:number,stop:boolean,compare:boolean,night:boolean,palette:string[],selection:number){
      focused=selection;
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
