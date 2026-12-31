// SPDX-License-Identifier: AGPL-3.0-or-later
// Each row is [animal, hunter, owner, x, y, z]. Ghost pairs are [animal, receiver].
(() => {
  const root = document.querySelector("#run-view");
  if (!root || !window.predatorRun) return;
  const get = s => root.querySelector(s);
  const {cells,frames} = window.predatorRun;
  const canvas = get("canvas"), ctx = canvas.getContext("2d");
  const slider = get("[data-time]"), play = get("[data-play]"), angle = get("[data-angle]");
  const paper="#faf9f5", ink="#182e34", muted="#496064", teal="#006c70", rust="#b14017", blue="#344f9a";
  const {radii,strike}=window.predatorRun;
  const end=frames.length-1;
  const maps=frames.map(([animals])=>new Map(animals.map(a=>[a[0],a])));
  const decisions=frames.map(f=>new Map(f[2].map(([n,target,seen])=>[n,{target,seen}])));
  const animalName=n=>(maps[0].get(n)[1]?"Hunter ":"Prey ")+n;
  const catches=frames.flatMap((f,t)=>f[3].map(([hunter,prey])=>{
    let start=t;
    while(start && decisions[start-1].get(hunter)?.target===prey)start--;
    let sight=start;
    while(sight&&decisions[sight-1].get(hunter)?.seen.includes(prey))sight--;
    return {hunter,prey,start,t,sight};
  }));
  const events=new Map();
  const crossings=new Map();
  let count=0;
  const totals=[];
  const follow=get("[data-animal]"), inspect=get("[data-cell]"), menu=get("[data-events]");
  follow.add(new Option("Guided story","auto"));
  for(const n of [...maps[0].keys()].sort((a,b)=>maps[0].get(b)[1]-maps[0].get(a)[1]||a-b)){
    follow.add(new Option(animalName(n),n));
    const log=[],changes=[];
    for(let t=0;t<=end;t++){
      const a=maps[t].get(n);
      if(!a)break;
      const old=maps[t-1]?.get(n);
      const previous=decisions[t-1]?.get(n)?.target;
      const aim=decisions[t].get(n).target;
      if(!old)log.push([t,"Start in T"+a[2]]);
      else if(old[2]!==a[2]){
        changes.push(t);
        log.push([t,"Crosses T"+old[2]+" → T"+a[2]]);
      }
      for(const k of catches){
        if(t===k.sight && (n===k.hunter||n===k.prey))log.push([t,'Hunter '+k.hunter+' sees prey '+k.prey]);
      }
      if(aim && aim!==previous)log.push([t,"Targets prey "+aim]);
      if(previous && !aim && !frames[t-1][3].some(([h])=>h===n))log.push([t,"Stops chasing "+previous]);
      for(const [h,p] of frames[t][3]){
        if(h===n)log.push([t,"Catches prey "+p]);
        if(p===n)log.push([t,"Caught by hunter "+h]);
      }
      if(!a[1]) for(const [h,d] of decisions[t]){
        if(d.target===n && decisions[t-1]?.get(h)?.target!==n)log.push([t,"Hunter "+h+" gives chase"]);
      }
    }
    events.set(n,log);
    crossings.set(n,changes);
  }
  for(let t=0;t<=end;t++){
    for(const changes of crossings.values())if(changes.includes(t))count++;
    totals.push(count);
  }
  function subject(t){
    return follow.value==="auto" ? (t<=catches[0].t+12?catches[0].hunter:catches[1].hunter) : +follow.value;
  }
  function lastOwner(n,t){
    return (maps[t].get(n)||maps[catches.find(k=>k.prey===n).t].get(n))[2];
  }
  // A fixed cell stays fixed across every seek. Automatic inspection watches T0
  // around the brief excursion. Otherwise the automatic view tracks the owner.
  function inspector(t,n){
    if(inspect.value!=="auto")return +inspect.value;
    return n===12 && t>=248 && t<=337 ? 0 : lastOwner(n,t);
  }
  function duration(t){
    if(t===end)return 2600;
    if(t===370||t===153||t===369||t===378||t===289||t===290||t===293||t===330)return 1800;
    if(t===291||t===292)return 450;
    for(const k of catches){
      if(t===k.start || t===k.t || t===k.t+1)return 1900;
      if(t>=k.start && t<k.t)return 450;
    }
    return 50;
  }
  function story(t,n,other,remote){
    const caught=catches.find(k=>k.prey===n && t>k.t);
    if(caught)return 'Hunter '+caught.hunter+' caught prey '+n+' on tick '+(caught.t+1)+'.';
    for(const k of catches){
      if(t===k.t)return 'Catch! Hunter '+k.hunter+' takes prey '+k.prey+(k.t===380?' across the face.':'.');
      if(t>k.t && t<=k.t+10)return 'Prey '+k.prey+' is gone. '+maps[t].size+' animals remain.';
    }
    if(n===18){
      if(t===153)return 'Hunter 18 sees prey 2 before the prey sees it.';
      if(t>=154&&t<162)return 'T1 uses a ghost from T0 to track prey 2.';
    }
    if(n===12){
      if(t===370)return 'At 41.8 units, prey 16 can now see hunter 12.';
      if(t===369)return "Hunter 12 can see prey 16. The prey cannot see it yet.";
      if(t>370&&t<375)return 'Hunter 12 senses prey 16 but has yet to give chase.';
      if(t>=375&&t<378)return 'Hunter 12 pursues prey 16 using a copy from T3.';
      if(t>=378&&t<380)return 'The chase continues as hunter 12 moves into T4.';
      if(t===289)return 'T0 owns hunter 12. T5 has a copy.';
      if(t>=290&&t<293)return 'Hunter 12 crosses into T5. T0 now holds a ghost.';
      if(t>=293&&t<306)return 'Three ticks later the hunter is back in T0.';
      if(t>=330&&t<=337)return 'T0 is empty. No animal needs a copy.';
    }
    if(other)return animalName(n)+(other[1]?' is pursued by hunter ':' is chasing prey ')+other[0]+'.';
    if(follow.value==="auto"){
      if(t===0)return 'Compare the whole world with one cell’s records.';
      if(t<50)return 'Hollow marks let a hunter sense prey in another cell.';
      if(t<100)return 'The dashed circle shows hunter 18’s sensing range.';
      if(t<153)return 'A hunter can sense several prey before choosing one.';
      if(t<175)return 'Hunter 18 finishes its hunt. Next, follow hunter 12.';
      if(t<211)return 'Now follow hunter 12 through the same world.';
      if(t<248)return 'Each crossing changes who moves hunter 12.';
      if(t<289)return 'Watch T0 as hunter 12 approaches the face.';
      if(t<330)return 'The owner moves the hunter. A copy only reports it.';
      if(t<369)return 'Next, watch for prey 16 in another cell.';
      if(t>=391&&t<440)return 'T4 could continue the hunt because T3 sent a copy.';
      if(t>=440)return 'Two catches. Fifteen prey and four hunters remain.';
    }
    return animalName(n)+' senses '+remote.length+(remote.length===1?' animal in another cell.':' animals in other cells.');
  }
  const edges = new Map();
  for (const cell of cells) for (let j=0;j<4;j++) for (let k=0;k<j;k++) {
    const pair=[cell[j],cell[k]].sort();
    edges.set(pair.join("/"),pair);
  }
  function line(a,b,color,width=1,dash=[]) {
    ctx.beginPath(); ctx.moveTo(...a);ctx.lineTo(...b);
    ctx.strokeStyle=color;ctx.lineWidth=width;ctx.setLineDash(dash);ctx.stroke();ctx.setLineDash([]);
  }
  function label(t,x,y,size=20,color=ink,weight=500,align="left") {
    ctx.fillStyle=color;ctx.textAlign=align;
    ctx.font=weight+' '+size+'px "Alegreya Sans",sans-serif';
    ctx.fillText(t,x,y);
  }
  function marker(x,y,hunter,ghost,r=6,theta=0) {
    ctx.save();ctx.translate(x,y);ctx.rotate(theta);
    ctx.beginPath();
    if (hunter) {
      ctx.moveTo(r*1.45,0);ctx.lineTo(-r,r);ctx.lineTo(-r*.62,0);ctx.lineTo(-r,-r);ctx.closePath();
    } else ctx.arc(0,0,r,0,2*Math.PI);
    const color=hunter?rust:teal;
    ctx.fillStyle=ghost?paper:color;ctx.fill();
    ctx.strokeStyle=ghost?color:paper;ctx.lineWidth=ghost?2.25:1.35;ctx.stroke();ctx.restore();
  }
  let i=0,timer,layoutWidth,layoutHeight,hits,menuId;
  const dist=(a,b)=>Math.hypot(a[3]-b[3],a[4]-b[4],a[5]-b[5]);
  function draw(index,wide=false) {
    i=index;
    const id=subject(i), cell=inspector(i,id);
    const narrow=!wide && root.clientWidth<590;
    const width=narrow?560:1120,height=narrow?1080:640;
    layoutWidth=width;layoutHeight=height;hits=[];
    const scale=wide?1.5:Math.min(2,window.devicePixelRatio||1);
    if(canvas.width!==Math.round(width*scale)||canvas.height!==Math.round(height*scale)){
      canvas.width=Math.round(width*scale);canvas.height=Math.round(height*scale);
    }
    ctx.setTransform(scale,0,0,scale,0,0);
    ctx.fillStyle=paper;ctx.fillRect(0,0,width,height);
    const [animals,ghosts]=frames[i], live=maps[i],focus=live.get(id);
    const held=new Set(ghosts.filter(g=>g[1]===cell).map(g=>g[0]));
    const owned=animals.filter(a=>a[2]===cell).length;
    const hidden=get("[data-local]").checked;
    const changes=crossings.get(id);
    const current=focus?.[2],local=!focus?"Caught":current===cell?"Owner":held.has(id)?"Ghost":"Absent";
    const who=animalName(id), decision=decisions[i].get(id);
    const radius=focus?radii[focus[1]]:0;
    const seen=new Set(decision?.seen);
    const remote=[...seen].filter(n=>live.get(n)[2]!==current);
    const victim=catches.find(k=>k.prey===id);
    const chase=decision?.target || [...decisions[i]].find(([,d])=>d.target===id)?.[0];
    // Identify the future quarry during the lead-in, before a pursuit is recorded.
    const lead=catches.find(k=>i>=k.sight&&i<k.start&&(id===k.hunter||id===k.prey));
    const partner=chase || (lead && (id===lead.hunter ? lead.prey : lead.hunter));
    const quarry=live.get(partner);
    const last=changes.filter(n=>n<=i).at(-1);
    const recent=focus && last!==undefined && i-last<8;
    const az=angle.valueAsNumber*Math.PI/180;
    const c=Math.cos(az),s=Math.sin(az);
    const project=([x,y,z])=>[280+1.72*(c*(x-64)-s*(y-64)),
      211+1.72*(.42*(s*(x-64)+c*(y-64))-.90752*(z-64))];
    const pos=a=>project(a.slice(3));
    const state=who+(focus?(recent?'    T'+maps[last-1].get(id)[2]+' → T'+current:'    owned by T'+current):'    caught on tick '+(victim.t+1));
    const msg=story(i,id,chase&&quarry,remote);
    const crossing=id===12 && ((i>=284&&i<=296)||(i>=328&&i<=331));
    const caughtNow=frames[i][3].some(pair=>pair.includes(id));
    label('Tick '+(i+1)+' / 480',12,30,23,ink,700);
    if(!narrow)label(msg,560,30,23,ink,500,"center");
    else label(lead?'Hunter range 45    ·    Prey range 42':seen.size+' sensed    ·    '+remote.length+' via ghosts',280,65,23,blue,500,"center");
    get('[data-caption]').textContent=msg;
    label(animals.length+' animals',width-12,30,22,ink,500,"right");
    line([12,47],[width-12,47],"#a7bab8");
    function panel(right) {
      const dx=right&&!narrow?560:0,dy=narrow?(right?499:89):59;
      ctx.save();ctx.translate(dx,dy);
      const active=right?cell:current;
      label(right?'Cell T'+cell+'   /   records':'World   /   six cells',12,22,23,ink,700);
      label(right?owned+' owned    '+held.size+(hidden?' hidden':' ghosts'):
        (focus?'Sensing radius '+radius.toFixed(1):'No live record'),548,22,21,muted,500,"right");
      for(const pair of edges.values())line(...pair.map(project),right?"#dce2de":"#b2c3c2",1.25);
      if(active!==undefined){
        const points=cells[active].map(project);
        for(let j=0;j<4;j++){
          ctx.beginPath();
          points.filter((_,k)=>j!==k).forEach(([x,y])=>ctx.lineTo(x,y));ctx.closePath();
          ctx.fillStyle=right?"#047f7810":"#415fba10";ctx.fill();
          for(let k=0;k<j;k++)line(points[j],points[k],right?"#488b84":"#748bb8",1.8);
        }
      }
      if(crossing&&!right){
        // T0 and T5 share three vertices on the x=z plane.
        const face=cells[0].filter(([x,,z])=>x===z).map(project);
        for(let j=0;j<3;j++)line(face[j],face[(j+1)%3],"#9c531f",2.1,[5,4]);
        for(const k of [0,5]){
          const apex=cells[k].find(([x,,z])=>x!==z);
          const [ax,ay]=project(apex);
          const side=ax<280?-1:1;
          const x=ax+side*44,y=ay<180?ay+5:ay-5;
          line([ax,ay],[x,y],muted,1.4);
          ctx.fillStyle=paper;ctx.fillRect(x-16,y-12,32,24);
          label('T'+k,x,y+7,20,k===active?blue:muted,700,'center');
        }
      }
      const visible=a=>!right || a[2]===cell || (!hidden&&held.has(a[0]));
      if(focus && !right){
        const [x,y]=pos(focus);
        ctx.save();ctx.beginPath();ctx.rect(0,34,560,338);ctx.clip();
        ctx.beginPath();ctx.arc(x,y,radius*1.72,0,Math.PI*2);
        ctx.fillStyle="#344f9a0d";ctx.fill();ctx.setLineDash([5,4]);ctx.strokeStyle="#6276ac";ctx.lineWidth=1.65;ctx.stroke();
        ctx.restore();
      }
      const paired=chase&&quarry&&visible(focus)&&visible(quarry);
      if(paired)line(pos(focus),pos(quarry),rust,3.5);
      function animal(a) {
        const [n,h,k]=a, ghost=right&&k!==cell;
        const [x,y]=pos(a);
        hits.push({n,x:x+dx,y:y+dy});
        const prev=maps[Math.max(0,i-1)].get(n)||a;
        const [px,py]=pos(prev);
        const color=h?rust:teal;
        if(!ghost){
          const length=n===id||n===partner?24:7;
          for(let j=i;j>Math.max(0,i-length);j--){
            const one=maps[j].get(n),two=maps[j-1].get(n);
            if(!two || !one || (right&&two[2]!==cell))break;
            ctx.globalAlpha=.83*(1-(i-j)/length);
            line(pos(one),pos(two),n===id?blue:color,length>7?3:1.7);
          }
          ctx.globalAlpha=1;
        }
        if(!right&&focus&&n!==id&&!seen.has(n)&&n!==partner)ctx.globalAlpha=.39;
        marker(x,y,h,ghost,n===id?9:h?7:5.8,Math.atan2(y-py,x-px));
        ctx.globalAlpha=1;
        if(n===id||n===partner){
          const tint=n===id?blue:rust;
          ctx.beginPath();ctx.arc(x,y,n===id?16:12,0,Math.PI*2);ctx.strokeStyle=tint;ctx.lineWidth=2.3;ctx.stroke();
          const tx=x+(n===id?-48:48),ty=y<85?y+29:y-29;
          line([x+(tx-x)*.31,y+(ty-y)*.31],[tx,ty],tint,1.6);
          ctx.fillStyle=paper;ctx.fillRect(tx-14,ty-13,28,26);label(n,tx,ty+7,21,tint,700,"center");
        }
      }
      animals.filter(a=>a[0]!==id&&a[0]!==partner&&visible(a)).sort((a,b)=>Number(held.has(b[0]))-Number(held.has(a[0]))).forEach(animal);
      if(quarry&&visible(quarry))animal(quarry);
      if(focus&&visible(focus))animal(focus);
      const description={Owner:"live record",Ghost:hidden?"ghost hidden":"read-only ghost",Absent:"no local record",Caught:"no longer alive"};
      label(right?who+'    '+description[local]:state,280,397,23,right?teal:blue,700,"center");
      ctx.restore();
    }
    panel(false);panel(true);
    if(!narrow)line([560,58],[560,457],"#c0ceca");
    const y=height-169;
    line([12,y],[width-12,y],"#a7bab8");
    marker(21,y+23,0,false);label('Prey',36,y+30);
    marker(103,y+23,1,false,7);label('Hunter',119,y+30);
    marker(208,y+23,0,true);marker(230,y+23,1,true,7);label('Ghosts',246,y+30);
    label(totals[i]+' migrations',width-12,y+30,20,muted,500,"right");
    if(!narrow){
      const note=i===380&&id===12?'T4 owns only hunter 12. All 14 neighbors are ghosts.':lead?"Hunter range 45    ·    Prey range 42":focus?seen.size+' sensed   ·   '+remote.length+' via ghosts':'No sensing after capture';
      label(note,560,y+30,20,blue,500,"center");
    }
    if(quarry){
      const gap=dist(focus,quarry),max=Math.max(radius,gap,1);
      const x0=14,w=width-28;
      const tx=x0+w*gap/max;
      label(caughtNow?(focus[1]?'Caught prey ':'Caught by hunter ')+partner:lead?(seen.has(partner)?"Senses ":"Cannot sense ")+animalName(partner).toLowerCase():(focus[1]?'Pursuing prey ':'Pursued by hunter ')+chase,12,y+59,21,rust,700);
      label('Gap '+gap.toFixed(1)+'    /    strike < '+strike.toFixed(1),width-12,y+59,20,ink,500,"right");
      line([x0,y+75],[x0+w,y+75],"#ccd6d5",4);
      line([x0,y+75],[x0+w*strike/max,y+75],"#e79565",9);
      line([tx,y+66],[tx,y+84],ink,4);
    } else if(crossing){
      const offset=(focus[3]-focus[5])/Math.SQRT2;
      const x=width/2,half=Math.min(240,x-110);
      label('T5',x-half-12,y+73,21,muted,700,'right');
      label('T0',x+half+12,y+73,21,muted,700,'left');
      label('Hunter 12    ·    '+Math.abs(offset).toFixed(3)+' units from the face',x,y+52,20,ink,500,'center');
      line([x-half,y+70],[x+half,y+70],"#acbdbb",3);
      line([x,y+58],[x,y+83],rust,2);
      marker(x+half*offset,y+70,true,false,7,offset<0?Math.PI:0);
    } else {
      label(wide&&i<50?'The owner moves the hunter. A ghost is a read-only copy.':narrow?msg:focus?"No pursuit involving "+who.toLowerCase()+" on this tick.":"The other animals continue.",width/2,y+65,narrow?17:21,muted,500,"center");
    }
    const X=n=>14+(width-28)*n/end;
    label(wide?'Orange diamonds mark catches':'Ghosts held by T'+cell,12,y+108,19,muted);
    label((wide?'Blue lines mark ':'')+who+' crossings',width-12,y+108,19,blue,500,"right");
    if(wide)line([X(0),y+139],[X(end),y+139],"#abc2c0",2);
    else for(let j=0;j<=end;j++){
      const qty=frames[j][1].filter(g=>g[1]===cell).length;
      line([X(j),y+158],[X(j),y+158-qty*1.78],j<=i?"#37948d":"#ccddda",(width-28)/end+.25);
    }
    for(const n of changes)line([X(n),y+119],[X(n),y+159],blue,1.6);
    for(const k of catches){
      ctx.save();ctx.translate(X(k.t),y+120);ctx.rotate(Math.PI/4);ctx.fillStyle=rust;ctx.fillRect(-5,-5,10,10);ctx.restore();
    }
    line([X(i),y+115],[X(i),y+163],rust,3);
    const status='Tick '+(i+1)+'. '+who+(focus?' belongs to T'+current:' was caught')+'. T'+cell+' holds '+owned+' live records and '+held.size+' ghosts. '+who+' here: '+local+'. '+msg;
    slider.value=i+1;
    get('[data-tick]').textContent=i+1;
    slider.setAttribute('aria-valuetext',status);
    canvas.setAttribute("aria-label",status);
    get('[data-prev]').disabled=i===0;
    get('[data-next]').disabled=i===end;
    get('[data-cross]').textContent=who+'’s next crossing';
    get('[data-cross]').disabled=!changes.some(n=>n>i);
    if(menuId!==id){
      const prompt=new Option('Jump to event','');
      prompt.disabled=true;
      menu.replaceChildren(prompt);
      for(const [t,what] of events.get(id))menu.add(new Option((t+1)+' · '+what,t));
      menuId=id;
    }
    menu.selectedIndex=1+events.get(id).findIndex(([t])=>t===i);
    const group=remote.length===1&&seen.size===1?' Without ghosts, this neighbor would be missing.':remote.length?' Without ghosts, '+(remote.length===seen.size?'all '+seen.size:remote.length+' of '+seen.size)+' neighbors in this query would be missing.':'';
    const relation=quarry?' '+animalName(partner)+' is in T'+quarry[2]+'. The gap is '+dist(focus,quarry).toFixed(1)+' units.':'';
    const hint=hidden?' Hiding copies changes the view only.':'';
    get('[data-reading]').textContent=msg+relation+group+hint;
    const names=ns=>ns.map(n=>animalName(n)+' (T'+live.get(n)[2]+')').join(', ')||'None';
    get('[data-nearby]').textContent=names([...seen].filter(n=>live.get(n)[2]===current));
    get('[data-far]').textContent=names(remote);
    get('[data-senses]').textContent=who+' · '+seen.size+' sensed, '+remote.length+' via ghosts';
  }
  function pause(){
    cancelAnimationFrame(timer);timer=undefined;
    play.textContent=i===end?'Replay':'Play';
  }
  function seek(n){draw(Math.max(0,Math.min(end,n)));pause();}
  play.onclick=()=>{
    if(timer)return pause();
    if(i===end)draw(0);
    let then=performance.now();
    play.textContent="Pause";
    function advance(now){
      const speed=get("[data-speed]").value;
      const wait=speed==="auto"?duration(i):50/Number(speed);
      if(now-then>=wait){
        then=Math.max(now-50,then+wait);
        draw(i+1);
      }
      if(i===end)return pause();
      timer=requestAnimationFrame(advance);
    }
    timer=requestAnimationFrame(advance);
  };
  slider.oninput=()=>seek(slider.valueAsNumber-1);
  slider.onpointerdown=pause;
  angle.oninput=()=>draw(i);
  get('[data-prev]').onclick=()=>seek(i-1);
  get('[data-next]').onclick=()=>seek(i+1);
  get('[data-cross]').onclick=()=>{
    follow.value=subject(i);
    seek(crossings.get(+follow.value).find(n=>n>i)??end);
  };
  inspect.onchange=()=>draw(i);
  get('[data-local]').onchange=()=>seek(i);
  get('[data-detail]').onclick=()=>{
    follow.value=12;

    seek(289);
  };
  for(const [j,selector] of ["[data-first]","[data-second]"].entries()){
    get(selector).onclick=()=>{
      follow.value=catches[j].hunter;
      seek(catches[j].sight);
    };
  }
  menu.onchange=()=>{
    follow.value=menuId;
    seek(Number(menu.value));
  };
  follow.onchange=()=>seek(i);
  canvas.onclick=e=>{
    const rect=canvas.getBoundingClientRect();
    const x=(e.clientX-rect.left)*layoutWidth/rect.width,y=(e.clientY-rect.top)*layoutHeight/rect.height;
    const dist=p=>Math.hypot(x-p.x,y-p.y);
    const pick=hits.filter(p=>dist(p)<19).sort((a,b)=>dist(a)-dist(b))[0];
    if(pick){follow.value=pick.n;seek(i);}
    else if(y>=layoutHeight-74)seek(Math.round((x-14)*end/(layoutWidth-28)));
  };
  document.addEventListener('visibilitychange',()=>{if(document.hidden)pause();});
  // Keep the same canvas, selection and playback clock in either presentation.
  // The modal also fills the viewport when native full screen is unavailable.
  const host=root.parentElement, expand=get('[data-expand]');
  const viewer=document.createElement('dialog');
  viewer.className='hunt-viewer';
  viewer.setAttribute('aria-label','Two hunts across six cells');
  document.body.append(viewer);
  function restore(){
    if(!viewer.open)return;
    viewer.close();
    host.append(root);
    expand.textContent='Full screen';
    draw(i);
    expand.focus({preventScroll:true});
    host.scrollIntoView({block:'nearest'});
  }
  function nativeView(){
    return (document.fullscreenElement || document.webkitFullscreenElement)===root;
  }
  function exit(){
    if(nativeView()) (document.exitFullscreen || document.webkitExitFullscreen).call(document);
    else restore();
  }
  viewer.oncancel=e=>{e.preventDefault();exit();};
  for(const event of ['fullscreenchange','webkitfullscreenchange']){
    document.addEventListener(event,()=>{
      if(viewer.open && !nativeView())restore();
    });
  }
  expand.onclick=async()=>{
    if(viewer.open)return exit();
    viewer.append(root);
    expand.textContent='Exit full screen';
    viewer.showModal();
    expand.focus({preventScroll:true});
    draw(i);
    const request=root.requestFullscreen || root.webkitRequestFullscreen;
    if(request){
      try { await request.call(root); }
      catch { /* Keep the modal open if the browser declines. */ }
    }
  };
  window.addEventListener('resize',()=>draw(i));
  root.hidden=false;
  draw(0);
  document.fonts.ready.then(()=>draw(i));
  canvas.renderFrame=n=>{draw(n,true);return n===0?2600:duration(n);};
})();
