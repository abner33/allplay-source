import {readFileSync} from "node:fs";
import {gunzipSync} from "node:zlib";
import {Signals} from "./scene-reference/signals.js";
import {SCENES} from "./scene-reference/scenes.js";
const fixtures=JSON.parse(gunzipSync(readFileSync(new URL("mono.json.gz",import.meta.url))));
const pad=[-30,-26,-28,-34,-42,-50,-60];
fixtures.steady=Array.from({length:600},(_,i)=>[i/50,...pad,...pad.map(x=>x+4)]);
for(const [name,on] of [["silent",i=>i<50],["gaps",i=>i%90<80]]){
  fixtures[name]=Array.from({length:1000},(_,i)=>on(i)?[i/50,...pad,...pad.map(x=>x+4)]:[i/50,...Array(14).fill(-100)]);
}
const gl=new Proxy({},{get:()=>()=>{}});
const g={gl,w:720,h:1440,half:[1,2],texture(){return null;},
 quad(name,u,count,blend,verts=4,data=[]){
    const values=Object.values(u).filter(v=>typeof v==="number"||Array.isArray(v)||ArrayBuffer.isView(v)).flatMap(v=>typeof v==="number"?[v]:[...v]);
    console.log([name,count,blend,verts,...values,...data].join(" "));
 }};
for(const calm of [false,true])for(const name of ["music","silence_music_30s","steady","silent","gaps"]){
 const scenes=Object.values(SCENES).map(C=>new C()),s=new Signals();
 scenes[5].tex={}; g.noise={};g.texture=()=>({});
 const rows=fixtures[name].slice(0,3000);
 console.log("begin",+calm);
 for(const [i,row] of rows.entries()){
   const progress=i/rows.length;
   console.log("row",progress,...row);
   s.push(row);
   for(const scene of scenes)scene.update(s,.02,{progress,half:g.half,calm});
   if(i%25===0||i===rows.length-1){
     for(const scene of scenes)scene.draw(g);
     console.log("history",...scenes[3].hist);
   }
 }
}
