// SPDX-License-Identifier: AGPL-3.0-only
// Camera-space projections of the same world positions used for steering.
const Reef=(()=>{
  const {add,sub,dot,scale,length,unit,cross,owner,latest}=Shoal;
  const tau=Math.PI*2,random=Shoal.random(761);
  const dust=Array.from({length:1800},()=>[random()*54-27,random()*22-11,random()*36-16,random()]);
  const mix=(a,b,u)=>add(a,sub(b,a),u);
  function fade(u){
    u=Math.max(0,Math.min(1,u));
    return u*u*(3-2*u);
  }
  // Broken surface light attenuates with depth. Cache the optical field.
  const field=document.createElement('canvas');
  field.width=1050;field.height=600;
  const ctx=field.getContext('2d');
  const rgb=ctx.createImageData(field.width,field.height);
  const waves=Array.from({length:18},(_,i)=>[Math.pow(1.39,i)*4,random()*tau,random()*4]);
  for(let i=0;i<field.width;i++){
    for(let j=0;j<field.height;j++){
      const u=i/field.width,v=j/field.height,x=(u-.65)/(v+.45);
      let ray=0;
      for(const [k,phase,s] of waves)ray+=Math.sin(k*x+phase+s*v)/(1+k*v*.08);
      const sun=Math.exp(-4*x*x-3*v),sky=Math.exp(-3.8*v);
      const light=Math.max(0,(.67+ray*.066)*sky+sun*.57);
      const b=4*(i+j*field.width),grain=(random()-.5)*6;
      rgb.data[b]=3+light*40+sun*50+grain;
      rgb.data[b+1]=17+light*108+sun*35+grain;
      rgb.data[b+2]=32+light*117+sun*23+grain;
      rgb.data[b+3]=255;
    }
  }
  ctx.putImageData(rgb,0,0);
  function render(canvas,run,t,mode,orbit,marks=true){
    const w=canvas.clientWidth,h=canvas.clientHeight,dpr=Math.min(devicePixelRatio,2);
    if(!w||!h)return;
    if(canvas.width!==Math.round(w*dpr)||canvas.height!==Math.round(h*dpr)){
      canvas.width=Math.round(w*dpr);canvas.height=Math.round(h*dpr);
    }
    const c=canvas.getContext('2d');
    c.setTransform(dpr,0,0,dpr,0,0);
    const {agents,at}=run;
    const attempt=run.shotAt(t)??run.attempt;
    const hunter=agents[0],p=at(hunter,t),dir=unit(latest(hunter.legs,t).v);
    const target=run.decision(t).id,fish=agents[target],alive=t<fish.death;
    const prey=at(fish,Math.min(t,fish.death)),side=owner(p),copy=run.sample(fish,t,side);
    const cut=orbit.cut;
    const first=cut?cut.eyes:mode==='eyes',atlas=mode==='map';
    const strike=attempt?.t??1500;
    const firstShot=run.attempt;
    const retry=firstShot&&!firstShot.hit;
    const chase=retry?fade((t-firstShot.test)/700):0;
    const approach=fade((t-350)/1000);
    const structure=cut?cut.cell:atlas?1:fade((t-(firstShot?.t??1500)+500)/400)*(1-fade(chase*2));
    const after=fade((t-run.finish)/1100);
    const measuring=attempt&&t>=strike&&t<attempt.reply+(attempt===firstShot&&retry?0:550);
    let eye,center,focus;
    if(first){
      eye=p;
      const heading=cut?mix(unit(latest(hunter.legs,840).v),dir,fade((t-960)/55)):dir;
      center=add(p,heading);focus=cut?Math.min(w*.88,h*1.72):Math.min(w*.46,h*.89);
    }else if(cut){
      center=mix(mix(p,prey,cut.fraction),[-1.2,0,2.35],cut.locked);
      const {yaw,pitch,distance}=cut;
      eye=add(center,scale([Math.sin(yaw)*Math.cos(pitch),Math.sin(pitch),Math.cos(yaw)*Math.cos(pitch)],distance));
      focus=Math.min(w*(.73+.17*approach),h*1.76);
    }else{
      // The focal point travels between the two animals. Turn broadside as
      // they approach the border, keeping the escape direction in frame.
      const yaw=orbit.yaw-.52-.64*approach+.91*chase;
      const elev=Math.min(1.43,orbit.pitch+.17+.39*approach+.28*chase);
      const radius=19-8.6*approach+after*12+(atlas?3:0)+chase*2;
      center=mix(p,prey,.4+.08*approach);
      if(measuring){
        const finish=attempt.reply+(attempt===firstShot&&retry?0:550);
        center=mix(center,attempt.point,.24*fade((t-strike)/240)*fade((finish-t)/160));
      }
      eye=add(center,scale([Math.sin(yaw)*Math.cos(elev),Math.sin(elev),Math.cos(yaw)*Math.cos(elev)],radius));
      focus=Math.min(w*(.73+.17*approach),h*1.78);
    }
    const f=unit(sub(center,eye)),r=unit(cross(f,[0,1,0])),up=cross(r,f);
    const project=a=>{
      const d=sub(a,eye),z=dot(d,f);
      return [w*.5+dot(d,r)*focus/z,h*.51-dot(d,up)*focus/z,z];
    };
    function path(points,fill,stroke,width=1,dash=[]){
      c.beginPath();
      for(const [x,y] of points)c.lineTo(x,y);
      if(fill){c.closePath();c.fillStyle=fill;c.fill();}
      if(stroke){c.setLineDash(dash);c.strokeStyle=stroke;c.lineWidth=width;c.stroke();}
    }
    function line(pts,color,width,dash){
      const v=pts.map(project);
      if(v.every(q=>q[2]>.15))path(v,null,color,width,dash);
    }
    function spot(q,radius,color){
      c.beginPath();c.arc(q[0],q[1],radius,0,tau);c.fillStyle=color;c.fill();
    }
    const font=cut?Math.max(14,Math.min(w/38,h/18)):Math.max(14,Math.min(w/38,19));
    function label(txt,x,y,color,align='center'){
      c.font='500 '+font+'px "Alegreya Sans",sans-serif';
      c.textAlign=align;c.fillStyle=color;c.shadowColor='#00121d';c.shadowBlur=5;
      c.fillText(txt,x,y,w-12);c.shadowBlur=0;
    }
    c.drawImage(field,-w*(.06+.025*Math.sin(t*.00063+orbit.yaw)),-h*.024,w*1.12,h*1.12);
    for(const a of dust){
      const q=project(add(a,[0,.05,.18],t*.001));
      if(q[2]>1&&q[0]>0&&q[0]<w&&q[1]>0&&q[1]<h){
        c.globalAlpha=(.08+.55*a[3])*Math.min(1,12/q[2]);
        spot(q,Math.min(2.8,.28+focus*.009*a[3]/q[2]),'#dcfbff');
      }
    }
    c.globalAlpha=1;
    // The six Freudenthal tetrahedra have the long cube diagonal in common.
    // A 7.5-unit subcube is two regular halvings of each regional axis.
    const {step,ordersByType}=Shoal;
    function tetra(origin,step,order){
      const v=[origin];
      for(const i of order){const next=v.at(-1).slice();next[i]+=step;v.push(next);}
      return v;
    }
    function lattice(){
      c.save();c.globalAlpha=structure;
      const {origin:bounds,order}=Shoal.containingTet(p);
      if(!cut&&t>=strike)c.globalAlpha*=.47;
      const current=tetra(bounds,step,order);
      const accent=side==='West'?'#ffb888':'#72ebdf';
      const tint=side==='West'?'#ffae6312':'#5dffdc15';
      if(!cut){
        // Fade the surrounding wireframe and draw shared edges just once.
        const edges=new Set();
        for(const x of new Set([bounds[0],-step,0])){
          for(const y of new Set([bounds[1],-step,0])){
            for(const perm of ordersByType){
              const v=tetra([x,y,bounds[2]],step,perm);
              for(let i=0;i<4;i++)for(let j=i+1;j<4;j++){
                const key=v[i]+'|'+v[j];
                if(edges.has(key))continue;
                edges.add(key);
                line([v[i],v[j]],'#bddbe239',.8);
              }
            }
          }
        }
        const z=bounds[2];
        const border=[[0,-7.5,z],[0,7.5,z],[0,7.5,z+step],[0,-7.5,z+step]];
        const face=border.map(project);
        if(face.every(q=>q[2]>.15))path(face,'#7ed9e520','#b3f6ffb0',1);
        line([border[0],border[1]],'#daf9ff',1.3,[5,3]);
      }
      if(atlas)c.globalAlpha=1;
      for(let i=0;i<4;i++){
        const v=current.filter((_,k)=>k!==i).map(project);
        if(v.every(q=>q[2]>.15))path(v,tint);
        for(let j=i+1;j<4;j++)line([current[i],current[j]],accent,atlas?2:1.4);
      }
      c.restore();
    }
    if(!first&&structure>0)lattice();
    const seen=run.sight(t);
    const actual=agents.slice(1).filter(a=>a.death>t).map(a=>({id:a.id,p:at(a,t),v:latest(a.legs,t).v}));
    const revealing=first&&marks&&copy&&alive;
    const school=first?seen.map(a=>revealing&&a.id===target?actual.find(q=>q.id===target):a):actual;
    const shoal=school.map(a=>({...a,q:project(a.p)}));
    if(!first)shoal.push({p,v:latest(hunter.legs,t).v,id:0,q:project(p)});
    const targetFish=shoal.find(a=>a.id===target);
    const gold='#ffda79',blue='#abedff';
    function history(a,to){
      const points=a.legs.filter(l=>l.t<to&&l.t>to-1100).map(l=>l.p);
      return [at(a,Math.max(0,to-1100)),...points,at(a,to)];
    }
    if(!first){
      if(cut?.dashed){
        const start=at(hunter,1080),old=unit(latest(hunter.legs,960).v);
        c.save();c.globalAlpha=cut.dashed;
        line([start,add(start,old,6.3)],'#bcefffcc',Math.max(2.5,w/330),[14,10]);
        if(t>=994&&!cut.replay){
          const [x,y]=project(add(start,old,5));
          label('Old course',Math.max(font*3,x-font*2.8),Math.max(60,y-font*.65),'#dbfaff');
        }
        c.restore();
      }
      line(history(hunter,t),'#e6f8ffff',1.8);
      line(history(fish,Math.min(t,fish.death)),gold,1.7);
    }
    function measurement(){
      if(!measuring||first)return;
      const origin=attempt.point;
      const endpoint=at(fish,Math.min(t,attempt.test));
      if(cut){
        if(!cut.arc)return;
        // One-dimensional projection onto the launch-to-prey axis.
        const d=length(sub(endpoint,origin)),x=w*.13,k=w*.74/6,y=h-font*2.12;
        const limit=x+k*Shoal.radius,point=x+k*d;
        const ink='#efffff';
        path([[x,y],[limit,y]],null,ink,2.5);
        path([[limit,y-font*.36],[limit,y+font*.36]],null,ink,2);
        path([[limit,y],[point,y]],null,gold,2);
        spot([x,y],font*.11,ink);spot([point,y],font*.2,gold);
        label('Launch',x,y+font*1.28,ink);
        label('Reach '+Shoal.radius.toFixed(2),limit,y+font*1.28,ink);
        const result=t<attempt.test?(attempt===firstShot?'First strike':'Second strike'):attempt.hit?'Caught':'Miss';
        label(result+' · '+d.toFixed(2)+' units from launch',w/2,y-font*.66,gold);
        return;
      }
      const along=unit(sub(endpoint,origin)),normal=unit(cross(along,[0,1,0]));
      const loop=[];
      for(let i=0;i<=80;i++){
        const a=i*tau/80;
        loop.push(add(add(origin,along,Shoal.radius*Math.cos(a)),normal,Shoal.radius*Math.sin(a)));
      }
      line(loop,'#ffe6a9bb',1.4,[5,4]);
      line([origin,endpoint],'#001729bb',3);
      line([origin,endpoint],gold,1.6);
      const [ox,oy]=project(origin);
      if(ox>0&&ox<w&&oy>0&&oy<h){
        const low=oy>h-95;
        const lx=Math.max(55,Math.min(w-55,ox-(low?58:0)));
        const ly=oy+(low?-33:52);
        path([[ox,oy],[lx,ly+(low?6:-17)]],null,gold);
        label('Strike origin',lx,ly,gold);
      }
      spot(project(origin),4,'#ffdb96');
      const edge=project(add(origin,along,Shoal.radius)),test=project(endpoint);
      spot(edge,4,'#fff');
      if(t>=attempt.test){
        const y=Math.min(h-55,Math.max(edge[1],test[1])+Math.min(h*.21,92));
        const x=Math.max(95,Math.min(w-95,(edge[0]+test[0])/2));
        const sign=edge[0]<test[0]?-1:1;
        for(const [q,offset,txt,color] of [[edge,sign*46,'Reach','#fff'],[test,-sign*46,'Fish at test',gold]]){
          path([q,[x+offset,y-13]],null,color,1.1);
          label(txt,x+offset,y,color);
          spot(q,4.5,color);
        }
      }
    }
    // Depth-sorted, articulated ellipsoidal sections. A travelling wave
    // increases towards the peduncle. The near flank carries gill and eye.
    function drawFish(a){
      const big=!a.id,chosen=a.id===target,q=a.q;
      const size=big?(cut?1.10:1.43):chosen?.53:.36+.067*Math.sin(a.id);
      if(q[2]<.42||q[0]<-w*.3||q[0]>w*1.3||q[1]<-h*.3||q[1]>h*1.3)return;
      const L=focus*size/q[2];
      // Let the body bank into a new leg without changing the model position.
      const legs=agents[a.id].legs,current=latest(legs,t);
      const previous=latest(legs,current.t-1);
      const heading=previous&&!first?mix(unit(previous.v),unit(a.v),fade((t-current.t)/90)):unit(a.v);
      const forward=unit(heading),lateral=unit(cross(forward,[0,1,0])),vertical=cross(lateral,forward);
      const camera=unit(sub(eye,a.p)),s=dot(lateral,camera)>0?1:-1;
      const phase=t*(big?.014:.023)+a.id*3.1;
      const thrust=big||chosen?Math.min(1.35,length(a.v)/8):1;
      function local(x,y,z){
        const bend=Math.max(0,.7-x)**2*(big?.076:.1)*(.55+.45*thrust)*Math.sin(phase+x*2.5);
        return project(add(add(add(a.p,forward,x*size),vertical,y*size),lateral,(z+bend)*size));
      }
      c.save();
      if(!big&&!chosen)c.globalAlpha=(cut?.school??1)*fade((q[2]-2)/4)*Math.min(.95,12/q[2])*(1-.87*structure)*(1-.79*chase)*(first?.66:1);
      const ghost=chosen&&first&&!revealing&&copy?.remote;
      const dark=ghost?'#155b83':chosen?'#904b13':big?'#102d46':'#36617a';
      const back=ghost?'#50c4ff':chosen?'#f6a42d':big?'#337588':'#729eb1';
      const band=ghost?'#bdefff':chosen?'#ffe16b':big?'#94cfce':'#b0d9e0';
      const belly=chosen?'#fff6b6':'#ecf5e6';
      function fin(points,color,stroke){
        const mesh=points.map(v=>local(...v));
        if(mesh.every(q=>q[2]>.1))path(mesh,color,stroke,.7);
      }
      const fork=Math.sin(phase-4)*.11;
      for(const sign of [-1,1]){
        fin([[-1.16,0,0],[-1.58,.33*sign,fork],[-2.14,.68*sign,fork],
          [-1.83,.23*sign,fork],[-1.73,0,fork],[-1.48,0,0]],back,band);
      }
      fin([[.58,.21,0],[.17,.61,0],[-.03,.72,0],[-.16,.48,0],[-.55,.22,0]],dark,back);
      fin([[-.61,.17,0],[-.95,.32,0],[-1.1,.08,0]],back);
      fin([[-.24,-.18,0],[-.82,-.42,0],[-.57,-.15,0]],back);
      const rings=[[1.53,.012],[1.31,.145],[1.09,.218],[.8,.28],[.42,.334],[.06,.345],[-.33,.3],[-.64,.23],[-.95,.143],[-1.21,.078],[-1.42,.063],[-1.57,.1]];
      const strips=[];
      const count=big||chosen?16:8;
      let prev;
      for(const [x,rad] of rings){
        const ring=Array.from({length:count},(_,i)=>local(x,rad*Math.cos(i*tau/count),rad*.73*Math.sin(i*tau/count)));
        if(prev)for(let i=0;i<count;i++){
          const j=(i+1)%count,points=[prev[i],ring[i],ring[j],prev[j]];
          const y=Math.cos((i+.5)*tau/count);
          const color=y>.88?back:y>.54?dark:y>.19?back:y>-.21?band:y>-.86?belly:band;
          if(points.every(q=>q[2]>.1))strips.push([points.reduce((s,q)=>s+q[2],0),points,color]);
        }
        prev=ring;
      }
      strips.sort((a,b)=>b[0]-a[0]);
      for(const [,points,col] of strips)path(points,col,col,.65);
      if(Math.abs(dot(lateral,camera))>.19){
        const v=(x,y,z)=>local(x,y,z*s);
        if(big||chosen){
          for(let i=0;i<10;i++){
            const x=.45-i*.135,z=.24-.08*x*x;
            path([v(x,.27-.09*x*x,z*.5),v(x-.075,.12,z),v(x-.095,.065,z)],'#082e4344');
          }
          path([v(.8,.235,.12),v(.64,.13,.23),v(.63,-.045,.235),v(.75,-.245,.125)],null,dark,L*.016);
          path([v(1.52,0,0),v(1.29,-.065,.116),v(1.04,-.09,.158)],null,dark,L*.014);
          path([v(.63,.005,.24),v(.4,-.11,.37),v(-.33,-.45,.66),v(-.05,-.14,.51)],back,band,.65);
          path([v(.58,-.01,.25),v(.12,-.14,.44),v(-.33,-.45,.66)],null,dark,1);
        }
        const pupil=v(1.12,.055,.161);
        spot(pupil,.084*L,belly);spot(pupil,.066*L,dark);spot(pupil,.042*L,'#00111c');
        if(L>15)spot([pupil[0]+.016*L,pupil[1]-.021*L],.013*L,'white');
      }
      c.restore();
    }
    shoal.sort((a,b)=>b.q[2]-a.q[2]).forEach(drawFish);
    c.save();
    if(cut?.replay&&measuring){
      const [x,y]=project(attempt.point);
      const lx=Math.max(font*2.1,x-font*1.8),ly=y-font*2.15;
      path([[x,y],[lx,ly+font*.25]],null,'#e0f6ff',1.5);
      spot([x,y],font*.21,'#092033');
      spot([x,y],font*.14,'#efffff');
      label('Launch',lx,ly,'#efffff');
    }
    if(cut)c.globalAlpha=cut.arc;
    measurement();
    c.restore();
    // An observer can reveal the true position over the hunter's estimate.
    const error=alive&&copy?length(sub(copy.p,prey)):0;
    // A ghost is a dated course for this same fish. The ring is its
    // projected position. Keep the explanation in the frame for video too.
    const opening=cut?cut.labels>0:!first&&t<firstShot?.t;
    const ghostVisible=copy?.remote&&alive&&(first?!!targetFish:!cut&&opening&&error>.13);
    if(ghostVisible){
      const estimate=project(copy.p),actualPoint=project(prey);
      const dt=Math.max(0,Math.min(280,copy.until-t))/1000;
      const tail=add(copy.p,copy.v,-Math.min(300,t-copy.stamp)/1000);
      line([tail,copy.p,add(copy.p,copy.v,dt)],blue,2,[4,3]);
      if(estimate[2]>.1){
        const age=Math.min(1,(t-copy.stamp)/650);
        const rad=Math.min(h*.14,(.48+.68*age)*focus/estimate[2]);
        c.beginPath();c.arc(estimate[0],estimate[1],rad,0,tau);
        c.setLineDash([3,4]);c.strokeStyle=blue;c.lineWidth=2;c.stroke();c.setLineDash([]);
        const [x,y]=estimate;
        const above=first||y>h*.7;
        const direction=above?-1:1;
        const caption='Predator’s estimate of the prey’s position';
        c.font='500 '+font+'px "Alegreya Sans",sans-serif';
        const pad=Math.min(w/2,c.measureText(caption).width/2+8);
        const lx=Math.max(pad,Math.min(w-pad,x+(first?-30:24)));
        const ly=above?Math.max(66,y-rad-56):Math.min(h-54-font,y+rad+54);
        const leader=[lx,ly+(above?font+7:-font)];
        path([[x,y+direction*rad],leader],null,blue,1.6);
        label('Ghost',lx,ly,blue);
        label(caption,lx,ly+font+2,blue);
        if(!first||marks){
          line([prey,copy.p],blue,1.3,[2,3]);
          spot(estimate,4,blue);
          if(first&&actualPoint[2]>.1){
            line(history(fish,t),gold,2);
            const ax=Math.min(w-font*2.7,Math.max(font*2.7,actualPoint[0]+24));
            const ay=Math.min(h-42,actualPoint[1]+Math.min(80,h*.23));
            path([actualPoint,[ax,ay-16]],null,gold,1.5);
            label('Actual prey',ax,ay,gold);
            spot(actualPoint,5,gold);
          }
        }
      }
    }
    if(first&&!cut){
      const x=w/2,y=h*.51;
      path([[x-10,y],[x+10,y]],null,'#001928',4);path([[x-10,y],[x+10,y]],null,'white',2);
      path([[x,y-10],[x,y+10]],null,'#001928',4);path([[x,y-10],[x,y+10]],null,'white',2);
    }
    c.save();
    if(cut)c.globalAlpha=cut.labels;
    if(opening){
      const [x,y,z]=project(p);
      if(z>.3&&x>0&&x<w&&y>0&&y<h){
        const lx=Math.max(46,Math.min(w-46,x-20)),ly=Math.max(65,y-Math.min(104,h*.23));
        path([[x,y-8],[lx,ly+6]],null,'#efffff',1.5);
        label('Predator',lx,ly,'#efffff');
      }
    }
    if(!first&&alive&&(!cut||opening)){
      const [x,y,z]=project(prey);
      if(z>.3&&x>0&&x<w&&y>0&&y<h){
        const a=Math.min(w-57,Math.max(57,x+24)),b=Math.max(68,y-(opening?Math.min(107,h*.23):44));
        path([[x,y-6],[a,b]],null,gold,1);
        label((opening?'Prey · Fish ':'Fish ')+target,a,b-5,gold);
      }
    }
    c.restore();
    if(cut?.caption){
      const color=cut.cell>0?(side==='West'?'#ffd5b3':'#a4ffed'):'#eefcf9';
      const base=h-Math.max(16,h*.06);
      label(cut.caption,w/2,base-(cut.detail?font*1.22:0),color);
      if(cut.detail)label(cut.detail,w/2,base,'#e0f1f7');
    }
    if(!cut&&!first&&structure>.05&&w>=430){
      // Plan inset. Same x=0 split, with x increasing to the right.
      const x=w-73,y=52,k=1.75;
      c.save();c.globalAlpha=structure;
      c.fillStyle='#031729c9';c.fillRect(x-59,y-41,118,86);
      c.fillStyle='#ffbe851c';c.fillRect(x-52.5,y-20,52.5,52.5);
      c.fillStyle='#77ffe321';c.fillRect(x,y-20,52.5,52.5);
      path([[x,y-20],[x,y+33]],null,'#ffffff88');
      label('West',x-27,y-26,'#ffca97');label('East',x+27,y-26,'#a9f4ed');
      const plan=q=>[x+q[0]*k,y+6+q[2]*k];
      path(history(hunter,t).map(plan),null,'#e0ede1',1.3);
      spot(plan(p),4,'white');if(alive)spot(plan(prey),3,gold);
      c.restore();
    }
    canvas.setAttribute('aria-label',(first?'Hunter’s view':'Pursuit')+' at '+t+' ms. '+side+' controls the hunter. '+seen.length+' fish in sensory range. Prey is fish '+target+'. '+(ghostVisible?'The ghost marks where the predator expects the prey to be.':''));
  }
  return {render};
})();
