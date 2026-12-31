// SPDX-License-Identifier: AGPL-3.0-only
// Local 3D frame: x east, y up, z toward the near edge of the face.
function drawHunt(canvas, {t, hunter, prey, old, copy, yaw, top, caught, judgment, westOnly, detail=false}) {
  const w=canvas.clientWidth, h=canvas.clientHeight, ratio=Math.min(devicePixelRatio,3);
  if(canvas.width!==Math.round(w*ratio)||canvas.height!==Math.round(h*ratio)){
    canvas.width=Math.round(w*ratio);
    canvas.height=Math.round(h*ratio);
  }
  const c=canvas.getContext("2d");
  c.setTransform(ratio,0,0,ratio,0,0);
  const orange="#ffac64", aqua="#78ebda", pale="#e4f2ec", ghost="#e6defb";
  const bg=c.createLinearGradient(0,0,0,h);
  bg.addColorStop(0,"#10292f"); bg.addColorStop(.57,"#17434a"); bg.addColorStop(1,"#0c222a");
  c.fillStyle=bg; c.fillRect(0,0,w,h);
  const add=(v,d,s=1)=>v.map((x,i)=>x+s*d[i]);
  const rotate=(x,z,a)=>[x*Math.cos(a)-z*Math.sin(a),x*Math.sin(a)+z*Math.cos(a)];
  const zoom=Math.max(0,Math.min(1,(t-10)/100));
  // Pull back as the climbing fish approaches the top of the volume.
  const climb=Math.max(0,Math.min(1,(t-165)/45));
  const scale=detail?Math.min((w-28)/9,(h-44)/6):Math.min((w-30)/(27-9*zoom),(h-62)/(14+3*climb));
  function proj([x,y,z]){
    x+=detail?-4:5-7*zoom;
    y-=detail?1.7:.8+climb;
    if(top) return [w/2+x*scale,h/2-(.8*y-.6*z)*scale,0];
    const [u,d]=rotate(x,z,yaw);
    const [v,depth]=rotate(y,d,.31);
    return [w/2+u*scale,h/2-v*scale,depth];
  }
  function line(points,color,width=1,dash=[],fill) {
    c.beginPath();
    for(const [x,y] of points)c.lineTo(x,y);
    if(fill){c.fillStyle=fill;c.fill();}
    c.strokeStyle=color;c.lineWidth=width;c.setLineDash(dash);c.stroke();
  }
  const path=(ps,...args)=>line(ps.map(proj),...args);
  function text(s,x,y,color=pale,align="left",small=false) {
    c.font=(small?'12px "Commit Mono", monospace':'bold 16px "Alegreya Sans", sans-serif');
    c.textAlign=align;c.lineWidth=3;c.strokeStyle="#112c32";c.setLineDash([]);
    c.strokeText(s,x,y);c.fillStyle=color;c.fillText(s,x,y);
  }
  function ring(center,r,first,second,color,fill,dash=[]) {
    const points=Array.from({length:81},(_,i)=>{
      const a=i*Math.PI/40;
      return add(add(center,first,r*Math.cos(a)),second,r*Math.sin(a));
    });
    path(points,color,1.25,dash,fill);
  }
  const X=[1,0,0],Y=[0,1,0],Z=[0,0,1],bank=[0,.8,-.6];
  if(!top){
    for(let k=-26;k<=26;k+=2){
      path([[k,-4,-16],[k,-4,16]],"#89d9ce26");
      path([[-26,-4,k],[26,-4,k]],"#89d9ce26");
    }
    const visible=westOnly||caught?[hunter(t)]:[hunter(t),prey(t)];
    const focus=westOnly?copy(t):prey(t);
    for(const pos of (detail?[focus]:visible)){
      const foot=[pos[0],-4,pos[2]];
      path([foot,pos],"#cce7dc70",1,[2,4]);
      ring(foot,.5,X,Z,"#94cdba88","#a3f9d634");
    }
  }
  // Two adjacent tetrahedra. The shared face is x=0.
  const face=[[0,-4,-18],[0,-4,12],[0,16,-4]];
  for(const apex of [[-20,0,0],[16,0,0]]) {
    for(const vertex of face)path([apex,vertex],"#8dd7ce57");
  }
  path([...face,face[0]],"#a1d6cd80",1,[],"#9dede218");
  if(!top)for(let j=1;j<10;j++){
    const edge=i=>add(face[i],add(face[2],face[i],-1),j/10);
    path([edge(0),edge(1)],"#b2fbf21f");
  }
  path([[0,-5,0],[0,13,0]],"#bde3d4aa",1,[4,4]);
  path([[2,-5,0],[2,13,0]],"#ffc99b85",1,[2,5]);
  const point=hunter(125);
  if(t>=125 && !detail){
    ring(point,6,X,bank,orange,"#ff994210",[5,4]);
    if(!top){
      ring(point,6,X,Z,"#ffb67970");
      ring(point,6,Y,Z,"#ffb67955");
    }
    const [x,y]=proj(point);
    line([[x-5,y],[x+5,y]],pale,2);line([[x,y-5],[x,y+5]],pale,2);
    if(!westOnly && t>=judgment)path([point,prey(judgment)],pale,1.8,[3,3]);
  }
  const mark=ms=>prey(Math.min(ms,caught?judgment:210));
  const H=hunter(t), P=mark(t);
  if(!detail)path([hunter(0),H],orange,3);
  if(!detail)path([H,hunter(190)],orange,1.7,[6,5]);
  if(!westOnly){
    path([old(0),old(Math.min(100,t)),P],aqua,2.5);
    if(!caught)path([P,t<100?old(200):prey(210)],aqua,1.7,[5,5]);
  }
  if(t<150 && (!detail||westOnly))path([old(0),old(t),old(200)],ghost,1.3,[3,5]);
  else if(westOnly)path([old(0),old(100),copy(t),prey(210)],ghost,1.5,[4,4]);
  // Faceted, articulated fish. Local longitudinal axis follows the active leg.
  function fish(pos,turn,size,colors,wire=false) {
    const f=turn?[-.242536,.776114,-.582086]:X;
    const up=turn?[.970143,.194029,-.145521]:bank, side=[0,.6,.8];
    const world=(x,y,z)=>add(add(add(pos,f,x*size),up,y*size),side,z*size);
    const sway=.29*Math.sin(t*.12+(turn?1:0));
    const nose=world(1.1,0,0), tail=world(-1.05,0,sway*.4);
    const body=[world(.12,.42,0),world(.1,0,.36),world(.12,-.35,0),world(.1,0,-.36)];
    const faces=[];
    for(let i=0;i<4;i++){
      const u=body[i],v=body[(i+1)%4];
      faces.push([[nose,u,v],i],[[tail,u,v],(i+1)%4]);
    }
    for(const sign of [1,-1]){
      faces.push([[tail,world(-1.8,sign*.57,sway),world(-1.52,0,sway)],1],
        [[body[sign>0?1:3],world(-.7,-.27,sign*.85),world(-.52,0,sign*.14)],2]);
    }
    faces.push([[body[0],world(-.54,.69,0),world(-.57,.17,0)],1]);
    const depth=ps=>ps.reduce((sum,p)=>sum+proj(p)[2],0);
    faces.sort(([a],[b])=>depth(a)-depth(b));
    for(const [ps,i] of faces)path([...ps,ps[0]],wire?ghost:colors[i],wire?1:.6,[],wire?null:colors[i]);
    if(!wire){
      const [x,y]=proj(world(.59,.1,.15));
      c.fillStyle="#11272e"; c.beginPath();c.arc(x,y,1.7,0,7);c.fill();
    }
  }
  const size=Math.max(1.08,13/scale);
  if(!detail)fish(H,false,size,["#ffd199","#ed813d","#b74d30","#ffab4c"]);
  const showCopy=westOnly || (!detail && t>=100 && t<150);
  if(showCopy)fish(copy(t),t>=150,size*.65,[],true);
  if(!westOnly && !caught)fish(P,t>=100,size*.65,["#baffec","#37ccbb","#278b89","#76f4d2"]);
  if(caught && !westOnly)ring(P,.33,X,bank,pale,orange);
  if(detail) {
    const [x,y]=proj(old(100));
    ring(old(100),.11,X,bank,pale,pale);
    text("100 ms",x,y+24,pale,"center",true);
    text(t < (westOnly ? 150 : 100) ?"Original course":"New course",12,22,westOnly?ghost:aqua);
    return;
  }
  function tag(pos,s,dx,dy,color) {
    const [x,y]=proj(pos);
    const tx=Math.max(12,Math.min(w-12,x+dx)),ty=Math.max(52,Math.min(h-43,y+dy));
    const align=tx>w-87?"right":tx<87?"left":dx<0?"right":"left";
    line([[x,y],[tx,ty]],color,1);
    text(s,tx+(align==="left"?4:-4),ty+5,color,align);
  }
  tag(H,"Hunter",-38,43,orange);
  if(!westOnly) tag(P,caught?"Captured":"Prey",37,-41,aqua);
  if(showCopy)tag(copy(t),"Ghost",40,westOnly?-42:42,ghost);
  text("WEST",13,23,pale,"left",true);
  text("EAST",w-13,23,pale,"right",true);
  text(westOnly?"West’s view":top?"Flight plane":"3D · drag to orbit",w/2,23,pale,"center",true);
  text((t<160?"West":"East")+" controls the hunter",12,h-12,orange);
  if(!westOnly && t>=100 && t<150 && w>=355){
    const gap=Math.hypot(...add(copy(t),P,-1));
    text("Ghost error "+gap.toFixed(2),w-12,h-12,ghost,"right");
  } else if(t>=125 && w>=355) text("Strike radius 6",w-12,h-12,orange,"right");
}
