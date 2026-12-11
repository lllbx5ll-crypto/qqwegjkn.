import http from 'node:http';
import net from 'node:net';
import {Readable} from 'node:stream';
import {pipeline} from 'node:stream/promises';
import {WebSocketServer,WebSocket} from 'ws';
import {inspectClientHello} from './sni.mjs';
const upstream='nexbots.pages.dev',base='https://'+upstream;
const port=Number(process.env.PORT||10000),maxConnections=64,maxBytes=128*1024*1024;
let active=0;
const esc=x=>String(x??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const headers={'cache-control':'no-store','x-content-type-options':'nosniff','referrer-policy':'no-referrer','content-security-policy':"default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'"};
const server=http.createServer(async(req,res)=>{
 const path=req.url?.split('?')[0];
 if(!['GET','HEAD'].includes(req.method)){res.writeHead(405,headers);return res.end()}
 if(path==='/health'){res.writeHead(200,{...headers,'content-type':'application/json'});return res.end(JSON.stringify({service:'NEXBOTS',upstream}))}
 if(path==='/'||path==='/download'){
  let release;try{const r=await fetch(base+'/api/app-release/latest',{redirect:'error',signal:AbortSignal.timeout(10000)});if(r.ok)release=await r.json()}catch{}
  res.writeHead(200,{...headers,'content-type':'text/html; charset=utf-8'});
  const ready=release?.available===true&&Number(release.versionCode)>=19;
  const title=ready?'الإصدار '+esc(release.versionName):'الإصدار الرسمي غير متاح مؤقتًا';
  return res.end(req.method==='HEAD'?undefined:'<!doctype html><html lang="ar" dir="rtl"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>NEXBOTS | التحميل الرسمي</title><style>body{font:17px system-ui;background:#10110f;color:#f4e6c8;display:grid;place-items:center;min-height:90vh;margin:0}main{max-width:420px;text-align:center;padding:35px}h1{color:#e5ba68;font-size:42px}a{display:block;background:#d4aa58;color:#111;padding:18px;border-radius:12px;text-decoration:none;font-weight:bold}p{line-height:1.8}</style><main><h1>NEXBOTS</h1><p>عالمك للتواصل والترفيه</p><p>'+title+'</p>'+(ready?'<a href="/apk">تحميل التطبيق للأندرويد</a>':'<p>يرجى المحاولة مرة أخرى.</p>')+'<p>صفحة التحميل الاحتياطية الرسمية.</p></main></html>');
 }
 if(path==='/apk'){
  try{
   const meta=await fetch(base+'/api/app-release/latest',{redirect:'error',signal:AbortSignal.timeout(10000)});
   if(!meta.ok){res.writeHead(503,headers);return res.end('Download unavailable')}
   const latest=await meta.json();if(latest.available!==true||Number(latest.versionCode)<19){res.writeHead(503,headers);return res.end('New release is not published yet')}
   const h={};if(/^bytes=\d*-\d*$/.test(req.headers.range||''))h.Range=req.headers.range;
   const r=await fetch(base+'/api/app-release/apk',{method:req.method,headers:h,redirect:'error',signal:AbortSignal.timeout(120000)});
   const out={...headers,'content-type':'application/vnd.android.package-archive','content-disposition':'attachment; filename="NEXBOTS.apk"'};
   for(const name of ['content-length','content-range','accept-ranges'])if(r.headers.has(name))out[name]=r.headers.get(name);
   if(!r.ok){res.writeHead(r.status,headers);return res.end('Download unavailable')}
   res.writeHead(r.status,out);if(!r.body||req.method==='HEAD')return res.end();
   const stream=Readable.fromWeb(r.body);res.on('close',()=>stream.destroy());await pipeline(stream,res);
  }catch{if(!res.headersSent)res.writeHead(503,headers);res.end()}return;
 }
 res.writeHead(404,headers);res.end();
});
const wss=new WebSocketServer({noServer:true,maxPayload:65536,perMessageDeflate:false});
server.on('upgrade',(req,socket,head)=>{
 if(req.url!=='/v1/nexbots'||active>=maxConnections||req.headers.origin){socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');return}
 wss.handleUpgrade(req,socket,head,ws=>wss.emit('connection',ws,req));
});
wss.on('connection',ws=>{
 active++;let remote,buffer=Buffer.alloc(0),total=0,done=false;
 let timer=setTimeout(()=>finish(),12000);
 const absolute=setTimeout(()=>finish(),30*60*1000);
 function finish(){if(done)return;done=true;active--;clearTimeout(timer);clearTimeout(absolute);remote?.destroy();ws.terminate()}
 const touch=()=>{clearTimeout(timer);timer=setTimeout(finish,90000)};
 ws.on('error',finish);ws.on('close',finish);
 ws.on('message',(chunk,binary)=>{
  if(done||!binary)return finish();
  total+=chunk.length;if(total>maxBytes)return finish();
  try{
   if(!remote){
    if(buffer.length+chunk.length>65536)return finish();
    buffer=Buffer.concat([buffer,chunk]);
    if(!inspectClientHello(buffer))return;
    remote=net.createConnection({host:upstream,port:443});remote.setNoDelay(true);
    remote.on('error',finish);remote.on('close',finish);remote.on('timeout',finish);
    remote.setTimeout(90000);
    remote.on('data',data=>{
     total+=data.length;if(total>maxBytes||ws.readyState!==WebSocket.OPEN||ws.bufferedAmount>1024*1024)return finish();
     touch();ws.send(data,{binary:true},err=>{if(err)finish()});
    });
    remote.write(buffer);buffer=Buffer.alloc(0);
   }else{
    if(remote.writableLength>1024*1024)return finish();remote.write(chunk);
   }
   touch();
  }catch{finish()}
 });
});
server.listen(port,'0.0.0.0');
