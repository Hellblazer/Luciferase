// SPDX-License-Identifier: AGPL-3.0-only
// Two views of Fish 42. Only the opening run has these events and camera marks.
const PursuitCut=(()=>{
  const matches=r=>r.seed===5&&r.S===450&&r.R===220;
  // Film seconds, model milliseconds. Interpolate with common tangents on
  // either side of each mark to change speed without jumping or rewinding.
  const times=[[0,0],[2.5,544],[4.5,860],[6.5,994],[9.5,1345],[11,1498],
    [12.5,1565],[13.3,1590],[14.5,1750],[16,2120],[18.5,2434],[21,3067],
    [23.5,3287],[24.3,3310],[26,3507]];
  const duration=times.at(-1)[0];
  const rates=times.slice(1).map(([x,y],i)=>(y-times[i][1])/(x-times[i][0]));
  function slope(i){
    if(i===0)return rates[0];
    if(i===rates.length)return 0;
    return 2/(1/rates[i-1]+1/rates[i]);
  }
  function modelTime(seconds){
    if(seconds>=duration)return times.at(-1)[1];
    const i=times.findIndex(([x])=>x>seconds)-1;
    const [x,y]=times[i],[next,z]=times[i+1],d=next-x,u=(seconds-x)/d;
    return y+(z-y)*u*u*(3-2*u)+d*u*(1-u)*((1-u)*slope(i)-u*slope(i+1));
  }
  function filmTime(t){
    let lo=0,hi=duration;
    for(let n=0;n<20;n++){
      const mid=(lo+hi)/2;
      if(modelTime(mid)<t)lo=mid;else hi=mid;
    }
    return (lo+hi)/2;
  }
  function scene(t,replay=false){
    const ease=(a,b)=>{
      const x=Math.min(1,Math.max(0,(t-a)/(b-a)));
      return x*x*(3-2*x);
    };
    const approach=ease(0,935),pull=ease(1200,1500),rise=ease(1580,2470),bank=ease(2600,3260);
    const correction=t>=994;
    const eyes=replay&&t>=860&&t<994;
    let caption='',detail='';
    if(!replay){
      if(t>=544&&t<994)caption='Fish 42 veers away';
      if(t>=1080&&t<1345)caption='The predator corrects its course';
      if(t>=1565&&t<1750)caption='Fish 42 slips past the first strike';
      if(t>=3287)caption='The second strike catches Fish 42';
    }else if(t<544){
      caption='The same hunt, replayed';
      detail='Two regions share the water';
    }else if(t<860){
      caption='West runs the predator';
      detail='East sends West the prey’s course';
    }else if(eyes)caption='West still has the old course';
    else if(t<1345){
      caption='West receives the turn 450 ms late';
      detail='The predator steers toward Fish 42';
    }else if(t<1498){
      caption='The predator strikes in West';
      detail='Reach starts at the launch point';
    }else if(t<1565){
      caption='The predator crosses into East';
      detail='East now controls it';
    }else if(t>=1785&&t<2434){
      caption='Both fish now swim in East';
      detail='East tracks them directly';
    }else if(t>=2434&&t<3067)caption='The predator aims ahead';
    return {
      replay,eyes,caption,detail,
      labels:1-ease(475,640),
      dashed:ease(960,1040)*(1-ease(1270,1345)),
      cell:replay?ease(1160,1300)*(1-ease(1510,1565)):0,
      school:eyes?.22:correction?.22+.13*rise:1-.43*approach,
      yaw:correction?-.57-.55*pull+.89*rise+1.11*bank:-.52-.37*approach,
      pitch:correction?.93-.40*pull+.31*rise-.24*bank:.17+.19*approach,
      distance:correction?12.8-1.3*pull+1.45*rise:19-5.6*approach,
      fraction:correction?.4+.03*rise-.21*bank:.4+.03*approach,
      locked:correction?1-pull:0,
      arc:replay?(t<2000?(t>=1565?1-ease(1750,1785):0):ease(3067,3110)):0
    };
  }
  return {matches,duration,modelTime,filmTime,scene};
})();
