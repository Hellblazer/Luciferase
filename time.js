// SPDX-License-Identifier: AGPL-3.0-only
// A worked strict-time example of RDR-026 D1, D5 and D6.
(() => {
  const el = id => document.getElementById(id);
  const rust = "#ac431e", teal = "#006c70", ink = "#182e34", muted = "#496064";
  let t=0, yaw=-.35, top=false, frame=0, westOnly=false;
  let events, end, reaction, judgment, reply, hit;
  const hunter = ms => [-14 + .1*Math.min(190,ms),0,0];
  const old = ms => [2 + .02*ms,0,0];
  function prey(ms) {
    if(ms<100) return old(ms);
    const u=Math.min(ms,210)-100;
    return [4-.02*u,.064*u,-.048*u];
  }
  const copy = ms => ms < 150 ? old(ms) : prey(ms);
  const distance = ms => Math.hypot(...prey(ms).map((v,i)=>v-hunter(125)[i]));
  function scenario(delay) {
    const followTest=t===judgment, followReply=t===reply;
    reaction=delay;
    judgment=125+reaction;
    reply=judgment+reaction;
    hit=distance(judgment)<=6;
    events=[
      [0,"West","First sight","The hunter picks up a moving copy of the prey through the triangular face. On these courses it will come within striking distance at 125 ms."],
      [100,"East","The prey banks away","The prey climbs and doubles back. East cancels its stop at 200 and posts one at 210. West will keep projecting the old course for 50 ms."],
      [125,"West","Strike","West sees the ghost on the rim of the sphere. The hunter strikes. The sphere stays here as the hunter swims on. East will test the prey at "+judgment+" ms."],
      [140,"West","Across the face","The hunter is inside East’s cell. West keeps control for two more units in case it turns back."],
      [150,"West","West sees the turn",hit?"West finally gets the turn. It still has no news of the capture. The hunter’s result is due at 165 ms.":"West replaces the ghost’s old course. The strike is already in flight. Its center stays where the hunter was at 125."],
      [160,"East","East takes over","The hunter reaches the margin. East inherits the outstanding attempt and the stop at 190 ms. The reply is due here at "+reply+" ms."],
      [judgment,"East","Test strike", "The prey is "+distance(judgment).toFixed(2)+" units from the strike point. "+(hit?"Inside six. East records a capture and cancels the prey’s stop.":"Outside six. East records a miss.")+" The reply costs another "+reaction+" ms."],
      [190,"East","The hunter stops",hit?"The hunter has eaten. Its leg expires at the same place as in the slower hunt.":"Its leg expires. The hunter still has 35 ms to wait for the reply."],
      [reply,"East",hit?"One meal":"The prey escaped",hit?"East delivers the result to the hunter. One successful attempt earns one meal. Its leg still has 25 ms to run.":"The hunter receives the miss. Try a 20 ms reaction delay. Same turn, same strike point. Will the prey still escape?"]
    ];
    if(!hit) events.push([210,"East","The prey stops","The climb ends. Nothing happened at 200, when the cancelled stop would have fired."]);
    events.sort((a,b)=>a[0]-b[0]);
    end=events.at(-1)[0];
    el("seek").max=end;
    el("slow").setAttribute("aria-pressed",delay===50);
    el("fast").setAttribute("aria-pressed",delay===20);
    el("headline").dataset.time="";
    const jump=key=>document.querySelector('[data-jump="'+key+'"]');
    jump("160").before(jump("test"));
    if(!hit)jump("160").after(jump("test"));
    seek(followTest?judgment:followReply?reply:Math.min(t,end));
  }
  function queue() {
    const pending = [
      [100,"East","Prey decides"], [125,"West","Strike"], [140,"West","Cross face"],
      [190,t < 160 ? "West":"East","Hunter stops"]
    ];
    if(!hit || t<judgment) pending.push([t < 100 ? 200:210,"East","Prey stops"]);
    if (t >= 100) pending.push([150,"West","See turn"]);
    if (t >= 125) pending.push([judgment,"East","Test strike"]);
    if (t >= 140) pending.push([160,"West","Hand over"]);
    if (t >= judgment) pending.push([reply,"East","Deliver result"]);
    el("queue").innerHTML = pending.filter(([due]) => due>t).sort((a,b)=>a[0]-b[0])
      .map(([due,region,call])=>`<li><span>${due}</span><b>${region}</b>${call}</li>`).join("") || "<li>Done</li>";
  }
  function surface(id) {
    const canvas = el(id), w = canvas.clientWidth, h = canvas.clientHeight;
    const ratio = Math.min(devicePixelRatio,3);
    if (canvas.width !== Math.round(w*ratio) || canvas.height !== Math.round(h*ratio)) {
      canvas.width = Math.round(w*ratio);
      canvas.height = Math.round(h*ratio);
    }
    const c = canvas.getContext("2d");
    c.setTransform(ratio,0,0,ratio,0,0);
    c.clearRect(0,0,w,h);
    function line(points,color,width=1,dash=[],fill=null) {
      c.beginPath();
      points.forEach(([x,y])=>c.lineTo(x,y));
      if(fill) { c.fillStyle=fill; c.fill(); }
      c.strokeStyle=color; c.lineWidth=width; c.setLineDash(dash); c.stroke();
    }
    function dot([x,y],r,color,fill=color) {
      c.beginPath(); c.arc(x,y,r,0,Math.PI*2); c.fillStyle=fill; c.fill();
      c.setLineDash([]); c.strokeStyle=color; c.lineWidth=2; c.stroke();
    }
    function label(str,x,y,color=ink,align="center") {
      c.font='bold 15px "Alegreya Sans", sans-serif';
      c.textAlign=align; c.fillStyle=color; c.fillText(str,x,y);
    }
    return {w,h,line,dot,label};
  }
  function scene() {
    const caught=hit && t>=judgment;
    const remote=westOnly && t<160;
    drawHunt(el("world"), {t,hunter,prey,old,copy,yaw,top,caught,judgment,westOnly:remote});
    const fmt=point=>point.map(n=>n.toFixed(2)).join(", ");
    el("world").ariaLabel = (t<160?"West":"East")+" controls the hunter at x "+hunter(t)[0].toFixed(2)+
      (remote?"":caught?". Prey captured.":". Prey at "+fmt(prey(t)))+
      (t<160?". West sees "+fmt(copy(t)):"");
    el("eyes").disabled=t>=160;
    el("eyes").title=t>=160?"East now controls the hunter":"Show only the trajectory available to West";
    el("eyes").setAttribute("aria-pressed",remote);
    el("eyes").textContent=remote?"Show both":"West only";
  }

  function timelines() {
    const {w,line,dot,label}=surface("lanes");
    const x = ms => 54 + ms/225*(w-76);
    const y = region => region==="West"?40:89;
    for (const ms of [0,50,100,150,200,225]) {
      if (w<380 && ms===200) continue;
      line([[x(ms),24],[x(ms),104]],"#d7dfda");
      label(ms,x(ms),16,muted);
    }
    label("ms",0,16,muted,"left");
    for (const r of ["West","East"]) {
      label(r,0,y(r)+5,ink,"left");
      line([[x(0),y(r)],[x(225),y(r)]],"#a2b5b0");
      line([[x(0),y(r)],[x(t),y(r)]],ink,2);
    }
    for (const [start,finish,color] of [[100,150,teal],[125,judgment,rust],[160,160,ink]]) {
      const from=start===100?89:40, to=129-from;
      const angle=Math.atan2(to-from,x(finish)-x(start));
      const at=(d,offset=0)=>[x(finish)-d*Math.cos(angle)-offset*Math.sin(angle),to-d*Math.sin(angle)+offset*Math.cos(angle)];
      if(t<start) continue;
      line([[x(start),from],at(6)],color,2,t<finish?[4,3]:[]);
      line([at(14,4),at(6),at(14,-4)],color,2);
    }
    for(const [ms,region] of events) {
      dot([x(ms),y(region)],ms===t?5:3.5,ink,ms<=t?ink:"#faf9f5");
    }
    line([[x(t),23],[x(t),108]],rust,2);
    if(t>=100) label("Turn ↗︎",x(100)-7,71,teal,"right");
    if(t>=125) label("↘︎ Strike",Math.min(w-58,x(175)+2),71,rust,"left");
    el("lanes").ariaLabel = events.filter(([ms])=>ms<=t).map(([ms,r,name])=>ms+" "+r+" "+name).join(". ");
  }
  function draw() { scene(); timelines(); }
  function show(ms) {
    t=ms;
    el("seek").value=t;
    el("clock").textContent=t+" ms";
    el("back").disabled=t===0;
    el("next").disabled=t===end;
    const [time,,title,story]=events.filter(([at])=>at<=t).at(-1);
    if(el("headline").dataset.time!==String(time)) {
      el("headline").dataset.time=time;
      el("headline").textContent=time+" ms · "+title;
      el("story").textContent=story;
      queue();
    }
    draw();
  }
  function pause() {
    cancelAnimationFrame(frame); frame=0;
    el("play").textContent=t===end?"Replay":"Play";
  }
  function seek(ms) { show(ms); pause(); }
  el("seek").oninput=e=>seek(+e.target.value);
  el("next").onclick=()=>seek(events.find(([ms])=>ms>t)[0]);
  el("back").onclick=()=>seek(events.filter(([ms])=>ms<t).at(-1)[0]);
  el("play").onclick=()=>{
    if(frame) return pause();
    if(t===end) show(0);
    el("play").textContent="Pause";
    let last=performance.now();
    function advance(now) {
      if(now-last>=65) {
        show(t+1);
        last=now+(events.some(([ms])=>t===ms)?2200:0);
      }
      if(t===end) pause();
      else frame=requestAnimationFrame(advance);
    }
    frame=requestAnimationFrame(advance);
  };
  document.addEventListener("visibilitychange",()=>{if(document.hidden) pause();});
  const canvas=el("world");
  let drag;
  canvas.onpointerdown=e=>{
    canvas.setPointerCapture(e.pointerId);
    drag=[e.clientX,yaw];
  };
  canvas.onlostpointercapture=()=>{drag=null;};
  canvas.onpointermove=e=>{
    if(!drag || top) return;
    yaw=Math.max(-1.15,Math.min(1.15,drag[1]+(e.clientX-drag[0])*.008));
    scene();
  };
  el("view").onclick=()=>{
    top=!top; yaw=-.35;
    el("view").textContent=top?"3D view":"Side view";
    scene();
  };
  el("player").hidden=false;
  el("eyes").onclick=()=>{ westOnly=!westOnly; scene(); };
  el("slow").onclick=()=>scenario(50);
  el("fast").onclick=()=>scenario(20);
  for(const button of document.querySelectorAll("[data-jump]")) button.onclick=()=>{
    const key=button.dataset.jump;
    seek(key==="test"?judgment:key==="result"?reply:Number(key));
  };
  // Independent continuous-delay experiment. Both plots use the same legs as the hunt.
  const chartX = r => 35+(r-10)*7.375;
  const chartY = d => 165-(d-6)*100;
  const set = (id, values) => {
    for (const [name,value] of Object.entries(values)) el(id).setAttribute(name,value);
  };
  set("curve",{d:Array.from({length:81},(_,i)=>{
    const r=10+i/2;
    return (i?"L":"M")+chartX(r)+" "+chartY(distance(125+r));
  }).join(" ")});
  function trial() {
    const r=+el("delay").value, time=125+r, d=distance(time);
    const [x,y,z]=prey(time), fill=d<=6?rust:teal;
    const cx=84+(x+1.5)*22.5, cy=207-Math.hypot(y,z)*22.5;
    set("fish-test",{cx,cy,fill});
    set("radius",{d:"M84 207L"+cx+" "+cy});
    set("distance-test",{cx:chartX(r),cy:chartY(d),fill});
    set("delay-line",{d:"M"+chartX(r)+" 205V"+chartY(d)});
    el("delay-value").textContent=r+" ms";
    el("verdict").textContent=(d<=6?"Caught":"Escaped")+" at "+time+" ms · "+d.toFixed(3)+" units from the strike point";
    el("verdict").style.color=fill;
  }
  el("delay").oninput=trial;
  document.querySelector(".experiment").hidden=false;
  trial();
  // Independent reads leave the main player's queue and clock untouched.
  function readLeg() {
    const ms=+el("leg-time").value, x=hunter(ms)[0];
    const u=40+1.6*ms, v=90-8*x;
    set("leg-read",{d:`M40 ${v}H${u}V210`});
    set("leg-dot",{cx:u,cy:v});
    el("read-at").textContent=ms+" ms";
    el("leg-value").textContent="−14 + 0.10 × "+ms+" = "+x.toFixed(1);
  }

  function turn(ms) {
    const changed=ms===100;
    for(const b of document.querySelectorAll("[data-turn]"))
      b.setAttribute("aria-pressed",+b.dataset.turn===ms);
    const posts=document.querySelector(".posts");
    posts.classList.toggle("before",!changed);
    const labels=changed?["Kept","Cancelled","Posted"]:["Pending","Pending","No call"];
    posts.querySelectorAll("b").forEach((b,i)=>b.textContent=labels[i]);
    posts.querySelector("div:last-child span").textContent=changed?"210 ms · Stop":"—";
  }

  function compareViews() {
    const ms=+el("observe").value;
    const error=Math.hypot(...copy(ms).map((n,i)=>n-prey(ms)[i]));
    for (const [id,fn] of [["seen",copy],["actual",prey]]) {
      const point=fn(ms).map(n=>n.toFixed(2)).join(", ");
      const canvas=el(id);
      drawHunt(canvas,{t:ms,hunter,prey,old,copy,yaw:-.35,top:false,caught:false,
        judgment:175,westOnly:id==="seen",detail:true});
      el(id+"-pos").textContent="("+point+")";
      canvas.setAttribute("aria-label",(id==="seen"?"Ghost":"Prey")+" at "+ms+" ms, "+point);
    }
    el("obs-time").textContent=ms+" ms";
    el("obs-note").textContent=ms<100?"Both regions still use the same course.":
      ms>=150?"The copy agrees with the fish again. The strike is already in flight.":
      "The positions differ by "+error.toFixed(2)+" units. West will see the turn in "+(150-ms)+" ms.";
    for(const b of document.querySelectorAll("[data-observe]"))
      b.setAttribute("aria-pressed",+b.dataset.observe===ms);
  }

  function compareWaits() {
    const lag=+el("late").value;
    el("lag").textContent=lag+" ms";
    document.querySelector(".wait-chart").style.setProperty("--delivery",lag/60*100+"%");
    document.querySelectorAll(".wait-row output").forEach((out,i)=>{
      out.textContent=[lag,Math.min(lag,20),0][i]+" ms";
    });
    el("wait-note").textContent=lag===0?"All inputs are present. No region needs to wait.":
      lag<=20?"The strike arrives within budget. Strict and bounded modes both wait "+lag+" ms.":
      "Bounded mode spends its 20 ms budget and records the overrun. Strict mode waits "+(lag-20)+" ms longer.";
  }

  function settlement(ms) {
    const early=ms===164;
    for(const b of document.querySelectorAll("[data-starve]"))
      b.setAttribute("aria-pressed",+b.dataset.starve===ms);
    el("balance").textContent=ms+" ms · Account";
    el("effect").textContent=early?"164 ms · Check":"165 ms · Credit";
    el("effect-detail").textContent=early?"No meal is due. The hunter dies.":"A living hunter gets the meal.";
    el("survival").textContent=early?"165 ms · Reply":"165 ms · Check";
    el("survival-detail").textContent=early?"The capture stands. No hunter remains to eat.":"Energy is positive. The hunter survives.";
    el("settle-note").textContent=early?"A successful reply cannot revive the hunter. The owner has already settled the capture.":
      "Three ordered operations share one instant. The proposed order settles meals before testing starvation.";
  }

  for(const controls of document.querySelectorAll(".study .adjust"))controls.hidden=false;
  el("leg-time").oninput=readLeg;
  el("late").oninput=compareWaits;
  el("observe").oninput=compareViews;
  for(const b of document.querySelectorAll("[data-observe]"))b.onclick=()=>{
    el("observe").value=b.dataset.observe;
    compareViews();
  };
  for(const b of document.querySelectorAll("[data-turn]"))b.onclick=()=>turn(+b.dataset.turn);
  for(const b of document.querySelectorAll("[data-starve]"))b.onclick=()=>settlement(+b.dataset.starve);
  readLeg();
  compareWaits();
  compareViews();
  new ResizeObserver(compareViews).observe(el("seen"));
  document.fonts.ready.then(compareViews);
  scenario(50);
  new ResizeObserver(draw).observe(canvas);
  document.fonts.ready.then(draw);
})();
