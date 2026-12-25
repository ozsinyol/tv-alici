(() => {
  'use strict';
  const t = (tr,en) => lang === 'tr' ? tr : en;
  const el = (parent,tag,text) => {
    const x = document.createElement(tag);
    if (text != null) x.textContent = text;
    parent.append(x);
    return x;
  };
  el(document.head,'style',`
    .rx{overflow-wrap:anywhere;min-width:0}
    .rx summary{font-weight:700;cursor:pointer;padding:5px 0}
    .rx p,.rx pre{font:inherit;font-size:14px;white-space:pre-wrap;line-height:1.55}
    .rx div,.rx label{display:flex;align-items:center;flex-wrap:wrap;gap:6px;margin:10px 0}
    .rx label{justify-content:space-between;min-height:40px}
    .rx input,.rx select{max-width:100%;min-width:0;font-size:16px}
    .rx select,.rx input:not([type=checkbox]){padding:9px;background:#182334;color:#fff;border:1px solid #435168;border-radius:10px}
    .rx input[type=checkbox]{width:24px;height:24px}
    .rx button{font-size:14px;min-height:40px;width:auto;padding:8px 12px}
    .rx article{border-top:1px solid #8996a54d;margin-top:14px}
    .rx output{display:block;margin:8px 0;color:#9ddcff}
  `);
  function panel(id,title) {
    const x=el(document.getElementById(id),'details');
    x.className='card rx';
    el(x,'summary',title);
    return x;
  }
  function button(parent,title,fn) {
    const b=el(parent,'button',title);
    b.type='button';
    b.onclick=async () => {
      b.disabled=true;
      try { await fn(); } catch(e){ hata(e); } finally { b.disabled=false; }
    };
    return b;
  }
  const cmd=(key,value)=>api('/control?cmd='+key+(value==null?'':'&v='+encodeURIComponent(value)),'POST');
  const set=(k,v)=>cmd('setting',k+':'+v);
  const query=obj=>new URLSearchParams(obj).toString();
  async function transfer(path,body) {
    const r=await fetch('/tools/'+path,{method:body?'PUT':'GET',headers:{'X-Pin':pin()},body,cache:'no-store'});
    if(!r.ok) throw Error(await r.text());
    return r.arrayBuffer();
  }
  const a=panel('gonder',t('Albümler ve oynatma listeleri','Albums and playlists'));
  el(a,'p',t('Dosyalar TV’de saklanır. Albüm seçin veya yeni bir ad yazın.','Files stay on the TV. Choose an album or enter a new name.'));
  const select=el(a,'select'), name=el(a,'input'), files=el(a,'input');
  name.placeholder=t('Albüm adı','Album name');
  name.maxLength=48;
  files.type='file'; files.multiple=true; files.accept='image/*,video/*';
  const progress=el(a,'output');
  button(a,t('Albüme ekle','Add to album'),async()=>{
    const group=name.value.trim(), batch=Array.from(files.files);
    if(!group||!batch.length) throw Error(t('Ad ve dosya seçin','Choose name and files'));
    let n=0;
    try {
      for(const f of batch) {
        progress.textContent=(n+1)+' / '+batch.length+' · '+f.name;
        await upload(group,f,f.type.startsWith('image/')?'photo':'video','');
        n++;
      }
      name.value=''; files.value='';
    } finally {
      progress.textContent=n+' / '+batch.length+' ✓';
      await refresh(group);
    }
  });
  const seconds=el(el(a,'label',t('Slayt süresi (sn)','Slide duration (s)')),'input');
  Object.assign(seconds,{type:'number',min:1,max:120,value:5});
  const bar=el(a,'div');
  button(bar,t('▶ Albümü oynat','▶ Play album'),()=>action('play'));
  for(const [key,label] of Object.entries({prev:'⏮',playpause:'⏯',next:'⏭',stop:'⏹'}))
    button(bar,label,()=>cmd(key)).setAttribute('aria-label',key);
  button(bar,'↻',()=>refresh()).setAttribute('aria-label',t('Yenile','Refresh'));
  const list=el(a,'section');
  list.style.display='block';
  let groups={};
  function upload(album,f,kind,id) {
    return transfer('file?'+query({album,name:f.name,kind,id}),f);
  }
  async function action(op,id='') {
    const album=select.value;
    if(!album) return;
    if(op==='delete'&&!confirm(t('TV’den silinsin mi?','Delete from TV?'))) return;
    await api('/tools/action?'+query({album,op,id,seconds:seconds.value}),'POST');
    if(op!=='play'&&op!=='wall') await refresh(album);
  }
  function render() {
    list.replaceChildren();
    const rows=groups[select.value]||[];
    rows.forEach((item,i)=>{
      const row=el(list,'article');
      el(row,'p',(i+1)+'. '+item.name+' · '+(item.bytes/1048576).toFixed(1)+' MB'+(item.sub?' · SRT':''));
      const buttons=el(row,'div');
      const act=(label,op)=>button(buttons,label,()=>action(op,item.id));
      act('▶','play');
      if(i) act('↑','up');
      if(i+1<rows.length) act('↓','down');
      if(item.photo) act(t('Duvar kâğıdı','Wallpaper'),'wall');
      else {
        const sub=el(row,'input');
        sub.type='file'; sub.accept='.srt'; sub.hidden=true; sub.style.display='none';
        const album=select.value;
        sub.onchange=async()=>{
          if(!sub.files.length) return;
          try { await upload(album,sub.files[0],'srt',item.id); await refresh(album); } catch(e){hata(e);}
        };
        button(buttons,'+ SRT',()=>sub.click());
        if(item.sub) act('− SRT','unsub');
      }
      act(t('Sil','Delete'),'delete');
    });
  }
  async function refresh(group=select.value) {
    groups=JSON.parse(await api('/tools/albums'));
    select.replaceChildren();
    for(const key of Object.keys(groups)) select.add(new Option(key,key));
    if(Object.hasOwnProperty.call(groups,group)) select.value=group;
    name.value=select.value;
    render();
  }
  a.ontoggle=()=>{if(a.open) refresh().catch(hata);};
  select.onchange=()=>{name.value=select.value;render();};

  const s=panel('ayar',t('TV ve cihaz profili','TV and device profile'));
  const device=el(s,'p'), fields={};
  function field(key,title,options) {
    const x=fields[key]=el(el(s,'label',title),options?'select':'input');
    if(options) for(const v of options) x.add(new Option(String(v),v));
    else x.type='checkbox';
    x.onchange=()=>set(key,options?x.value:Number(x.checked)).catch(hata);
  }
  field('profile',t('AirPlay profili','AirPlay profile'),[]);
  field('rotate',t('Döndürme (°)','Rotation (°)'),[0,90,180,270]);
  field('sleep',t('Uyku (dk, 0 kapalı)','Sleep (min, 0 off)'),[0,15,30,60,90,120]);
  for(const [k,label] of Object.entries({
    clock:t('Saat','Clock'),fill:t('Ekranı doldur','Fill screen'),stats:t('İstatistikler','Statistics'),
    wifi:t('Wi-Fi kilidi','Wi-Fi lock'),ipv4:t('Yalnızca IPv4','IPv4 only'),dlna:'DLNA',
    boot:t('Otomatik başlat','Start at boot'),autosync:t('Yerel A/V düzeltmesi','Local A/V correction')
  })) field(k,label);
  el(s,'p',t('Profil ve yansıtma açısı yeniden bağlanınca uygulanır. Ağ değişiklikleri bağlantıyı kesebilir.','Reconnect to apply profile and mirror rotation. Network changes may disconnect the TV.'));
  button(s,t('Duvar kâğıdını sıfırla','Reset wallpaper'),()=>set('resetwall',1));
  const check=button(s,t('Güncellemeyi denetle','Check updates'),()=>set('check',1));
  check.hidden=true;
  window.receiverStatus=d=>{
    const v=d.settings;
    if(!v) return;
    device.textContent=v.device+' · v'+v.version+' · '+v.limit+' · A/V '+v.offset+' ms + ('+v.correction+' ms)';
    check.style.display=v.preview?'none':'inline-block'; check.hidden=!!v.preview;
    if(!fields.profile.options.length) for(const m of v.profiles) fields.profile.add(new Option(m,m));
    for(const [k,x] of Object.entries(fields)){
      if(x===document.activeElement&&x.tagName==='SELECT') continue;
      if(x.type==='checkbox') x.checked=!!v[k]; else x.value=v[k];
    }
  };
  const net=panel('ayar',t('Yerel ağ hız testi','Local network test'));
  el(net,'p',t('Telefon ile TV arasında her yönde 2 MiB ölçer. Yayın kapalıyken deneyin.','Measures 2 MiB each way between phone and TV. Stop streaming first.'));
  const result=el(net,'output');
  button(net,t('Testi başlat','Run test'),async()=>{
    result.textContent='…';
    try{
      const now=()=>performance.now();
      let start=now();
      await cmd('ping');
      const ping=Math.round(now()-start);
      start=now();
      const data=await transfer('speed');
      const rate=()=> (data.byteLength*8/1000/Math.max(1,now()-start)).toFixed(1);
      const down=rate();
      start=now();
      await transfer('speed',data);
      result.textContent='TV → 📱 '+down+' Mbps\n📱 → TV '+rate()+' Mbps · HTTP '+ping+' ms';
    } catch(e){result.textContent=e.message;}
  });
  const history=panel('gunluk',t('Bağlantılar, performans ve hatalar','Connections, performance and errors'));
  const row=el(history,'div'), log=el(history,'pre');
  async function read(){
    const rows=JSON.parse(await api('/tools/reports'));
    log.textContent=rows.reverse().map(r=>new Date(r.time).toLocaleString()+' · v'+r.version+' · '+r.kind+'\n'+r.data).join('\n\n')||t('Kayıt yok','No entries');
  }
  history.ontoggle=()=>{if(history.open)read().catch(hata);};
  button(row,'↻',read);
  button(row,'TXT',async()=>{
    await read();
    const link=el(history,'a');
    link.href=URL.createObjectURL(new Blob([log.textContent],{type:'text/plain;charset=utf-8'}));
    link.download='tv-alici-report.txt'; link.click(); link.remove();
    setTimeout(()=>URL.revokeObjectURL(link.href),30000);
  });
  button(row,t('Temizle','Clear'),async()=>{
    if(confirm(t('Raporlar silinsin mi?','Clear reports?'))){await api('/tools/clear','POST');await read();}
  });
  const releases=panel('guncelle',t('Sürüm geçmişi','Version history'));
  el(releases,'p',t('75 · Albümler, SRT, cihaz profilleri, raporlar, Oyun, Dengeli, Sinema ve DLNA\n74 · IP seçimi\n73 · Wi-Fi kilidi\n72 · Bağlantı tanılama\n71 · Paket işleme\n70 · TXT günlükleri','75 · Albums, SRT, device profiles, reports, Game, Balanced, Cinema and DLNA\n74 · IP selection\n73 · Wi-Fi lock\n72 · Diagnostics\n71 · Packet handling\n70 · TXT logs'));
})();
