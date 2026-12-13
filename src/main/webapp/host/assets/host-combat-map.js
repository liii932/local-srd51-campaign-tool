'use strict';
(() => {
  const map = document.getElementById('domain-combat-map');
  const status = document.getElementById('domain-combat-map-status');
  const content = document.getElementById('domain-combat-map-content');
  const toggle = document.getElementById('domain-combat-map-toggle');
  const empty = document.getElementById('domain-combat-map-empty');
  const workspace = document.getElementById('workspace-center-body');
  const viewport = document.getElementById('domain-combat-map-overview');
  const canvas = document.getElementById('domain-combat-map-canvas');
  const markerList = document.getElementById('domain-combat-map-marker-list');
  const rows = document.getElementById('domain-combat-map-markers');
  const sidebar = document.getElementById('sidebar-combat-map');
  const sidebarStatus = document.getElementById('sidebar-combat-map-status');
  const sidebarCanvas = document.getElementById('sidebar-combat-map-canvas');
  const zoomIn = document.getElementById('sidebar-combat-map-in');
  const zoomOut = document.getElementById('sidebar-combat-map-out');
  const zoomReset = document.getElementById('sidebar-combat-map-reset');
  const details = id => ({element: document.getElementById(id), key: null});
  const centerInfo = details('domain-combat-map-cell-info');
  const sidebarInfo = details('sidebar-combat-map-cell-info');
  const centerContext = canvas.getContext('2d');
  const sidebarContext = sidebarCanvas.getContext('2d');
  const gutters = {left: 36, top: 26, right: 18, bottom: 15};
  const dragThreshold = 5;
  const modes = {COMBAT: '战斗', EXPLORATION: '探索'};
  const cover = {HALF: '半掩护（AC +2）', THREE_QUARTERS: '四分之三掩护（AC +5）', TOTAL: '全掩护'};
  const rowsByCell = new Map();
  let model = null;
  let centerGeometry = null;
  let sidebarGeometry = null;
  let sidebarCenter = null;
  let sidebarZoom = 1;
  let runId = null;
  let drag = null;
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
    const label = subject => window.DndHostLabels.subject(subject.id);
    for (const person of domain.characters) people.set(person.id, {name: label(person), type: '规则角色'});
    for (const {current: person} of domain.manual.characters) people.set(person.id, {name: label(person), type: '自由卡'});
    for (const monster of domain.space.monsters) people.set(monster.id, {name: label(monster),
      type: monster.disposition === 'CAPTURED' ? '怪物 · 看押中' : '怪物'});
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

  function setExpanded(expanded) {
    toggle.setAttribute('aria-expanded', String(expanded));
    content.hidden = !expanded || !model;
    if (content.hidden) showCellInfo(centerInfo, null);
    scheduleDraw();
  }

  function resetSidebar() {
    sidebarCenter = null;
    sidebarZoom = 1;
    stopDragging();
  }

  function render(view) {
    const next = fromDomain(view.campaign?.domain);
    const nextRun = view.campaign && view.storage.runId;
    const runChanged = nextRun !== runId;
    if (runChanged || next?.scene.id !== model?.scene.id
        || next?.scene.width !== model?.scene.width || next?.scene.height !== model?.scene.height) resetSidebar();
    runId = nextRun;
    model = next;
    centerGeometry = sidebarGeometry = null;
    showCellInfo(centerInfo, null);
    showCellInfo(sidebarInfo, null);
    setExpanded(!runChanged && toggle.getAttribute('aria-expanded') === 'true');
    sidebar.hidden = !model;
    rowsByCell.clear();
    rows.replaceChildren();
    if (!model) {
      markerList.hidden = true;
      status.textContent = '局部场景获得执行焦点后显示地图。';
      canvas.width = canvas.height = 0;
      sidebarCanvas.width = sidebarCanvas.height = 0;
      return;
    }

    const {scene, terrain, features, active, round} = model;
    const markers = [...features, ...terrain];
    status.textContent = `${window.DndHostLabels.space({kind: 'SCENE', id: scene.id})} · ${modes[scene.mode]} · X 0–${scene.width - 1}，Y 0–${scene.height - 1} · 每格 5 尺`
      + (active ? ` · 第 ${round} 轮，当前回合 ${active.name}` : '');
    sidebarStatus.textContent = status.textContent;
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

  function canvasPoint(target, event) {
    const bounds = target.getBoundingClientRect();
    if (!bounds.width || !bounds.height) return null;
    return {x: (event.clientX - bounds.left) * target.width / bounds.width,
      y: (event.clientY - bounds.top) * target.height / bounds.height};
  }

  function pointedCell(target, geometry, event) {
    if (!geometry || map.inert) return null;
    const pointOnCanvas = canvasPoint(target, event);
    if (!pointOnCanvas) return null;
    const {left, top, cell, clip} = geometry;
    if (clip && (pointOnCanvas.x < clip.left || pointOnCanvas.x >= clip.right
        || pointOnCanvas.y < clip.top || pointOnCanvas.y >= clip.bottom)) return null;
    const x = Math.floor((pointOnCanvas.x - left) / cell);
    const y = Math.floor((pointOnCanvas.y - top) / cell);
    const point = {x, y};
    return inside(point, model.scene) ? point : null;
  }

  function showCellInfo(info, cell) {
    const key = cell ? `${cell.x},${cell.y}` : null;
    if (key === info.key) return;
    info.key = key;
    const matches = rowsByCell.get(key) || [];
    info.element.querySelector('tbody').replaceChildren(...matches.map(row => row.cloneNode(true)));
    info.element.hidden = matches.length === 0;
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

  function drawFeature(ctx, feature, x, y, cell) {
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

  function drawCenter() {
    centerGeometry = null;
    if (!centerContext || !model || viewport.clientWidth === 0) return;
    const {scene} = model;
    const {left, top, right, bottom} = gutters;
    const width = Math.min(860, viewport.clientWidth - 8);
    const available = workspace.clientHeight;
    const mapHeight = Math.min(available * .6, available - 95);
    const labelsAndPadding = map.offsetHeight - canvas.offsetHeight;
    const height = Math.max(18, Math.min(425, mapHeight - labelsAndPadding - top - bottom));
    const cell = Math.min((width - left - right) / scene.width, height / scene.height, 46);
    if (cell <= 0) return;
    centerGeometry = {left, top, cell};
    canvas.width = Math.ceil(left + cell * scene.width + right);
    canvas.height = Math.ceil(top + cell * scene.height + bottom);
    drawGrid(centerContext, centerGeometry);
  }

  function drawGrid(ctx, {left, top, cell, clip}) {
    const {scene, terrain, features} = model;
    const xEnd = left + cell * scene.width, yEnd = top + cell * scene.height;
    ctx.save();
    if (clip) {
      ctx.beginPath();
      ctx.rect(clip.left, clip.top, clip.right - clip.left, clip.bottom - clip.top);
      ctx.clip();
    }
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
    for (const feature of features) drawFeature(ctx, feature, xFor(feature.cell.x), yFor(feature.cell.y), cell);
    ctx.fillStyle = '#81502a';
    const corner = Math.max(3, Math.min(11, cell * .3));
    for (const {cell: position} of terrain) {
      const x = left + cell * position.x, y = top + cell * position.y;
      ctx.beginPath(); ctx.moveTo(x, y); ctx.lineTo(x + corner, y); ctx.lineTo(x, y + corner); ctx.fill();
    }
    ctx.restore();

    const axisLeft = clip?.left ?? left, axisTop = clip?.top ?? top;
    ctx.font = '11px system-ui, sans-serif';
    ctx.fillStyle = '#51443b';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText('X', axisLeft - 14, axisTop - 9);
    ticks(scene.width, cell, 29, (column, label) => {
      const x = xFor(column);
      if (!clip || x >= clip.left && x < clip.right) ctx.fillText(label, x, axisTop - 9);
    });
    ctx.textAlign = 'right';
    ctx.fillText('Y', axisLeft - 7, axisTop - 21);
    ticks(scene.height, cell, 15, (row, label) => {
      const y = yFor(row);
      if (!clip || y >= clip.top && y < clip.bottom) ctx.fillText(label, axisLeft - 7, y);
    });
  }

  function clamp(value, low, high) {
    return Math.min(high, Math.max(low, value));
  }

  function drawSidebar() {
    sidebarGeometry = null;
    if (!sidebarContext || !model || !sidebarCanvas.clientWidth) return;
    const {scene} = model;
    const {left, top, right, bottom} = gutters;
    const width = sidebarCanvas.clientWidth - left - right;
    const height = sidebarCanvas.clientHeight - top - bottom;
    if (width <= 0 || height <= 0) return;
    const fitted = Math.min(width / scene.width, height / scene.height, 46);
    const maxZoom = 64 / fitted;
    sidebarZoom = clamp(sidebarZoom, 1, maxZoom);
    const cell = fitted * sidebarZoom;
    const betweenEdges = (length, available, value) => {
      const margin = Math.min(length, available / cell) / 2;
      return clamp(value, margin, length - margin);
    };
    sidebarCenter = {
      x: betweenEdges(scene.width, width, sidebarCenter?.x ?? scene.width / 2),
      y: betweenEdges(scene.height, height, sidebarCenter?.y ?? scene.height / 2)
    };
    const middle = {x: left + width / 2, y: top + height / 2};
    const clip = {left, top, right: left + width, bottom: top + height};
    sidebarGeometry = {left: middle.x - sidebarCenter.x * cell, top: middle.y - sidebarCenter.y * cell,
      cell, clip, middle, maxZoom};
    sidebarCanvas.width = sidebarCanvas.clientWidth;
    sidebarCanvas.height = sidebarCanvas.clientHeight;
    zoomIn.disabled = sidebarZoom >= maxZoom;
    zoomOut.disabled = zoomReset.disabled = sidebarZoom <= 1;
    drawGrid(sidebarContext, sidebarGeometry);
  }

  function draw() {
    frame = null;
    drawCenter();
    drawSidebar();
  }

  function scheduleDraw() {
    if (frame === null) frame = requestAnimationFrame(draw);
  }

  function selectCell(cell) {
    if (cell && !map.hidden && !map.inert && map.hasAttribute('data-move-available')) {
      document.dispatchEvent(new CustomEvent('dnd:combat-map-cell', {detail: {sceneId: model.scene.id, ...cell}}));
    }
  }

  function changeZoom(factor, anchor = sidebarGeometry?.middle) {
    if (!sidebarGeometry || sidebar.inert || drag) return;
    const {left, top, cell, middle, maxZoom} = sidebarGeometry;
    const next = clamp(sidebarZoom * factor, 1, maxZoom);
    const nextCell = cell * next / sidebarZoom;
    sidebarCenter = {
      x: (anchor.x - left) / cell + (middle.x - anchor.x) / nextCell,
      y: (anchor.y - top) / cell + (middle.y - anchor.y) / nextCell
    };
    sidebarZoom = next;
    showCellInfo(sidebarInfo, null);
    drawSidebar();
  }

  function stopDragging() {
    const pointer = drag?.pointer;
    drag = null;
    sidebarCanvas.removeAttribute('data-panning');
    if (pointer != null && sidebarCanvas.hasPointerCapture(pointer)) sidebarCanvas.releasePointerCapture(pointer);
  }

  toggle.addEventListener('click', () => setExpanded(toggle.getAttribute('aria-expanded') !== 'true'));
  window.DndHostCombatMap = Object.freeze({open: () => setExpanded(true)});
  const observer = new ResizeObserver(scheduleDraw);
  observer.observe(workspace);
  observer.observe(map);
  observer.observe(sidebarCanvas);
  new MutationObserver(() => {
    sidebar.inert = map.inert;
    if (sidebar.inert || map.hidden) showCellInfo(centerInfo, null);
    if (sidebar.inert) {
      stopDragging();
      showCellInfo(sidebarInfo, null);
    }
  }).observe(map, {attributes: true, attributeFilter: ['hidden', 'inert']});

  canvas.addEventListener('pointermove', event => {
    if (event.pointerType !== 'touch') showCellInfo(centerInfo, pointedCell(canvas, centerGeometry, event));
  });
  canvas.addEventListener('pointerleave', () => showCellInfo(centerInfo, null));
  canvas.addEventListener('mousedown', event => {
    if (event.button === 0) event.preventDefault();
  });
  canvas.addEventListener('click', event => {
    const cell = pointedCell(canvas, centerGeometry, event);
    showCellInfo(centerInfo, cell);
    selectCell(cell);
  });

  zoomIn.addEventListener('click', () => changeZoom(1.5));
  zoomOut.addEventListener('click', () => changeZoom(1 / 1.5));
  zoomReset.addEventListener('click', () => {
    resetSidebar();
    showCellInfo(sidebarInfo, null);
    drawSidebar();
  });
  sidebarCanvas.addEventListener('wheel', event => {
    if ((!event.ctrlKey && !event.metaKey) || !sidebarGeometry) return;
    event.preventDefault();
    const point = canvasPoint(sidebarCanvas, event);
    if (point && event.deltaY !== 0) changeZoom(event.deltaY < 0 ? 1.25 : 1 / 1.25, point);
  }, {passive: false});
  sidebarCanvas.addEventListener('pointerdown', event => {
    if (!event.isPrimary || event.button !== 0 || !sidebarGeometry) return;
    event.preventDefault();
    const point = canvasPoint(sidebarCanvas, event);
    if (!point) return;
    drag = {pointer: event.pointerId, start: point, last: point, moved: false};
    sidebarCanvas.setPointerCapture(event.pointerId);
  });
  sidebarCanvas.addEventListener('pointermove', event => {
    if (!drag) {
      if (event.pointerType !== 'touch') showCellInfo(sidebarInfo, pointedCell(sidebarCanvas, sidebarGeometry, event));
      return;
    }
    if (event.pointerId !== drag.pointer || !sidebarGeometry) return;
    const point = canvasPoint(sidebarCanvas, event);
    if (!point || (!drag.moved && Math.hypot(point.x - drag.start.x, point.y - drag.start.y) < dragThreshold)) return;
    drag.moved = true;
    sidebarCanvas.setAttribute('data-panning', '');
    showCellInfo(sidebarInfo, null);
    sidebarCenter.x -= (point.x - drag.last.x) / sidebarGeometry.cell;
    sidebarCenter.y -= (point.y - drag.last.y) / sidebarGeometry.cell;
    drag.last = point;
    scheduleDraw();
  });
  sidebarCanvas.addEventListener('pointerup', event => {
    if (event.pointerId !== drag?.pointer) return;
    if (!drag.moved) {
      const point = canvasPoint(sidebarCanvas, event);
      if (point && Math.hypot(point.x - drag.start.x, point.y - drag.start.y) < dragThreshold) {
        const cell = pointedCell(sidebarCanvas, sidebarGeometry, event);
        showCellInfo(sidebarInfo, cell);
        selectCell(cell);
      }
    }
    stopDragging();
  });
  for (const type of ['pointercancel', 'lostpointercapture']) sidebarCanvas.addEventListener(type, event => {
    if (event.pointerId === drag?.pointer) stopDragging();
  });
  sidebarCanvas.addEventListener('pointerleave', () => showCellInfo(sidebarInfo, null));
  document.addEventListener('dnd:storage-view', event => render(event.detail));
})();
