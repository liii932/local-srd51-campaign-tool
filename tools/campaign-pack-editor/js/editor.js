(() => {
  'use strict';
  const C = PackContract, P = PackPanels, icon = packIcon;
  const {act, escape, options, label, isUnit} = P;
  const $ = selector => document.querySelector(selector);
  const props = $('#properties'), tree = $('#tree'), dialog = $('dialog');
  const general = () => ({kind:'pack',index:0});
  const at = (kind,index) => ({kind,index});
  const initialFolds = ['nodes','links','cell'];
  let editor, selection, sceneIndex, folded, filename, sample, draftMode;
  let tool, routeStart, lastScene, panel = '', monster = 'monster.wolf';
  let entries = [], hover = {}, pending = false, reading = false, timer;
  let savedLayout, exportedPack;
  const pack = () => editor.pack;
  const local = () => pack().scenes[sceneIndex];
  const home = () => pack().scenes.findIndex(s=>s.key===pack().openingScene);
  const changed = () => pending || (exportedPack ? exportedPack !== C.preview(pack()) ||
    JSON.stringify(editor.positions)!==savedLayout : editor.dirty);
  const map = PackMap.create($('canvas'), {
    select: sel => attempt(()=>{
      if (tool==='route' && sel.kind==='nodes') {
        if (routeStart===null) {
          routeStart = sel.index;
          select(sel, true);
        } else {
          const i = editor.add('links',{from:pack().nodes[routeStart].key,to:pack().nodes[sel.index].key});
          select(at('links',i));
          notify('已创建双向路线');
        }
      } else if (tool!=='route') select(sel);
    }),
    moveUnit: (kind,i,cell)=>attempt(()=>{
      editor.update(kind,i,cell);
      select(at(kind,i));
    }),
    moveNode: (i,point)=>attempt(()=>{
      editor.moveNode(i,point);
      select(at('nodes',i));
    }),
    addNode: point=>attempt(()=>add('nodes',point)),
    paint: cells=>attempt(()=>paint(cells)),
    status: status=>{ hover=status; coordinates(); },
    message: msg=>notify(msg,true)
  });

  function notify(message, bad=false) {
    const toast = $('#toast');
    toast.textContent = message;
    toast.hidden = false;
    toast.classList.toggle('bad',bad);
    clearTimeout(timer);
    timer = setTimeout(()=>{toast.hidden=true;},bad?5200:2600);
  }
  function confirmAction(title, text, button='确定') {
    $('#modalTitle').textContent=title;
    $('#modalText').textContent=text;
    dialog.querySelector('button[value="ok"]').textContent=button;
    dialog.returnValue='cancel';
    dialog.showModal();
    return new Promise(resolve=>dialog.addEventListener('close',()=>resolve(dialog.returnValue==='ok'),{once:true}));
  }
  function mayReplace() {
    return !changed() || confirmAction('替换当前战役包？','尚有未保存的修改。继续会丢弃当前编辑内容及撤销记录。','继续替换');
  }
  function attempt(fn,allowPending=false) {
    if (reading || dialog.open) return;
    if (pending && !allowPending) {
      notify('请先应用或取消属性面板内的修改。',true);
      $('#pending').scrollIntoView({block:'nearest'});
      return;
    }
    try { Promise.resolve(fn()).catch(err=>notify(err.message,true)); }
    catch (err) { notify(err.message,true); }
  }
  function stopTool() {
    tool='select';
    routeStart=null;
  }
  function start(next,file,extra={},example=false) {
    editor=next;
    filename=file;
    sample=example;
    exportedPack=null;
    savedLayout=JSON.stringify(editor.positions);
    lastScene=home();
    sceneIndex=Number.isInteger(extra.sceneIndex) && (extra.sceneIndex===-1 || pack().scenes[extra.sceneIndex]) ? extra.sceneIndex : lastScene;
    selection=sceneIndex>=0 ? at('scenes',sceneIndex) : general();
    folded=new Set(extra.folded ?? initialFolds);
    pending=false;
    panel='';
    stopTool();
    map.setViews(extra.views || null);
    render(true);
    tree.scrollTop=0;
  }
  function select(sel, keepTool=false, reveal=false) {
    if (!keepTool) stopTool();
    selection=sel;
    const {kind,index}=sel;
    if (kind==='nodes' || kind==='links') sceneIndex=-1;
    if (kind==='scenes' || kind==='cell') sceneIndex=index;
    if (isUnit(kind)) sceneIndex=pack().scenes.findIndex(s=>s.key===pack()[kind][index].scene);
    if (local()) lastScene=sceneIndex;
    if (kind!=='cell' && kind!=='pack') folded.delete(kind);
    if (reveal) show('right',true);
    render(true);
    tree.querySelector('.active')?.scrollIntoView({block:'nearest'});
  }
  function selectTool(next) {
    stopTool();
    tool=next;
    if (next==='route' && pack().nodes.length<2) {
      stopTool();
      notify('请先创建两个世界节点。',true);
    }
    renderTools();
    draw();
  }
  function add(kind,point) {
    if (kind==='cell') {
      if (!pack().scenes.length) throw Error('请先创建场景。');
      select(at('scenes',lastScene>=0?lastScene:home()));
      selectTool('hide');
      return;
    }
    if (kind==='links') {
      sceneIndex=-1;
      selection=general();
      render(true);
      selectTool('route');
      return;
    }
    const fields={};
    if (kind==='scenes' && selection.kind==='nodes') fields.node=pack().nodes[selection.index].key;
    if (isUnit(kind) && local()) {
      fields.scene=local().key;
      if (selection.kind==='cell' || point) {
        const {x,y}=point || selection;
        Object.assign(fields,{x,y});
      }
    }
    if (kind==='monsters') {
      fields.ruleKey=monster;
      fields.name=C.monsters[monster]+' '+(pack().monsters.length+1);
    }
    const index=editor.add(kind,fields,kind==='nodes'?point:undefined);
    select(at(kind,index),!!point,!point);
    if (!point) {
      if (kind==='nodes') map.fit();
      if (isUnit(kind)) map.locate(selection);
      props.querySelector('[name=name]')?.select();
    }
    notify('已添加'+label[kind]);
  }
  function paint(cells) {
    if (tool==='monster' || tool==='character') return add(tool+'s',cells[0]);
    const patch = {hide:{hideAllowed:true},block:{blocksSight:true},exit:{withdrawal:true},erase:{erase:true}}[tool] || {cover:tool};
    editor.paint(sceneIndex,cells,patch);
    select({...at('cell',sceneIndex),...cells.at(-1)},true);
  }
  function draw() {
    map.render({pack:pack(),positions:editor.positions,sceneIndex,selection,tool,routeStart});
  }
  function coordinates() {
    $('#zoom').textContent=Math.round((hover.zoom??1)*100)+'%';
    const r=selection.kind==='cell'?selection:isUnit(selection.kind)?pack()[selection.kind][selection.index]:null;
    const point=hover.x!=null?`X ${Math.round(hover.x)}   Y ${Math.round(hover.y)}`:'X —   Y —';
    $('#coords').textContent=point+(r?`    选中 (${r.x}, ${r.y})`:'');
  }

  const actions = [
    ['new','新建','新建空白战役包'],['open','打开','打开本地 JSON (Ctrl+O)'],
    ['save','保存草稿','保存编辑草稿 (Ctrl+S)'],['restore','恢复草稿','从文件恢复编辑草稿'],
    ['undo','','撤销 (Ctrl+Z)'],['redo','','重做 (Ctrl+Y)'],
    ['check','校验','校验战役包'],['export','导出 JSON','导出正式战役包'],['help','','操作帮助']
  ];
  $('#actions').innerHTML=actions.map(([key,text,title])=>act(key,'',key,`title="${title}" aria-label="${title}"`)
    .replace('</button>',`<span>${text}</span></button>`)).join('');
  function renderTools() {
    const buttons = [
      ['select','选择','选择格位，拖动单位或节点 (V)'],['pan','平移','平移画布 (H)，也可按住鼠标中键'],
      ...(!local() ? [['node','节点','点击空白处添加节点','nodes'],['route','路线','依次选择两个节点','links']] :
        [['character','角色','在空格放置角色','characters'],['monster','怪物','选择种类并连续放置','monsters'],
          ['hide','躲藏','绘制允许躲藏格'],['block','遮挡','绘制遮挡视线格'],
          ['cover','掩护','选择掩护等级'],['exit','撤出','设置撤出格'],['erase','擦除','清除格中标记，保留单位']])
    ];
    $('#tools').innerHTML=buttons.map(([key,text,title,symbol])=>{
      if (key==='cover') return `<label class="cover ${P.covers[tool]?'chosen':''}" title="${title}">${icon(key)}
        <select aria-label="掩护画笔" id="cover">
        ${options([['','掩护'],['HALF','半身'],['THREE_QUARTERS','四分之三'],['TOTAL','完全']],P.covers[tool]?tool:'')}</select></label>`;
      return `<button type="button" title="${title}" data-tool="${key}" aria-pressed="${tool===key}">${icon(symbol||key)}<span>${text}</span></button>`;
    }).join('');
    const tip = {route:routeStart===null?'点选起点，再点选终点':'已选 '+(pack().nodes[routeStart]?.name||'起点')+'，请点选终点',
      node:'点击空白处放置新节点',pan:'拖动平移地图',character:'点击空格放置角色',monster:'点击空格连续放置',
      exit:'点击格位设置本场唯一撤出格',erase:'拖动擦除标记和撤出格，保留单位'};
    $('#legend').innerHTML=tool==='select' ? (local() ?
      ['玩家角色','怪物','可躲藏','遮挡视线','掩护','撤出格'].map((t,i)=>`<span><i class="mark m${i}"></i>${t}</span>`).join('') :
      `${icon('pan')} 拖动节点调整布局　·　点选路线可编辑　·　布局只随草稿保存`) :
      `${tool==='monster'?`<select id="monster" aria-label="连续布置怪物种类">${options(Object.entries(C.monsters),monster)}</select>`:''}
       <span>${escape(tip[tool] || '点击或拖动绘制'+(P.covers[tool] || (tool==='hide'?'躲藏格':'遮挡格')))}</span>${act('stop','结束 (Esc)')}`;
  }
  function renderWorkspace() {
    const p=pack();
    const scene=$('#sceneChoice');
    scene.hidden=!local();
    scene.innerHTML=options(p.scenes.map((s,i)=>[i,s.name||'未命名']),sceneIndex);
    $('#modes [data-action=local]').disabled=!p.scenes.length;
    $('#modes [data-action=world]').setAttribute('aria-pressed',!local());
    $('#modes [data-action=local]').setAttribute('aria-pressed',!!local());
    $('#empty').hidden=!!p.nodes.length;
    $('#empty').innerHTML=p.nodes.length?'':`${icon('world')}<h3>从一个世界节点开始</h3>
      <p>先创建地点，再为它添加局部场景和角色。</p>${act('add','新建世界节点','plus','data-kind="nodes" class="primary"')}${act('sample','打开示例')}`;
    renderTools();
    draw();
  }
  function warnings(p) {
    const list=[];
    if (p.openingScene && !p.characters.some(u=>u.scene===p.openingScene))
      list.push({path:'openingScene',message:'初始场景中没有玩家角色。'});
    const start=p.scenes.find(s=>s.key===p.openingScene)?.node;
    const reached=new Set([start]);
    for (let i=0;i<p.nodes.length;i++) for (const {from,to} of p.links) {
      if (reached.has(from)) reached.add(to);
      if (reached.has(to)) reached.add(from);
    }
    if (start) p.nodes.forEach((n,i)=>{
      if (!reached.has(n.key)) list.push({path:`nodes[${i}]`,message:'从起始节点沿路线无法抵达此处。'});
    });
    return list;
  }
  function target(path,p) {
    const m=/^(\w+)\[(\d+)\](?:\.(\w+)(?:\[(\d+)\])?)?/.exec(path);
    if (!m) return general();
    const [,kind,i,key,n]=m;
    if (kind==='scenes' && (key==='observationCells' || key==='withdrawalCell')) {
      const cell=key==='withdrawalCell'?p.scenes[i][key]:p.scenes[i][key]?.[n];
      if (cell) return {...at('cell',+i),x:cell.x,y:cell.y};
    }
    return at(kind,+i);
  }
  function describe(path,p) {
    const {kind,index,x,y}=target(path,p);
    if (kind==='cell') return `${p.scenes[index].name} (${x}, ${y})`;
    const field=P.fieldLabel[path.split('.').at(-1)] || '';
    if (kind==='pack') return label[path] || field || '战役包';
    return `${label[kind]} ${index+1} · ${p[kind][index].name||''} ${field}`;
  }
  function status(p=pack()) {
    const errors=C.validate(p), tips=warnings(p);
    entries=[...errors,...tips];
    const size=C.bytes(C.preview(p));
    const current=changed() || (p!==pack() && C.preview(p)!==C.preview(pack()));
    const layoutOnly=exportedPack && exportedPack===C.preview(p) && !pending;
    $('#saved').textContent=current?(layoutOnly?'● 布局未保存':'● 未保存'):sample?'示例战役包':exportedPack?'已导出':'已就绪';
    $('#saved').classList.toggle('dirty',current);
    $('#filename').textContent=filename;
    $('#filename').title=filename;
    document.title=(current?'* ':'')+filename+' · 战役包编辑器';
    $('#actions [data-action=undo]').disabled=!editor.canUndo;
    $('#actions [data-action=redo]').disabled=!editor.canRedo;
    $('#stats').textContent=`${p.scenes.length} 场景　${p.characters.length} 角色　${p.monsters.length} 怪物`;
    $('#bytes').textContent=(size/1024).toFixed(2)+' / 64 KiB';
    $('#bytes').title=size+' 字节';
    $('#issues').innerHTML=(errors.length ? icon('error')+errors.length+' 个错误' : icon('ok')+'校验通过')+
      (tips.length ? `<span>${tips.length} 个警告</span>` : '')+icon('down');
    $('#issues').classList.toggle('bad',!!errors.length);
    const related=errors.filter(e=>{
      const t=target(e.path,p);
      return t.kind===selection.kind && t.index===selection.index && (t.kind!=='cell'||(t.x===selection.x && t.y===selection.y));
    });
    $('#fieldErrors').textContent=related.map(e=>e.message).join(' ');
    $('#drawer').hidden=!panel;
    if (!panel) return;
    $('#drawerTitle').textContent=panel==='json'?'正式 JSON 预览 · 只读':'离线校验';
    if (panel==='json') {
      $('#report').innerHTML='<pre></pre>';
      $('#report pre').textContent=JSON.stringify(p,null,2);
    } else {
      $('#report').innerHTML=`<p>${errors.length?'请修复错误后再导出。':'格式与初始布置检查通过。'}警告不阻止导出。规则实例化与首存容量由主程序最终确认。</p>`+
        entries.map(({path,message},i)=>`<button data-jump="${i}">${icon(i<errors.length?'error':'warning')}
          <strong>${escape(describe(path,p))}</strong>${escape(message)}</button>`).join('');
    }
  }
  function render(reset=false) {
    const y=props.scrollTop;
    tree.innerHTML=P.tree(pack(),selection,folded);
    props.innerHTML=P.inspector(pack(),selection);
    props.scrollTop=reset?0:y;
    status();
    renderWorkspace();
    coordinates();
  }
  function show(side,visible) {
    document.body.classList.toggle('no-'+side,!visible);
    if (visible && innerWidth<960) document.body.classList.add('no-'+(side==='left'?'right':'left'));
  }
  function layout() {
    show('left',innerWidth>=960);
    show('right',innerWidth>=660);
  }
  for (const width of [660,960]) matchMedia(`(min-width: ${width}px)`).addEventListener('change',layout);
  function timeTravel(direction) {
    if (!editor[direction]()) return;
    const {kind,index}=selection;
    if (kind==='cell' ? !pack().scenes[index] : kind!=='pack' && !pack()[kind][index]) selection=general();
    if (!local()) sceneIndex=-1;
    if (!pack().scenes[lastScene]) lastScene=home();
    select(selection);
  }
  function download(text,name) {
    const url=URL.createObjectURL(new Blob([text],{type:'application/json;charset=utf-8'}));
    const a=document.createElement('a');
    a.href=url;
    a.download=name;
    a.click();
    setTimeout(()=>URL.revokeObjectURL(url),30000);
  }
  function save(draft) {
    const base=Array.from(pack().name.replace(/[\\/:*?"<>|\x00-\x1f]/g,'_').trim() || '我的战役').slice(0,60).join('');
    if (draft) {
      const text=editor.draft({views:map.getViews(),sceneIndex,folded:[...folded]});
      filename=base+'.draft.json';
      download(text,filename);
      editor.markSaved();
      exportedPack=null;
      savedLayout=JSON.stringify(editor.positions);
      notify('已请求下载编辑草稿，可用“恢复草稿”继续编辑。');
    } else {
      if (C.validate(pack()).length) {
        panel='check';
        status();
        notify('还有未解决的错误。可以先保存草稿。',true);
        return;
      }
      const text=C.stringify(pack());
      filename=base+'.json';
      download(text,filename);
      exportedPack=text;
      notify('已请求下载格式 2 战役包。要保留地图布局，请另存草稿。');
    }
    sample=false;
    status();
  }
  function validateExtra(extra, p) {
    const {views,sceneIndex,folded}=extra;
    const badView=views!==undefined && (!Array.isArray(views) || PackMap.decodeViews(views).size!==views.length ||
      views.some(v=>v.key!==null && !p.scenes.some(s=>s.key===v.key)));
    const badScene=sceneIndex!==undefined && (!Number.isInteger(sceneIndex) || sceneIndex < -1 || sceneIndex >= p.scenes.length);
    const badTree=folded!==undefined && (!Array.isArray(folded) || folded.length>Object.keys(label).length ||
      folded.some(k=>typeof k!=='string' || !Object.hasOwn(label,k)));
    if (badView || badScene || badTree) throw Error('草稿中的地图视图、场景或折叠状态无效。');
  }
  async function read(file,draft) {
    if (!file || reading) return;
    reading=true;
    try {
      if (file.size>(draft?2097152:C.MAX_BYTES)) throw Error(draft?'草稿超过 2 MiB。':'战役包超过 64 KiB。请勿选择完整存档。');
      const bytes=new Uint8Array(await file.arrayBuffer());
      const next=PackModel.create();
      let extra={};
      if (draft) {
        extra=next.restore(bytes);
        validateExtra(extra,next.pack);
      } else next.open(bytes);
      if (await mayReplace()) {
        start(next,file.name,extra);
        notify(draft?'已恢复草稿':'已载入战役包');
      }
    } catch (err) {
      await confirmAction('无法打开文件',err.message+'\n\n当前编辑内容已保留。请确认文件类型和格式，不要选择完整存档。','知道了');
    } finally { reading=false; }
  }
  $('#openFile').addEventListener('change',e=>read(e.target.files[0],draftMode));
  function jump(i) {
    const {path}=entries[i];
    const dest=target(path,pack());
    select(dest,false,true);
    map.locate(dest);
    if (dest.kind==='pack' && C.MAX_ROWS[path]) {
      show('left',true);
      folded.delete(path);
      render();
      tree.querySelector(`[data-kind="${path}"]`)?.focus();
    } else {
      const input=props.querySelector(`[name="${path.split('.').at(-1)}"]`);
      if (input) {
        if (input.closest('details')) input.closest('details').open=true;
        input.focus();
      }
    }
  }
  function pairValues() {
    return Object.fromEntries([...props.querySelectorAll('[type=number]')].map(el=>[el.name,el.valueAsNumber]));
  }
  function previewPair() {
    const {kind,index}=selection;
    const fields=pairValues();
    pending=Object.entries(fields).some(([k,v])=>pack()[kind][index][k]!==v);
    $('#pending').hidden=!pending;
    if (pending) {
      let tip='';
      try {
        if (kind==='scenes') {
          tip=editor.resizeImpact(index,fields.width,fields.height);
          if (tip) {
            const names=[...pack().characters,...pack().monsters].filter(u=>u.scene===local().key &&
              u.x<local().width && u.y<local().height && (u.x>=fields.width || u.y>=fields.height)).map(u=>u.name);
            if (names.length) tip+=' 受影响的单位有 '+names.join('、')+'。';
          }
        } else if (props.querySelector('[type=number]:invalid') || fields.x>=local().width || fields.y>=local().height) {
          tip=`坐标须为地图内的整数，X 范围 0–${local().width-1}，Y 范围 0–${local().height-1}。`;
        } else if ([...pack().characters,...pack().monsters].some(u=>u.scene===local().key && u.x===fields.x && u.y===fields.y)) {
          tip='此格已有单位，请另选空格。';
        }
      } catch (err) { tip=err.message; }
      $('#pending p').textContent=tip;
    }
    props.querySelectorAll('input:not([type=number]), select').forEach(el=>el.disabled=pending);
    status();
  }
  props.addEventListener('input',e=>{
    const el=e.target;
    if (el.type==='number') previewPair();
    if (el.name==='name') {
      const p=structuredClone(pack());
      (selection.kind==='pack'?p:p[selection.kind][selection.index]).name=el.value.normalize('NFC');
      status(p);
    }
  });
  props.addEventListener('change',e=>{
    const el=e.target;
    if (el.type==='number') return;
    const key=el.name, {kind,index}=selection;
    const value=el.type==='checkbox'?el.checked:el.value;
    try {
      if (kind==='cell') editor.paint(index,[selection],{[key]:value});
      else {
        const fields={[key]:key==='name'?value.normalize('NFC'):value};
        if (key==='raceKey') fields.subraceKey=undefined;
        if (key==='subraceKey' && !value) fields.subraceKey=undefined;
        editor.update(kind,index,fields);
      }
      if (key==='name' || key==='key') {
        // Keep the clicked control in place during blur, so the first click still reaches it.
        const item=kind==='pack'?pack():pack()[kind][index];
        el.value=item[key];
        $('#objectName').title=$('#objectName').textContent=item.name || '未命名';
        // Renaming may also change route and marker labels. Keep every button mounted
        // until pointerup, including the next action the DM clicked to leave this field.
        const staged=document.createElement('div');
        staged.innerHTML=P.tree(pack(),selection,folded);
        const rows=staged.querySelectorAll('[data-go]');
        tree.querySelectorAll('[data-go]').forEach((row,i)=>{
          row.title=rows[i].title;
          for (const selector of ['.cut','.token']) {
            const text=row.querySelector(selector);
            if (text) text.textContent=rows[i].querySelector(selector).textContent;
          }
        });
        status();
        draw();
        if (kind==='scenes' && local()) $('#sceneChoice').selectedOptions[0].textContent=item.name||'未命名';
      } else if (key==='scene') {
        select(selection);
        map.locate(selection);
      } else render();
    } catch (err) {
      notify(err.message,true);
      if (key==='key') el.value=pack()[kind][index].key;
      else render();
    }
  });
  async function run(action,btn) {
    const {kind,index}=selection;
    switch (action) {
      case 'new':
      case 'sample':
        if (await mayReplace()) {
          if (action==='new') start(PackModel.create(),'未命名战役.json');
          else start(PackModel.create(packSample),packSample.name+'.json',{},true);
        }
        break;
      case 'open':
      case 'restore':
        draftMode=action==='restore';
        $('#openFile').value='';
        $('#openFile').click();
        break;
      case 'save': case 'export': save(action==='save'); break;
      case 'undo': case 'redo': timeTravel(action); break;
      case 'check': case 'json': case 'close':
        panel=action==='close' || (action===panel && btn?.closest('footer')) ? '' : action;
        status();
        break;
      case 'left': case 'right':
        show(action,document.body.classList.contains('no-'+action));
        break;
      case 'fit': map.fit(); break;
      case 'reset': map.reset(); break;
      case 'in': case 'out': map.zoom(action==='in'?1.25:0.8); break;
      case 'locate': if (!map.locate(selection)) notify('该位置在地图之外，请修改尺寸或格位。',true); break;
      case 'world':
        sceneIndex=-1;
        select(general());
        break;
      case 'local': select(at('scenes',lastScene)); break;
      case 'stop': selectTool('select'); break;
      case 'add': add(btn.dataset.kind); break;
      case 'copy':
        select(at('monsters',editor.copyMonster(index)));
        map.locate(selection);
        notify('已复制到附近空格');
        break;
      case 'repeat':
        monster=pack().monsters[index].ruleKey;
        selectTool('monster');
        break;
      case 'connect':
        selectTool('route');
        if (tool==='route') { routeStart=index; renderTools(); draw(); }
        break;
      case 'opening':
        editor.update('pack',0,{openingScene:local().key});
        render();
        break;
      case 'apply':
        if (props.querySelector('[type=number]:invalid')) {
          props.querySelector('[type=number]:invalid').reportValidity();
          break;
        }
        editor.update(kind,index,pairValues());
        pending=false;
        render();
        map.locate(selection);
        break;
      case 'discard': pending=false; render(); break;
      case 'cell': {
        const {x,y}=pack()[kind][index];
        select({...at('cell',sceneIndex),x,y});
        break;
      }
      case 'erase':
        editor.paint(index,[selection],{erase:true});
        select(at('scenes',index));
        notify('已清除格位标记');
        break;
      case 'delete': {
        const name=pack()[kind][index].name || label[kind];
        const impact=editor.impact(kind,index);
        if (await confirmAction('删除'+label[kind]+'？',`将删除“${name}”。${impact}\n可通过撤销恢复。`,'确认删除')) {
          editor.remove(kind,index);
          lastScene=home();
          if (isUnit(kind)) select(at('scenes',sceneIndex));
          else {
            sceneIndex=-1;
            select(general());
            map.fit();
          }
          notify('已删除'+label[kind]);
        }
        break;
      }
      case 'help':
        await confirmAction('编辑器快捷操作','资源目录的加号可直接添加对象。双向路线需要依次点选两个节点。\n\n选择工具可拖动单位、节点，空白处拖动平移。滚轮缩放，F 适应窗口，点击百分比恢复默认视图。V 选择，H 平移，Esc 结束绘制。\n\nCtrl+Z 撤销，Ctrl+Y 重做，Ctrl+S 保存草稿。正式 JSON 仅含初始布置。\n\n在战役信息中可重新打开示例。','知道了');
        break;
    }
  }
  // A tree refresh can replace the original button between two pointer clicks.
  let lastCreate;
  document.addEventListener('click',e=>{
    const b=e.target.closest('button');
    if (!b || b.closest('dialog')) return;
    const {action,go,index,x,y,fold,tool:brush,jump:issue}=b.dataset;
    if (e.detail>1 && ['add','copy','new','save','export','delete'].includes(action)) return;
    if (e.detail && (action==='add'||action==='copy')) {
      const key=action+'-'+b.dataset.kind;
      if (lastCreate?.key===key && e.timeStamp-lastCreate.time<360 &&
          Math.hypot(e.clientX-lastCreate.x,e.clientY-lastCreate.y)<5) return;
      lastCreate={key,time:e.timeStamp,x:e.clientX,y:e.clientY};
    }
    attempt(()=>{
      if (go) {
        const dest=go==='cell'?{...at(go,+index),x:+x,y:+y}:at(go,+index);
        select(dest,false,true);
        if (go!=='pack' && go!=='scenes') map.locate(dest);
      } else if (fold) {
        if (!folded.delete(fold)) folded.add(fold);
        tree.innerHTML=P.tree(pack(),selection,folded);
      } else if (brush) selectTool(brush);
      else if (issue!==undefined) jump(+issue);
      else return run(action,b);
    },action==='apply' || action==='discard');
  });
  $('#workspace').addEventListener('change',e=>{
    const {id,value}=e.target;
    if (pending) { renderWorkspace(); notify('请先应用或取消属性修改。',true); return; }
    if (id==='sceneChoice') select(at('scenes',+value));
    if (id==='cover') selectTool(value || 'select');
    if (id==='monster') monster=value;
  });
  window.addEventListener('keydown',e=>{
    if (e.isComposing || dialog.open || e.altKey) return;
    const input=e.target.matches('input,select');
    if (input && e.key==='Enter' && e.target.matches('input')) {
      e.preventDefault();
      if (pending) attempt(()=>run('apply'),true);
      else e.target.blur();
      return;
    }
    if (e.key==='Escape') {
      if (pending) run('discard');
      else if (tool!=='select') selectTool('select');
      else run('close');
      return;
    }
    const key=e.key.toLowerCase();
    const cmd=e.ctrlKey||e.metaKey;
    if (input && (!cmd || !['s','o'].includes(key))) return;
    const action=cmd?{s:'save',o:'open',z:e.shiftKey?'redo':'undo',y:'redo'}[key]:{f:'fit'}[key];
    if (action) {
      e.preventDefault();
      if (!e.repeat) {
        if (input) e.target.blur();
        attempt(()=>run(action));
      }
    } else if (!cmd && (key==='v'||key==='h')) selectTool(key==='v'?'select':'pan');
  });
  window.addEventListener('beforeunload',e=>{
    const el=document.activeElement;
    if (changed() || (el.matches('input[type=text]') && el.defaultValue!==el.value)) {
      e.preventDefault();
      e.returnValue=true;
    }
  });
  layout();
  start(PackModel.create(packSample),packSample.name+'.json',{},true);
})();
