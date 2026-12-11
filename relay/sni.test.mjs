import test from 'node:test';
import assert from 'node:assert/strict';
import {inspectClientHello} from './sni.mjs';
function hello(host){
 const name=Buffer.from(host), list=Buffer.alloc(5);list.writeUInt16BE(name.length+3);list.writeUInt16BE(name.length,3);
 const extBody=Buffer.concat([list,name]),ext=Buffer.alloc(4);ext.writeUInt16BE(extBody.length,2);
 const base=Buffer.concat([Buffer.from([3,3]),Buffer.alloc(32),Buffer.from([0,0,2,0x13,1,1,0])]);
 const len=Buffer.alloc(2);len.writeUInt16BE(extBody.length+4);
 const body=Buffer.concat([base,len,ext,extBody]),handshake=Buffer.alloc(4);handshake[0]=1;handshake.writeUIntBE(body.length,1,3);
 const payload=Buffer.concat([handshake,body]),rec=Buffer.from([22,3,1,0,0]);rec.writeUInt16BE(payload.length,3);
 return Buffer.concat([rec,payload]);
}
test('only canonical NEXBOTS SNI, including fragmented input',()=>{
 const raw=hello('nexbots.pages.dev');assert.equal(inspectClientHello(raw),true);
 for(let i=0;i<raw.length;i++)assert.equal(inspectClientHello(raw.subarray(0,i)),false);
 assert.throws(()=>inspectClientHello(hello('example.com')));
 assert.throws(()=>inspectClientHello(hello('nexbots.pages.dev.example.com')));
 assert.throws(()=>inspectClientHello(Buffer.alloc(65537)));
 assert.throws(()=>inspectClientHello(Buffer.from('GET / HTTP/1.1\r\n\r\n')));
});
