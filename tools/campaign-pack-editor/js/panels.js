// Produce markup only from escaped pack strings. Object actions use list indices, never names.
(() => {
  'use strict';
  const C = PackContract;
  const icon = packIcon;
  const escape = value => String(value ?? '').replaceAll('&', '&amp;').replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;').replaceAll('"', '&quot;').replaceAll("'", '&#39;');
  const short = key => key?.split('.').pop();
  const label = {pack:'战役信息', nodes:'世界节点', links:'路线', scenes:'局部场景',
    characters:'玩家角色', monsters:'怪物实例', cell:'地图标记'};
  const covers = {NONE:'无掩护', HALF:'半身掩护', THREE_QUARTERS:'四分之三掩护', TOTAL:'完全掩护'};
  const tag = (text, style = '') => `<small class="tag ${style}">${escape(text)}</small>`;
  const act = (action, text, symbol, attr = '') =>
    `<button type="button" data-action="${action}" ${attr}>${symbol ? icon(symbol) : ''}${escape(text)}</button>`;
  const names = rows => rows.map(({key,name},i) => [key, `${i+1}. ${name || '未命名'}`]);
  const nameOf = (rows,key) => rows.find(r => r.key === key)?.name || '未命名';
  const linkName = (p,row) => `${nameOf(p.nodes,row.from)} ↔ ${nameOf(p.nodes,row.to)}`;
  const coordinates = r => `(${r.x}, ${r.y})`;
  const isUnit = k => k === 'characters' || k === 'monsters';
  const same = (a,b) => a?.x === b.x && a.y === b.y;
  const fieldLabel = {name:'名称', key:'引用键', from:'起点', to:'终点', node:'所属节点', openingScene:'初始场景',
    classKey:'职业', backgroundKey:'背景', raceKey:'种族', subraceKey:'亚种', scene:'初始场景', ruleKey:'怪物种类',
    width:'宽度', height:'高度', x:'横坐标', y:'纵坐标', observationCells:'观察格', withdrawalCell:'撤出格'};
  function options(entries, value) {
    return entries.map(([k,v]) => `<option value="${escape(k)}"${value === k ? ' selected' : ''}>${escape(v)}</option>`).join('');
  }
  function choice(key, entries, value, title = fieldLabel[key]) {
    const menu = entries.some(([k])=>k===value) ? entries : [['','请选择'], ...entries];
    return `<label>${title}<select name="${key}">${options(menu,value)}</select></label>`;
  }
  function part(title, body) {
    return `<section><h3>${title}</h3>${body}</section>`;
  }
  function badge(kind, row) {
    return isUnit(kind) ? `<span class="token ${kind}">${escape(Array.from(row.name)[0] || '?')}</span>` : icon(kind);
  }
  function rowButton(p,kind,index,detail='',active=false,cell=null) {
    const r = kind === 'pack' ? p : kind === 'cell' ? cell : p[kind][index];
    const title = kind === 'pack' ? '战役信息' : kind === 'links' ? linkName(p,r) :
      cell ? `${nameOf(p.scenes,p.scenes[index].key)} ${coordinates(cell)}` : r.name || '未命名';
    return `<button type="button" class="entry${active?' active':''}" title="${escape(title)}" data-go="${kind}" data-index="${index}"
      ${cell ? `data-x="${cell.x}" data-y="${cell.y}"` : ''}>${badge(kind,r)}<span class="cut">${escape(title)}</span>${detail}</button>`;
  }
  function markers(s) {
    const cells = [...(s.observationCells || [])];
    if (s.withdrawalCell && !cells.some(c=>same(c,s.withdrawalCell))) cells.push(s.withdrawalCell);
    return cells;
  }
  function tree(p, sel, collapsed) {
    let html = rowButton(p,'pack',0, '', sel.kind === 'pack');
    for (const kind of ['nodes','links','scenes','characters','monsters','cell']) {
      const folded = collapsed.has(kind);
      const items = kind === 'cell' ? p.scenes.flatMap((s,i)=> markers(s).map(cell=>[i,cell]))
        : p[kind].map((r,i)=>[i,null]);
      const add = kind === 'cell' ? '选择画笔' : '添加' + label[kind];
      html += `<div class="group"><button type="button" data-fold="${kind}" aria-expanded="${!folded}">
        ${icon(folded?'next':'down')}${icon(kind)}${label[kind]}<span>${items.length}</span></button>
        ${act('add','', 'plus', `data-kind="${kind}" title="${add}"`)}</div>`;
      if (folded) continue;
      html += '<div class="children">';
      for (const [i,cell] of items) {
        const r = p[kind]?.[i];
        let detail = '';
        if (kind === 'scenes' && r.key === p.openingScene) detail = tag('起始','start');
        if (isUnit(kind)) detail = `<small>${escape(kind==='characters'? C.classes[short(r.classKey)] : C.monsters[r.ruleKey])}</small>`;
        if (cell) detail = tag(same(p.scenes[i].withdrawalCell,cell) ? '撤出' : '观察');
        html += rowButton(p,kind,i,detail,sel.kind===kind && sel.index===i && (!cell || same(sel,cell)),cell);
      }
      if (!items.length) html += act('add','添加' + label[kind], 'plus', `class="subtle" data-kind="${kind}"`);
      html += '</div>';
    }
    return html;
  }
  function pair(row, size) {
    const fields = size ? ['width','height'] : ['x','y'];
    return `<div class="pair">${fields.map(key=>`<label>${size ? fieldLabel[key]+'（格）' : key.toUpperCase()}
      <input name="${key}" type="number" min="${size?1:0}" max="${size?201:200}" step="1" required value="${row[key]}"></label>`).join('')}</div>
      <div id="pending" hidden><p></p>${act('apply',size?'应用尺寸':'移动到此格',null,'class="primary"')}${act('discard','取消')}</div>`;
  }
  function unitActions() {
    return act('add','角色','plus','data-kind="characters"')+act('add','怪物','plus','data-kind="monsters"');
  }
  function cellForm(s, sel) {
    const observation = s.observationCells?.find(c=>same(c,sel));
    const toggle = (key,text,checked)=>`<label class="toggle"><input type="checkbox" name="${key}" ${checked?'checked':''}>${text}</label>`;
    return part('观察与撤出', toggle('hideAllowed','允许躲藏',observation?.hideAllowed) +
      toggle('blocksSight','遮挡视线',observation?.blocksSight) +
      choice('cover',Object.entries(covers),observation?.cover || 'NONE','掩护等级') +
      toggle('withdrawal','本场撤出格',same(s.withdrawalCell,sel)) +
      act('erase','清除此格标记','erase') + '<p>标记可以与单位共存。每场只能设一个撤出格。</p>');
  }
  function inspector(p,sel) {
    const {kind,index} = sel;
    const r = kind==='pack' ? p : kind==='cell' ? sel : p[kind][index];
    const nodeMenu = names(p.nodes), sceneMenu = names(p.scenes);
    const heading = kind==='links' ? linkName(p,r) : kind==='cell' ? '格位 '+coordinates(r) : r.name;
    let html = `<div class="object"><div class="stamp">${icon(kind)}</div><div><small>${label[kind]}</small>
      <strong id="objectName" title="${escape(heading)}">${escape(heading || '未命名')}</strong></div>
      ${kind!=='pack'?act('locate','','locate','title="在地图中定位"'):tag('格式 2')}</div><div id="fieldErrors"></div>`;
    const name = title=>`<label>${title} <b>*</b><input type="text" name="name" value="${escape(r.name)}" required autocomplete="off"></label>`;
    if (kind === 'pack') {
      const counts = [['nodes',16],['links',32],['scenes',16],['characters',16],['monsters',16]]
        .map(([k,max])=>[label[k],p[k].length,max]);
      counts.push(['观察格',p.scenes.reduce((n,s)=>n+(s.observationCells?.length||0),0),128]);
      return html + part('基本信息',name('战役名称')+choice('openingScene',sceneMenu,p.openingScene)) +
        part('战役包用量', counts.map(([text,n,max])=>`<div class="usage">${text}<span>${n} / ${max}</span></div>`).join('') +
          '<p>格式 2 · UTF-8 文件最多 64 KiB。仅包含冒险初始布置，最终规则和首存容量由主程序核验。</p>') +
        part('快速开始',act('add','创建节点','plus','data-kind="nodes"')+act('sample','载入示例','pack'));
    }
    if (kind === 'nodes') {
      const adjacent = p.links.filter(l=>l.from===r.key || l.to===r.key).map(l=>l.from===r.key?l.to:l.from);
      html += part('基本信息',name('节点名称')+'<p>在世界地图上拖动节点。位置随草稿保存。</p>') +
        part('相邻节点',p.nodes.map((n,i)=>adjacent.includes(n.key)?rowButton(p,'nodes',i):'').join('') +
          act('connect','连接路线','links')) +
        part('所属局部场景',p.scenes.map((s,i)=>s.node===r.key?rowButton(p,'scenes',i):'').join('') +
          act('add','新建场景','plus','data-kind="scenes"'));
    }
    if (kind === 'links') {
      html += part('双向路线',choice('from',nodeMenu,r.from)+choice('to',nodeMenu,r.to)+'<p>一次连接即可双向通行，不能重复连接同一对节点。</p>');
    }
    if (kind === 'scenes') {
      const units = ['characters','monsters'].flatMap(k=>p[k].flatMap((u,i)=>u.scene===r.key ? [rowButton(p,k,i,tag(coordinates(u)))] : []));
      html += part('基本信息',name('场景名称')+choice('node',nodeMenu,r.node)+
        (p.openingScene===r.key ? `<div class="starting">${icon('cell')}当前为初始场景</div>` : act('opening','设为初始场景','cell'))) +
        part('地图尺寸',pair(r,true)+'<p>宽高各 1–201 格，左上角为 (0, 0)。</p>') +
        part('场内布置',`<div class="usage">单位 ${units.length}<span>观察格 ${r.observationCells?.length || 0} / 32</span></div>`+
          unitActions()+`<details><summary>查看本场单位与标记</summary>${units.join('')}${markers(r).map(c=>rowButton(p,'cell',index,tag(same(c,r.withdrawalCell)?'撤出':'观察'),false,c)).join('')}</details>`);
    }
    if (isUnit(kind)) {
      const race = short(r.raceKey || 'human');
      const rules = kind === 'characters' ?
        choice('classKey',Object.entries(C.classes),short(r.classKey)) +
        choice('backgroundKey',Object.entries(C.backgrounds),short(r.backgroundKey)) +
        `<div class="pair">${choice('raceKey',Object.entries(C.races),race)}${choice('subraceKey',[['','无'],...Object.entries(C.subraces[race] || {})],short(r.subraceKey) || '')}</div>` :
        choice('ruleKey',Object.entries(C.monsters),r.ruleKey);
      html += part('基本信息',name('显示名称')+rules) +
        part('初始位置',choice('scene',sceneMenu,r.scene)+pair(r,false)+
          '<p>可拖动棋子调整位置。切换场景时自动寻找空格。</p>');
      if (kind === 'monsters') html += part('布置同类怪物',act('copy','复制实例','copy')+act('repeat','连续布置','monsters'));
      html += act('cell','编辑脚下格位','cell');
    }
    if (kind === 'cell') {
      const s = p.scenes[index];
      let unit = '';
      for (const k of ['characters','monsters']) {
        const i = p[k].findIndex(u=>u.scene===s.key && same(u,r));
        if (i>=0) unit = rowButton(p,k,i,tag('已占用'));
      }
      return html + part('所在场景',rowButton(p,'scenes',index,tag(`${s.width} × ${s.height}`))) +
        cellForm(s,r) + part('本格单位',unit || unitActions());
    }
    if ('key' in r) html += `<details><summary>高级设置</summary><label>引用键<input type="text" name="key" value="${escape(r.key)}" required></label><p>以小写字母开头，限小写字母、数字和连字符，最多 40 位。修改后同步更新关联。</p></details>`;
    return html + `<div class="danger">${act('delete','删除'+label[kind],'remove')}</div>`;
  }
  globalThis.PackPanels = {escape,options,act,label,fieldLabel,covers,short,tree,inspector,isUnit};
})();
