'use strict';
const $ = id => document.getElementById(id);
const palette = ['#73eac2','#92afff','#ffb979','#db9cf4','#f58fa6','#84d7ff'];
const colors = new Map();
const historyByNode = new Map();
let state, center, selected, drag, paused = false, mode = 'heat', metric = 'mspt';
let size = 36, revision = 0, loading = false;
const clock = ms => new Date(ms).toLocaleTimeString('zh-CN',{hour12:false});
function color(name) {
  if (!colors.has(name)) colors.set(name,palette[colors.size % palette.length]);
  return colors.get(name);
}
function el(tag,text,cls='') {
  const element = document.createElement(tag);
  element.textContent = text;
  element.className = cls;
  return element;
}
function label(text,tint) {
  const node = el('span',text);
  const dot = el('i','','dot');
  dot.style.color = tint;
  node.prepend(dot);
  return node;
}
function list(id,rows,empty) {
  $(id).replaceChildren(...(rows.length ? rows : [el('div',empty,'empty')]));
}
function locate(world,x,z) {
  center = {world,x,z};
  selected = {x,z};
  revision++;
  refresh(true);
}
function canvas(id) {
  const target = $(id), w = target.clientWidth, h = target.clientHeight;
  const scale = devicePixelRatio || 1;
  target.width = Math.round(w*scale);
  target.height = Math.round(h*scale);
  const ctx = target.getContext('2d');
  ctx.scale(scale,scale);
  ctx.font = '12px Consolas, monospace';
  return {ctx,w,h};
}
const heatColor = score => score >= 30 ? '#ff805c' : score >= 5 ? '#efbe62' : score > 0 ? '#429a93' : '#245458';
function drawMap() {
  if (!state) return;
  const {ctx,w,h} = canvas('grid');
  const view = center?.x===undefined ? state : center;
  const px = x => w/2 + (x-view.x)*size;
  const pz = z => h/2 + (z-view.z)*size;
  const span = Math.min(48,Math.ceil(w/size/2));
  const depth = Math.min(48,Math.ceil(h/size/2));
  ctx.fillStyle = '#192127';
  for (let x=-span;x<=span;x++) for (let z=-depth;z<=depth;z++) {
    ctx.fillRect(w/2+(x-.5)*size+1,h/2+(z-.5)*size+1,size-2,size-2);
  }
  let hot = 0;
  if (view.world===state.world) for (const [x,z,score,owner] of state.chunks) {
    if (Math.abs(px(x)-w/2)>w/2+size/2 || Math.abs(pz(z)-h/2)>h/2+size/2) continue;
    if (score>=30) hot++;
    ctx.fillStyle = mode==='heat' ? heatColor(score) : color(owner)+'aa';
    ctx.fillRect(px(x)-size/2+1,pz(z)-size/2+1,size-2,size-2);
    if (size>=46 && score>0 && mode==='heat') {
      ctx.fillStyle='#132227';
      ctx.textAlign='center';
      ctx.fillText(Math.round(score),px(x),pz(z)+4);
    }
  }
  $('hot').textContent = hot;
  for (const event of state.events) {
    if (event.world!==view.world || event.status==='expired' || state.time-event.at>10000) continue;
    ctx.strokeStyle = event.status==='done' ? color(event.to) : '#ffcf6a';
    ctx.lineWidth=3;
    ctx.setLineDash([6,3]);
    ctx.strokeRect(px(event.x)-size/2,pz(event.z)-size/2,size,size);
    ctx.setLineDash([]);
  }
  if (selected) {
    ctx.strokeStyle='#fff';
    ctx.lineWidth=2;
    ctx.strokeRect(px(selected.x)-size/2,pz(selected.z)-size/2,size,size);
    const hit=state.chunks.find(([x,z])=>x===selected.x && z===selected.z);
    $('detail').textContent='区块 ('+selected.x+', '+selected.z+')   ·   '+(hit ?
      '归属 '+hit[3]+'   ·   热度 '+hit[2].toFixed(1) : '无归属数据');
  } else $('detail').textContent='点击区块查看归属和热度';
  const labels=new Map();
  for (const p of state.players) {
    if (p.world!==view.world) continue;
    const x=px((p.x+.5)/16-.5), y=pz((p.z+.5)/16-.5);
    const key=Math.floor(p.x/16)+','+Math.floor(p.z/16);
    const line=labels.get(key)||0;
    labels.set(key,line+1);
    const tint=color(p.node);
    ctx.beginPath();
    ctx.arc(x,y,6,0,2*Math.PI);
    ctx.strokeStyle='#0b1118';
    ctx.lineWidth=3;
    ctx.stroke();
    ctx.fillStyle=tint;
    ctx.fill();
    ctx.textAlign='left';
    const width=ctx.measureText(p.name).width+14;
    const left=x+width+10>w ? x-width-10 : x+10;
    ctx.fillStyle='#101317ef';
    ctx.fillRect(left,y-11+line*23,width,21);
    ctx.fillStyle=tint;
    ctx.fillText(p.name,left+7,y+4+line*23);
  }
  $('coords').textContent='X '+view.x+'   Z '+view.z;
  $('hint').textContent=!state.heat && mode==='heat' ? 'Master 未启用热度调度' :
    !state.chunks.length ? '当前区域没有已分配区块' : '';
  $('scale').replaceChildren(...(mode==='heat' ?
    [label('冷',heatColor(0)),label('活跃 < 5',heatColor(1)),label('温 ≥ 5',heatColor(5)),label('热 ≥ 30',heatColor(30))] :
    state.nodes.map(n=>label(n.name,color(n.name)))));
}
function drawChart() {
  if (!state) return;
  const {ctx,w,h}=canvas('chart');
  const max = metric==='tps' ? 20 : Math.max(50,...Array.from(historyByNode.values(),
    series=>Math.ceil(Math.max(...series.map(point=>point.mspt))/10)*10));
  const y = value=>14+(1-Math.min(1,Math.max(0,value/max)))*(h-43);
  ctx.fillStyle='#98a6b5';
  ctx.strokeStyle='#303841';
  for (const value of [0,max/2,max]) {
    ctx.fillText(value,14,y(value)+4);
    ctx.beginPath(); ctx.moveTo(42,y(value)); ctx.lineTo(w-18,y(value)); ctx.stroke();
  }
  ctx.fillText('−60s',42,h-7);
  ctx.fillText('现在',w-45,h-7);
  for (const [name,points] of historyByNode) {
    ctx.beginPath();
    ctx.strokeStyle=color(name);
    ctx.lineWidth=2;
    let last=0;
    for (const point of points) {
      const x=w-18-(state.time-point.time)/60000*(w-60);
      if (point.time-last>2500) ctx.moveTo(x,y(point[metric]));
      ctx.lineTo(x,y(point[metric]));
      last=point.time;
    }
    ctx.stroke();
    const end=points.at(-1);
    if (end && state.time===end.time) {
      ctx.fillStyle=color(name); ctx.beginPath(); ctx.arc(w-18,y(end[metric]),3,0,2*Math.PI); ctx.fill();
    }
  }
}
function render(data) {
  state=data;
  if (center && center.x===undefined) center={world:data.world,x:data.x,z:data.z};
  $('clock').textContent=clock(data.time);
  $('online').textContent=data.nodes.filter(n=>n.online).length+' / '+data.nodes.length;
  $('count').textContent=data.players.length;
  $('total').textContent=data.owned.toLocaleString();
  $('moving').textContent=data.events.filter(e=>e.status==='pending').length;
  const worlds=[...new Set([...data.worlds,data.world].filter(Boolean))];
  if (JSON.stringify(worlds)!==$('world').dataset.options) {
    $('world').replaceChildren(...worlds.map(name=>new Option(name,name)));
    $('world').dataset.options=JSON.stringify(worlds);
  }
  if ($('world').value!==data.world) $('world').value=data.world;
  for (const [name,points] of historyByNode) {
    while (points.length && points[0].time<data.time-60000) points.shift();
    if (!points.length) historyByNode.delete(name);
  }
  list('nodes',data.nodes.map(n=>{
    if (!historyByNode.has(n.name)) historyByNode.set(n.name,[]);
    if (n.online) historyByNode.get(n.name).push({...n,time:data.time});
    const row=el('div','','item');
    row.append(label(n.name,color(n.name)),el('span','','spacer'),
      el('span',n.online ? n.tps.toFixed(1)+' TPS' : '离线','num '+(n.penalty ? 'warn':'ok')),
      el('span',n.online ? n.mspt.toFixed(1)+' ms' : '—','num'));
    return row;
  }),'等待节点注册');
  list('people',data.players.map(p=>{
    const row=el('button','','item');
    row.append(label(p.name,color(p.node)),el('span',p.node,'sub'),el('span','','spacer'),
      el('span',[p.x,p.y,p.z].join(' / '),'num'));
    row.title=p.world;
    row.onclick=()=>locate(p.world,Math.floor(p.x/16),Math.floor(p.z/16));
    return row;
  }),'暂无玩家位置上报');
  list('events',data.events.reverse().map(e=>{
    const row=el('button','','item');
    row.append(el('time',clock(e.at)),el('span',e.world+' ('+e.x+', '+e.z+')'),
      el('span',e.from+'   →   '+e.to,'num'),
      el('span',({pending:'交接中',done:'已完成',expired:'已超时'})[e.status],e.status==='done'?'ok':'warn'));
    row.onclick=()=>locate(e.world,e.x,e.z);
    return row;
  }),'暂无在线迁移记录');
  drawMap();
  drawChart();
}
async function refresh(force=false) {
  if (loading || (paused && !force)) return;
  const request=revision;
  loading=true;
  try {
    const response=await fetch('/state?'+new URLSearchParams(center||{}),{signal:AbortSignal.timeout(4500)});
    if (!response.ok) throw Error(response.status);
    const data=await response.json();
    if (request!==revision) return;
    render(data);
    $('status').textContent=paused?'已暂停':'实时连接';
    $('status').className=paused?'':'live';
  } catch {
    $('status').textContent='连接中断';
    $('status').className='';
  } finally {
    loading=false;
    if (request!==revision) refresh(true);
  }
}
$('pause').onclick=()=>{
  paused=!paused;
  $('pause').textContent=paused?'继续刷新':'暂停刷新';
  $('status').textContent=paused?'已暂停':'连接中';
  $('status').className='';
  if (!paused) refresh();
};
$('world').onchange=()=>{
  center={world:$('world').value}; selected=null; revision++; refresh(true);
};
$('home').onclick=()=>{center=null; selected=null; revision++; refresh(true)};
for (const id of ['heat','owners','mspt','tps']) $(id).onclick=()=>{
  for (const button of $(id).parentElement.children) button.classList.toggle('selected',button.id===id);
  if (id==='heat'||id==='owners') {mode=id; drawMap()} else {metric=id; drawChart()}
};
function zoom(delta) {
  size=Math.min(80,Math.max(12,Math.ceil($('grid').clientWidth/96),size+delta));
  drawMap();
}
$('plus').onclick=()=>zoom(6);
$('minus').onclick=()=>zoom(-6);
$('grid').onwheel=e=>{e.preventDefault();zoom(Math.sign(-e.deltaY)*6)};
$('grid').onpointerdown=e=>{
  if (!state) return;
  $('grid').setPointerCapture(e.pointerId);
  drag={x:e.clientX,z:e.clientY,view:{...(center||state)}};
};
$('grid').onpointermove=e=>{
  if (!drag) return;
  const {world,x,z}=drag.view;
  center={world,x:x-Math.round((e.clientX-drag.x)/size),z:z-Math.round((e.clientY-drag.z)/size)};
  drawMap();
};
$('grid').onpointercancel=()=>{drag=null};
$('grid').onpointerup=e=>{
  if (!drag) return;
  const view=center||state;
  if (Math.hypot(e.clientX-drag.x,e.clientY-drag.z)<5) {
    selected={x:view.x+Math.round((e.offsetX-$('grid').clientWidth/2)/size),
      z:view.z+Math.round((e.offsetY-$('grid').clientHeight/2)/size)};
  }
  drag=null; revision++; drawMap(); refresh(true);
};
window.onresize=()=>{drawMap();drawChart()};
refresh();
setInterval(refresh,1000);
