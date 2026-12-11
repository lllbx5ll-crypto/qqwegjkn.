import test from 'node:test';
import assert from 'node:assert/strict';
import tls from 'node:tls';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {WebSocket,createWebSocketStream} from 'ws';
const host='nexbots.pages.dev',port=18741,base='http://127.0.0.1:'+port;
test('relay delivers original verified TLS over WebSocket and refuses unapproved requests', {timeout:40000},async()=>{
 const child=spawn(process.execPath,['server.mjs'],{env:{...process.env,PORT:String(port)},stdio:'ignore'});
 let ws,secure;
 try{
  let health;
  for(let i=0;i<40;i++){try{health=await (await fetch(base+'/health')).json();break}catch{await new Promise(r=>setTimeout(r,150))}}
  assert.equal(health?.upstream,host);
  assert.equal((await fetch(base+'/api/private')).status,404);
  assert.equal((await fetch(base+'/apk',{method:'POST'})).status,405);
  ws=new WebSocket('ws://127.0.0.1:'+port+'/v1/nexbots');
  const stream=createWebSocketStream(ws);
  secure=tls.connect({socket:stream,servername:host,rejectUnauthorized:true});
  secure.setTimeout(16000,()=>secure.destroy(Error('TLS timeout')));
  await once(secure,'secureConnect');
  assert.equal(secure.authorized,true);
  secure.write('GET /download HTTP/1.1\r\nHost: '+host+'\r\nConnection: close\r\n\r\n');
  let response='';
  for await(const chunk of secure){response+=chunk.toString('utf8');if(response.length>65536)break;}
  assert.match(response,/^HTTP\/1\.[01] 200/);
  assert.match(response,/NEXBOTS/);
 }finally{secure?.destroy();ws?.terminate();child.kill()}
});
