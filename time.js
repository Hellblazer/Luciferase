// SPDX-License-Identifier: AGPL-3.0-only
(()=>{
  const $=id=>document.getElementById(id);
  const {simulate,owner,latest,length,sub,containingTet,end,radius}=Shoal;
  let stop,turn,previousInspection,holdUntil=0;
  const orbit={yaw:0,pitch:0},map={yaw:0,pitch:0};
  const ms=t=>t+' ms',fmt=n=>n.toFixed(2);
  const coords=p=>p.map(fmt).join(', ');
  let referenceR=50,run,base,crossing,cellChange,jumps,mode='track',t=0,frame,last,elapsed;
  const distance=(r,time,shot=r.attempt)=>length(sub(r.at(r.agents[shot.id],time),shot.point));
  function status(r){
    const a=r.shotAt(t);
    if(!a||t<a.t)return 'Following #'+r.decision(t).id;
    if(t<a.test)return fmt(distance(r,t,a))+' units from strike';
    return '#'+a.id+(a.hit?' caught':' escaped')+' · '+fmt(a.distance)+' units';
  }
  function guided(){
    return $('speed').value==='guided'&&PursuitCut.matches(run)&&!$('full').checked;
  }
  function draw(){
    const first=mode==='eyes';
    const replay=$('pass').value==='1';
    orbit.cut=guided()&&!first&&!$('controls').open&&!orbit.yaw&&!orbit.pitch?PursuitCut.scene(t,replay):null;
    $('pass').hidden=!orbit.cut;
    Reef.render($('world'),run,t,mode,orbit,!!orbit.cut||$('reveal').getAttribute('aria-pressed')==='true');
    const p=run.at(run.agents[0],t),side=owner(p),id=run.decision(t).id;
    const fish=run.agents[id],copy=run.sample(fish,t,side),visible=run.sight(t);
    const error=copy&&fish.death>t?length(sub(copy.p,run.at(fish,t))):0;
    // A local target is already shown at its actual position.
    $('reveal').hidden=!(first&&copy?.remote&&t<fish.death&&visible.some(q=>q.id===id));
    const a=run.shotAt(t),second=run.attempts[1];
    const gap=run.distanceAt(t),closing=gap<run.distanceAt(Math.max(0,t-90));
    const live=t<fish.death;
    let title=t<turn?'Target · Fish '+id:(closing?'Closing':'Pulling away')+' · '+gap.toFixed(1)+' units apart';
    let note='The dark blue predator singles out fish '+id+', the gold fish at the edge of the school.';
    if(copy?.remote&&error>.13)note='The ghost follows the last reported course of fish '+id+'. The estimate is off by '+fmt(error)+' units.';
    if(t>=turn+run.S)note='The hunter adjusts its heading as the new course reaches West.';
    if(t>=crossing)note='The hunter crosses into East, where the prey already swims.';
    if(a){
      const retry=a===second;
      if(t<a.test){
        title=retry?'Second strike':'First strike';
        note=t>=crossing&&a.t<crossing?'East takes over the hunter. The strike point stays in West.':
          retry?'The hunter lunges along the new course.':'The hunter strikes from '+owner(a.point)+'. The strike point stays fixed.';
        note+=' Distance '+fmt(distance(run,t,a))+' units, reach '+radius+'.';
      }else if(a.hit||retry||t<a.reply){
        title=a.hit?'Fish '+id+' caught':retry?'Fish '+id+' escaped':'First strike missed';
        note='Fish '+id+' was '+fmt(Math.abs(a.distance-radius))+' units '+(a.hit?'inside':'beyond')+' the capture radius.';
        if(t<a.reply)note+=' The hunter is waiting for the result.';
        else note+=' '+owner(run.at(run.agents[0],a.reply))+' received the result at '+ms(a.reply)+'.';
      }else{
        note='The hunter missed. Fish '+id+' sprints away while the hunter recovers.';
        if(t>=run.dodges[1]?.t)note='Fish '+id+' changes direction again. Follow the bend in the gold trail.';
        if(t>=Math.max(a.reply+760,(run.dodges[1]?.t??0)+320))note='The hunter speeds up and aims ahead of the fish.';
        if(!visible.some(q=>q.id===id))note='The hunter has lost sight of fish '+id+' and turns toward its last known position.';
        if(t===end){title='Fish '+id+' escaped';note='The hunter ran out of time for another strike.';}
      }
    }
    if(first&&live&&(!a||t>=a.reply&&!a.hit&&a!==second)){
      title='Hunter’s view · '+visible.length+' fish in range';
      if(copy?.remote&&t<run.attempt?.t)note=($('reveal').getAttribute('aria-pressed')==='true'?'Gold shows the actual fish. The pale blue ghost marks the estimate. ':'The blue ghost shows where the predator expects the prey. ')+'The estimate is off by '+fmt(error)+' units.';
    }
    if(!first&&t>=run.attempt?.t-245&&t<run.attempt?.reply){
      title=side+' controls the predator'+(a?' · '+title:'');
    }
    if(orbit.cut){
      if(!replay){
        note=t<turn?'Follow the gold fish at the edge of the school.':
          t<1080?'Fish 42 turns away while the hunter keeps going straight.':
          t<1345?'The dashed line shows where the hunter would have gone.':
          t<1565?'The predator lunges. Watch the gap between the two fish.':
          t<2434?'Fish 42 gets away and doubles back.':
          t<3067?'The predator cuts across the turn.':
          t<3287?'The predator lunges again.':'The predator catches Fish 42.';
      }else if(t<turn)note='West and East each control the animals in their part of the water.';
      else if(t>=turn&&t<860)note='Fish 42 accelerates. The predator still follows the old course.';
      if(orbit.cut.eyes)note='The blue ghost is the predator’s estimate. The gold fish has already turned.';
      if(replay&&t>=994&&t<1310)note='The report arrives. The predator banks away from its old heading, shown dashed.';
      if(replay&&t>=1310&&t<1345)note='The copper edges enclose the predator’s cell in West.';
    }
    if(orbit.cut&&replay&&t>=1565&&t<1785)note='Fish 42 was 0.61 units beyond reach. Crossing the boundary did not move the launch point.';
    $('left').hidden=!!orbit.cut;
    $('left').textContent=title;
    $('observation').textContent=note;
    $('clock').textContent=$('space-time').textContent=ms(t);
    $('seek').value=$('space').value=t;
    for(const b of document.querySelectorAll('.jumps button'))b.setAttribute('aria-pressed',Number(b.value)===t);
    const decision=run.decision(t);
    if(decision!==previousInspection||!frame){inspect();previousInspection=decision;}
    const box=$('atlas').getBoundingClientRect();
    if(box.top<innerHeight&&box.bottom>0)atlas();
  }
  function atlas(){
    Reef.render($('atlas'),run,t,'map',map);
    const hunter=run.at(run.agents[0],t);
    const cell=containingTet(hunter);
    for(const [id,time] of [['launch-cell',run.attempt?.t],['new-cell',cellChange],['migration',crossing]]){
      $(id).setAttribute('aria-pressed',String(time===t));
    }
    $('atlas').setAttribute('aria-label',ms(t)+'. '+owner(hunter)+' controls the hunter. Its highlighted cell is T'+cell.type+'.');
    for(const [i,side] of ['West','East'].entries()){
      let n=0,ghosts=0,lastTurn=0;
      for(const a of run.agents){
        if(owner(run.at(a,t))===side){if(a.death>t)n++;}
        else if(run.sample(a,t,side))ghosts++;
        for(let j=a.legs.length-1;j>=0;j--){
          const leg=a.legs[j];
          if(leg.t<=lastTurn)break;
          if(leg.t<=t&&owner(leg.p)===side){lastTurn=leg.t;break;}
        }
      }
      $('counts').children[i].innerHTML='<strong>'+side+' · '+n+(n===1?' animal':' animals')+' · '+ghosts+(ghosts===1?' copy':' copies')+'</strong>Last turn at '+ms(lastTurn)+(owner(hunter)===side?' · Hunter in T'+cell.type:'');
    }
  }
  function inspect(){
    const d=run.decision(t),h=run.agents[0],p=run.at(h,d.t);
    const a=run.agents[d.id],f=run.sample(a,d.t,owner(p));
    if($('record').open)turns(h,a,d,f);
    $('decision').value=d.t/120;
    $('earlier').disabled=d.t===0;$('later').disabled=d.t===end;
    $('when').textContent=ms(d.t);
    const rows=[['Hunter (x, y, z)',coords(p)],['Velocity / s',coords(latest(h.legs,d.t).v)],['Fish in view',d.n],
      ['Fish '+d.id,a.death<=d.t?'Caught':coords(run.at(a,d.t))],
      ['Hunter’s estimate',f?coords(f.p):'No copy'],['Course from',f?ms(f.stamp):'—']];
    $('values').innerHTML=rows.map(([k,v])=>'<dt>'+k+'</dt><dd>'+v+'</dd>').join('');
    const due=latest(run.predictions,t)?.due,attempt=run.shotAt(t);
    $('forecast').textContent=attempt&&!attempt.hit&&t>=attempt.reply&&attempt===run.attempt?'The hunter is following the same fish after its first miss.':attempt&&attempt.t<=t?status(run)+(t<attempt.test?'. Distance check at '+ms(attempt.test):t<attempt.reply?'. Result due at '+ms(attempt.reply):'')+'.':
      due?'On these courses the hunter will strike at '+ms(due)+'.':'The present courses give no strike within the prediction interval.';
  }
  // Show the steering history up to the selected decision and the next interval.
  function turns(hunter,fish,d,copy){
    const canvas=$('turns'),w=canvas.clientWidth;
    if(!w)return;
    const c=canvas.getContext('2d');
    canvas.width=w*2;canvas.height=216;c.scale(2,2);
    const start=Math.max(0,Math.min(end-1440,d.t-1080));
    const x=u=>68+(w-80)*(u-start)/1440;
    c.font='14px sans-serif';
    if(copy){
      c.fillStyle='#f4e3c8';
      c.fillRect(x(copy.stamp),8,x(d.t)-x(copy.stamp),68);
    }
    for(const [a,y] of [[hunter,24],[fish,60]]){
      c.fillStyle='#244249';c.fillText(a.id?'Fish '+a.id:'Hunter',0,y+5);
      c.fillRect(68,y,w-80,1);
      for(const leg of a.legs){
        if(leg.t<start||leg.t>start+1440)continue;
        c.fillStyle=owner(leg.p)==='West'?'#ac431e':'#006c70';
        c.globalAlpha=leg.t>d.t?.35:1;c.fillRect(x(leg.t)-1.5,y-10,3,20);
      }
      c.globalAlpha=1;
    }
    c.fillStyle='#19363a';c.fillRect(x(d.t)-.5,0,1,80);
    c.fillText(ms(start),54,99);c.textAlign='right';c.fillText(ms(start+1440),w,99);
    canvas.setAttribute('aria-label','Decisions from '+ms(start)+' to '+ms(start+1440)+'. The hunter steered at '+ms(d.t)+(copy?' using the course from '+ms(copy.stamp):'')+'.');
  }
  function chart(){
    const canvas=$('plot'),w=canvas.clientWidth,h=canvas.clientHeight;
    const c=canvas.getContext('2d'),runs=[base,run].filter(r=>r.attempt);
    canvas.width=w*2;canvas.height=h*2;c.scale(2,2);
    if(!runs.length)return;
    // Common x,z coordinates, with equal scale on both axes.
    const tracks=$('tracks'),g=tracks.getContext('2d'),H=tracks.clientHeight;
    tracks.width=w*2;tracks.height=H*2;g.scale(2,2);
    const samples=r=>[...r.agents[0].legs.filter(l=>l.t<r.attempt.t).map(l=>l.p),r.attempt.point];
    const points=runs.flatMap(samples);
    const xs=points.map(p=>p[0]),zs=points.map(p=>p[2]);
    const minX=Math.min(...xs),minZ=Math.min(...zs),maxZ=Math.max(...zs);
    const scale=Math.min((w-60)/(Math.max(...xs)-minX),(H-66)/(maxZ-minZ||1));
    const px=p=>34+scale*(p[0]-minX),pz=p=>H/2+scale*(p[2]-(maxZ+minZ)/2);
    g.font='14px sans-serif';g.fillStyle='#294447';
    g.fillText('Hunter from above · x, z',8,18);
    for(const r of runs){
      g.strokeStyle=g.fillStyle=r===base?'#006c70':'#ac431e';
      g.lineWidth=2.5;g.setLineDash(r===base?[5,4]:[]);g.beginPath();
      for(const p of samples(r))g.lineTo(px(p),pz(p));
      g.stroke();const q=r.attempt.point;
      g.beginPath();g.arc(px(q),pz(q),4,0,Math.PI*2);g.fill();
    }
    const xmax=Math.max(...runs.map(r=>r.R)),ymax=Math.max(5,...runs.map(r=>r.attempt.distance+.2));
    const ymin=Math.min(3.5,...runs.map(r=>distance(r,r.attempt.t)-.1));
    const x=u=>40+u/xmax*(w-56),y=v=>h-32-(v-ymin)*(h-52)/(ymax-ymin);
    c.fillStyle='#d8eae5';c.fillRect(40,y(radius),w-56,y(ymin)-y(radius));
    c.font='14px sans-serif';c.fillStyle='#244249';
    for(const v of [ymin,radius,ymax])c.fillText(v.toFixed(1),8,y(v)+4);
    c.fillText('Strike',40,h-9);c.textAlign='right';c.fillText(ms(xmax),w-12,h-9);
    for(const r of runs){
      const color=r===base?'#006c70':'#ac431e';
      c.strokeStyle=c.fillStyle=color;c.lineWidth=2.5;c.beginPath();
      c.setLineDash(r===base?[5,3]:[]);
      for(let u=0;u<=r.R;u++)c.lineTo(x(u),y(distance(r,r.attempt.t+u)));
      c.stroke();c.beginPath();c.arc(x(r.R),y(r.attempt.distance),4,0,Math.PI*2);c.fill();
    }
  }
  function pause(){
    cancelAnimationFrame(frame);frame=null;$('play').textContent=t===stop?'Replay':'Play';
  }
  function go(time){
    t=Math.max(0,Math.min(end,Math.round(time)));
    if(t>stop){$('full').checked=true;setStop();}
    pause();draw();
  }
  function tick(now){
    if(now<holdUntil){last=now;frame=requestAnimationFrame(tick);return;}
    if(guided()){
      if(last!==null)elapsed+=Math.max(0,Math.min(100,now-last));
      last=now;
      const period=1000*PursuitCut.duration;
      if(elapsed>=period&&orbit.cut&&!orbit.cut.replay){
        $('pass').value='1';
        elapsed-=period;
      }
      const done=elapsed>=period;
      t=done?stop:Math.min(stop-1,Math.round(PursuitCut.modelTime(elapsed/1000)));
      draw();
      if(done)pause();else frame=requestAnimationFrame(tick);
      return;
    }
    let speed=Number($('speed').value);
    if($('speed').value==='guided'){
      // Run the pursuit continuously. Slow only at a lunge or handover.
      const shot=run.shotAt(t);
      speed=shot&&t<shot.test?.125:shot?.22:.31;
      if(Math.abs(t-crossing)<60)speed=.075;
    }
    // The first animation timestamp may precede the click that started playback.
    if(last!==null)elapsed+=Math.max(0,Math.min(100,now-last))*speed;
    last=now;
    if($('speed').value==='guided'){
      const shot=run.attempts.find(a=>t<a.test&&Math.round(elapsed)>=a.test);
      if(shot){elapsed=shot.test;holdUntil=now+530;}
    }
    t=Math.min(stop,Math.round(elapsed));draw();
    if(t===stop)pause();else frame=requestAnimationFrame(tick);
  }
  const film=$('escape');
  if(film){
    film.addEventListener('play',pause);
    const scenes=$('film-scenes');
    scenes.hidden=false;
    scenes.addEventListener('click',event=>{
      const button=event.target.closest('button[data-second]');
      if(!button)return;
      film.currentTime=Number(button.dataset.second);
      film.scrollIntoView({block:'nearest'});
      film.play().catch(()=>film.focus());
    });
  }
  function play(){
    if(frame)return pause();
    film?.pause();
    if(t===stop){
      t=0;
      $('pass').value='0';
    }
    elapsed=guided()?1000*PursuitCut.filmTime(t):t;
    last=null;holdUntil=0;$('play').textContent='Pause';
    frame=requestAnimationFrame(tick);
  }
  function view(name){
    mode=name;
    const first=mode==='eyes';
    $('eyes').setAttribute('aria-pressed',first);
    $('eyes').textContent=first?'Follow':'Hunter’s eyes';
    draw();
  }
  function setStop(){
    stop=$('full').checked?end:run.finish;
    $('seek').max=stop;t=Math.min(t,stop);
  }
  $('pass').onchange=draw;
  $('controls').ontoggle=draw;
  $('speed').onchange=()=>{const resume=!!frame;go(t);if(resume)play();};
  $('full').onchange=()=>{setStop();go(t);};
  function setup(){
    $('pass').value='0';
    pause();
    const seed=Number($('seed').value),S=Number($('lag').value),R=Number($('reaction').value);
    $('lag-value').textContent=ms(S);$('reaction-value').textContent=ms(R);
    if(base?.seed!==seed||base.R!==referenceR)base=simulate(seed,50,referenceR);
    run=simulate(seed,S,R);
    crossing=run.events.find(e=>e.kind==='cross'&&e.detail===0)?.t;
    const a=run.attempt;
    turn=run.agents[run.decision(0).id].legs.find(l=>length(l.v)>5)?.t??0;
    setStop();pause();
    const steering=Math.floor((turn+S-1)/120)*120;
    jumps=[[0,'Start'],[turn,'Turn'],[steering>=turn?steering:null,'Steer'],[turn+S,'Report'],[crossing,'Crossing'],[a?.t,'Strike'],[a?.test,'Test'],[a?.reply,'Result'],
      ...run.dodges.map((d,i)=>[d.t,'Dodge '+(i+1)]),
      ...run.attempts.slice(1).flatMap(q=>[[q.t,'Strike 2'],[q.test,'Test 2'],[q.reply,'Result 2']])].filter(([u])=>u!=null).sort((a,b)=>a[0]-b[0]);
    document.querySelector('.jumps').innerHTML=jumps.map(([u,name])=>'<button value="'+u+'">'+name+'<small>'+u+'</small></button>').join('');
    // Find the first change of cell after launch that leaves control unchanged.
    cellChange=undefined;
    if(a){
      const hunter=run.agents[0],from=run.at(hunter,a.t),start=containingTet(from);
      for(let u=a.t+1;u<=Math.min(run.finish,a.test);u++){
        const p=run.at(hunter,u);
        if(owner(p)!==owner(from))break;
        const next=containingTet(p);
        if(next.type!==start.type||next.origin.some((v,i)=>v!==start.origin[i])){
          cellChange=u;break;
        }
      }
    }
    $('launch-cell').disabled=!a;
    $('new-cell').hidden=cellChange==null;
    $('migration').disabled=crossing==null;
    $('transfer').textContent=crossing==null?'The hunter stays in West.':'The hunter enters East at '+ms(crossing)+'. '+(!a?'':crossing<a.t?'It strikes after the crossing.':crossing<a.reply?'It struck in West at '+ms(a.t)+'. East receives the result at '+ms(a.reply)+'.':'It already knows the outcome by then.');
    $('results').innerHTML=[base,run].map((r,i)=>'<div><strong style="color:'+(i?'#ac431e':'#006c70')+'">'+(i?'Selected':'Reference')+' · '+ms(r.S)+' / '+ms(r.R)+'</strong>'+(r.attempt?'Fish '+r.attempt.id+(r.attempt.hit?' caught':' escaped the first strike')+' · '+fmt(r.attempt.distance)+' units ('+fmt(Math.abs(r.attempt.distance-radius))+(r.attempt.hit?' inside':' beyond')+')':'No strike')+'</div>').join('');
    chart();draw();atlas();
  }
  function reset(){
    $('full').checked=false;$('speed').value='guided';
    $('reveal').setAttribute('aria-pressed','false');$('reveal').textContent='Reveal prey';
    referenceR=50;$('seed').value=5;$('lag').value=450;$('reaction').value=220;
    orbit.yaw=orbit.pitch=map.yaw=map.pitch=t=0;setup();view('track');
  }
  $('eyes').onclick=()=>view(mode==='eyes'?'track':'eyes');
  $('reveal').onclick=()=>{
    const show=$('reveal').getAttribute('aria-pressed')!=='true';
    $('reveal').setAttribute('aria-pressed',show);
    $('reveal').textContent=show?'Hide prey':'Reveal prey';draw();
  };
  $('center').onclick=()=>{orbit.yaw=orbit.pitch=0;view('track');};
  for(const id of ['seek','space','decision'])$(id).oninput=e=>go(e.target.valueAsNumber*(id==='decision'?120:1));
  for(const id of ['lag','reaction','seed'])$(id).oninput=setup;
  $('record').ontoggle=inspect;
  $('isolate').onclick=()=>{
    referenceR=140;$('seed').value=5;$('lag').value=450;$('reaction').value=140;setup();
  };
  $('reset').onclick=reset;
  $('play').onclick=play;
  $('earlier').onclick=()=>go(run.decision(t).t-120);
  $('later').onclick=()=>go(run.decision(t).next);
  document.querySelector('.jumps').onclick=e=>{const b=e.target.closest('button');if(b)go(+b.value);};
  $('launch-cell').onclick=()=>go(run.attempt.t);
  $('new-cell').onclick=()=>go(cellChange);
  $('migration').onclick=()=>{go(crossing);atlas();};
  function show(name,time){
    go(time);view(name);$('tank').scrollIntoView({block:'center'});$('play').focus({preventScroll:true});
  }
  $('compare').onclick=()=>{show('track',0);play();};
  $('again').onclick=()=>{reset();show('track',run.attempt.test);play();};
  $('locate').onclick=()=>show('track',run.decision(t).t);
  document.querySelector('[data-study]').onclick=()=>{reset();show('eyes',960);};
  const theatre=$('theatre');
  $('expand').onclick=()=>{
    if(theatre.open)return theatre.close();
    theatre.append($('tank'));theatre.showModal();
    $('expand').textContent='Close';$('expand').setAttribute('aria-label','Close expanded simulation');draw();
  };
  theatre.onclose=()=>{
    theatre.before($('tank'));$('expand').textContent='Expand';$('expand').setAttribute('aria-label','Expand simulation');
    $('expand').focus({preventScroll:true});draw();
  };
  for(const canvas of [$('atlas'),$('world')]){
    let start;
    canvas.onpointerdown=e=>{
      if(canvas!==$('atlas')&&mode==='eyes')return;
      const o=canvas===$('atlas')?map:orbit;
      start={o,x:e.clientX,y:e.clientY,...o};canvas.setPointerCapture(e.pointerId);
    };
    canvas.onpointermove=e=>{
      if(!start)return;
      const {o,x,y,yaw,pitch}=start;
      o.yaw=yaw+(x-e.clientX)*.009;o.pitch=Math.max(-.94,Math.min(.82,pitch+(e.clientY-y)*.006));
      draw();if(canvas===$('atlas'))atlas();
    };
    canvas.onlostpointercapture=()=>start=null;
  }
  document.querySelectorAll('#tank,#settings,#paths,#record,#inspection,#partition,.revisit').forEach(el=>el.hidden=false);
  $('counts').innerHTML='<div></div><div></div>';
  reset();
  new IntersectionObserver(entries=>{if(entries[0].isIntersecting)atlas();}).observe($('atlas'));
  new ResizeObserver(()=>{draw();chart();atlas();}).observe($('water'));
})();
