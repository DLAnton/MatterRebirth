// Проверка шейдера линзы излучателя вне игры (headless Chromium, WebGL 1): тот же текст emitter_lens.fsh рисуется в
// «атлас» (ячейка «освещаемое» и ячейка «светится само»), затем плита с линзой показывается в перспективе, как это делает
// отрисовщик машины: одна грань, обрезанная по прозрачности (ступени выемки), сверху сложением — свечение. Заодно снимается вид сверху —
// неподвижная картинка линзы для текстур плиты (gen_emitter.py).
//   node lens_preview.js persp <out.png> [cell=128] [camX,camY,camZ] [state rrggbb|grow] [t]
//   node lens_preview.js top   <out.png> <state rrggbb|grow|off> [t]
//   node lens_preview.js atlas <out.png> <state rrggbb|grow|off> [t] [cell=256]   — сама текстура: слева «освещаемое», справа «светится само», вид строго сверху
//   FIELD=0 — без кольца поля удержания в линзе (пустая машина)
const fs = require('fs'), path = require('path');
const {chromium} = require('playwright');
const ROOT = path.resolve(__dirname, '../../..');
const HW = [15, 15, 15, 15, 15, 14, 13, 13, 13, 12, 11, 10, 9, 6, 5, 0]; // как EmitterLens.HW
const hwText = '    return ' + HW.map((w, j) => j < 15 ? `j < ${j + 1}.0 ? ${w}.0 : ` : `${w}.0;`).join('');
const frag = 'precision highp float;\n' + fs.readFileSync(process.env.LENS || ROOT + '/src/main/resources/assets/matterrebirth/shaders/emitter_lens.fsh', 'utf8')
    .replace('#version 120\n', '').replace('//HW', hwText);
const mode = process.argv[2], out = process.argv[3];
const texFile = process.env.PLATE || ROOT + '/src/main/resources/assets/matterrebirth/textures/blocks/replicator_floor_grow.png';
const plate = 'data:image/png;base64,' + fs.readFileSync(texFile).toString('base64');
const args = mode === 'persp' ? {cell: +(process.argv[4] || 128), cam: (process.argv[5] || '0,10,14').split(',').map(Number), state: process.argv[6] || 'grow', t: +(process.argv[7] || 3), cut: +(process.env.CUT || .5)}
    : mode === 'atlas' ? {cell: +(process.argv[6] || 256), cam: [0, 4000, 0], state: process.argv[4] || 'grow', t: +(process.argv[5] || 3)}
    : {cell: 30, cam: [0, 4000, 0], state: process.argv[4] || 'grow', t: +(process.argv[5] || 3)};
