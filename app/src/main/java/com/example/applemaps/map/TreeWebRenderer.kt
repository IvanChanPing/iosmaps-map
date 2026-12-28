package com.example.applemaps.map

/**
 * Apple's 3D street trees in the web map's 3D mode (2026-12-28), port of iosmaps-core's tree pass (vk_renderer.cpp drawTrees,
 * landmark_inst.vert, landmark.frag, navcam model_view.rs at fb76e13).
 * Invocation: ConsumerMapController injects this before its adapter; the 3D buildings pass calls render() after its buildings,
 * with the same camera and depth, so trees and buildings hide each other. Never used in 2D or satellite.
 * Tiles: the web map draws its own streets, so only a few street-detail tiles are asked for, for their tree places alone:
 * at most MAX_TILES, nearest first, two at a time, and only when no building tile is waiting. No trees further away. They show
 * over the same zoom range as the 3D buildings.
 * Drawing: each tree's level of detail comes from its own height on the screen (60 / 20 px, nothing under 1.5 px), trees
 * outside the picture are left out, one instanced draw per model and level.
 * The caller saves and restores the GL state. A failure here switches the trees off and leaves the buildings alone.
 */
internal val TREE_WEB_SCRIPT = """
(() => {
  'use strict';
  if (window.IosTreeRenderer) return;
  const MAX_TILES=9, KEEP_TILES=32, LOADS=2, RETRY_MS=30000, FLOATS=7, NOTHING=1.5, FINE=60, MIDDLE=20;
  const hex=(v,o)=>v.getUint32(o+4,true).toString(16).padStart(8,'0')+v.getUint32(o,true).toString(16).padStart(8,'0');
  class IosTreeRenderer {
    constructor(env){this.env=env;this.tiles=new Map();this.models=new Map();this.pending=new Map();this.failed=new Map();
      this.wanted=new Set();this.gl=null;this.program=null;this.errors=0;this.drawn=-1;this.scratch=new Float32Array(4096*FLOATS);}
    stop(){for(const c of this.pending.values())c.abort();this.pending.clear();this.wanted.clear();}
    release(gl){this.stop();
      for(const m of this.models.values())if(m.vao){gl.deleteVertexArray(m.vao);gl.deleteBuffer(m.vbo);gl.deleteBuffer(m.ibo);if(m.texture)gl.deleteTexture(m.texture);}
      this.models.clear();
      if(this.instances)gl.deleteBuffer(this.instances);if(this.program)gl.deleteProgram(this.program);
      this.instances=null;this.program=null;this.gl=null;}
    load(key,path,done){
      if(this.pending.has(key)||this.pending.size>=LOADS)return;
      const failed=this.failed.get(key);if(failed!==undefined&&performance.now()-failed<RETRY_MS)return;
      const controller=new AbortController();this.pending.set(key,controller);
      fetch(path,{signal:controller.signal}).then(r=>{if(!r.ok)throw new Error('HTTP '+r.status);return r.arrayBuffer()})
        .then(b=>{if(controller.signal.aborted)return;done(b);this.failed.delete(key)})
        .catch(e=>{if(e.name==='AbortError')return;this.failed.set(key,performance.now());this.env.report('trees '+key+' fail '+(e&&e.message))})
        .finally(()=>{if(this.pending.get(key)===controller){this.pending.delete(key);this.env.requestFrame()}});
    }
    // "TRE1": groups of one model + material map; x, y, cos, sin, scale x, y, z per tree (street_trees.cpp).
    readPlaces(buffer){
      const v=new DataView(buffer),groups=[];if(v.getUint32(0,true)!==0x31455254)throw new Error('tree places format');
      let at=8;for(let i=v.getUint32(4,true);i>0;i--){const count=v.getUint32(at+16,true);
        groups.push({model:hex(v,at)+'/'+hex(v,at+8),count,data:new Float32Array(buffer,at+24,count*FLOATS)});at+=24+count*FLOATS*4;}
      return groups;
    }
    // "TRM1": one model, all levels of detail in one buffer (street_trees.cpp). Kept in memory until render() uploads it.
    readModel(buffer){
      const v=new DataView(buffer),n=i=>v.getUint32(4*i,true);if(n(0)!==0x314d5254)throw new Error('tree model format');
      const vertices=72,indices=vertices+n(1)*28,atlas=indices+Math.ceil(n(2)/2)*4;
      if(atlas+n(5)!==buffer.byteLength)throw new Error('tree model size');
      return {vertices:new Uint8Array(buffer,vertices,n(1)*28),indices:new Uint16Array(buffer,indices,n(2)),
        atlas:new Uint8Array(buffer,atlas,n(5)),width:n(3),height:n(4),levels:[0,1,2].map(l=>({first:n(12+2*l),count:n(13+2*l)})),vao:null};
    }
    prepare(gl){
      if(this.program&&this.gl===gl)return;
      this.gl=gl;this.models.clear();
      const shader=(type,src)=>{const s=gl.createShader(type);gl.shaderSource(s,src);gl.compileShader(s);
        if(!gl.getShaderParameter(s,gl.COMPILE_STATUS))throw new Error(gl.getShaderInfoLog(s));return s};
      // landmark_inst.vert: ambient 0.62 + sun 0.38 towards east/north/up (-0.35, 0.45, 0.82).
      const vs=shader(gl.VERTEX_SHADER,`#version 300 es
        layout(location=0) in vec3 aPos;layout(location=1) in vec4 aNormal;layout(location=2) in vec4 aColour;layout(location=3) in vec2 aUv;
        layout(location=4) in vec4 iPlace;layout(location=5) in vec3 iScale;
        uniform mat4 uVP;out vec3 vColour;out highp vec2 vUv;out float vTex;
        void main(){
          float c=iPlace.z,s=iPlace.w;vec2 p=aPos.xy*iScale.xy;
          vec3 n=normalize(vec3(c*aNormal.x-s*aNormal.y,s*aNormal.x+c*aNormal.y,aNormal.z));
          vColour=aColour.rgb*(0.62+0.38*max(dot(n,normalize(vec3(-0.35,0.45,0.82))),0.0));vUv=aUv;vTex=aNormal.w;
          gl_Position=uVP*vec4(iPlace.xy+vec2(c*p.x-s*p.y,s*p.x+c*p.y),aPos.z*iScale.z,1.0);
        }`);
      const fs=shader(gl.FRAGMENT_SHADER,`#version 300 es
        precision mediump float;in vec3 vColour;in highp vec2 vUv;in float vTex;uniform sampler2D uAtlas;uniform float uTextured;out vec4 o;
        void main(){vec3 t=textureLod(uAtlas,vUv,0.0).rgb;o=vec4(clamp(vColour*(uTextured>0.5&&vTex>0.5?t:vec3(1.0)),0.0,1.0),1.0);}`);
      const p=gl.createProgram();gl.attachShader(p,vs);gl.attachShader(p,fs);gl.linkProgram(p);gl.deleteShader(vs);gl.deleteShader(fs);
      if(!gl.getProgramParameter(p,gl.LINK_STATUS))throw new Error(gl.getProgramInfoLog(p));
      this.program=p;this.locations={vp:gl.getUniformLocation(p,'uVP'),atlas:gl.getUniformLocation(p,'uAtlas'),textured:gl.getUniformLocation(p,'uTextured')};
      this.instances=gl.createBuffer();
      this.astc=gl.getExtension('WEBGL_compressed_texture_astc');   // absent: trees keep their colour without the leaf pattern
    }
    upload(gl,m){
      m.vao=gl.createVertexArray();gl.bindVertexArray(m.vao);
      m.vbo=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,m.vbo);gl.bufferData(gl.ARRAY_BUFFER,m.vertices,gl.STATIC_DRAW);
      gl.vertexAttribPointer(0,3,gl.FLOAT,false,28,0);gl.vertexAttribPointer(1,4,gl.BYTE,true,28,12);
      gl.vertexAttribPointer(2,4,gl.UNSIGNED_BYTE,true,28,16);gl.vertexAttribPointer(3,2,gl.FLOAT,false,28,20);
      gl.bindBuffer(gl.ARRAY_BUFFER,this.instances);
      gl.vertexAttribPointer(4,4,gl.FLOAT,false,FLOATS*4,0);gl.vertexAttribPointer(5,3,gl.FLOAT,false,FLOATS*4,16);
      gl.vertexAttribDivisor(4,1);gl.vertexAttribDivisor(5,1);for(let i=0;i<6;i++)gl.enableVertexAttribArray(i);
      m.ibo=gl.createBuffer();gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,m.ibo);gl.bufferData(gl.ELEMENT_ARRAY_BUFFER,m.indices,gl.STATIC_DRAW);
      if(this.astc&&m.atlas.length){
        m.texture=gl.createTexture();gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,m.texture);gl.bindBuffer(gl.PIXEL_UNPACK_BUFFER,null);
        gl.compressedTexImage2D(gl.TEXTURE_2D,0,this.astc.COMPRESSED_RGBA_ASTC_8x8_KHR,m.width,m.height,0,m.atlas);
        for(const [k,v] of [[gl.TEXTURE_MIN_FILTER,gl.LINEAR],[gl.TEXTURE_MAG_FILTER,gl.LINEAR],[gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE],[gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE]])gl.texParameteri(gl.TEXTURE_2D,k,v);
      }
      m.vertices=m.indices=m.atlas=null;
    }
    // Tiles of level z whose ground is in the picture, nearest to the middle first.
    visible(f,z){
      const n=1<<z,vp=f.vp,out=[],reach=Math.min(Math.ceil((2.3*f.distance+Math.hypot(f.widthWorld,f.heightWorld)/2)*n),6);
      const tx=Math.floor(f.cx*n),ty=Math.floor(f.cy*n);
      for(let y=Math.max(0,ty-reach);y<=Math.min(n-1,ty+reach);y++)for(let x=tx-reach;x<=tx+reach;x++){
        const x0=x/n-f.cx,y0=1-(y+1)/n-f.cyUp,outside=[0,0,0,0,0];
        for(let i=0;i<4;i++){const px=x0+(i&1)/n,py=y0+(i>>1)/n,cx=vp[0]*px+vp[4]*py+vp[12],cy=vp[1]*px+vp[5]*py+vp[13],w=vp[3]*px+vp[7]*py+vp[15];
          if(cx<-w)outside[0]++;if(cx>w)outside[1]++;if(cy<-w)outside[2]++;if(cy>w)outside[3]++;if(w<=0)outside[4]++;}
        if(outside.includes(4))continue;
        out.push({z,x:((x%n)+n)%n,y,x0,y0,size:1/n,away:Math.hypot(x0+0.5/n,y0+0.5/n)});
      }
      return out.sort((a,b)=>a.away-b.away).slice(0,MAX_TILES);
    }
    key(t){return t.z+'/'+t.x+'/'+t.y}
    // Loaded places for a wanted tile, else those of the other level at the same spot until it arrives (never both).
    pieces(t){
      const own=this.tiles.get(this.key(t));if(own)return [{t,groups:own}];
      if(t.z===16){
        const right=t.x&1,up=1-(t.y&1),groups=this.tiles.get('15/'+(t.x>>1)+'/'+(t.y>>1));
        return groups?[{t:{x0:t.x0-right*t.size,y0:t.y0-up*t.size,size:t.size*2},groups,quarter:[right,up]}]:[];
      }
      const out=[];
      for(let i=0;i<4;i++){const right=i&1,up=i>>1,groups=this.tiles.get('16/'+(t.x*2+right)+'/'+(t.y*2+1-up));
        if(groups)out.push({t:{x0:t.x0+right*t.size/2,y0:t.y0+up*t.size/2,size:t.size/2},groups});}
      return out;
    }
    render(gl,f,buildingsBusy){
      if(this.errors>=3)return;
      try{this.draw(gl,f,buildingsBusy)}catch(e){this.errors++;this.env.report('trees error '+(e&&e.message))}
    }
    draw(gl,f,buildingsBusy){
      const Z15=1<<15;   // the buildings pass already stops when zoomed out beyond four zoom-15 tiles of height
      this.prepare(gl);
      const tiles=this.visible(f,f.heightWorld>1/Z15?15:16);
      this.wanted=new Set(tiles.map(t=>this.key(t)));
      for(const [k,c] of this.pending)if(!k.startsWith('model ')&&!this.wanted.has(k)){c.abort();this.pending.delete(k);}
      for(const k of this.failed.keys())if(!k.startsWith('model ')&&!this.wanted.has(k))this.failed.delete(k);
      const vp=f.vp,focal=Math.hypot(vp[1],vp[5],vp[9]),wide=Math.hypot(vp[0],vp[4],vp[8]),lists=new Map(),missing=new Set();
      for(const t of tiles)for(const {t:p,groups,quarter} of this.pieces(t))for(const g of groups){
        const model=this.models.get(g.model);if(!model){missing.add(g.model);continue;}
        let list=lists.get(model);if(!list)lists.set(model,list=[[],[],[]]);
        const d=g.data;
        for(let i=0;i<d.length;i+=FLOATS){
          if(quarter&&((d[i]>=0.5?1:0)!==quarter[0]||(d[i+1]>=0.5?1:0)!==quarter[1]))continue;
          const x=p.x0+d[i]*p.size,y=p.y0+d[i+1]*p.size,up=d[i+6]*p.size,w=vp[3]*x+vp[7]*y+vp[15],r=1.5*Math.max(d[i+4],d[i+5],d[i+6])*p.size;
          if(w<=f.near)continue;
          const cx=vp[0]*x+vp[4]*y+vp[12],cy=vp[1]*x+vp[5]*y+vp[13];
          if(Math.abs(cx)>w+r*(wide+1)||Math.abs(cy)>w+r*(focal+1))continue;
          const pixels=up*focal*f.height/2/w;if(!(pixels>=NOTHING))continue;
          list[pixels>=FINE?0:pixels>=MIDDLE?1:2].push(x,y,d[i+2],d[i+3],d[i+4]*p.size,d[i+5]*p.size,up);
        }
      }
      let drawn=0;
      gl.useProgram(this.program);gl.uniformMatrix4fv(this.locations.vp,false,new Float32Array(vp));gl.uniform1i(this.locations.atlas,0);
      for(const [model,levels] of lists){
        if(!model.vao)this.upload(gl,model);
        gl.bindVertexArray(model.vao);gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,model.texture||null);
        gl.uniform1f(this.locations.textured,model.texture?1:0);
        levels.forEach((list,l)=>{
          if(!list.length||!model.levels[l].count)return;
          if(list.length>this.scratch.length)this.scratch=new Float32Array(list.length*2);
          this.scratch.set(list);
          gl.bindBuffer(gl.ARRAY_BUFFER,this.instances);gl.bufferData(gl.ARRAY_BUFFER,this.scratch,gl.STREAM_DRAW,0,list.length);
          gl.drawElementsInstanced(gl.TRIANGLES,model.levels[l].count,gl.UNSIGNED_SHORT,model.levels[l].first*2,list.length/FLOATS);
          drawn+=list.length/FLOATS;
        });
      }
      if(drawn!==this.drawn){this.drawn=drawn;this.env.report('trees drawn='+drawn+' tiles='+tiles.length+' z='+(tiles[0]?tiles[0].z:0));}
      for(const m of missing)this.load('model '+m,'/__iosmaps/treemodel/'+m,b=>this.models.set(m,this.readModel(b)));
      if(buildingsBusy)return;
      for(const t of tiles){const k=this.key(t),groups=this.tiles.get(k);
        if(groups){this.tiles.delete(k);this.tiles.set(k,groups);continue;}   // most recently used last
        this.load(k,'/__iosmaps/trees/'+k,b=>{this.tiles.set(k,this.readPlaces(b));
          for(const old of this.tiles.keys()){if(this.tiles.size<=KEEP_TILES)break;if(!this.wanted.has(old))this.tiles.delete(old);}});}
    }
  }
  window.IosTreeRenderer=IosTreeRenderer;
})()
""".trimIndent()
