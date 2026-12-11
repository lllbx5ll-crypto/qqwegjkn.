// Strictly accept the first TLS handshake for the NEXBOTS hostname.
// A fixed upstream IP alone is insufficient for a shared CDN.
const target='nexbots.pages.dev';
export function inspectClientHello(raw){
 if(!Buffer.isBuffer(raw)||raw.length>65536)throw Error('TLS hello too large');
 let at=0,parts=[],length=0;
 while(at+5<=raw.length){
  if(raw[at]!==22||raw[at+1]!==3)throw Error('TLS handshake required');
  const n=raw.readUInt16BE(at+3);if(n<1||n>18432)throw Error('Invalid TLS record');
  if(at+5+n>raw.length)return false;
  const record=raw.subarray(at+5,at+5+n);parts.push(record);length+=n;at+=5+n;
  const hello=Buffer.concat(parts,length);
  if(hello.length<4)continue;
  if(hello[0]!==1)throw Error('ClientHello required');
  const size=hello.readUIntBE(1,3);if(size>60000)throw Error('TLS hello too large');
  if(hello.length<4+size)continue;
  const b=hello.subarray(4,4+size);let p=34;
  const take=n=>{if(!Number.isInteger(n)||n<0||p+n>b.length)throw Error('Malformed ClientHello');const v=b.subarray(p,p+n);p+=n;return v};
  const u8=()=>take(1)[0],u16=()=>take(2).readUInt16BE(0);
  take(u8());take(u16());take(u8());const extLen=u16();const end=p+extLen;
  if(end!==b.length)throw Error('Invalid extensions');
  let names=[];
  while(p<end){
   const type=u16(),n=u16(),ext=take(n);
   if(type!==0)continue;
   if(ext.length<2||ext.readUInt16BE(0)!==ext.length-2)throw Error('Invalid server name');
   let i=2;while(i<ext.length){if(i+3>ext.length||ext[i]!==0)throw Error('Invalid server name');const sz=ext.readUInt16BE(i+1);i+=3;if(!sz||i+sz>ext.length)throw Error('Invalid server name');names.push(ext.subarray(i,i+sz).toString('ascii'));i+=sz;}
  }
  if(names.length!==1||names[0]!==target)throw Error('Unapproved TLS destination');
  return true;
 }
 return false;
}
