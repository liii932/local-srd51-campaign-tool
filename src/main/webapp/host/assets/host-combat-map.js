'use strict';
(() => {
  const map = document.getElementById('domain-combat-map');
  const status = document.getElementById('domain-combat-map-status');
  const content = document.getElementById('domain-combat-map-content');
  const empty = document.getElementById('domain-combat-map-empty');
  const workspace = document.getElementById('workspace-center-body');
  const viewport = document.getElementById('domain-combat-map-overview');
  const canvas = document.getElementById('domain-combat-map-canvas');
  const markerList = document.getElementById('domain-combat-map-marker-list');
  const rows = document.getElementById('domain-combat-map-markers');
  const cellInfo = document.getElementById('domain-combat-map-cell-info');
  const cellInfoRows = cellInfo.querySelector('tbody');
  const ctx = canvas.getContext('2d');
  const modes = {COMBAT: '战斗', EXPLORATION: '探索'};
  const cover = {HALF: '半掩护（AC +2）', THREE_QUARTERS: '四分之三掩护（AC +5）', TOTAL: '全掩护'};
  const rowsByCell = new Map();
  let model = null;
  let geometry = null;
  let inspectedCell = null;
  let frame = null;

  function inside(cell, scene) {
    return cell && Number.isInteger(cell.x) && Number.isInteger(cell.y)
      && cell.x >= 0 && cell.x < scene.width && cell.y >= 0 && cell.y < scene.height;
  }

  function fromDomain(domain) {
    const focus = domain?.space?.focus?.space;
    if (focus?.kind !== 'SCENE') return null;
    const scene = domain.space.scenes.find(scene => scene.id === focus.id && scene.mode !== 'CLOSED');
    if (!scene) return null;

    const battle = scene.resolution === 'RULES'
      ? domain.combats.find(history => history.current.combatId === scene.id && history.current.status !== 'ENDED')?.current
      : null;
    const activeId = battle?.status === 'ACTIVE' ? battle.initiative[battle.activeOrdinal]?.characterId : null;
    const people = new Map();
    for (const person of domain.characters) people.set(person.id, {name: person.name, type: '规则角色'});
    for (const {current: person} of domain.manual.characters) people.set(person.id, {name: person.name, type: '自由卡'});
    for (const monster of domain.space.monsters) people.set(monster.id, {name: monster.name, type: '怪物'});
    const participants = domain.positions.filter(position => position.space.kind === 'SCENE'
      && position.space.id === scene.id && inside(position.grid, scene)).map((position, index) => {
      const subject = people.get(position.characterId) || {name: '生物', type: '参战主体'};
      return {...subject, kind: 'participant', cell: position.grid, side: position.side,
        marker: String(index + 1), active: position.characterId === activeId};
    });
    const catalog = domain.rules?.catalog || [];
    const terrain = (battle?.observation?.cells || []).filter(mark => inside(mark.position, scene)
      && (mark.hideAllowed || mark.blocksSight || cover[mark.cover])).map(mark => ({
      cell: mark.position, marker: '◤', name: '观察标记格',
      type: [mark.hideAllowed && '可躲藏', mark.blocksSight && '遮挡视线', cover[mark.cover]].filter(Boolean).join(' · ')
    }));
    const zones = (battle?.environmentZones || []).filter(zone => !zone.endedOperationId && inside(zone.center, scene)).map(zone => {
      const rule = catalog.find(rule => rule.moduleKey === zone.rule.moduleKey
        && rule.type === zone.rule.ruleType && rule.key === zone.rule.ruleKey);
      return {kind: 'zone', cell: zone.center, marker: '◇', name: rule?.name || zone.rule.ruleKey, type: '环境区域中心'};
    });
    const exit = battle?.handoff?.exit;
    const features = [...zones];
    if (inside(exit, scene)) features.push({kind: 'exit', cell: exit, marker: '□', name: '场景撤出格', type: '出口'});
    features.push(...participants);
    return {scene, terrain, features, active: participants.find(subject => subject.active), round: battle?.round};
  }

  function render(domain) {
    model = fromDomain(domain);
    geometry = null;
    showCellInfo(null);
    content.hidden = !model;
    rowsByCell.clear();
    rows.replaceChildren();
    if (!model) {
      markerList.hidden = true;
      status.textContent = '局部场景获得执行焦点后显示地图。';
      canvas.width = canvas.height = 0;
      return;
    }

    const {scene, terrain, features, active, round} = model;
    const markers = [...features, ...terrain];
    status.textContent = `${scene.name} · ${modes[scene.mode]} · X 0–${scene.width - 1}，Y 0–${scene.height - 1} · 每格 5 尺`
      + (active ? ` · 第 ${round} 轮，当前回合 ${active.name}` : '');
    empty.hidden = markers.length > 0;
    markerList.hidden = markers.length === 0;
    const fragment = document.createDocumentFragment();
    for (const {marker, name, type, cell, side, active} of markers) {
      const row = document.createElement('tr');
      if (active) row.dataset.currentTurn = '';
      const state = [type, side == null ? '' : `阵营 ${side}`, active ? '当前回合' : ''].filter(Boolean).join(' · ');
      for (const value of [marker, name, `(${cell.x}, ${cell.y})`, state]) {
        const column = document.createElement('td');
        column.textContent = value;
        row.append(column);
      }
      const key = `${cell.x},${cell.y}`;
      if (!rowsByCell.has(key)) rowsByCell.set(key, []);
      rowsByCell.get(key).push(row);
      fragment.append(row);
    }
    rows.append(fragment);
    scheduleDraw();
  }

  function pointedCell(event) {
    if (!geometry || map.inert) return null;
    const bounds = canvas.getBoundingClientRect();
    if (!bounds.width || !bounds.height) return null;
    const {left, top, cell} = geometry;
    const x = Math.floor(((event.clientX - bounds.left) * canvas.width / bounds.width - left) / cell);
    const y = Math.floor(((event.clientY - bounds.top) * canvas.height / bounds.height - top) / cell);
    const point = {x, y};
    return inside(point, model.scene) ? point : null;
  }

  function showCellInfo(cell) {
    const key = cell ? `${cell.x},${cell.y}` : null;
    if (key === inspectedCell) return;
    inspectedCell = key;
    const matches = rowsByCell.get(key) || [];
    cellInfoRows.replaceChildren(...matches.map(row => row.cloneNode(true)));
    cellInfo.hidden = matches.length === 0;
  }

  function ticks(count, cell, spacing, draw) {
    const last = count - 1;
    if (last === 0) { draw(0, '0'); return; }
    if (last * cell < spacing) { draw(last / 2, `0–${last}`); return; }
    const step = [1, 2, 5, 10, 20, 25, 50, 100, 200].find(value => value * cell >= spacing) || last;
    draw(0, '0');
    for (let n = step; (last - n) * cell >= spacing; n += step) draw(n, String(n));
    draw(last, String(last));
  }

  function drawFeature(feature, x, y, cell) {
    const radius = Math.max(3, Math.min(13, cell * .39));
    ctx.lineWidth = 2;
    if (feature.kind === 'zone') {
      const size = radius + 3;
      ctx.strokeStyle = '#4d316e';
      ctx.beginPath();
      ctx.moveTo(x, y - size); ctx.lineTo(x + size, y); ctx.lineTo(x, y + size); ctx.lineTo(x - size, y);
      ctx.closePath(); ctx.stroke();
      return;
    }
    if (feature.kind === 'exit') {
      const size = radius + 2;
      ctx.strokeStyle = '#216357';
      ctx.strokeRect(x - size, y - size, size * 2, size * 2);
      return;
    }
    ctx.beginPath();
    ctx.arc(x, y, radius, 0, 2 * Math.PI);
    ctx.fillStyle = feature.active ? '#58180d' : '#344c58';
    ctx.fill();
    ctx.strokeStyle = '#fff';
    ctx.stroke();
    if (feature.active) {
      ctx.beginPath();
      ctx.arc(x, y, radius + 2, 0, 2 * Math.PI);
      ctx.strokeStyle = '#58180d';
      ctx.stroke();
    }
    if (ctx.measureText(feature.marker).width + 2 <= radius * 2) {
      ctx.fillStyle = '#fff';
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      ctx.fillText(feature.marker, x, y);
    }
  }

  function draw() {
    frame = null;
    geometry = null;
    if (!ctx || !model || viewport.clientWidth === 0) return;
    const {scene, terrain, features} = model;
    const left = 36, top = 26, right = 18, bottom = 15;
    const width = Math.min(860, viewport.clientWidth - 8);
    // Leave space for the scrolling form below the map, or use the full height in the side-by-side layout.
    const available = workspace.clientHeight;
    const besideForm = getComputedStyle(workspace).flexDirection === 'row';
    const mapHeight = besideForm ? available : Math.min(available * .65, available - 100);
    const labelsAndPadding = map.offsetHeight - canvas.offsetHeight;
    const height = Math.max(18, Math.min(425, mapHeight - labelsAndPadding - top - bottom));
    const cell = Math.min((width - left - right) / scene.width, height / scene.height, 46);
    if (cell <= 0) return;
    geometry = {left, top, cell};
    const xEnd = left + cell * scene.width, yEnd = top + cell * scene.height;
    canvas.width = Math.ceil(xEnd + right);
    canvas.height = Math.ceil(yEnd + bottom);
    ctx.fillStyle = '#fff';
    ctx.fillRect(left, top, xEnd - left, yEnd - top);
    ctx.fillStyle = '#f2e5d5';
    for (const {cell: position} of terrain) {
      ctx.fillRect(left + cell * position.x, top + cell * position.y, cell, cell);
    }

    ctx.beginPath();
    for (let x = 1; x < scene.width; x++) {
      ctx.moveTo(left + cell * x, top); ctx.lineTo(left + cell * x, yEnd);
    }
    for (let y = 1; y < scene.height; y++) {
      ctx.moveTo(left, top + cell * y); ctx.lineTo(xEnd, top + cell * y);
    }
    ctx.strokeStyle = '#ded4cb';
    ctx.lineWidth = cell < 3 ? .5 : 1;
    ctx.stroke();
    ctx.strokeStyle = '#797979';
    ctx.lineWidth = 1;
    ctx.strokeRect(left, top, xEnd - left, yEnd - top);

    const xFor = column => left + cell * (column + .5);
    const yFor = row => top + cell * (row + .5);
    ctx.font = '11px system-ui, sans-serif';
    ctx.fillStyle = '#51443b';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText('X', left - 14, top - 9);
    ticks(scene.width, cell, 29, (column, label) => ctx.fillText(label, xFor(column), top - 9));
    ctx.textAlign = 'right';
    ctx.fillText('Y', left - 7, top - 21);
    ticks(scene.height, cell, 15, (row, label) => ctx.fillText(label, left - 7, yFor(row)));
    for (const feature of features) drawFeature(feature, xFor(feature.cell.x), yFor(feature.cell.y), cell);
    ctx.fillStyle = '#81502a';
    const corner = Math.max(3, Math.min(11, cell * .3));
    for (const {cell: position} of terrain) {
      const x = left + cell * position.x, y = top + cell * position.y;
      ctx.beginPath(); ctx.moveTo(x, y); ctx.lineTo(x + corner, y); ctx.lineTo(x, y + corner); ctx.fill();
    }
  }

  function scheduleDraw() {
    if (frame === null) frame = requestAnimationFrame(draw);
  }

  const observer = new ResizeObserver(scheduleDraw);
  observer.observe(workspace);
  observer.observe(map);
  canvas.addEventListener('pointermove', event => {
    if (event.pointerType !== 'touch') showCellInfo(pointedCell(event));
  });
  canvas.addEventListener('pointerleave', () => showCellInfo(null));
  canvas.addEventListener('mousedown', event => {
    if (event.button === 0) event.preventDefault();
  });
  canvas.addEventListener('click', event => {
    const cell = pointedCell(event);
    showCellInfo(cell);
    if (cell) document.dispatchEvent(new CustomEvent('dnd:combat-map-cell', {detail: {sceneId: model.scene.id, ...cell}}));
  });
  document.addEventListener('dnd:storage-view', event => render(event.detail.campaign?.domain));
})();