const page = `<canvas id=c width=${mode === 'persp' ? 860 : mode === 'atlas' ? 2 * args.cell : 30} height=${mode === 'persp' ? 830 : mode === 'atlas' ? args.cell : 30}></canvas><script>
const A=${JSON.stringify(args)},HW=${JSON.stringify(HW)},MODE='${mode}';
const cv=document.getElementById('c'),gl=cv.getContext('webgl',{preserveDrawingBuffer:true,antialias:MODE==='persp'});
function prog(v,f){const p=gl.createProgram();for(const [t,s] of [[gl.VERTEX_SHADER,v],[gl.FRAGMENT_SHADER,f]]){const h=gl.createShader(t);gl.shaderSource(h,s);gl.compileShader(h);
 if(!gl.getShaderParameter(h,gl.COMPILE_STATUS))throw new Error(gl.getShaderInfoLog(h));gl.attachShader(p,h);}
 ['aPos','aPlane','aCam','aSt','aCore','aM'].forEach((n,i)=>gl.bindAttribLocation(p,i,n));gl.linkProgram(p);if(!gl.getProgramParameter(p,gl.LINK_STATUS))throw new Error(gl.getProgramInfoLog(p));return p;}
const VS='attribute vec2 aPos;attribute vec2 aPlane;attribute vec3 aCam;attribute vec3 aSt;attribute vec3 aCore;attribute vec4 aM;'
 +'varying vec2 vP;varying vec3 vCam;varying vec3 vSt;varying vec3 vCore;varying vec4 vM;void main(){vP=aPlane;vCam=aCam;vSt=aSt;vCore=aCore;vM=aM;gl_Position=vec4(aPos,0.,1.);}';
const lens=prog(VS,${JSON.stringify(frag)});
const E=4.0,S=A.cell,W=2*S,H=S;
const off=A.state==='off',grow=A.state==='grow'||off,st=grow?[0,0,0]:[1,3,5].map(i=>parseInt(A.state.substr(i-1,2),16)/255);
const ka=.35+.65*(.5-.5*Math.cos(A.t*20/64*Math.PI*2)),own=[0x5C/255,0xE0/255,0xE0/255],core=grow?own:own.map((c,i)=>c+(st[i]-c)*ka);
// атлас: слева «освещаемое», справа «светится само»
const tex=gl.createTexture();gl.bindTexture(gl.TEXTURE_2D,tex);gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,W,H,0,gl.RGBA,gl.UNSIGNED_BYTE,null);
for(const [k,v] of [[gl.TEXTURE_MIN_FILTER,gl.LINEAR],[gl.TEXTURE_MAG_FILTER,gl.LINEAR],[gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE],[gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE]])gl.texParameteri(gl.TEXTURE_2D,k,v);
const fbo=gl.createFramebuffer();gl.bindFramebuffer(gl.FRAMEBUFFER,fbo);gl.framebufferTexture2D(gl.FRAMEBUFFER,gl.COLOR_ATTACHMENT0,gl.TEXTURE_2D,tex,0);
const V=[];for(let m=0;m<2;m++){const x0=-1+m,x1=m;for(const [x,y,u,w] of [[x0,-1,-E,-E],[x1,-1,E,-E],[x1,1,E,E],[x0,-1,-E,-E],[x1,1,E,E],[x0,1,-E,E]])V.push(x,y,u,w,...A.cam,...st,...core,off?0:1,${process.env.FIELD === '0' ? 0 : 1},0,m);}
const vb=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,vb);gl.bufferData(gl.ARRAY_BUFFER,new Float32Array(V),gl.STATIC_DRAW);
let o=0;[2,2,3,3,3,4].forEach((n,i)=>{gl.enableVertexAttribArray(i);gl.vertexAttribPointer(i,n,gl.FLOAT,false,68,o);o+=n*4;});
gl.useProgram(lens);gl.uniform1f(gl.getUniformLocation(lens,'uT'),A.t);gl.viewport(0,0,W,H);gl.drawArrays(gl.TRIANGLES,0,12);
gl.bindFramebuffer(gl.FRAMEBUFFER,null);gl.viewport(0,0,cv.width,cv.height);[2,3,4,5].forEach(i=>gl.disableVertexAttribArray(i));
// показ
const show=prog('attribute vec2 aPos;attribute vec2 aPlane;uniform mat4 m;uniform float top;varying vec2 uv;void main(){uv=aPlane;gl_Position=top>.5?vec4(aPos,0.,1.):m*vec4(aPos.x,0.,aPos.y,1.);}',
 'precision highp float;uniform sampler2D s;uniform float k;uniform float cut;varying vec2 uv;void main(){vec4 c=texture2D(s,uv);if(c.a<cut)discard;gl_FragColor=vec4(c.rgb*k,1.);}');
gl.useProgram(show);const Q=3.875,CUT=+(A.cut||.5),uc=gl.getUniformLocation(show,'cut');gl.uniform1f(uc,.1);const um=gl.getUniformLocation(show,'m'),uk=gl.getUniformLocation(show,'k'),ut=gl.getUniformLocation(show,'top');
function quads(q){gl.bufferData(gl.ARRAY_BUFFER,new Float32Array(q),gl.STATIC_DRAW);gl.vertexAttribPointer(0,2,gl.FLOAT,false,16,0);gl.vertexAttribPointer(1,2,gl.FLOAT,false,16,8);gl.drawArrays(gl.TRIANGLES,0,q.length/4);}
function rect(q,x0,z0,x1,z1,f){const p=[[x0,z0],[x1,z0],[x1,z1],[x0,z0],[x1,z1],[x0,z1]];for(const [x,z] of p)q.push(x,z,...f(x,z));}
if(MODE==='atlas'){gl.uniform1f(ut,1);gl.uniform1f(uk,1);gl.uniform1f(uc,-1);gl.disable(gl.BLEND);const q=[];
 for(const [x,y,u,v] of [[-1,-1,0,0],[1,-1,1,0],[1,1,1,1],[-1,-1,0,0],[1,1,1,1],[-1,1,0,1]])q.push(x,y,u,v);
 gl.bufferData(gl.ARRAY_BUFFER,new Float32Array(q),gl.STATIC_DRAW);gl.vertexAttribPointer(0,2,gl.FLOAT,false,16,0);gl.vertexAttribPointer(1,2,gl.FLOAT,false,16,8);gl.drawArrays(gl.TRIANGLES,0,6);
 window.__done=true;}
else if(MODE==='top'){gl.uniform1f(ut,1);gl.uniform1f(uk,1);gl.clearColor(0,0,0,1);gl.clear(gl.COLOR_BUFFER_BIT);
 // вид сверху: окно ±3,75 px на 30 текселей, оба слоя сложением
 const e=3.75/E*.5;for(let m=0;m<2;m++){if(m){gl.enable(gl.BLEND);gl.blendFunc(gl.ONE,gl.ONE);}const q=[];const u0=(m+.5-e)/2,u1=(m+.5+e)/2;
  for(const [x,y,u,v] of [[-1,-1,u0,.5-e],[1,-1,u1,.5-e],[1,1,u1,.5+e],[-1,-1,u0,.5-e],[1,1,u1,.5+e],[-1,1,u0,.5+e]])q.push(x,y,u,v);
  gl.bufferData(gl.ARRAY_BUFFER,new Float32Array(q),gl.STATIC_DRAW);gl.vertexAttribPointer(0,2,gl.FLOAT,false,16,0);gl.vertexAttribPointer(1,2,gl.FLOAT,false,16,8);gl.drawArrays(gl.TRIANGLES,0,6);}
 window.__done=true;}
else{const img=new Image();img.onload=()=>{
 const pt=gl.createTexture();gl.bindTexture(gl.TEXTURE_2D,pt);gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL,false);gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,img);
 gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.NEAREST);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MAG_FILTER,gl.NEAREST);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE);
 // камера: в точку (0,0,0) плиты, угол 32° по высоте (как у раскадровки)
 const c=A.cam,f=1/Math.tan(16*Math.PI/180),as=cv.width/cv.height,n=.5,fa=200;
 const nz=(v=>{const l=Math.hypot(...v);return v.map(x=>x/l);}),z=nz(c),x=nz([z[2],0,-z[0]]),y=[z[1]*x[2]-z[2]*x[1],z[2]*x[0]-z[0]*x[2],z[0]*x[1]-z[1]*x[0]];
 const dot=(a,b)=>a[0]*b[0]+a[1]*b[1]+a[2]*b[2];
 const view=[x[0],y[0],z[0],0,x[1],y[1],z[1],0,x[2],y[2],z[2],0,-dot(x,c),-dot(y,c),-dot(z,c),1];
 const pr=[f/as,0,0,0,0,f,0,0,0,0,(fa+n)/(n-fa),-1,0,0,2*fa*n/(n-fa),0];
 const m=new Float32Array(16);for(let i=0;i<4;i++)for(let j=0;j<4;j++){let s=0;for(let k=0;k<4;k++)s+=pr[k*4+j]*view[i*4+k];m[i*4+j]=s;}
 gl.uniformMatrix4fv(um,false,m);gl.uniform1f(ut,0);gl.clearColor(.69,.75,.76,1);gl.clear(gl.COLOR_BUFFER_BIT);
 let q=[];rect(q,-6.5,-6.5,6.5,6.5,(x,z)=>[(x+8)/16,(z+8)/16]);gl.uniform1f(uk,1);quads(q);
 gl.bindTexture(gl.TEXTURE_2D,tex);
 for(let m=0;m<2;m++){q=[];rect(q,-Q,-Q,Q,Q,(x,z)=>[(m+(x+E)/(2*E))/2,(z+E)/(2*E)]);
  gl.uniform1f(uc,m?-1:CUT);if(m){gl.enable(gl.BLEND);gl.blendFunc(gl.ONE,gl.ONE);}quads(q);}
 window.__done=true;};img.src='${plate}';}
</script>`;
(async () => {
    const b = await chromium.launch({args: ['--use-gl=angle', '--use-angle=swiftshader', '--enable-unsafe-swiftshader']});
    const p = await b.newPage({viewport: {width: 900, height: 860}, deviceScaleFactor: 1});
    p.on('pageerror', e => { console.log('ERR', e.message); process.exitCode = 1; });
    await p.setContent(page);
    await p.waitForFunction(() => window.__done, null, {timeout: 60000});
    const data = await p.evaluate(() => document.getElementById('c').toDataURL('image/png'));
    fs.writeFileSync(out, Buffer.from(data.split(',')[1], 'base64'));
    await b.close();
})();
