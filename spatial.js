// Orthographic projections for the sensor and subdivision figures.
(() => {
  const fmt = n => +n.toFixed(2);
  const points = vertices => vertices.map(v => v.map(fmt).join(',')).join(' ');
  const add = (a,b) => a.map((x,i) => x+b[i]);
  const diff = (a,b) => a.map((x,i) => x-b[i]);
  const mul = (a,k) => a.map(x => x*k);
  const dot = (a,b) => a.reduce((sum,x,i) => sum+x*b[i],0);
  const mean = vs => mul(vs.reduce(add),1/vs.length);
  function curve(fn, attrs) {
    const ring = Array.from({length:64},(_,i) => fn(i*Math.PI/32));
    return '<polygon points="'+points(ring)+'" '+attrs+'/>';
  }

  function sensor(radius, limit) {
    const birds = [['A',4,2],['B',5,3],['C',8,6],['D',9,5]]
      .map(([id,x,y]) => ({id,x:x-5,y:y-2,d:Math.hypot(x-5,y-2)}));
    const inside = birds.filter(b => b.d<=radius).sort((a,b) => a.d-b.d || a.id.localeCompare(b.id));
    const hits = inside.slice(0,limit);
    const scale = 34, r = scale*radius, tilt = .58, height = Math.sqrt(1-tilt*tilt);
    const project = (x,y) => [(x-y)*scale/Math.SQRT2,-(x+y)*scale*tilt/Math.SQRT2];
    let svg = '<g transform="translate(246 222)">';
    const floor = [[-5,-5],[5,-5],[5,5],[-5,5]];
    svg += '<polygon points="'+points(floor.map(([x,y])=>project(x,y)))+'" fill="#e5efea" stroke="#8caea7"/>';
    for (let i=-4;i<=4;i++) {
      const lines = [[[-5,i],[5,i]],[[i,-5],[i,5]]];
      for (const line of lines) svg += '<polyline points="'+points(line.map(([x,y])=>project(x,y)))+'" stroke="#94b4af" opacity=".6"/>';
    }
    if (radius>0) {
      svg += '<circle r="'+r+'" fill="#6eb9b0" fill-opacity=".12" stroke="#4e918e"/>';
      for (const angle of [Math.PI/4,-Math.PI/4]) {
        svg += curve(t => [r*Math.cos(t)*Math.cos(angle), r*(tilt*Math.cos(t)*Math.sin(angle)+height*Math.sin(t))],
          'fill="none" stroke="#538e89" stroke-dasharray="4 5" opacity=".6"');
      }
      svg += '<ellipse rx="'+r+'" ry="'+fmt(r*tilt)+'" fill="#5ea9a2" fill-opacity=".19" stroke="#006c70" stroke-width="1.6"/>';
    }
    for (const bird of birds) {
      const {id,x,y,d}=bird, [u,v] = project(x,y), chosen=hits.includes(bird);
      const color = chosen ? '#ac431e' : d<=radius ? '#006c70' : '#52636a';
      const offset = id==='A'||id==='B' ? -38 : id==='C' ? -32 : 32;
      svg += '<path d="M0 0L'+fmt(u)+' '+fmt(v)+'" stroke="'+color+'" '+(chosen?'stroke-width="2.2"':'stroke-dasharray="4 4"')+'/>';
      svg += '<g transform="translate('+fmt(u)+' '+fmt(v)+')"><path d="M0 -9Q3 -9 4 -4Q13 -10 22 -7Q12 -5 6 2L3 3 5 9 0 7 -5 9 -3 3 -6 2Q-12 -5 -22 -7Q-13 -10 -4 -4Q-3 -9 0 -9Z" fill="'+(chosen?color:'#faf9f5')+'" stroke="'+(chosen?'#faf9f5':color)+'" stroke-width="1.6"/><text x="'+offset+'" y="6" fill="'+color+'">'+id+'</text></g>';
    }
    svg += '<path d="M0 -9L9 0L0 9L-9 0Z" fill="#182e34" stroke="#faf9f5" stroke-width="2"/><text x="43" y="22" fill="#182e34">Sensor</text></g>';
    return {svg,hits:hits.map(b=>b.id),inside:inside.length};
  }

  // Unit children, in the order of the type-6 parent in TetreeConnectivity.
  const pyramid = [[0,0,0],[1,0,0],[1,1,0],[0,1,0],[1,1,1]];
  const faces = [[0,1,2,3],[0,1,4],[1,2,4],[2,3,4],[3,0,4]];
  const tetFaces = [[0,1,2],[0,1,3],[0,2,3],[1,2,3]];
  function children(kind) {
    if (kind==='pyramid') {
      return [[6,0],[3,1],[6,1],[0,2],[6,2],[0,3],[3,3],[6,3],[7,3],[6,7]].map(([type,cid])=>{
        const anchor = [cid&1,(cid>>1)&1,cid>>2];
        const vertices = type===6 ? pyramid : type===7 ? pyramid.map(p=>diff([1,1,1],p)) :
          [[0,0,0],[1,0,0],[1,0,1],[1,1,1]].map(([x,y,z])=>type===0?[x,y,z]:[y,x,z]);
        return {type,cid,vs:vertices.map(v=>add(anchor,v)),fs:type<6?tetFaces:faces,warm:type<6};
      });
    }
    const triangles = [[[0,0],[1,0],[1,1]],[[1,0],[2,0],[2,1]],[[1,1],[2,1],[2,2]],[[1,0],[1,1],[2,1]]];
    return [0,1].flatMap(z=>triangles.map(tri=>({
      vs:[z,z+1].flatMap(h=>tri.map(([x,y])=>[x,y,h])),
      fs:[[0,1,2],[3,4,5],[0,1,4,3],[1,2,5,4],[0,2,5,3]],warm:false
    })));
  }
  function solid(kind, angle, gap, onlyTets) {
    const a=angle*Math.PI/180, c=Math.cos(a), s=Math.sin(a), h=.42, v=Math.sqrt(1-h*h);
    const camera=[-s*v,-c*v,h];
    const project=([x,y,z])=>[c*x-s*y,-h*(s*x+c*y)-v*z];
    const pieces=children(kind);
    const center=mean(pieces.map(p=>mean(p.vs)));
    const spread=(p,k)=>p.vs.map(vertex=>project(add(vertex,mul(diff(mean(p.vs),center),k))));
    const extent=pieces.flatMap(p=>spread(p,.95));
    const bounds=[0,1].map(i=>[Math.min(...extent.map(p=>p[i])),Math.max(...extent.map(p=>p[i]))]);
    const zoom=Math.min(...bounds.map(([lo,hi],i)=>(i?306:368)/(hi-lo)));
    const offset=diff([199,168],mul(mean(pieces.flatMap(p=>spread(p,gap))),zoom));
    const projected=pieces.flatMap(p=>spread(p,gap)).map(p=>add(offset,mul(p,zoom)));
    const mid=[0,1].map(i=>(Math.min(...projected.map(p=>p[i]))+Math.max(...projected.map(p=>p[i])))/2);
    const shift=add(offset,diff([199,168],mid));
    pieces.sort((a,b)=>dot(camera,diff(mean(a.vs),mean(b.vs))));
    let svg='';
    for (const p of pieces) {
      if (onlyTets && !p.warm) continue;
      if (kind==='pyramid') svg+=`<g data-type="${p.type}" data-cid="${p.cid}">`;
      const vs=spread(p,gap).map(point=>add(shift,mul(point,zoom)));
      for(const face of p.fs) {
        const [a,b,c]=face.map(i=>p.vs[i]), [x,y,z]=diff(b,a), [u,w,t]=diff(c,a);
        let n=[y*t-z*w,z*u-x*t,x*w-y*u];
        n=mul(n,Math.sign(dot(n,diff(a,mean(p.vs))))/Math.hypot(...n));
        if(dot(n,camera)<=0) continue;
        const shade=dot(n,[.52,-.42,.76]);
        const palette=p.warm?['#b95328','#df8050','#f5b385','#f9d4af']:['#378586','#6db0ab','#9bcac1','#c8e6dc'];
        const color=palette[shade<-.15?0:shade<.15?1:shade<.62?2:3];
        svg+='<polygon points="'+points(face.map(i=>vs[i]))+'" fill="'+color+'" stroke="'+(p.warm?'#8d3c18':'#23565a')+'" stroke-linejoin="round" stroke-width="1.35"/>';
      }
      if (kind==='pyramid') svg+='</g>';
    }
    return svg;
  }

  const query=document.querySelector('.spatial-query');
  if(query) {
    const [radius,count]=query.querySelectorAll('input');
    const update=()=>{
      const r=radius.valueAsNumber,k=count.valueAsNumber;
      const {svg,hits,inside}=sensor(r,k);
      query.querySelector('svg').innerHTML=svg;
      query.querySelector('code').textContent='kNearestNeighbors(sensor, '+k+', '+r+'f)';
      query.querySelector('.matches').textContent=inside+' in range · '+(hits.length?'Returned '+hits.join(', '):'None returned');
      for(const input of [radius,count]) input.nextElementSibling.textContent=input.value;
    };
    query.addEventListener('input',update);
    update();
    query.querySelector('.spatial-tools').hidden=false;
  }
  const pair=document.querySelector('#spatial-cells');
  if(pair) {
    const [angle,gap,only]=pair.querySelectorAll('input');
    const update=()=>{
      for (const svg of pair.querySelectorAll('svg')) {
        const isolate=only.checked && svg.dataset.kind==='pyramid';
        svg.innerHTML=solid(svg.dataset.kind,angle.valueAsNumber,gap.valueAsNumber/100,isolate);
        if(svg.dataset.kind==='pyramid') svg.setAttribute('aria-label',isolate?'The four tetrahedra in their original orientation':'Six pyramids and four orange tetrahedra');
      }
    };
    pair.addEventListener('input',update);
    update();
    pair.querySelector('.spatial-tools').hidden=false;
  }
})();
