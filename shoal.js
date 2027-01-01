// SPDX-License-Identifier: AGPL-3.0-only
// A reproducible, single-threaded experiment with piecewise linear motion.
// Distances in model units, velocities per second, event times in milliseconds.
const Shoal=(()=>{
  const add=(a,b,s=1)=>[a[0]+s*b[0],a[1]+s*b[1],a[2]+s*b[2]];
  const sub=(a,b)=>add(a,b,-1);
  const dot=(a,b)=>a[0]*b[0]+a[1]*b[1]+a[2]*b[2];
  const length=a=>Math.sqrt(dot(a,a));
  const scale=(a,k)=>a.map(n=>n*k);
  const unit=(a,k=1)=>scale(a,k/(length(a)||1));
  const cross=([x,y,z],[a,b,c])=>[y*c-z*b,z*a-x*c,x*b-y*a];
  const owner=p=>p[0]<0?'West':'East';
  // Kuhn simplices in two cubes. Ties on internal diagonals go to the first match.
  const step=7.5;
  const ordersByType=[[0,2,1],[0,1,2],[1,0,2],[1,2,0],[2,1,0],[2,0,1]];
  function containingTet(p){
    const origin=p.map(v=>Math.floor(v/step)*step);
    const d=sub(p,origin);
    const type=ordersByType.findIndex(([a,b,c])=>d[a]>=d[b]&&d[b]>=d[c]);
    return {origin,type,order:ordersByType[type]};
  }
  const end=4800, reach=26, commit=3.7, radius=4.6, band=12, cosine=Math.cos(Math.PI/3);
  const inView=(eye,direction,p)=>{
    const d=sub(p,eye),dist=length(d);
    return dist<=reach && dot(direction,d)>=cosine*length(direction)*dist;
  };
  function random(seed){
    return ()=>{seed=(Math.imul(seed,1664525)+1013904223)>>>0;return seed/4294967296;};
  }
  const position=(leg,t)=>add(leg.p,leg.v,Math.min(leg.until-leg.t,t-leg.t)/1000);
  function latest(list,t){
    let l=0,h=list.length;
    while(l<h){const m=(h+l)>>1;if(list[m].t<=t)l=m+1;else h=m;}
    return list[l-1];
  }
  function simulate(seed,S,R){
    const rng=random(seed);
    const agents=[],events=[],orders=[],decisions=[],predictions=[];
    const fish=(p,v,period)=>agents.push({id:agents.length,period,legs:[{t:0,p,v,until:650}],death:Infinity});
    fish([-15,0,0],[10,0,0],120);
    // A loose ellipsoid of swimmers with a common initial heading.
    for(let i=0;i<52;i++){
      let d;
      do {d=[rng()*2-1,rng()*2-1,rng()*2-1];} while(dot(d,d)>1);
      fish([5.3+4.9*d[0],3.7*d[1],6*d[2]-3],[.45,rng()-.5,2+rng()],130+Math.floor(rng()*90));
    }
    const at=(a,t)=>position(latest(a.legs,t),t);
    // Remote copies are published throughout the band. At a handover this
    // simplified observer switches sources immediately. Each copy has a horizon.
    function sample(a,t,side){
      const actual=at(a,t),remote=owner(actual)!==side;
      const time=remote?Math.max(0,t-S):t;
      if(a.death<=time || remote && Math.abs(actual[0])>band)return null;
      const leg=latest(a.legs,time);
      return {id:a.id,remote,p:position(leg,t),v:leg.v,stamp:leg.t,until:leg.until};
    }
    const hunter=agents[0];
    function sight(t){
      const p=at(hunter,t),v=latest(hunter.legs,t).v;
      return agents.slice(1).map(a=>sample(a,t,owner(p))).filter(f=>f&&inView(p,v,f.p));
    }
    const log=(t,side,kind,detail)=>events.push({t,side,kind,detail});
    let target=null,attempt=null,token=0;
    const attempts=[],dodges=[];
    const retrying=()=>attempts.length===1&&!attempt;
    // Priority by instant, phase and insertion order. Superseded predictions
    // are guarded by a generation number even when already in the queue.
    function post(t,phase,fn){
      if(t>end)return;
      const item={t,phase,fn};
      let i=orders.length;
      while(i && (orders[i-1].t<t || orders[i-1].t===t && orders[i-1].phase<phase))i--;
      orders.splice(i,0,item);
    }
    function change(a,t,v){
      const p=at(a,t);
      // Keep the next steering interval inside the two regional cubes.
      v=v.map((u,i)=>Math.abs(p[i]+u*a.period/1000)>[30,15,15][i]?-u:u);
      const leg={p,v,t,until:t+650};
      a.legs.push(leg);
      // The first millisecond in a different region, including x=0 on entry to East.
      const dt=-p[0]*1000/v[0];
      if(dt>0 && dt<=650){
        post(t+(v[0]>0?Math.ceil(dt):Math.floor(dt)+1),0,c=>{
          if(a.death<=c||a.legs.at(-1)!==leg)return;
          const side=owner(at(a,c));
          log(c,side,"cross",a.id);
          if(!a.id || a.id===target)predict(c);
        });
      }
      if(a.id===target && !attempt){
        if(owner(p)===owner(at(hunter,t)))predict(t);
        else post(t+S,1,c=>predict(c));
      }
    }
    function steer(a,t){
      if(t>=a.death)return;
      const p=at(a,t),v=a.legs.at(-1).v;
      let n=0,center=[0,0,0],mean=[0,0,0],avoid=[0,0,0];
      for(const other of agents.slice(1)){
        if(other===a || other.death<=t)continue;
        const d=sub(at(other,t),p),l=length(d);
        if(l>5)continue;
        center=add(center,d); mean=add(mean,other.legs.at(-1).v); n++;
        if(l<1.9)avoid=add(avoid,unit(d,1.9-l));
      }
      let next=add(v,[-.85,0,2.1],.23);
      if(n)next=add(add(next,center,.17/n),mean,.27/n);
      next=add(next,avoid,-1.1);
      const away=sub(p,at(hunter,t)),dist=length(away);
      const rush=dist<11;
      if(rush){
        // Bank to opposite sides of the approach line.
        const flank=dot(away,[0,0,1])>=0?1:-1;
        next=add(next,unit([.16*away[0],away[1]+Math.sin(a.id)*2,away[2]+flank*3]),(11-dist)*1.1);
      }
      for(let i=0;i<3;i++){
        const limit=[21,8,10][i];
        if(Math.abs(p[i])>limit)next[i]-=Math.sign(p[i])*(Math.abs(p[i])-limit)*4;
      }
      let speed=rush?6.4:2.55;
      // A survivor can sprint twice. Cut across the line of pursuit on
      // the first close pass, then break the other way when approached.
      const first=attempts[0];
      if(first&&a.id===first.id&&t>=first.test&&!first.hit){
        if(!dodges.length||(dodges.length===1&&dist<5.8&&t-dodges[0].t>600)){
          const sign=dodges.length?2.8:-2.6;
          const course=unit([away[0]-sign*away[2],away[1]*.2,away[2]+sign*away[0]]);
          if(Math.abs(p[2])>6&&p[2]*course[2]>0)course[2]*=-1;
          dodges.push({t,course});
          log(t,owner(p),'dodge',a.id);
        }
        const dodge=dodges.at(-1);
        next=dodge.course.slice();
        // Bank away from the tank walls.
        for(let i=0;i<3;i++){
          const limit=[23,10,10][i];
          if(Math.abs(p[i])>limit)next[i]-=Math.sign(p[i])*(Math.abs(p[i])-limit)*.65;
        }
        speed=t-dodge.t<470?10.8:3.2;
      }
      change(a,t,unit(next,speed));
      post(t+a.period,3,c=>steer(a,c));
    }
    function strike(t){
      if(attempt||t+2*R>end)return;
      if(retrying()&&!sight(t).some(f=>f.id===target))return;
      const point=at(hunter,t),victim=agents[target];
      attempt={t,point,id:target,test:t+R,reply:t+2*R};
      const shot=attempt;
      attempts.push(shot);
      log(t,owner(point),"strike",target);
      post(shot.test,2,c=>{
        const p=at(victim,c);
        shot.distance=length(sub(p,point));
        shot.hit=shot.distance<=radius;
        if(shot.hit)victim.death=c;
        log(c,owner(p),"test",victim.id);
        post(shot.reply,2,r=>{
          log(r,owner(at(hunter,r)),"reply",victim.id);
          if(!shot.hit&&attempts.length===1)attempt=null;
        });
      });
    }
    function predict(t){
      const generation=++token;
      if(target===null||attempt)return;
      if(retrying()&&t<attempts[0].reply+1150)return;
      const prediction={t,due:null};
      predictions.push(prediction);
      const h=at(hunter,t),leg=hunter.legs.at(-1),f=sample(agents[target],t,owner(h));
      if(!f||retrying()&&!inView(h,leg.v,f.p))return;
      const d=sub(f.p,h),v=sub(t>=f.until?[0,0,0]:f.v,leg.v);
      const a=dot(v,v),b=dot(v,d),c=dot(d,d)-commit*commit;
      if(c>0 && (b>=0||b*b<a*c))return;
      const dt=c<=0?0:1000*(-b-Math.sqrt(b*b-a*c))/a;
      if(dt>Math.min(leg.until,t>=f.until?Infinity:f.until)-t)return;
      const due=Math.ceil(t+dt);
      prediction.due=due;
      post(due,1,time=>{if(token===generation)strike(time);});
    }
    function pursue(t){
      const h=at(hunter,t),v=hunter.legs.at(-1).v;
      const visible=sight(t);
      if(!attempt){
        const nearest=visible.sort((a,b)=>length(sub(a.p,h))-length(sub(b.p,h)))[0];
        const chosen=visible.find(f=>f.id===target)||(retrying()?null:nearest);
        if(chosen){
          if(chosen.id!==target)log(t,owner(h),"choose",chosen.id);
          target=chosen.id;
          const recovering=retrying()&&t<attempts[0].reply+760;
          const aim=retrying()&&!recovering?add(chosen.p,chosen.v,.15):chosen.p;
          const desired=unit(sub(aim,h));
          change(hunter,t,unit(add(unit(v),desired,1.8),recovering?4:11));
          predict(t);
        } else {
          // After losing sight, turn toward the last observation.
          const memory=decisions.at(-1)?.lastSeen;
          const heading=memory&&retrying()?unit(add(unit(v),unit(sub(memory,h)),1.4),5):v;
          change(hunter,t,heading);predict(t);
        }
      } else {
        if(t<attempt.reply){
          // On the second lunge, keep swimming along the closing course.
          const lunge=attempts.length>1;
          change(hunter,t,lunge?unit(v,12):unit(add(unit(v),[0,.025,-.055]),8));
        }
        else {
          // Circle back through the school after the hunt.
          const [x,y,z]=unit(v);
          change(hunter,t,unit([x+.146*z,y*.86,z-.146*x],3.2));
        }
      }
      const lastSeen=visible.find(f=>f.id===target)?.p??decisions.at(-1)?.lastSeen;
      decisions.push({t,id:target,n:visible.length,next:t+hunter.period,lastSeen});
      post(t+hunter.period,4,pursue);
    }
    post(0,4,pursue);
    for(const a of agents.slice(1))post(1+Math.floor(rng()*a.period),3,t=>steer(a,t));
    while(orders.length){const {fn,t}=orders.pop();fn(t);}
    const decision=t=>latest(decisions,t);
    const last=attempts.at(-1);
    const finish=last?.hit||attempts.length===2?last.reply:end;
    const shotAt=t=>latest(attempts,t);
    const distanceAt=t=>{
      const a=agents[decision(t).id],time=Math.min(t,a.death);
      return length(sub(at(a,time),at(hunter,time)));
    };
    return {agents,events,predictions,attempt:attempts[0],attempts,dodges,finish,shotAt,distanceAt,decision,at,sight,sample,seed,S,R};
  }
  return {simulate,containingTet,step,ordersByType,random,add,sub,scale,dot,unit,cross,length,owner,latest,inView,end,reach,commit,radius,band};
})();
if(typeof module!=="undefined")module.exports=Shoal;
