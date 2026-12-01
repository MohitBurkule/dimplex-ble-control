package com.mohit.dimplex.hub

/**
 * The page served at "/": hub status cards for every hub, the merged heater list, and the event log.
 * Plain JS with no template literals, so the Kotlin raw string needs no escaping.
 */
internal val HUB_PAGE = """<!doctype html><html><head><meta name=viewport content="width=device-width,initial-scale=1">
<title>Heaters</title><style>
body{font-family:system-ui,sans-serif;margin:0;padding:12px;background:#f4f4f2;color:#222}
@media(prefers-color-scheme:dark){body{background:#151515;color:#eee}.c,.hub{background:#232323!important}}
.c{background:#fff;border-radius:12px;padding:14px;margin-bottom:12px}
h2{margin:0 0 4px;font-size:1.2em}.big{font-size:2.2em;font-weight:600}.m{opacity:.7;font-size:.9em}
button,select{font-size:1em;padding:8px 12px;margin:4px 4px 0 0;border-radius:8px;border:1px solid #888;background:none;color:inherit}
button.on{background:#2b6cb0;color:#fff;border-color:#2b6cb0}.err{color:#c53030}.ok{color:#2f855a}.warn{color:#b7791f}
.row{display:flex;flex-wrap:wrap;gap:10px}.hub{flex:1 1 260px;background:#fff;border:1px solid #8884;border-radius:10px;padding:10px;font-size:.92em}
table{width:100%;border-collapse:collapse;font-size:.85em;margin-top:6px}td{padding:3px 4px;border-bottom:1px solid #8883;vertical-align:top}
</style></head><body>
<div class=c><h2>Hubs</h2><div class=row id=hubs></div></div>
<div id=h></div><p class=m id=u></p>
<div class=c><h2>Logs</h2>
<select id=cat onchange="loadLogs()"><option value="">all categories</option><option>BLE</option><option>HTTP</option><option>COMMAND</option><option>HUB</option><option>TELEMETRY</option><option>PEER</option></select>
<table id=logs></table></div>
<script>
const TK=new URLSearchParams(location.search).get('token');
const A=u=>TK?u+(u.indexOf('?')>=0?'&':'?')+'token='+encodeURIComponent(TK):u;
function esc(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;').replace(/'/g,'&#39;')}
function since(ts){if(!ts)return '-';const d=Math.round(Date.now()/1000-ts);return d<90?d+' s ago':d<5400?Math.round(d/60)+' min ago':Math.round(d/3600)+' h ago'}
function post(l,p,b){return fetch(A('/api/heater/'+encodeURIComponent(l)+'/'+p),{method:'POST',body:JSON.stringify(b||{})}).then(load)}
function hubCard(e){
 if(!e.info)return '<div class=hub><b>'+esc(e.url)+'</b><div class=err>unreachable: '+esc(e.error||'no data')+'</div></div>';
 const i=e.info,b=i.battery,w=i.wifi,n=i.network;
 const bat=b.percent==null?'?':b.percent+'%'+(b.charging?' charging':'')+' ('+esc(b.plugged)+')';
 const ts=n.tailscaleUp?'<span class=ok>up</span>':'<span class=err>down</span>';
 const rows=i.heaters.map(x=>'<tr><td>'+esc(x.label)+'</td><td>'+(x.ownedByThisHub?'owner':'')+(x.rssiDbm!=null?' '+x.rssiDbm+' dBm':'')+'</td><td>'+(x.failCount>0?'<span class=warn>'+x.failCount+' failed</span>':'<span class=ok>ok</span>')+' / '+x.okCount+'</td><td class=m>'+since(x.lastOkTs)+'</td></tr>').join('');
 return '<div class=hub><b>'+esc(i.hubName)+'</b>'+(e.url?'':' <span class=m>(this hub)</span>')+'<div class=m>'+esc(i.appVersion)+' · up '+Math.round(i.uptimeSec/3600)+' h</div>'
  +'<div>battery '+bat+(b.tempC!=null?' · '+b.tempC.toFixed(1)+' °C':'')+' · '+esc(b.health)+'</div>'
  +'<div>wifi '+esc(w.ssid)+(w.rssiDbm!=null?' '+w.rssiDbm+' dBm':'')+(w.linkMbps!=null?' · '+w.linkMbps+' Mbps':'')+'</div>'
  +'<div>tailscale '+ts+(n.tailscaleIp?' '+esc(n.tailscaleIp):'')+' · bluetooth '+(i.bluetooth.enabled?'on':'off')+'</div>'
  +'<div>RAM free '+i.memory.freeMb+' / '+i.memory.totalMb+' MB</div>'
  +'<table><tr><td class=m>heater</td><td class=m>ownership / RSSI</td><td class=m>ok / fail</td><td class=m>last ok</td></tr>'+rows+'</table></div>';
}
async function loadHubs(){try{const hs=await (await fetch(A('/api/hubs'))).json();document.getElementById('hubs').innerHTML=hs.map(hubCard).join('')}catch(x){}}
async function loadStatus(){const s=await (await fetch(A('/api/status'))).json();
 document.getElementById('h').innerHTML=s.heaters.map(x=>{const r=x.reading||{};const mode=r.mode||'?';
  const via=x.stale?' <span class=warn>stale: owner '+esc(x.ownerHubName)+' unreachable</span>':(x.ownerHubName?' · owner '+esc(x.ownerHubName):'');
  const modes=[['manual','Manual'],['eco','Eco'],['frost','Frost'],['off','Off']];
  return '<div class=c><h2>'+esc(x.label)+'</h2><div class=big>'+(r.room!=null?r.room.toFixed(1)+'°C':'–')+'</div>'
   +'<div class=m>avg 24h '+(x.avg24!=null?x.avg24.toFixed(1)+'°C':'–')+' · '+(mode=='off'?'Off':'target '+(r.target==null?'?':r.target)+'°C · '+esc(mode))+(r.heating?' · <b>heating</b> ~'+(r.watts||0)+' W':'')+'</div>'
   +'<div class=m>'+(x.age!=null?'updated '+Math.round(x.age/60)+' min ago':'')+' '+(x.error?'<span class=err>'+esc(x.error)+'</span>':'')+via+'</div>'
   +'<button data-act=temp data-l="'+esc(x.label)+'" data-v="'+((r.target||18)-1)+'">−</button>'
   +'<button data-act=temp data-l="'+esc(x.label)+'" data-v="'+((r.target||18)+1)+'">+</button>'
   +modes.map(m=>'<button class="'+(mode==m[0]?'on':'')+'" data-act=mode data-l="'+esc(x.label)+'" data-v="'+m[0]+'">'+m[1]+'</button>').join('')
   +'<button data-act=refresh data-l="'+esc(x.label)+'">↻</button></div>';
 }).join('');
 document.getElementById('u').textContent='hub '+s.hub+' · polled every '+s.interval+'s'}
async function loadLogs(){const c=document.getElementById('cat').value;
 try{const ev=await (await fetch(A('/api/logs?limit=100'+(c?'&category='+c:'')))).json();
 document.getElementById('logs').innerHTML=ev.map(e=>'<tr><td class=m>'+new Date(e.ts*1000).toLocaleString()+'</td><td class='+(e.level=='ERROR'?'err':e.level=='WARN'?'warn':'m')+'>'+esc(e.category)+'</td><td>'+(e.heater?esc(e.heater)+': ':'')+esc(e.message)+'</td></tr>').join('')}catch(x){}}
function load(){loadStatus().catch(()=>{});loadHubs();loadLogs()}
document.addEventListener('click',e=>{const b=e.target.closest?e.target.closest('button[data-act]'):null;if(!b)return;
 const l=b.dataset.l,a=b.dataset.act;
 if(a=='mode')post(l,'mode',{mode:b.dataset.v});else if(a=='temp')post(l,'temp',{temp:+b.dataset.v});else post(l,'refresh')});
load();setInterval(load,15000)
</script></body></html>"""
