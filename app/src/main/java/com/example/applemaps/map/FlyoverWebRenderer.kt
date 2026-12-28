package com.example.applemaps.map

/**
 * Purpose: render the donor's Flyover mesh and triangle splats inside the browse map's existing GL pass.
 * Invocation: ConsumerMapController injects this before its adapter, then supplies the actual layer camera.
 * Contract: source tiles, shader equations, vertex order, quadtree selection and preload priorities come from
 * FlyoverTileOverlay. Google projection reconstruction is replaced by the shared map-camera transform.
 * Uploads are staged under both time and byte budgets; only a completely uploaded tile can replace a parent.
 * CPU chunks are bounded and discarded on cancellation; native prepared files retain decoded data for revisits.
 * GL state is restored, and custom depth is cleared before the map's later icon/label passes.
 * Visual: satellite/hybrid 3D retains the old tile under a new tile during its fade; labels remain above.
 * Verification: JS/Kotlin parsing and real-tile checks precede GitHub build and actual UI/performance acceptance.
 */
internal val FLYOVER_WEB_SCRIPT = """
(() => {
  'use strict';
  if (window.IosFlyoverRenderer) return;
  const LIMITS = {gpu:400000000, ready:64000000, chunk:262144, uploadBytes:2097152,
    uploadMs:2, visible:64, preload:48, requests:6, refine:1000, roof:450, ring:1.6, ahead:0.8};
  const keyOf = k => k.z+'/'+k.x+'/'+k.y;
  const parentOf = k => ({z:k.z-1,x:Math.floor(k.x/2),y:Math.floor(k.y/2)});
  const wrap = x => x-Math.floor(x+0.5);
  const aborted = () => new DOMException('Obsolete tile', 'AbortError');
  class GpuBudgetError extends Error {}

  // Read only the next upload chunk. Awaiting its upload propagates backpressure to the response stream.
  class TileReader {
    constructor(response, valid) { this.reader=response.body.getReader();this.valid=valid;this.buffer=null;this.offset=0; }
    async read(size) {
      if (!Number.isSafeInteger(size)||size<0) throw Error('Invalid Flyover section size');
      const out=new Uint8Array(size);let offset=0;
      while(offset<size) {
        if(!this.valid())throw aborted();
        if(!this.buffer||this.offset===this.buffer.length) {
          const next=await this.reader.read();if(next.done)throw Error('Truncated Flyover tile');
          this.buffer=next.value;this.offset=0;
        }
        const n=Math.min(size-offset,this.buffer.length-this.offset);
        out.set(this.buffer.subarray(this.offset,this.offset+n),offset);this.offset+=n;offset+=n;
      }
      return out;
    }
    close() { this.buffer=null;return this.reader.cancel().catch(()=>{}); }
  }

  // Purpose: isolate both direct and offscreen Flyover passes from MapKit's GL state.
  // Invocation: one snapshot per custom render callback; restore runs even on upload/draw failure.
  // Contract: framebuffer, viewport, color mask, scissor, clear color, polygon offset and both texture units belong
  // to the host on entry. Clear only our depth on the saved host framebuffer before later icons/labels.
  // Verification: headless live WebGLLayer FBO/viewport probe passed; Android WebView remains unverified.
  function saveState(gl) {
    const active=gl.getParameter(gl.ACTIVE_TEXTURE);gl.activeTexture(gl.TEXTURE0);
    const texture0=gl.getParameter(gl.TEXTURE_BINDING_2D);gl.activeTexture(gl.TEXTURE1);
    const texture1=gl.getParameter(gl.TEXTURE_BINDING_2D);gl.activeTexture(active);
    return {active,texture0,texture1,vao:gl.getParameter(gl.VERTEX_ARRAY_BINDING),
      buffer:gl.getParameter(gl.ARRAY_BUFFER_BINDING),program:gl.getParameter(gl.CURRENT_PROGRAM),
      drawFramebuffer:gl.getParameter(gl.DRAW_FRAMEBUFFER_BINDING),readFramebuffer:gl.getParameter(gl.READ_FRAMEBUFFER_BINDING),
      renderbuffer:gl.getParameter(gl.RENDERBUFFER_BINDING),
      viewport:[...gl.getParameter(gl.VIEWPORT)],colorMask:[...gl.getParameter(gl.COLOR_WRITEMASK)],
      clearColor:[...gl.getParameter(gl.COLOR_CLEAR_VALUE)],scissor:gl.isEnabled(gl.SCISSOR_TEST),
      polygonOffset:gl.isEnabled(gl.POLYGON_OFFSET_FILL),offsetFactor:gl.getParameter(gl.POLYGON_OFFSET_FACTOR),
      offsetUnits:gl.getParameter(gl.POLYGON_OFFSET_UNITS),
      depth:gl.isEnabled(gl.DEPTH_TEST),blend:gl.isEnabled(gl.BLEND),cull:gl.isEnabled(gl.CULL_FACE),
      depthMask:gl.getParameter(gl.DEPTH_WRITEMASK),depthFunc:gl.getParameter(gl.DEPTH_FUNC),
      clearDepth:gl.getParameter(gl.DEPTH_CLEAR_VALUE),srcRGB:gl.getParameter(gl.BLEND_SRC_RGB),
      dstRGB:gl.getParameter(gl.BLEND_DST_RGB),srcA:gl.getParameter(gl.BLEND_SRC_ALPHA),dstA:gl.getParameter(gl.BLEND_DST_ALPHA),
      alignment:gl.getParameter(gl.UNPACK_ALIGNMENT),flip:gl.getParameter(gl.UNPACK_FLIP_Y_WEBGL),
      premultiply:gl.getParameter(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL),
      rowLength:gl.getParameter(gl.UNPACK_ROW_LENGTH),skipRows:gl.getParameter(gl.UNPACK_SKIP_ROWS),
      skipPixels:gl.getParameter(gl.UNPACK_SKIP_PIXELS),unpackBuffer:gl.getParameter(gl.PIXEL_UNPACK_BUFFER_BINDING)};
  }
  function restoreState(gl,s,clearDepth) {
    gl.bindFramebuffer(gl.DRAW_FRAMEBUFFER,s.drawFramebuffer);gl.bindFramebuffer(gl.READ_FRAMEBUFFER,s.readFramebuffer);
    gl.viewport(...s.viewport);gl.colorMask(...s.colorMask);
    if(clearDepth){gl.depthMask(true);gl.clearDepth(1);gl.clear(gl.DEPTH_BUFFER_BIT);}
    gl.clearDepth(s.clearDepth);gl.depthMask(s.depthMask);gl.depthFunc(s.depthFunc);
    for(const [cap,on] of [[gl.DEPTH_TEST,s.depth],[gl.BLEND,s.blend],[gl.CULL_FACE,s.cull],
      [gl.SCISSOR_TEST,s.scissor],[gl.POLYGON_OFFSET_FILL,s.polygonOffset]])on?gl.enable(cap):gl.disable(cap);
    gl.polygonOffset(s.offsetFactor,s.offsetUnits);gl.clearColor(...s.clearColor);
    gl.blendFuncSeparate(s.srcRGB,s.dstRGB,s.srcA,s.dstA);
    gl.pixelStorei(gl.UNPACK_ALIGNMENT,s.alignment);gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL,s.flip);
    gl.pixelStorei(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL,s.premultiply);
    gl.pixelStorei(gl.UNPACK_ROW_LENGTH,s.rowLength);gl.pixelStorei(gl.UNPACK_SKIP_ROWS,s.skipRows);gl.pixelStorei(gl.UNPACK_SKIP_PIXELS,s.skipPixels);
    gl.bindBuffer(gl.PIXEL_UNPACK_BUFFER,s.unpackBuffer);
    gl.bindRenderbuffer(gl.RENDERBUFFER,s.renderbuffer);
    gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,s.texture0);
    gl.activeTexture(gl.TEXTURE1);gl.bindTexture(gl.TEXTURE_2D,s.texture1);gl.activeTexture(s.active);
    gl.bindVertexArray(s.vao);gl.bindBuffer(gl.ARRAY_BUFFER,s.buffer);gl.useProgram(s.program);
  }

  // Purpose: sort the donor's triangle indices away from MapKit's render callback.
  // Invocation: load sends aligned chunks once; render sends the latest camera only when a sort is needed.
  // Contract: keep group ranges intact and return far-to-near indices for premultiplied over blending.
  // Verification: a live maps.apple.com Blob Worker sorted 5,782 real R3D triangles; phone timing unverified.
  function flyoverSortWorker() {
    const tiles=new Map();
    self.onmessage=event=>{
      const d=event.data;
      try {
        if(d.kind==='drop'){tiles.delete(d.id);return;}
        if(d.kind==='begin'){tiles.set(d.id,{points:new Float32Array(d.vertices),groups:d.groups});return;}
        const tile=tiles.get(d.id);if(!tile)return;
        if(d.kind==='chunk'){
          const bytes=new DataView(d.bytes);const first=d.offset/48;
          for(let at=0;at<bytes.byteLength;at+=48)for(let axis=0;axis<3;axis++){
            tile.points[3*(first+at/48)+axis]=(bytes.getFloat32(at+axis*4,true)+
              bytes.getFloat32(at+16+axis*4,true)+bytes.getFloat32(at+32+axis*4,true))/3;
          }
          return;
        }
        if(d.kind!=='sort')return;
        const p=tile.points,m=d.vp,indices=new Uint32Array(p.length),groups=tile.groups;
        const depth=i=>{const x=d.offX+p[3*i]*d.scale,y=d.offY+p[3*i+1]*d.scale,
          z=d.offZ+p[3*i+2]*d.scale;return m[3]*x+m[7]*y+m[11]*z+m[15];};
        for(let g=0;g<groups.length;g+=6){
          const first=groups[g+2],count=groups[g+3],start=first/3,order=Array.from({length:count/3},(_,i)=>start+i);
          order.sort((a,b)=>depth(b)-depth(a));
          for(let i=0;i<order.length;i++){const out=first+i*3,v=order[i]*3;
            indices[out]=v;indices[out+1]=v+1;indices[out+2]=v+2;}
        }
        self.postMessage({kind:'sorted',id:d.id,revision:d.revision,indices:indices.buffer},[indices.buffer]);
      }catch(error){self.postMessage({kind:'error',id:d.id,revision:d.revision,message:String(error)});}
    };
  }

  class IosFlyoverRenderer {
    constructor(env) {
      this.env=env;this.tiles=new Map();this.pending=new Map();this.empty=new Set();this.failures=new Map();
      this.wanted=new Map();this.visible=[];this.jobs=[];this.retired=[];this.gpuBytes=0;this.readyBytes=0;this.emptyUntil=new Map();
      this.active=false;this.generation=0;this.lastFrame=null;this.lastPlan=0;this.lastSummary=0;
      this.velocity=[0,0];this.move=null;this.program=null;this.splatProgram=null;this.retryTimer=0;
      this.sorter=null;this.sortUnavailable=false;this.sortRevision=0;
      this.planner=null;this.planUnavailable=false;this.planPending=false;this.nextPlan=null;this.planEpoch=0;this.settleTimer=0;
      this.idleKeys=[];this.idleSent=false;
      this.advancedMesh=null;this.advancedSplat=null;this.resolveProgram=null;this.targets=null;this.advancedFailed=false;
      this.advancedSeen=false;this.shownAt=new Map();this.underOf=new Map();this.prevDraw=[];
      this.datum=NaN;this.datumLat=NaN;this.datumLon=NaN;
      this.stats={uploads:0,uploadedBytes:0,submittedSplats:0,meshMs:0,splatMs:0,uploadMs:0,cacheHits:0,preparedHits:0};
      this.queries=[];this.timer=null;this.lastQuery=0;this.summarySeq=0;
    }
    static saveState(gl) { return saveState(gl); }
    static restoreState(gl,state,clearDepth) { restoreState(gl,state,clearDepth); }
    static get limits() { return LIMITS; }
    // Purpose/Invocation: apply the native donor-style RAM/thermal budget without a synchronous bridge read per frame.
    // Contract: clamps never exceed existing ceilings; visible/fading resources remain protected during eviction.
    // Verification: actual-camera Worker plan with pressure budgets, shader/resource checks and GitHub compile.
    configureResources(values) {
      for(const [key,min,max] of [['gpu',64000000,400000000],['ready',4000000,64000000],['requests',1,6],['preload',0,48]]){
        const n=Number(values?.[key]);if(Number.isFinite(n))LIMITS[key]=Math.max(min,Math.min(max,Math.floor(n)));
      }
      this.lastFrame=null;
    }
    requestFrame() { this.env.requestFrame(); }
    valid(entry) { return this.active&&entry.generation===this.generation&&this.wanted.has(entry.id)&&!entry.controller.signal.aborted; }
    setActive(active) {
      if(this.active===active)return;
      this.active=active;this.lastFrame=null;
      this.planEpoch++;this.nextPlan=null;clearTimeout(this.settleTimer);this.settleTimer=0;
      if(!active){this.wanted.clear();this.visible=[];this.env.plan([]);for(const p of this.pending.values())p.controller.abort();
        clearTimeout(this.retryTimer);this.retryTimer=0;this.cancelJobs();this.env.recovered();}
      this.requestFrame();
    }
    cancelJobs() {
      const keep=[];
      for(const job of this.jobs){if(this.valid(job.entry))keep.push(job);else{this.readyBytes-=job.bytes;job.reject(aborted());}}
      this.jobs=keep;
    }
    enqueue(entry,bytes,run) {
      if(!this.valid(entry))return Promise.reject(aborted());
      if(this.readyBytes+bytes>LIMITS.ready)return Promise.reject(Error('Flyover preparation budget reached'));
      return new Promise((resolve,reject)=>{this.readyBytes+=bytes;this.jobs.push({entry,bytes,run,resolve,reject});this.requestFrame();});
    }
    // Purpose: create one disposable Worker for CPU sorting without spending MapKit's frame budget.
    // Invocation: first splat upload or grouped render; Contract: capability failure keeps direct rendering.
    // Verification: live browser Worker and real tile sort passed; Android WebView Worker unverified.
    ensureSorter() {
      if(this.sorter)return true;if(this.sortUnavailable)return false;
      let url;
      try {
        url=URL.createObjectURL(new Blob(['('+flyoverSortWorker.toString()+')()'],{type:'text/javascript'}));
        this.sorter=new Worker(url);
        this.sorter.onmessage=e=>{if(e.data.kind==='sorted')this.acceptSort(e.data);else if(e.data.kind==='error'){
          const tile=this.tiles.get(e.data.id);if(tile?.splat)tile.splat.pending=false;
          this.sortUnavailable=true;this.env.error('Flyover sort '+e.data.message);this.requestFrame();}};
        this.sorter.onerror=e=>{this.sortUnavailable=true;this.sorter?.terminate();this.sorter=null;
          this.env.report('Flyover Worker '+e.message);this.requestFrame();};
        return true;
      }catch(error){this.sortUnavailable=true;this.env.report('Flyover Worker unavailable: '+error);return false;}
      finally{if(url)URL.revokeObjectURL(url);}
    }
    // Purpose: publish Worker order onto the owning VAO only after bounded GL-thread uploads finish.
    // Invocation: a sorted Worker response for a resident, still-wanted tile.
    // Contract: stage chunks in the spare index buffer, then swap atomically; never draw half an updated order.
    // One sort per tile at a time; stale revisions never overwrite the live index buffer.
    // Verification: real-tile headless grouped draw passed; phone frame pacing unverified.
    async acceptSort(result) {
      const tile=this.tiles.get(result.id),splat=tile?.splat;
      if(!splat||tile.freed||result.revision!==splat.revision)return;
      try {
        const indices=new Uint8Array(result.indices),step=Math.floor(LIMITS.chunk/4)*4;
        for(let offset=0;offset<indices.byteLength;offset+=step){const piece=indices.subarray(offset,Math.min(offset+step,indices.byteLength));
          await this.enqueue(tile.entry,piece.byteLength,gl=>{gl.bindVertexArray(null);gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,splat.nextIbo);
            gl.bufferSubData(gl.ELEMENT_ARRAY_BUFFER,offset,piece);});}
        await this.enqueue(tile.entry,0,gl=>{
          const previous=splat.ibo;splat.ibo=splat.nextIbo;splat.nextIbo=previous;
          gl.bindVertexArray(splat.vao);gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,splat.ibo);
          splat.sortedOnce=true;splat.sortedCam=splat.requestCam;
        });
      }catch(error){if(error.name!=='AbortError')this.env.error('Flyover index upload: '+error);}
      finally{splat.pending=false;this.requestFrame();}
    }
    collect(gl) { while(this.retired.length)this.free(gl,this.retired.pop()); }
    free(gl,tile) {
      if(tile.freed)return;tile.freed=true;
      for(const p of tile.parts){gl.deleteVertexArray(p.vao);gl.deleteBuffer(p.vbo);if(p.texture)gl.deleteTexture(p.texture);if(p.uvTexture)gl.deleteTexture(p.uvTexture);}
      if(tile.splat){gl.deleteVertexArray(tile.splat.vao);gl.deleteBuffer(tile.splat.vbo);gl.deleteBuffer(tile.splat.ibo);gl.deleteBuffer(tile.splat.nextIbo);}
      this.sorter?.postMessage({kind:'drop',id:tile.id});
      this.gpuBytes-=tile.bytes;
    }
    release(gl) {
      this.setActive(false);this.generation++;
      for(const p of this.pending.values())p.controller.abort();this.pending.clear();this.cancelJobs();
      for(const t of this.tiles.values())this.free(gl,t);this.tiles.clear();this.collect(gl);
      this.sorter?.terminate();this.sorter=null;this.sortUnavailable=false;
      this.planner?.terminate();this.planner=null;this.planPending=false;this.nextPlan=null;this.planUnavailable=false;
      if(this.program)gl.deleteProgram(this.program);if(this.splatProgram)gl.deleteProgram(this.splatProgram);
      if(this.advancedMesh)gl.deleteProgram(this.advancedMesh);if(this.advancedSplat)gl.deleteProgram(this.advancedSplat);
      if(this.resolveProgram)gl.deleteProgram(this.resolveProgram);this.freeTargets(gl);
      for(const q of this.queries)gl.deleteQuery(q.query);this.queries=[];
      this.program=null;this.splatProgram=null;this.advancedMesh=null;this.advancedSplat=null;this.resolveProgram=null;
      this.timer=null;this.gpuBytes=0;this.advancedFailed=false;this.advancedSeen=false;
      this.shownAt.clear();this.underOf.clear();this.prevDraw=[];this.datum=NaN;
    }
    compile(gl,vs,fs) {
      const shaders=[];let program=null;
      try {
        for(const [type,src] of [[gl.VERTEX_SHADER,vs],[gl.FRAGMENT_SHADER,fs]]){
          const shader=gl.createShader(type);shaders.push(shader);gl.shaderSource(shader,src);gl.compileShader(shader);
          if(!gl.getShaderParameter(shader,gl.COMPILE_STATUS))throw Error(gl.getShaderInfoLog(shader));
        }
        program=gl.createProgram();for(const shader of shaders)gl.attachShader(program,shader);gl.linkProgram(program);
        if(!gl.getProgramParameter(program,gl.LINK_STATUS))throw Error(gl.getProgramInfoLog(program));return program;
      }catch(error){if(program)gl.deleteProgram(program);throw error;}finally{for(const shader of shaders)gl.deleteShader(shader);}
    }
    // Purpose/Invocation: initialize fallback shaders once, preserving the shared datum while indices prepare.
    // Contract: mesh and tree vertices use the same uGround offset as grouped rendering.
    // Visual/Verification: both paths keep adjacent tile heights aligned; real-tile shader checks.
    initialize(gl) {
      if(this.program&&this.splatProgram)return;
      if(this.program){gl.deleteProgram(this.program);this.program=null;}
      const prefix='#version 300 es\n';
      this.program=this.compile(gl,prefix+`layout(location=0) in vec3 aPos;layout(location=1) in vec2 aUv;
        uniform mat4 uVP;uniform vec2 uOff;uniform float uScale;uniform float uGround;out vec2 vUv;
        void main(){gl_Position=uVP*vec4(uOff+aPos.xy*uScale,(aPos.z+uGround)*uScale,1.0);vUv=aUv;}`,
        prefix+`precision highp float;in vec2 vUv;uniform sampler2D uTex;uniform sampler2D uTexUv;
        uniform int uYuv;uniform mat3 uYuvM;uniform vec2 uYuvY;out vec4 color;
        void main(){vec2 tc=vec2(vUv.x,1.0-vUv.y);vec3 rgb=uYuv==1?
          clamp(uYuvM*vec3((texture(uTex,tc).r-uYuvY.x)*uYuvY.y,texture(uTexUv,tc).rg-0.5),0.0,1.0):texture(uTex,tc).rgb;
          color=vec4(rgb,1.0);}`);
      this.splatProgram=this.compile(gl,prefix+`layout(location=0) in vec3 aPos;layout(location=1) in vec4 aCol;
        uniform mat4 uVP;uniform vec2 uOff;uniform float uScale;uniform float uGround;out vec4 vCol;out vec3 vBary;
        void main(){gl_Position=uVP*vec4(uOff+aPos.xy*uScale,(aPos.z+uGround)*uScale,1.0);int k=gl_VertexID%3;
        vBary=vec3(k==0?1.0:0.0,k==1?1.0:0.0,k==2?1.0:0.0);vCol=aCol;}`,
        prefix+`precision highp float;in vec4 vCol;in vec3 vBary;out vec4 color;
        void main(){float p=vBary.x*vBary.y*vBary.z;if(p<=0.0||vCol.a<=0.0)discard;
        color=vec4(vCol.rgb,min(0.99,vCol.a*p*81.0));}`);
      const locations=p=>({vp:gl.getUniformLocation(p,'uVP'),off:gl.getUniformLocation(p,'uOff'),
        scale:gl.getUniformLocation(p,'uScale'),ground:gl.getUniformLocation(p,'uGround'),texture:gl.getUniformLocation(p,'uTex'),
        textureUv:gl.getUniformLocation(p,'uTexUv'),yuv:gl.getUniformLocation(p,'uYuv'),
        yuvM:gl.getUniformLocation(p,'uYuvM'),yuvY:gl.getUniformLocation(p,'uYuvY')});
      this.meshLoc=locations(this.program);this.splatLoc=locations(this.splatProgram);
      this.timer=this.env.debug?gl.getExtension('EXT_disjoint_timer_query_webgl2'):null;
    }
    // Purpose: compile the grouped, clipped and linear-resolve path separately from the direct fallback.
    // Invocation: the enabled quality path first renders inside a WebGLLayer callback.
    // Contract: one group per draw has no uniform-array cap; every output is premultiplied before GL over blending.
    // Verification: Google overlay shader equations were read; headless GL and phone pixels remain to test.
    initializeAdvanced(gl) {
      if(this.advancedFailed)return false;
      if(this.advancedMesh&&this.advancedSplat&&this.resolveProgram)return true;
      const prefix='#version 300 es\n';
      try {
        this.advancedMesh=this.compile(gl,prefix+`layout(location=0) in vec3 aPos;layout(location=1) in vec2 aUv;
          uniform mat4 uVP;uniform vec2 uOff;uniform float uScale;uniform float uGround;
          out vec2 vUv;out vec2 vWorld;
          void main(){vWorld=uOff+aPos.xy*uScale;gl_Position=uVP*vec4(vWorld,(aPos.z+uGround)*uScale,1.0);vUv=aUv;}`,
          prefix+`precision highp float;in vec2 vUv;in vec2 vWorld;uniform sampler2D uTex;
          uniform sampler2D uTexUv;uniform int uYuv;uniform mat3 uYuvM;uniform vec2 uYuvY;
          uniform vec4 uClip;uniform float uAlpha;out vec4 color;
          void main(){if(uClip.z>uClip.x&&(vWorld.x<uClip.x||vWorld.x>uClip.z||vWorld.y<uClip.y||vWorld.y>uClip.w))discard;
            vec2 tc=vec2(vUv.x,1.0-vUv.y);vec3 rgb=uYuv==1?
              clamp(uYuvM*vec3((texture(uTex,tc).r-uYuvY.x)*uYuvY.y,texture(uTexUv,tc).rg-0.5),0.0,1.0):texture(uTex,tc).rgb;
            color=vec4(rgb*uAlpha,uAlpha);}`);
        this.advancedSplat=this.compile(gl,prefix+`layout(location=0) in vec3 aPos;layout(location=1) in vec4 aCol;
          uniform mat4 uVP;uniform vec2 uOff;uniform float uScale;uniform float uGround;
          flat out vec4 vCol;out vec3 vBary;out vec2 vWorld;
          void main(){vWorld=uOff+aPos.xy*uScale;gl_Position=uVP*vec4(vWorld,(aPos.z+uGround)*uScale,1.0);
            int k=gl_VertexID%3;vBary=vec3(k==0?1.0:0.0,k==1?1.0:0.0,k==2?1.0:0.0);vCol=aCol;}`,
          prefix+`precision highp float;flat in vec4 vCol;in vec3 vBary;in vec2 vWorld;
          uniform vec4 uClip;uniform float uAlpha;uniform float uC;uniform float uPre;out vec4 color;
          void main(){if(uClip.z>uClip.x&&(vWorld.x<uClip.x||vWorld.x>uClip.z||vWorld.y<uClip.y||vWorld.y>uClip.w))discard;
            float b=vBary.x*vBary.y*vBary.z;if(b<=0.0||vCol.a<=0.0)discard;
            float a=min(0.99,uPre*vCol.a*pow(b,uC))*uAlpha;color=vec4(vCol.rgb*a,a);}`);
        this.resolveProgram=this.compile(gl,prefix+`out vec2 vUv;
          void main(){vec2 q=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));vUv=q;
            gl_Position=vec4(q*2.0-1.0,0.0,1.0);}`,
          prefix+`precision highp float;in vec2 vUv;uniform sampler2D uMesh;uniform sampler2D uSplat;out vec4 color;
          vec3 toLin(vec3 c){return mix(c/12.92,pow((c+0.055)/1.055,vec3(2.4)),step(vec3(0.04045),c));}
          vec3 toSrgb(vec3 l){return mix(l*12.92,1.055*pow(l,vec3(1.0/2.4))-0.055,step(vec3(0.0031308),l));}
          void main(){vec4 m=texture(uMesh,vUv),s=texture(uSplat,vUv);float op=s.a;
            vec3 splat=op>0.0?toLin(clamp(s.rgb/op,0.0,1.0))*op:vec3(0.0);
            vec3 mesh=m.a>0.0?toLin(clamp(m.rgb/m.a,0.0,1.0))*m.a:vec3(0.0);
            float a=op+(1.0-op)*m.a;if(a<=0.0){color=vec4(0.0);return;}
            vec3 linear=splat+(1.0-op)*mesh;color=vec4(toSrgb(linear/a)*a,a);}`);
        const loc=p=>({vp:gl.getUniformLocation(p,'uVP'),off:gl.getUniformLocation(p,'uOff'),
          scale:gl.getUniformLocation(p,'uScale'),ground:gl.getUniformLocation(p,'uGround'),
          clip:gl.getUniformLocation(p,'uClip'),alpha:gl.getUniformLocation(p,'uAlpha')});
        this.advancedMeshLoc={...loc(this.advancedMesh),texture:gl.getUniformLocation(this.advancedMesh,'uTex'),
          textureUv:gl.getUniformLocation(this.advancedMesh,'uTexUv'),yuv:gl.getUniformLocation(this.advancedMesh,'uYuv'),
          yuvM:gl.getUniformLocation(this.advancedMesh,'uYuvM'),yuvY:gl.getUniformLocation(this.advancedMesh,'uYuvY')};
        this.advancedSplatLoc={...loc(this.advancedSplat),c:gl.getUniformLocation(this.advancedSplat,'uC'),
          pre:gl.getUniformLocation(this.advancedSplat,'uPre')};
        this.resolveLoc={mesh:gl.getUniformLocation(this.resolveProgram,'uMesh'),
          splat:gl.getUniformLocation(this.resolveProgram,'uSplat')};
        return true;
      }catch(error){
        for(const p of [this.advancedMesh,this.advancedSplat,this.resolveProgram])if(p)gl.deleteProgram(p);
        this.advancedMesh=null;this.advancedSplat=null;this.resolveProgram=null;this.advancedFailed=true;
        this.env.error('Flyover grouped shader unavailable: '+error);return false;
      }
    }
    // Purpose: retain opaque mesh, transparent splats and one shared depth buffer at the host viewport size.
    // Invocation: advanced render on first use and after a size change. Contract: fail closed on incomplete targets;
    // Targets share the tile GPU budget and are released on resize or layer removal.
    // Verification: real-tile WebGL allocation/draw/release checks; phone memory remains to measure.
    freeTargets(gl) {
      const t=this.targets;if(!t)return;
      gl.deleteFramebuffer(t.meshFbo);gl.deleteFramebuffer(t.splatFbo);
      gl.deleteTexture(t.meshTex);gl.deleteTexture(t.splatTex);gl.deleteRenderbuffer(t.depth);
      this.gpuBytes-=t.bytes;this.targets=null;
    }
    ensureTargets(gl,frame) {
      const w=frame.width,h=frame.height;
      if(this.targets&&this.targets.w===w&&this.targets.h===h)return true;
      const host=gl.getParameter(gl.FRAMEBUFFER_BINDING),renderbuffer=gl.getParameter(gl.RENDERBUFFER_BINDING),
        texture=gl.getParameter(gl.TEXTURE_BINDING_2D);
      this.freeTargets(gl);
      try {
        if(w<=0||h<=0||w>gl.getParameter(gl.MAX_TEXTURE_SIZE)||h>gl.getParameter(gl.MAX_TEXTURE_SIZE))throw Error('viewport exceeds texture size');
        this.reserve(gl,w*h*12);
        const t={w,h,bytes:w*h*12,meshFbo:gl.createFramebuffer(),splatFbo:gl.createFramebuffer(),
          meshTex:gl.createTexture(),splatTex:gl.createTexture(),depth:gl.createRenderbuffer()};
        this.targets=t;
        for(const tex of [t.meshTex,t.splatTex]){gl.bindTexture(gl.TEXTURE_2D,tex);
          gl.texStorage2D(gl.TEXTURE_2D,1,gl.RGBA8,w,h);
          gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.NEAREST);
          gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MAG_FILTER,gl.NEAREST);
          gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE);
          gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE);}
        gl.bindRenderbuffer(gl.RENDERBUFFER,t.depth);gl.renderbufferStorage(gl.RENDERBUFFER,gl.DEPTH_COMPONENT24,w,h);
        for(const [fbo,tex] of [[t.meshFbo,t.meshTex],[t.splatFbo,t.splatTex]]){
          gl.bindFramebuffer(gl.FRAMEBUFFER,fbo);gl.framebufferTexture2D(gl.FRAMEBUFFER,gl.COLOR_ATTACHMENT0,gl.TEXTURE_2D,tex,0);
          gl.framebufferRenderbuffer(gl.FRAMEBUFFER,gl.DEPTH_ATTACHMENT,gl.RENDERBUFFER,t.depth);
          if(gl.checkFramebufferStatus(gl.FRAMEBUFFER)!==gl.FRAMEBUFFER_COMPLETE)throw Error('incomplete Flyover framebuffer');
        }
        return true;
      }catch(error){this.freeTargets(gl);this.advancedFailed=!(error instanceof GpuBudgetError);
        this.env.error('Flyover offscreen unavailable: '+error);return false;}
      finally{gl.bindFramebuffer(gl.FRAMEBUFFER,host);gl.bindRenderbuffer(gl.RENDERBUFFER,renderbuffer);
        gl.bindTexture(gl.TEXTURE_2D,texture);}
    }
    // Same z13..20 screen-size quadtree and 450m roof bounds as the donor, using the actual map matrix.
    select(frame,scale,maxTiles,ahead) {
      const matrix=frame.vp,w=frame.width,h=frame.height;
      const measure=k=>{
        const n=2**k.z,x0=wrap(k.x/n-frame.cx)-(ahead?.[0]||0),y0=1-(k.y+1)/n-frame.cyUp-(ahead?.[1]||0);
        const lat=Math.atan(Math.sinh(Math.PI*(1-2*(k.y+.5)/n)));
        const roof=LIMITS.roof/(40075016.686*Math.cos(lat));const points=[];
        for(const z of [0,roof])for(const x of [x0,x0+1/n])for(const y of [y0,y0+1/n]){
          const p=[];for(let r=0;r<4;r++)p[r]=matrix[r]*x+matrix[4+r]*y+matrix[8+r]*z+matrix[12+r];
          p[0]/=scale;p[1]/=scale;points.push(p);
        }
        for(let axis=0;axis<3;axis++)if(points.every(p=>p[axis]<-p[3])||points.every(p=>p[axis]>p[3]))return -1;
        if(points.every(p=>p[3]<frame.near))return -1;
        if(points.some(p=>p[3]<frame.near))return Infinity;
        let span=0;for(let i=0;i<4;i++)for(let j=i+1;j<4;j++)span=Math.max(span,
          Math.hypot((points[i][0]/points[i][3]-points[j][0]/points[j][3])*w/2,
          (points[i][1]/points[i][3]-points[j][1]/points[j][3])*h/2));
        return span;
      };
      const root=8192,cx=Math.floor(frame.cx*root),cy=Math.floor((1-frame.cyUp)*root),todo=[];
      for(let x=cx-3;x<=cx+3;x++)for(let y=Math.max(0,cy-3);y<=Math.min(root-1,cy+3);y++){
        const k={z:13,x:((x%root)+root)%root,y},span=measure(k);if(span>=0)todo.push({k,span});
      }
      const out=[];let count=todo.length;
      while(todo.length){todo.sort((a,b)=>b.span-a.span);const {k,span}=todo.shift();
        if(k.z>=20||span<=LIMITS.refine||count+3>maxTiles){out.push(k);continue;}
        count--;for(let dx=0;dx<2;dx++)for(let dy=0;dy<2;dy++){
          const child={z:k.z+1,x:k.x*2+dx,y:k.y*2+dy},size=measure(child);if(size>=0){todo.push({k:child,span:size});count++;}
        }
      }
      return out;
    }
    // Purpose/Invocation: run the existing tile selector off MapKit's main/render thread, as in Google plan().
    // Contract: reuse select's exact source in one Worker, at most one running and one latest queued camera;
    // epoch checks discard pause/teardown replies. Capability failure retains the synchronous selector.
    // Verification: actual MapKit camera planning and Worker lifecycle checks; phone timing separate.
    ensurePlanner() {
      if(this.planner)return true;if(this.planUnavailable)return false;
      let url;
      try {
        const source='const LIMITS='+JSON.stringify(LIMITS)+';const wrap='+wrap.toString()+';const selector={'+this.select.toString()+'};'+
          'onmessage=e=>{const t=e.data;try{postMessage({task:t,selection:{visible:selector.select(t.frame,1,LIMITS.visible,null),'+
          'ahead:selector.select(t.frame,1,LIMITS.visible,t.ahead),ring:t.moving?[]:selector.select(t.frame,LIMITS.ring,LIMITS.visible+LIMITS.preload,null),'+
          'idle:t.moving?[]:selector.select(t.frame,2.5,96,null)}})}'+
          'catch(error){postMessage({task:t,error:String(error)})}}';
        url=URL.createObjectURL(new Blob([source],{type:'text/javascript'}));this.planner=new Worker(url);
        this.planner.onmessage=e=>{
          this.planPending=false;const {task,selection,error}=e.data;
          if(error){this.planUnavailable=true;this.planner?.terminate();this.planner=null;this.env.report?.('Flyover planner fallback: '+error);}
          if(this.active&&task.epoch===this.planEpoch)this.applyPlan(task,selection||this.selectPlan(task));
          const next=this.nextPlan;this.nextPlan=null;if(next&&this.active)this.sendPlan(next);
        };
        this.planner.onerror=e=>{
          this.planPending=false;this.planUnavailable=true;this.planner?.terminate();this.planner=null;
          this.env.report?.('Flyover planner fallback: '+e.message);
          const next=this.nextPlan;this.nextPlan=null;this.lastFrame=null;if(next&&this.active)this.sendPlan(next);
          this.requestFrame();
        };
        return true;
      }catch(error){this.planUnavailable=true;this.env.report?.('Flyover planner unavailable: '+error);return false;}
      finally{if(url)URL.revokeObjectURL(url);}
    }
    selectPlan(task) {
      return {visible:this.select(task.frame,1,LIMITS.visible,null),ahead:this.select(task.frame,1,LIMITS.visible,task.ahead),
        ring:task.moving?[]:this.select(task.frame,LIMITS.ring,LIMITS.visible+LIMITS.preload,null),
        idle:task.moving?[]:this.select(task.frame,2.5,96,null)};
    }
    sendPlan(task) {
      if(this.ensurePlanner()){
        if(this.planPending){this.nextPlan=task;return;}
        this.planPending=true;this.planner.postMessage(task);
      }else this.applyPlan(task,this.selectPlan(task));
    }
    // Purpose/Invocation: latest-camera detail-first scheduling, centre priority and next-zoom preparation.
    // Contract: defer fine tiles only when a ready ancestor covers them during rapid motion; settle reloads them.
    // Visual: keep coverage while moving and restore detail when settled. Verification: real-camera demand checks.
    plan(frame,now,settled=false) {
      const old=this.lastFrame;
      if(old&&now-this.lastPlan<32)return;
      if(old&&Math.abs(wrap(old.cx-frame.cx))<frame.heightWorld*0.00002&&Math.abs(old.cyUp-frame.cyUp)<frame.heightWorld*0.00002&&
        Math.abs(old.heightWorld-frame.heightWorld)<frame.heightWorld*0.00004&&Math.abs(old.pitch-frame.pitch)<0.0001&&
        Math.abs(old.rotation-frame.rotation)<0.0001&&old.width===frame.width&&old.height===frame.height)return;
      this.lastFrame=frame;this.lastPlan=now;
      if(this.move){const dt=(now-this.move.time)/1000;if(dt>0&&dt<.5){
        this.velocity[0]=this.velocity[0]*.6+.4*wrap(frame.cx-this.move.x)/dt;
        this.velocity[1]=this.velocity[1]*.6+.4*(frame.cyUp-this.move.y)/dt;
      }else this.velocity=[0,0];}
      this.move={x:frame.cx,y:frame.cyUp,time:now};
      const ahead=this.velocity.map(v=>Math.max(-3*frame.distance,Math.min(3*frame.distance,v*LIMITS.ahead)));
      const moving=!settled&&Math.hypot(...this.velocity)>frame.distance*.25;
      clearTimeout(this.settleTimer);this.settleTimer=0;
      if(moving)this.settleTimer=setTimeout(()=>{this.settleTimer=0;if(this.active&&this.lastFrame===frame){this.lastFrame=null;this.plan(frame,performance.now(),true);}},300);
      this.sendPlan({frame,now,ahead,moving,epoch:this.planEpoch});
    }
    applyPlan(task,selection) {
      const {frame,moving}=task;
      const distance=k=>{const n=2**k.z;return Math.hypot(wrap((k.x+.5)/n-frame.cx),1-(k.y+.5)/n-frame.cyUp);};
      this.visible=selection.visible.sort((a,b)=>distance(a)-distance(b));
      this.stats.cacheHits+=this.visible.filter(k=>this.tiles.get(keyOf(k))?.ready).length;
      const parents=new Map();for(const k of this.visible){let p=k;for(let i=0;i<3&&p.z>13;i++){p=parentOf(p);parents.set(keyOf(p),p);}}
      const zoomIn=this.visible.filter(k=>k.z<20&&!this.empty.has(keyOf(k))).slice(0,6).flatMap(k=>[
        {z:k.z+1,x:k.x*2,y:k.y*2},{z:k.z+1,x:k.x*2+1,y:k.y*2},
        {z:k.z+1,x:k.x*2,y:k.y*2+1},{z:k.z+1,x:k.x*2+1,y:k.y*2+1}]);
      const preload=selection.ahead.concat(zoomIn,selection.ring);
      const wanted=new Map();let rank=0;
      for(const k of this.visible){
        let p=k,covered=false;for(let i=0;i<3&&p.z>13;i++){p=parentOf(p);if(this.tiles.get(keyOf(p))?.ready){covered=true;break;}}
        if(moving&&covered&&!this.tiles.get(keyOf(k))?.ready)continue;
        wanted.set(keyOf(k),{k,tier:0,rank:rank++});
      }
      for(const k of [...parents.values()].sort((a,b)=>b.z-a.z))if(!wanted.has(keyOf(k)))wanted.set(keyOf(k),{k,tier:1,rank:rank++});
      let extra=0;for(const k of preload){const id=keyOf(k);if(!wanted.has(id)&&extra++<LIMITS.preload)wanted.set(id,{k,tier:2,rank:rank++});}
      this.wanted=wanted;this.env.plan([...wanted.keys()]);
      const deep=zoomIn.filter(k=>k.z<20).flatMap(k=>[{z:k.z+1,x:k.x*2,y:k.y*2},{z:k.z+1,x:k.x*2+1,y:k.y*2},
        {z:k.z+1,x:k.x*2,y:k.y*2+1},{z:k.z+1,x:k.x*2+1,y:k.y*2+1}]);
      this.idleKeys=[...new Set(deep.concat(selection.idle).map(keyOf))].filter(id=>!wanted.has(id)).slice(0,96);this.idleSent=false;
      for(const [id,p] of this.pending)if(!wanted.has(id))p.controller.abort();
      for(const id of this.empty)if(!wanted.has(id)){this.empty.delete(id);this.emptyUntil.delete(id);}
      for(const id of this.failures.keys())if(!wanted.has(id))this.failures.delete(id);
      this.cancelJobs();
      this.requestFrame();
    }
    // Purpose/Invocation: reuse complete cached descendants when zooming out, as in the Google renderer.
    // Contract: require every child branch ready or proven empty before substituting; else retain parent coverage.
    // Visual: keep fine detail already on the GPU while replacement tiles load. Verification: real tile cache checks.
    drawList() {
      const chosen=new Map();
      const children=k=>[{z:k.z+1,x:k.x*2,y:k.y*2},{z:k.z+1,x:k.x*2+1,y:k.y*2},
        {z:k.z+1,x:k.x*2,y:k.y*2+1},{z:k.z+1,x:k.x*2+1,y:k.y*2+1}];
      const ready=k=>this.tiles.get(keyOf(k))?.ready,done=k=>ready(k)||this.empty.has(keyOf(k));
      for(const k of this.visible){let p=k,t=this.tiles.get(keyOf(p));
        if(this.empty.has(keyOf(k)))continue;
        if(!t?.ready){const c=children(k),fine=c.flatMap(child=>done(child)?[child]:children(child));
          if(fine.every(done)){for(const child of fine)if(ready(child)){const tile=this.tiles.get(keyOf(child));chosen.set(tile.id,tile);}continue;}}
        for(let i=0;!t?.ready&&i<3&&p.z>13;i++){p=parentOf(p);t=this.tiles.get(keyOf(p));}
        if(t?.ready)chosen.set(t.id,t);
      }
      return [...chosen.values()].filter(t=>{let p=t.key;for(let i=0;i<3&&p.z>13;i++){p=parentOf(p);if(chosen.has(keyOf(p)))return false;}return true;});
    }
    pump() {
      if(!this.active)return;
      const now=performance.now();
      for(const [id,until] of this.emptyUntil)if(until<=now){this.emptyUntil.delete(id);this.empty.delete(id);}
      for(const [id,item] of this.wanted){
        if(this.pending.size>=LIMITS.requests)break;
        if(this.tiles.get(id)?.ready||this.pending.has(id)||this.empty.has(id)||(this.failures.get(id)||0)>now)continue;
        const entry={id,key:item.k,generation:this.generation,controller:new AbortController(),tile:null};this.pending.set(id,entry);
        this.load(entry).catch(error=>{
          if(entry.tile&&!entry.tile.ready){if(this.tiles.get(id)===entry.tile)this.tiles.delete(id);this.retired.push(entry.tile);}
          if(error.name!=='AbortError'&&this.valid(entry)){
            this.failures.set(id,performance.now()+5000);this.env.error(String(error.message||error));
            if(!this.retryTimer)this.retryTimer=setTimeout(()=>{this.retryTimer=0;this.requestFrame();},5000);
          }
        }).finally(()=>{if(this.pending.get(id)===entry)this.pending.delete(id);this.requestFrame();});
      }
      // Re-arm the next outstanding retry even if an earlier retry succeeded and the camera is stationary.
      const next=Math.min(...[...this.failures,...this.emptyUntil].filter(([id,time])=>this.wanted.has(id)&&time>now).map(([,time])=>time));
      if(Number.isFinite(next)&&!this.retryTimer)this.retryTimer=setTimeout(()=>{this.retryTimer=0;this.requestFrame();},next-now);
    }
    reserve(gl,bytes) {
      if(bytes>LIMITS.gpu)throw new GpuBudgetError('Flyover tile exceeds available GPU cache');
      const protectedKeys=new Set(this.drawList().map(t=>t.id));
      // Preserve replacement underlays only for the current view; a distant previous view cannot pin the entire cache.
      const relevant=t=>this.visible.some(k=>this.related(t,{key:k}));
      for(const t of this.prevDraw)if(relevant(t))protectedKeys.add(t.id);
      for(const [id,under] of this.underOf){const owner=this.tiles.get(id);
        if(owner&&relevant(owner))for(const t of under)protectedKeys.add(t.id);}
      const victims=[...this.tiles.values()].filter(t=>t.ready&&!protectedKeys.has(t.id)).sort((a,b)=>a.used-b.used);
      for(const t of victims){if(this.gpuBytes+bytes<=LIMITS.gpu)break;this.tiles.delete(t.id);this.free(gl,t);}
      if(this.gpuBytes+bytes>LIMITS.gpu)throw new GpuBudgetError('Flyover GPU cache is retaining visible parent coverage');
      this.gpuBytes+=bytes;
    }
    allocate(gl,entry,meta) {
      this.reserve(gl,meta.bytes);
      const tile={id:entry.id,key:entry.key,entry,lat:meta.lat,lon:meta.lon,ground:meta.ground,groups:meta.groups,
        parts:[],splat:null,bytes:meta.bytes,ready:false,used:performance.now(),freed:false};
      entry.tile=tile;this.tiles.set(tile.id,tile);
      return tile;
    }
    makeBuffer(gl,count,stride,color) {
        const vao=gl.createVertexArray(),vbo=gl.createBuffer();gl.bindVertexArray(vao);gl.bindBuffer(gl.ARRAY_BUFFER,vbo);
        gl.bufferData(gl.ARRAY_BUFFER,count*stride,gl.STATIC_DRAW);gl.enableVertexAttribArray(0);gl.vertexAttribPointer(0,3,gl.FLOAT,false,stride,0);
        gl.enableVertexAttribArray(1);gl.vertexAttribPointer(1,color?4:2,color?gl.UNSIGNED_BYTE:gl.FLOAT,color,stride,12);
        return {vao,vbo,count};
    }
    // Purpose: allocate live and staging index buffers without changing the existing 16-byte tree vertex layout.
    // Invocation: load allocates GPU resources on a bounded MapKit render callback.
    // Contract: only the fully uploaded live order belongs to the VAO; both buffers are counted and released.
    // Verification: headless real tile grouped draw used the VAO/IBO; phone GL remains unverified.
    makeSplat(gl,count) {
      const splat=this.makeBuffer(gl,count,16,true);
      splat.nextIbo=gl.createBuffer();gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,splat.nextIbo);
      gl.bufferData(gl.ELEMENT_ARRAY_BUFFER,count*4,gl.DYNAMIC_DRAW);
      splat.ibo=gl.createBuffer();gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,splat.ibo);
      gl.bufferData(gl.ELEMENT_ARRAY_BUFFER,count*4,gl.DYNAMIC_DRAW);
      splat.pending=false;splat.sortedOnce=false;splat.revision=0;splat.sortedCam=null;
      return splat;
    }
    allocatePart(gl,tile,part) {
        if(part.width>gl.getParameter(gl.MAX_TEXTURE_SIZE)||part.height>gl.getParameter(gl.MAX_TEXTURE_SIZE))throw Error('Flyover atlas exceeds GPU texture size');
        const p=this.makeBuffer(gl,part.count,20,false);tile.parts.push(p);p.width=part.width;p.height=part.height;
        return p;
    }
    // Purpose/Invocation: allocate full-resolution donor Y/UV textures or the software RGBA fallback per atlas.
    // Contract: version3 carries the exact colour matrix; mip levels and both planes enter GPU accounting.
    // Visual: preserve atlas detail and colour while avoiding CPU RGB conversion on the hardware path.
    // Verification: actual captured atlas plane rendering and software path; Android hardware execution separate.
    allocateAtlas(gl,tile,p,format,values) {
      p.yuv=format===1;p.matrix=new Float32Array(values.slice(0,9));p.range=new Float32Array(values.slice(9));
      const make=(w,h,internal,external,bpp)=>{
        const texture=gl.createTexture();gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,texture);
        gl.texStorage2D(gl.TEXTURE_2D,1+Math.floor(Math.log2(Math.max(w,h))),internal,w,h);
        gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.LINEAR_MIPMAP_LINEAR);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MAG_FILTER,gl.LINEAR);
        gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE);
        return {texture,w,h,format:external,bpp};
      };
      p.planes=[make(p.width,p.height,p.yuv?gl.R8:gl.RGBA8,p.yuv?gl.RED:gl.RGBA,p.yuv?1:4)];p.texture=p.planes[0].texture;
      if(p.yuv){p.planes.push(make(Math.ceil(p.width/2),Math.ceil(p.height/2),gl.RG8,gl.RG,2));p.uvTexture=p.planes[1].texture;
        const bytes=(w,h,bpp)=>{let n=0;for(;;){n+=w*h*bpp;if(w===1&&h===1)return n;w=Math.max(1,Math.floor(w/2));h=Math.max(1,Math.floor(h/2));}};
        const saved=bytes(p.width,p.height,4)-p.planes.reduce((n,x)=>n+bytes(x.w,x.h,x.bpp),0);
        tile.bytes-=saved;this.gpuBytes-=saved;
      }
    }
    bindAtlas(gl,loc,p) {
      gl.uniform1i(loc.texture,0);gl.uniform1i(loc.textureUv,1);gl.uniform1i(loc.yuv,p.yuv?1:0);
      if(p.yuv){gl.uniformMatrix3fv(loc.yuvM,false,p.matrix);gl.uniform2fv(loc.yuvY,p.range);}
      gl.activeTexture(gl.TEXTURE1);gl.bindTexture(gl.TEXTURE_2D,p.uvTexture||p.texture);
      gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,p.texture);
    }
    async load(entry) {
      const response=await fetch('/__iosmaps/flyover/'+entry.id,{signal:entry.controller.signal,cache:'no-store'});
      if(!this.valid(entry))throw aborted();
      if(response.status===204){this.empty.add(entry.id);this.emptyUntil.set(entry.id,performance.now()+600000);return;}
      if(response.status===409)throw aborted();
      if(!response.ok)throw Error('Flyover tile unavailable (HTTP '+response.status+')');
      if(response.headers.get('X-Flyover-Prepared')==='hit')this.stats.preparedHits++;
      const reader=new TileReader(response,()=>this.valid(entry));
      try {
        const header=new DataView((await reader.read(56)).buffer);
        if(header.getUint32(0,true)!==0x32574c46||header.getUint32(4,true)!==3)throw Error('Unsupported Flyover tile format');
        const count=header.getUint32(32,true),splats=header.getUint32(36,true),groupCount=header.getUint32(40,true),
          flags=header.getUint32(44,true),bytes=header.getUint32(48,true)+header.getUint32(52,true)*4294967296;
        const meta={lat:header.getFloat64(8,true),lon:header.getFloat64(16,true),ground:header.getFloat64(24,true),
          splats,bytes,parts:[],groups:null};
        if(!Number.isFinite(meta.lat)||!Number.isFinite(meta.lon)||!Number.isFinite(meta.ground)||
          !Number.isSafeInteger(bytes)||bytes>LIMITS.gpu||splats*24>bytes||splats%3||flags!==0||
          groupCount>splats/3||groupCount>2048||count>2048)
          throw Error('Invalid Flyover tile metadata');
        meta.groups=new Float32Array(groupCount*6);
        // Height identities use eight bits at z17, expanded by at most8 at supported z20: at most2048 parts.
        const info=new DataView((await reader.read(count*12)).buffer);
        for(let i=0;i<count;i++){const p={count:info.getUint32(i*12,true),width:info.getUint32(i*12+4,true),height:info.getUint32(i*12+8,true)};
          if(!p.width||!p.height||p.count%3||p.count*20>bytes||p.width*p.height*4>bytes)throw Error('Invalid Flyover part metadata');meta.parts.push(p);}
        const groupInfo=new DataView((await reader.read(groupCount*24)).buffer);let next=0;
        for(let i=0;i<groupCount;i++){
          for(let j=0;j<6;j++)meta.groups[i*6+j]=groupInfo.getFloat32(i*24+j*4,true);
          const g=meta.groups,at=i*6,first=g[at+2],length=g[at+3];
          if(!Number.isFinite(g[at])||g[at]<=0||!Number.isFinite(g[at+1])||g[at+1]<=0||
            !Number.isInteger(first)||first!==next||!Number.isInteger(length)||length<=0||length%3||
            length>splats-next||!Number.isFinite(g[at+4])||!Number.isFinite(g[at+5])||g[at+4]>g[at+5])
            throw Error('Invalid Flyover splat group');
          next+=length;
        }
        if(next!==splats)throw Error('Incomplete Flyover splat groups');
        const tile=await this.enqueue(entry,0,gl=>this.allocate(gl,entry,meta));
        const uploadBuffer=async(part,stride)=>{
          const total=part.count*stride,step=Math.floor(LIMITS.chunk/stride)*stride;
          for(let offset=0;offset<total;offset+=step){const data=await reader.read(Math.min(step,total-offset));
            await this.enqueue(entry,data.byteLength,gl=>{gl.bindBuffer(gl.ARRAY_BUFFER,part.vbo);gl.bufferSubData(gl.ARRAY_BUFFER,offset,data);});}
        };
        for(const part of meta.parts){
          const p=await this.enqueue(entry,0,gl=>this.allocatePart(gl,tile,part));
          await uploadBuffer(p,20);
          const atlas=new DataView((await reader.read(48)).buffer),format=atlas.getUint32(0,true);
          const values=Array.from({length:11},(_,i)=>atlas.getFloat32(4+i*4,true));
          if(format>1||values.some(v=>!Number.isFinite(v))||(format===1&&values[10]<=0))throw Error('Invalid atlas plane metadata');
          await this.enqueue(entry,0,gl=>this.allocateAtlas(gl,tile,p,format,values));
          for(const plane of p.planes){const rows=Math.max(1,Math.floor(LIMITS.chunk/(plane.w*plane.bpp)));
          for(let y=0;y<plane.h;y+=rows){const height=Math.min(rows,plane.h-y),data=await reader.read(plane.w*height*plane.bpp);
            await this.enqueue(entry,data.byteLength,gl=>{
              gl.bindBuffer(gl.PIXEL_UNPACK_BUFFER,null);gl.pixelStorei(gl.UNPACK_ALIGNMENT,1);gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL,false);
              gl.pixelStorei(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL,false);gl.pixelStorei(gl.UNPACK_ROW_LENGTH,0);
              gl.pixelStorei(gl.UNPACK_SKIP_ROWS,0);gl.pixelStorei(gl.UNPACK_SKIP_PIXELS,0);
              gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,plane.texture);
              gl.texSubImage2D(gl.TEXTURE_2D,0,0,y,plane.w,height,plane.format,gl.UNSIGNED_BYTE,data);
            });
          }
          await this.enqueue(entry,0,gl=>{gl.bindTexture(gl.TEXTURE_2D,plane.texture);gl.generateMipmap(gl.TEXTURE_2D);});}
        }
        if(meta.splats){
          tile.splat=await this.enqueue(entry,0,gl=>this.makeSplat(gl,meta.splats));
          const worker=this.ensureSorter();
          if(worker)this.sorter.postMessage({kind:'begin',id:tile.id,vertices:meta.splats,groups:Array.from(meta.groups)});
          const total=meta.splats*16,step=Math.floor(LIMITS.chunk/48)*48;
          for(let offset=0;offset<total;offset+=step){const data=await reader.read(Math.min(step,total-offset));
            await this.enqueue(entry,data.byteLength,gl=>{gl.bindBuffer(gl.ARRAY_BUFFER,tile.splat.vbo);
              gl.bufferSubData(gl.ARRAY_BUFFER,offset,data);});
            if(worker)this.sorter.postMessage({kind:'chunk',id:tile.id,offset,bytes:data.buffer},[data.buffer]);
          }
        }
        if(!this.valid(entry))throw aborted();
        tile.ready=true;tile.used=performance.now();this.failures.delete(entry.id);this.env.recovered();this.requestFrame();
      }finally{await reader.close();}
    }
    uploads(gl) {
      const start=performance.now();let bytes=0;
      this.jobs.sort((a,b)=>(this.wanted.get(a.entry.id)?.rank??Infinity)-(this.wanted.get(b.entry.id)?.rank??Infinity));
      while(this.jobs.length&&performance.now()-start<LIMITS.uploadMs){
        const job=this.jobs[0];if(bytes+job.bytes>LIMITS.uploadBytes)break;
        this.jobs.shift();this.readyBytes-=job.bytes;
        if(!this.valid(job.entry)){job.reject(aborted());continue;}
        try{const result=job.run(gl);job.resolve(result);bytes+=job.bytes;this.stats.uploads++;}catch(error){job.reject(error);}
      }
      this.stats.uploadedBytes+=bytes;this.stats.uploadMs+=performance.now()-start;
      if(this.jobs.length)this.requestFrame();
    }
    uniformTile(gl,loc,frame,tile) {
      const t=this.tileTransform(frame,tile);
      gl.uniform2f(loc.off,t.offX,t.offY);gl.uniform1f(loc.scale,t.scale);
      if(loc.ground)gl.uniform1f(loc.ground,t.ground);
      return t;
    }
    tileTransform(frame,tile) {
      const yUp=1-(1-Math.log(Math.tan(Math.PI/4+tile.lat*Math.PI/360))/Math.PI)/2;
      const scale=1/(40075016.686*Math.cos(tile.lat*Math.PI/180));
      return {offX:wrap((tile.lon+180)/360-frame.cx),offY:yUp-frame.cyUp,
        scale,ground:tile.ground-frame.datum,offZ:(tile.ground-frame.datum)*scale};
    }
    // Purpose: keep every tile at one ellipsoid-height origin so adjacent roofs do not step.
    // Invocation: grouped render after selecting visible or stand-in tiles.
    // Contract: reselect only after the datum-distance threshold; empty view keeps prior datum.
    // Verification: source and one-tile headless draw; multi-tile phone continuity unverified.
    latchDatum(frame,tiles) {
      const latitude=Math.atan(Math.sinh(Math.PI*(2*frame.cyUp-1)))*180/Math.PI,longitude=frame.cx*360-180;
      const mLon=111320*Math.cos(latitude*Math.PI/180);
      const moved=Math.hypot((latitude-this.datumLat)*111320,wrap((longitude-this.datumLon)/360)*360*mLon);
      const relatch=Math.max(0,this.env.tune?.('DATUM_RELATCH_M',5000)??5000);
      if(Number.isFinite(this.datum)&&moved<relatch){frame.datum=this.datum;return;}
      let best=null,score=Infinity;
      for(const tile of tiles){
        const meters=40075016.686*Math.cos(latitude*Math.PI/180)/2**tile.key.z;
        const candidate=Math.hypot((tile.lat-latitude)*111320,wrap((tile.lon-longitude)/360)*360*mLon)/meters-tile.key.z*.001;
        if(candidate<score){score=candidate;best=tile;}
      }
      if(best){this.datum=best.ground;this.datumLat=latitude;this.datumLon=longitude;}
      frame.datum=Number.isFinite(this.datum)?this.datum:0;
    }
    related(a,b) {
      const c=a.key.z<=b.key.z?a.key:b.key,f=a.key.z<=b.key.z?b.key:a.key,shift=f.z-c.z;
      return f.x>>shift===c.x&&f.y>>shift===c.y;
    }
    // Purpose: keep the previously visible geometry beneath each replacement until its fade completes.
    // Invocation: one advanced frame after drawList; old entries clip to the new tile's square.
    // Contract: settled, clipped old, then fading new; underlay tiles stay eviction-protected.
    // Verification: source ordering ported from the approved test/Google draw path; phone visuals unverified.
    drawEntries(tiles,now) {
      const fadeMs=Math.min(2000,Math.max(0,this.env.tune?.('WEB_FADE_MS',250)??250));
      if(!this.advancedSeen){for(const t of tiles)this.shownAt.set(t.id,now-fadeMs);this.prevDraw=tiles;this.advancedSeen=true;}
      const current=new Set(tiles.map(t=>t.id));
      for(const t of tiles)if(!this.shownAt.has(t.id)){
        this.shownAt.set(t.id,now);this.underOf.set(t.id,this.prevDraw.filter(old=>old.id!==t.id&&this.related(old,t)&&!old.freed));}
      for(const id of this.shownAt.keys())if(!current.has(id)){this.shownAt.delete(id);this.underOf.delete(id);}
      const fading=new Set(tiles.filter(t=>now-this.shownAt.get(t.id)<fadeMs).map(t=>t.id));
      for(const id of this.underOf.keys())if(!fading.has(id))this.underOf.delete(id);
      const entries=[];
      for(const t of tiles)if(!fading.has(t.id))entries.push({tile:t,clip:null,alpha:1});
      for(const t of tiles)if(fading.has(t.id))for(const old of this.underOf.get(t.id)||[])
        entries.push({tile:old,clip:t.key,alpha:1});
      const fadeStart=entries.length;
      for(const t of tiles)if(fading.has(t.id))entries.push({tile:t,clip:null,alpha:Math.max(0,Math.min(1,(now-this.shownAt.get(t.id))/fadeMs))});
      this.prevDraw=tiles;if(fading.size)this.requestFrame();
      return {entries,fadeStart,fading:fading.size};
    }
    setClip(gl,loc,frame,key) {
      if(!key){gl.uniform4f(loc,0,0,0,0);return;}
      const n=2**key.z,x=wrap(key.x/n-frame.cx),y=1-(key.y+1)/n-frame.cyUp;
      gl.uniform4f(loc,x,y,x+1/n,y+1/n);
    }
    camera(frame) {
      const sine=Math.sin(frame.pitch),d=frame.distance;
      return {x:-Math.sin(frame.rotation)*sine*d,y:-Math.cos(frame.rotation)*sine*d,z:Math.cos(frame.pitch)*d,
        pitch:frame.pitch,rotation:frame.rotation,datum:frame.datum};
    }
    // Purpose: order splat height-layer items using VectorKit's camera-plane bucket rule.
    // Invocation: grouped splat pass builds items from all current/fading tile layers.
    // Contract: camera-side plane partitions, distance fallback, front-to-back output; GL reverses for over.
    // Verification: Google sortBucket source and REA evidence read; multi-layer browser/device parity unverified.
    sortBucket(cam,a,lo0,hi) {
      let lo=lo0;
      while(hi-lo>1){
        let pivot=-1,weight=0;
        for(let i=lo;i<hi;i++)if(a[i].weight>weight){weight=a[i].weight;pivot=i;}
        if(pivot<0)return;
        const planes=a[pivot].planes,side=(k,x,y,z)=>planes[4*k]*x+planes[4*k+1]*y+planes[4*k+2]*z+planes[4*k+3];
        const counts=[];
        for(let k=0;k<4;k++){const camNonPos=side(k,cam.x,cam.y,cam.z)<=0;
          let n=0;for(let i=lo;i<hi;i++)if(camNonPos!==(side(k,a[i].cx,a[i].cy,a[i].cz)>0))n++;counts.push(n);}
        const size=hi-lo,mx=n=>Math.max(n,size-n),m0=mx(counts[0]);
        const s0=m0<size?counts[0]:size;let count=m0<size?counts[0]:0,plane=m0<size?0:-1;
        const m1=mx(counts[1]),sel1=m1<s0;if(sel1){count=counts[1];plane=1;}
        const any1=m0>=size?sel1:true,m2=mx(counts[2]),s2=any1?count:size,sel2=m2<s2;
        if(sel2){count=counts[2];plane=2;}
        const any2=m2>=s2?any1:true,m3=mx(counts[3]),s3=any2?count:size;
        if(m3<s3){count=counts[3];plane=3;}
        else if(!any2){const sorted=a.slice(lo,hi).sort((u,v)=>
          (u.cx-cam.x)**2+(u.cy-cam.y)**2+(u.cz-cam.z)**2-
          ((v.cx-cam.x)**2+(v.cy-cam.y)**2+(v.cz-cam.z)**2));
          for(let i=0;i<sorted.length;i++)a[lo+i]=sorted[i];return;}
        const mid=lo+count,camPos=side(plane,cam.x,cam.y,cam.z)>0;
        let i=lo,j=mid;
        while(i!==mid){if((side(plane,a[i].cx,a[i].cy,a[i].cz)>0)===camPos)i++;
          else{const tmp=a[i];a[i]=a[j];a[j]=tmp;j++;}}
        this.sortBucket(cam,a,lo,mid);lo=mid;
      }
    }
    // Purpose: refresh triangle depth order only after a material camera change.
    // Invocation: grouped render after Worker creation and shared-datum selection.
    // Contract: compare tile-relative camera positions (including pan), retain the live order until an atomic swap;
    // thresholds remain available through the renderer's optional tune provider.
    // Verification: one real tile headless Worker sort passed; phone camera-motion performance unverified.
    requestSorts(frame,entries) {
      if(!this.sorter||this.sortUnavailable)return false;
      const cam=this.camera(frame),rel=Math.min(1,Math.max(0,this.env.tune?.('WEB_SORT_REL',.02)??.02)),
        angle=Math.max(0,this.env.tune?.('WEB_SORT_ANGLE_RAD',.02)??.02),
        datumDelta=Math.max(0,this.env.tune?.('WEB_SORT_DATUM_M',1)??1);
      let allReady=true;
      for(const tile of new Set(entries.map(e=>e.tile))){const s=tile.splat;if(!s)continue;
        if(!s.sortedOnce)allReady=false;
        const t=this.tileTransform(frame,tile),old=s.sortedCam;
        const relative={...cam,x:cam.x-t.offX,y:cam.y-t.offY,z:cam.z-t.offZ};
        const distance=Math.hypot(cam.x-t.offX,cam.y-t.offY,cam.z-t.offZ);
        const moved=old?Math.hypot(relative.x-old.x,relative.y-old.y,relative.z-old.z):Infinity;
        if(s.pending||s.sortedOnce&&moved<=rel*distance&&Math.abs(cam.pitch-old.pitch)<angle&&
          Math.abs(cam.rotation-old.rotation)<angle&&Math.abs(cam.datum-old.datum)<datumDelta)continue;
        s.pending=true;s.revision=++this.sortRevision;s.requestCam=relative;
        this.sorter.postMessage({kind:'sort',id:tile.id,revision:s.revision,vp:Array.from(frame.vp),
          offX:t.offX,offY:t.offY,offZ:t.offZ,scale:t.scale});
        this.stats.sortRequests=(this.stats.sortRequests||0)+1;
      }
      return allReady;
    }
    beginQuery(gl,kind,now) {
      if(!this.timer||this.queries.length>=8||now-this.lastQuery<1000)return null;
      const query=gl.createQuery();gl.beginQuery(this.timer.TIME_ELAPSED_EXT,query);return {query,kind};
    }
    endQuery(gl,item) { if(item){gl.endQuery(this.timer.TIME_ELAPSED_EXT);this.queries.push(item);} }
    pollQueries(gl) {
      if(!this.timer)return;
      const disjoint=gl.getParameter(this.timer.GPU_DISJOINT_EXT),keep=[];
      for(const item of this.queries){if(gl.getQueryParameter(item.query,gl.QUERY_RESULT_AVAILABLE)){
        if(!disjoint)this.stats[item.kind]=gl.getQueryParameter(item.query,gl.QUERY_RESULT)/1000000;
        gl.deleteQuery(item.query);
      }else keep.push(item);}this.queries=keep;
    }
    // Purpose: preserve the old direct MapKit pass when the remote switch is off or capability checks fail.
    // Invocation: render chooses this while preparing sorted indices or after an offscreen failure.
    // Contract: same mesh/splat submission and blend order as the published FLW1 renderer; FLW2 extras are ignored.
    // Verification: existing live MapKit source path; new FLW2 fallback requires browser/device checks.
    renderDirect(gl,frame,now,tiles) {
      gl.enable(gl.DEPTH_TEST);gl.depthFunc(gl.LEQUAL);gl.depthMask(true);
      gl.clearDepth(1);gl.clear(gl.DEPTH_BUFFER_BIT);gl.disable(gl.CULL_FACE);gl.disable(gl.BLEND);
      gl.useProgram(this.program);gl.uniformMatrix4fv(this.meshLoc.vp,false,new Float32Array(frame.vp));
      gl.activeTexture(gl.TEXTURE0);gl.uniform1i(this.meshLoc.texture,0);
      const meshQuery=this.beginQuery(gl,'meshMs',now);
      for(const t of tiles){t.used=now;this.uniformTile(gl,this.meshLoc,frame,t);
        for(const p of t.parts){gl.bindVertexArray(p.vao);this.bindAtlas(gl,this.meshLoc,p);gl.drawArrays(gl.TRIANGLES,0,p.count);}}
      this.endQuery(gl,meshQuery);
      gl.useProgram(this.splatProgram);gl.uniformMatrix4fv(this.splatLoc.vp,false,new Float32Array(frame.vp));
      gl.enable(gl.BLEND);gl.blendFuncSeparate(gl.SRC_ALPHA,gl.ONE_MINUS_SRC_ALPHA,gl.ONE,gl.ONE_MINUS_SRC_ALPHA);gl.depthMask(false);
      const splatQuery=this.beginQuery(gl,'splatMs',now);let submitted=0;
      for(const t of tiles)if(t.splat){this.uniformTile(gl,this.splatLoc,frame,t);gl.bindVertexArray(t.splat.vao);gl.drawArrays(gl.TRIANGLES,0,t.splat.count);submitted+=t.splat.count/3;}
      this.endQuery(gl,splatQuery);if(meshQuery||splatQuery)this.lastQuery=now;
      this.stats.submittedSplats=submitted;
    }
    // Purpose: reproduce grouped splat shading and a separate encoded-color resolve without hiding MapKit labels.
    // Invocation: render after remote/capability checks and first Worker index results.
    // Contract: mesh depth is shared with splats. Within each phase, group items use camera-plane order in
    // reverse for GL over; settled, clipped old and fading new phases remain ordered so old stays underneath.
    // The saved host framebuffer receives premultiplied color before its later icon/label passes.
    // Verification: headless real-tile MapKit draw submitted 10,873 splat triangles with zero GL errors;
    // phone pixels and frame timing remain unverified.
    // Purpose/Invocation: resolve old coverage before drawing a fading replacement with independent depth.
    // Contract: reuse the same two targets sequentially, avoiding another full-screen allocation.
    // A zero-alpha new mesh cannot occlude old trees; both completed scenes blend on the saved host framebuffer.
    // Visual/Verification: old trees remain under the incoming tile through the full fade; real parent/child pixels.
    renderAdvanced(gl,frame,now,entries,fadeStart) {
      if(fadeStart>=entries.length){this.renderPhase(gl,frame,now,entries,fadeStart);return;}
      let submitted=0,groups=0;
      if(fadeStart>0){this.renderPhase(gl,frame,now,entries.slice(0,fadeStart),fadeStart);
        submitted=this.stats.submittedSplats;groups=this.stats.groupItems;}
      this.renderPhase(gl,frame,now,entries.slice(fadeStart),0);
      this.stats.submittedSplats+=submitted;this.stats.groupItems+=groups;
    }
    renderPhase(gl,frame,now,entries,fadeStart) {
      const target=this.targets,host=gl.getParameter(gl.DRAW_FRAMEBUFFER_BINDING),viewport=[...gl.getParameter(gl.VIEWPORT)];
      gl.disable(gl.SCISSOR_TEST);gl.colorMask(true,true,true,true);gl.viewport(0,0,target.w,target.h);
      gl.bindFramebuffer(gl.FRAMEBUFFER,target.meshFbo);gl.clearColor(0,0,0,0);gl.clearDepth(1);
      gl.depthMask(true);gl.clear(gl.COLOR_BUFFER_BIT|gl.DEPTH_BUFFER_BIT);
      gl.enable(gl.DEPTH_TEST);gl.depthFunc(gl.LEQUAL);gl.disable(gl.CULL_FACE);gl.disable(gl.BLEND);
      gl.useProgram(this.advancedMesh);gl.uniformMatrix4fv(this.advancedMeshLoc.vp,false,new Float32Array(frame.vp));
      gl.activeTexture(gl.TEXTURE0);gl.uniform1i(this.advancedMeshLoc.texture,0);
      const meshQuery=this.beginQuery(gl,'meshMs',now);
      for(let i=0;i<entries.length;i++){
        if(i===fadeStart){gl.enable(gl.BLEND);gl.blendFunc(gl.ONE,gl.ONE_MINUS_SRC_ALPHA);
          gl.enable(gl.POLYGON_OFFSET_FILL);gl.polygonOffset(-1,-1);}
        const e=entries[i],t=e.tile;t.used=now;
        this.uniformTile(gl,this.advancedMeshLoc,frame,t);
        this.setClip(gl,this.advancedMeshLoc.clip,frame,e.clip);gl.uniform1f(this.advancedMeshLoc.alpha,e.alpha);
        for(const p of t.parts){gl.bindVertexArray(p.vao);this.bindAtlas(gl,this.advancedMeshLoc,p);gl.drawArrays(gl.TRIANGLES,0,p.count);}
      }
      this.endQuery(gl,meshQuery);gl.disable(gl.POLYGON_OFFSET_FILL);gl.disable(gl.BLEND);
      gl.bindFramebuffer(gl.FRAMEBUFFER,target.splatFbo);gl.clearColor(0,0,0,0);gl.clear(gl.COLOR_BUFFER_BIT);
      gl.depthMask(false);gl.enable(gl.BLEND);gl.blendFunc(gl.ONE,gl.ONE_MINUS_SRC_ALPHA);
      gl.useProgram(this.advancedSplat);gl.uniformMatrix4fv(this.advancedSplatLoc.vp,false,new Float32Array(frame.vp));
      const phases=[[],[],[]];
      for(let ei=0;ei<entries.length;ei++){const entry=entries[ei],t=entry.tile;if(!t.splat)continue;
        const items=phases[ei>=fadeStart?2:(entry.clip?1:0)];
        const k=entry.clip||t.key,n=2**k.z,x0=wrap(k.x/n-frame.cx),x1=x0+1/n,
          y0=1-(k.y+1)/n-frame.cyUp,y1=y0+1/n,transform=this.tileTransform(frame,t);
        for(let g=0;g<t.groups.length;g+=6){const z0=(t.groups[g+4]+t.ground-frame.datum)*transform.scale,
          z1=(t.groups[g+5]+t.ground-frame.datum)*transform.scale;
          items.push({entry,tile:t,group:g,cx:(x0+x1)/2,cy:(y0+y1)/2,cz:(z0+z1)/2,
            weight:Math.hypot(x1-x0,y1-y0),planes:[0,1,0,-y0,0,1,0,-y1,1,0,0,-x0,1,0,0,-x1]});}
      }
      const splatQuery=this.beginQuery(gl,'splatMs',now);let submitted=0;
      for(const items of phases){
        if(items.length>1)this.sortBucket(this.camera(frame),items,0,items.length);
        for(let i=items.length-1;i>=0;i--){const item=items[i],t=item.tile,e=item.entry,g=item.group;
          this.uniformTile(gl,this.advancedSplatLoc,frame,t);this.setClip(gl,this.advancedSplatLoc.clip,frame,e.clip);
          gl.uniform1f(this.advancedSplatLoc.alpha,e.alpha);gl.uniform1f(this.advancedSplatLoc.c,t.groups[g]);
          gl.uniform1f(this.advancedSplatLoc.pre,t.groups[g+1]);gl.bindVertexArray(t.splat.vao);
          const first=t.groups[g+2],count=t.groups[g+3];
          // Newly ready geometry keeps its per-layer tree shading while the first Worker order prepares.
          if(t.splat.sortedOnce)gl.drawElements(gl.TRIANGLES,count,gl.UNSIGNED_INT,first*4);
          else gl.drawArrays(gl.TRIANGLES,first,count);
          submitted+=count/3;
        }
      }
      this.endQuery(gl,splatQuery);gl.depthMask(true);
      gl.bindFramebuffer(gl.FRAMEBUFFER,host);gl.viewport(...viewport);gl.disable(gl.DEPTH_TEST);
      gl.useProgram(this.resolveProgram);gl.bindVertexArray(null);
      gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,target.meshTex);gl.uniform1i(this.resolveLoc.mesh,0);
      gl.activeTexture(gl.TEXTURE1);gl.bindTexture(gl.TEXTURE_2D,target.splatTex);gl.uniform1i(this.resolveLoc.splat,1);
      gl.blendFunc(gl.ONE,gl.ONE_MINUS_SRC_ALPHA);
      const resolveQuery=this.beginQuery(gl,'resolveMs',now);
      gl.drawArrays(gl.TRIANGLES,0,3);this.endQuery(gl,resolveQuery);
      if(meshQuery||splatQuery||resolveQuery)this.lastQuery=now;
      this.stats.submittedSplats=submitted;this.stats.groupItems=phases.reduce((n,items)=>n+items.length,0);
    }
    // Purpose: use grouped tree shading and fades when the full-quality path's FBO contract is ready.
    // Invocation: ConsumerMapController's MapKit WebGLLayer render callback on satellite/hybrid 3D.
    // Contract: FBO/shader failures use the direct fallback; pending first sorts retain grouped shading.
    // Every upload and frame uses the latest camera; no new tile switches all existing trees to the old shader.
    // Verification: real MapKit headless GL probes; GitHub build and phone click path remain unverified.
    render(gl,frame,now) {
      if(!this.active)return;
      this.initialize(gl);this.plan(frame,now);this.pump();this.uploads(gl);
      const tiles=this.drawList(),quality=this.env.qualityEnabled?.()===true;
      // Both paths share the height datum, including the first frame while sorted indices are preparing.
      this.latchDatum(frame,tiles);
      const host=gl.getParameter(gl.DRAW_FRAMEBUFFER_BINDING),viewport=[...gl.getParameter(gl.VIEWPORT)];
      let advanced=false,fading=0;
      if(quality&&this.sortUnavailable&&!this.advancedFailed){this.advancedFailed=true;
        this.env.error('Flyover Worker unavailable; using direct path');}
      if(quality&&tiles.length&&!this.advancedFailed&&this.ensureSorter()&&
          this.initializeAdvanced(gl)&&this.ensureTargets(gl,frame)){
        this.latchDatum(frame,tiles);
        const draw=this.drawEntries(tiles,now);fading=draw.fading;
        this.requestSorts(frame,draw.entries);
        {
          try{this.renderAdvanced(gl,frame,now,draw.entries,draw.fadeStart);advanced=true;this.env.recovered();}
          catch(error){this.advancedFailed=true;this.env.error('Flyover grouped draw failed: '+error);
            this.freeTargets(gl);}
        }
      }
      if(!advanced){
        gl.bindFramebuffer(gl.FRAMEBUFFER,host);gl.viewport(...viewport);
        this.renderDirect(gl,frame,now,tiles);
        if(!quality||this.advancedFailed){this.advancedSeen=false;this.shownAt.clear();this.underOf.clear();
          this.prevDraw=tiles;if(this.targets)this.freeTargets(gl);}
        if(!quality&&this.advancedFailed){this.advancedFailed=false;this.env.recovered();}
      }
      // Purpose/Invocation: use genuinely empty loader/upload time to warm disk, without another GPU frame loop.
      // Contract: one bounded native request per plan; hot/low-memory preload0 disables idle work too.
      // Verification: actual-camera plan counts and lifecycle gates; native cache preparation tested separately.
      if(!this.idleSent&&LIMITS.preload>0&&!this.planPending&&!this.pending.size&&!this.jobs.length&&!fading){
        this.idleSent=true;this.env.idle?.(this.idleKeys);
      }
      // Purpose: deliver complete frame metrics through the existing bounded auto-upload path.
      // Contract: one compact JSON record fits the native 300-character cap after its prefixes. Keys are:
      // m mode, t tiles, g groups, s splats, sp/sr sort pending/requests, gm/fm GPU/FBO MB,
      // f fade, um/mm/sm/rm upload/mesh/splat/resolve ms, u uploads, j jobs, p pending.
      // Debug-only collection never runs on release builds; phone delivery unverified.
      if(this.env.debug&&now-this.lastSummary>=2000){this.lastSummary=now;this.pollQueries(gl);
        const seq=++this.summarySeq,ms=x=>Math.round((x||0)*100)/100;
        this.env.report(JSON.stringify({kind:'frame',seq,m:advanced?'grouped':'direct',t:tiles.length,
          g:this.stats.groupItems||0,s:this.stats.submittedSplats,
          sp:[...this.tiles.values()].filter(t=>t.splat?.pending).length,sr:this.stats.sortRequests||0,
          gm:ms(this.gpuBytes/1e6),fm:ms((this.targets?.bytes||0)/1e6),f:fading,
          um:ms(this.stats.uploadMs),mm:ms(this.stats.meshMs),sm:ms(this.stats.splatMs),
          rm:ms(this.stats.resolveMs),u:this.stats.uploads,j:this.jobs.length,p:this.pending.size}));
        this.stats.uploads=0;this.stats.uploadedBytes=0;this.stats.uploadMs=0;this.stats.sortRequests=0;
      }
    }
  }
  window.IosFlyoverRenderer=IosFlyoverRenderer;
})()
""".trimIndent()
