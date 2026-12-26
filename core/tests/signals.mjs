// Use the original test cases twice. Capture every input (including synthesized
// and attenuated ones), then drive all assertions and both JS scenes from Rust.
import {readFileSync} from "node:fs";
import {gunzipSync} from "node:zlib";
import assert from "node:assert/strict";
import {Signals as Reference,N} from "./scene-reference/signals.js";
import {Auto,NEEDS_KICK} from "./scene-reference/auto.js";
import {SCENES} from "./scene-reference/scenes.js";
const fixtures=JSON.parse(gunzipSync(readFileSync(new URL("mono.json.gz",import.meta.url))));
const rows=name=>fixtures[name].map(r=>r.slice());
const input=process.argv[2]==="inputs";
const output=[], data=input?null:readFileSync(0);
let offset=0,frames=0,max32=0,max64=0;
function number(){let v=data.readDoubleLE(offset);offset+=8;return v;}
class Signals {
    constructor(){this.reference=new Reference();this.first=true;}
    push(row){
        this.reference.push(row);
        if(input){
            output.push(+this.first,...row);
            this.first=false;
            Object.assign(this,this.reference);
            return;
        }
        frames++;
        const read=(expected,single=false)=>{
            const x=number(),diff=Math.abs(x-expected);
            if(single)max32=Math.max(max32,diff);else max64=Math.max(max64,diff);
            assert(diff<=(single?1e-7:1e-10),`frame ${frames}: ${x} vs ${expected}`);
            return x;
        };
        for(const k of ["level","hit"])this[k]=this.reference[k].map(v=>read(v,true));
        for(const k of ["t","kick","loud","slow","energy","bright","low","quiet","beat","silentFor"])
            this[k]=read(this.reference[k]);
        this.width=this.balance=0;
        this.section=number();
        assert.equal(this.section,this.reference.section);
        this.kicks=new Array(number());
        assert.equal(this.kicks.length,this.reference.kicks.length);
        assert.equal(number(),this.reference.onsets.length);
        this.onsets=this.reference.onsets.map(o=>{
            const band=number();assert.equal(band,o.band);
            return {band,strength:read(o.strength)};
        });
    }
}
const script=readFileSync(new URL("./scene-reference/test_signals.mjs",import.meta.url),"utf8");
// Only replace the imports and fixture loader, keep the original assertions.
const body=script.slice(script.indexOf("const run ="));
assert(body.includes("new SCENES.ridge()"));
new Function("Auto","NEEDS_KICK","Signals","SCENES","N","assert","rows","cols","console",body)(
    Auto,NEEDS_KICK,Signals,SCENES,N,assert,rows,15,input?{log(){}}:console);
if(input)process.stdout.write(Buffer.from(new Float64Array(output).buffer));
else{
    assert.equal(offset,data.length);
    console.log({frames,max32,max64});
}
