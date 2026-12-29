(function (root) {
  'use strict';

  const UNIT = 52;
  const CARD = {width: 172, height: 76};
  const MIN_SCALE = 0.0001;
  const MAX_SCALE = 5;
  const MAX_CENTER = 200000;
  const DRAG_DISTANCE = 4;
  const MAX_LABEL_CHARACTERS = 96;
  const INK = '#413c30';
  const GOLD = '#ae7828';
  const HIDE = '#447a5c';
  const BLOCK = '#685577';
  const COVER = '#a87631';
  const EXIT = '#337786';
  const PC = '#21665e';
  const MONSTER = '#963d30';
  const COVER_BARS = {HALF: 1, THREE_QUARTERS: 2, TOTAL: 3};
  const BRUSHES = new Set(['hide', 'block', 'HALF', 'THREE_QUARTERS', 'TOTAL', 'exit', 'erase']);
  const PLACEMENT = new Set(['character', 'monster']);

  function clamp(value, min, max) {
    return Math.max(min, Math.min(max, value));
  }

  function project(point, view, size) {
    return {
      x: size.width / 2 + (point.x - view.x) * view.scale,
      y: size.height / 2 + (point.y - view.y) * view.scale
    };
  }

  function unproject(point, view, size) {
    return {
      x: view.x + (point.x - size.width / 2) / view.scale,
      y: view.y + (point.y - size.height / 2) / view.scale
    };
  }

  function zoomAt(view, size, anchor, factor) {
    const fixed = unproject(anchor, view, size);
    const scale = clamp(view.scale * factor, MIN_SCALE, MAX_SCALE);
    return {
      x: clamp(fixed.x - (anchor.x - size.width / 2) / scale, -MAX_CENTER, MAX_CENTER),
      y: clamp(fixed.y - (anchor.y - size.height / 2) / scale, -MAX_CENTER, MAX_CENTER),
      scale
    };
  }

  function fitView(bounds, size, maxScale = 1.25) {
    const padding = Math.min(44, Math.min(size.width, size.height) / 5);
    return {
      x: (bounds.left + bounds.right) / 2,
      y: (bounds.top + bounds.bottom) / 2,
      scale: clamp(Math.min((size.width - padding * 2) / (bounds.right - bounds.left),
        (size.height - padding * 2) / (bounds.bottom - bounds.top)), MIN_SCALE, maxScale)
    };
  }

  function inside(cell, scene) {
    return cell != null && Number.isInteger(cell.x) && Number.isInteger(cell.y)
      && cell.x >= 0 && cell.y >= 0 && cell.x < scene.width && cell.y < scene.height;
  }

  function cellAt(point, view, size, scene) {
    const world = unproject(point, view, size);
    const cell = {x: Math.floor(world.x / UNIT), y: Math.floor(world.y / UNIT)};
    return inside(cell, scene) ? cell : null;
  }

  function centerOf(cell) {
    return {x: (cell.x + 0.5) * UNIT, y: (cell.y + 0.5) * UNIT};
  }

  function cellKey({x, y}) {
    return `${x},${y}`;
  }

  function lineCells(from, to) {
    const reverse = from.x > to.x || (from.x === to.x && from.y > to.y);
    const start = reverse ? to : from;
    const end = reverse ? from : to;
    const cells = [];
    let {x, y} = start;
    const dx = Math.abs(end.x - x);
    const dy = -Math.abs(end.y - y);
    const stepX = Math.sign(end.x - x);
    const stepY = Math.sign(end.y - y);
    let error = dx + dy;
    while (true) {
      cells.push({x, y});
      if (x === end.x && y === end.y) return reverse ? cells.reverse() : cells;
      const doubled = error * 2;
      if (doubled >= dy) {
        error += dy;
        x += stepX;
      }
      if (doubled <= dx) {
        error += dx;
        y += stepY;
      }
    }
  }

  function decodeViews(records) {
    if (!Array.isArray(records) || records.length > 17) return new Map();
    const result = new Map();
    for (const record of records) {
      if (!record || Object.keys(record).length !== 4 || !['key', 'x', 'y', 'scale'].every(key => Object.hasOwn(record, key))
          || (record.key !== null && (typeof record.key !== 'string' || !/^[a-z][a-z0-9-]{0,39}$/.test(record.key)))
          || result.has(record.key) || ![record.x, record.y, record.scale].every(Number.isFinite)
          || Math.abs(record.x) > MAX_CENTER || Math.abs(record.y) > MAX_CENTER
          || record.scale < MIN_SCALE || record.scale > MAX_SCALE) return new Map();
      result.set(record.key, {x: record.x, y: record.y, scale: record.scale});
    }
    return result;
  }

  function worldLayout(state) {
    const opening = state.pack.scenes.find(scene => scene.key === state.pack.openingScene);
    const nodes = state.pack.nodes.map((node, index) => ({...node, index,
      point: state.positions[index],
      sceneCount: state.pack.scenes.filter(scene => scene.node === node.key).length,
      opening: opening?.node === node.key}));
    const byKey = new Map(nodes.map(node => [node.key, node]));
    const edges = state.pack.links.map((link, index) => ({index, from: byKey.get(link.from), to: byKey.get(link.to)}))
      .filter(edge => edge.from && edge.to);
    return {nodes, edges};
  }

  function worldBounds(nodes) {
    if (!nodes.length) return {left: -CARD.width, right: CARD.width, top: -CARD.height, bottom: CARD.height};
    return {
      left: Math.min(...nodes.map(node => node.point.x)) - CARD.width / 2,
      right: Math.max(...nodes.map(node => node.point.x)) + CARD.width / 2,
      top: Math.min(...nodes.map(node => node.point.y)) - CARD.height / 2,
      bottom: Math.max(...nodes.map(node => node.point.y)) + CARD.height / 2
    };
  }

  function distanceToLine(point, from, to) {
    const dx = to.x - from.x;
    const dy = to.y - from.y;
    const length = dx * dx + dy * dy;
    const t = length ? clamp(((point.x - from.x) * dx + (point.y - from.y) * dy) / length, 0, 1) : 0;
    return Math.hypot(point.x - (from.x + t * dx), point.y - (from.y + t * dy));
  }

  function hitWorld(point, layout, view, size) {
    const halfWidth = Math.max(6, CARD.width * view.scale / 2);
    const halfHeight = Math.max(6, CARD.height * view.scale / 2);
    for (let i = layout.nodes.length - 1; i >= 0; i--) {
      const node = layout.nodes[i];
      const at = project(node.point, view, size);
      if (Math.abs(point.x - at.x) <= halfWidth && Math.abs(point.y - at.y) <= halfHeight) {
        return {kind: 'nodes', index: node.index};
      }
    }
    let hit = null;
    let closest = 9;
    for (const edge of layout.edges) {
      const distance = distanceToLine(point, project(edge.from.point, view, size), project(edge.to.point, view, size));
      if (distance < closest) {
        closest = distance;
        hit = {kind: 'links', index: edge.index};
      }
    }
    return hit;
  }

  function drawBackdrop(ctx, size) {
    ctx.fillStyle = '#eee9de';
    ctx.fillRect(0, 0, size.width, size.height);
    ctx.fillStyle = '#d7cdbb';
    for (let y = 10; y < size.height; y += 18) {
      for (let x = 10; x < size.width; x += 18) ctx.fillRect(x, y, 1.25, 1.25);
    }
  }

  function line(ctx, x1, y1, x2, y2) {
    ctx.beginPath();
    ctx.moveTo(x1, y1);
    ctx.lineTo(x2, y2);
    ctx.stroke();
  }

  function selected(selection, kind, index) {
    return selection?.kind === kind && selection.index === index;
  }

  function drawEdges(ctx, layout, view, size, selection) {
    for (const edge of layout.edges) {
      const from = project(edge.from.point, view, size);
      const to = project(edge.to.point, view, size);
      const active = selected(selection, 'links', edge.index);
      ctx.strokeStyle = active ? '#cfad6b' : '#c3ae83';
      ctx.lineWidth = active ? 5 : 4;
      line(ctx, from.x, from.y, to.x, to.y);
      ctx.strokeStyle = active ? '#80581e' : '#826849';
      ctx.lineWidth = 1;
      ctx.setLineDash([3, 4]);
      line(ctx, from.x, from.y, to.x, to.y);
      ctx.setLineDash([]);
      if (Math.hypot(from.x - to.x, from.y - to.y) < 24) continue;
      ctx.save();
      ctx.translate((from.x + to.x) / 2, (from.y + to.y) / 2);
      ctx.rotate(Math.PI / 4);
      ctx.fillStyle = '#fffaec';
      ctx.fillRect(-3.5, -3.5, 7, 7);
      ctx.strokeStyle = active ? GOLD : '#9c8159';
      ctx.strokeRect(-3.5, -3.5, 7, 7);
      ctx.restore();
    }
  }

  function drawNode(ctx, node, at, scale, active, route) {
    const w = Math.max(12, CARD.width * scale);
    const h = Math.max(12, CARD.height * scale);
    const left = at.x - w / 2;
    const top = at.y - h / 2;
    const highlighted = active || route;
    ctx.save();
    ctx.shadowColor = '#50442e26';
    ctx.shadowBlur = 9;
    ctx.shadowOffsetY = 3;
    ctx.fillStyle = highlighted ? '#fff5db' : '#fffdf4';
    ctx.beginPath();
    ctx.roundRect(left, top, w, h, 5);
    ctx.fill();
    ctx.shadowColor = 'transparent';
    ctx.strokeStyle = highlighted ? GOLD : '#a9926e';
    ctx.lineWidth = highlighted ? 2 : 1;
    ctx.stroke();
    if (w >= 68 && h >= 32) {
      const radius = clamp(h * 0.23, 8, 20);
      const iconX = left + radius + Math.min(12, w * .07);
      ctx.fillStyle = node.opening ? '#9b7136' : '#587167';
      ctx.beginPath();
      ctx.arc(iconX, at.y, radius, 0, 2 * Math.PI);
      ctx.fill();
      ctx.strokeStyle = '#fff6df';
      ctx.lineWidth = 1.25;
      ctx.beginPath();
      ctx.moveTo(iconX - radius * .6, at.y + radius * .35);
      ctx.lineTo(iconX, at.y - radius * .5);
      ctx.lineTo(iconX + radius * .6, at.y + radius * .35);
      ctx.closePath();
      ctx.stroke();
      ctx.fillStyle = '#fff6df';
      ctx.fillRect(iconX - 1, at.y + radius * .12, 2, radius * .22);
      const labelX = iconX + radius + Math.min(9, w * .06);
      const maxWidth = left + w - labelX - 7;
      ctx.textAlign = 'left';
      ctx.textBaseline = 'middle';
      ctx.fillStyle = INK;
      ctx.font = `600 ${clamp(h * .22, 10, 21)}px system-ui, sans-serif`;
      ctx.fillText(ellipsize(ctx, node.name, maxWidth), labelX, at.y - Math.min(10, h * .13));
      ctx.fillStyle = '#776750';
      ctx.font = `${clamp(h * .16, 8, 14)}px system-ui, sans-serif`;
      const detail = `${node.opening ? '开场 · ' : ''}${node.sceneCount} 场景`;
      ctx.fillText(ellipsize(ctx, detail, maxWidth), labelX, at.y + Math.min(11, h * .15));
    }
    ctx.restore();
  }

  function displayCharacters(value) {
    const characters = [];
    for (const character of String(value ?? '')) {
      if (characters.length === MAX_LABEL_CHARACTERS) return {characters, truncated: true};
      characters.push(character);
    }
    return {characters, truncated: false};
  }

  function ellipsize(ctx, label, width) {
    if (width <= 0) return '';
    const {characters, truncated} = displayCharacters(label);
    const full = `${characters.join('')}${truncated ? '…' : ''}`;
    if (ctx.measureText(full).width <= width) return full;
    if (ctx.measureText('…').width > width) return '';
    let text = '…';
    let low = 1;
    let high = characters.length;
    while (low <= high) {
      const count = Math.floor((low + high) / 2);
      const candidate = `${characters.slice(0, count).join('')}…`;
      if (ctx.measureText(candidate).width <= width) {
        text = candidate;
        low = count + 1;
      } else {
        high = count - 1;
      }
    }
    return text;
  }

  function drawFrame(ctx, left, top, width, height) {
    ctx.save();
    ctx.shadowColor = '#47381f26';
    ctx.shadowBlur = 22;
    ctx.shadowOffsetY = 6;
    ctx.fillStyle = '#f7efdb';
    ctx.fillRect(left - 6, top - 6, width + 12, height + 12);
    ctx.restore();
    ctx.fillStyle = '#fffbef';
    ctx.fillRect(left, top, width, height);
    ctx.lineWidth = 1;
    ctx.strokeStyle = '#ab9670';
    ctx.strokeRect(left - 6.5, top - 6.5, width + 13, height + 13);
    ctx.strokeStyle = '#bfae8a';
    ctx.strokeRect(left - .5, top - .5, width + 1, height + 1);
    ctx.fillStyle = '#a38960';
    for (const x of [left - 6, left + width + 6]) {
      for (const y of [top - 6, top + height + 6]) {
        ctx.save();
        ctx.translate(x, y);
        ctx.rotate(Math.PI / 4);
        ctx.fillRect(-2, -2, 4, 4);
        ctx.restore();
      }
    }
  }

  function visibleCells(count, cellSize, start, viewport) {
    return {first: Math.max(0, Math.floor(-start / cellSize)),
      last: Math.min(count - 1, Math.ceil((viewport - start) / cellSize) - 1)};
  }

  function drawGrid(ctx, area, cellSize) {
    const {left, top, cols, rows} = area;
    if (cols.first > cols.last || rows.first > rows.last) return;
    if (cellSize >= 20) {
      ctx.fillStyle = '#f9f3e6';
      for (let y = rows.first; y <= rows.last; y++) {
        for (let x = cols.first + (cols.first + y) % 2; x <= cols.last; x += 2) {
          ctx.fillRect(left + x * cellSize, top + y * cellSize, cellSize, cellSize);
        }
      }
    }
    const step = cellSize >= 6 ? 1 : Math.ceil(10 / cellSize);
    ctx.strokeStyle = cellSize < 6 ? '#e0d5bc' : '#ded2b7';
    ctx.lineWidth = cellSize < 14 ? .65 : .9;
    ctx.beginPath();
    for (let x = Math.ceil(cols.first / step) * step; x <= cols.last; x += step) {
      if (!x) continue;
      const at = left + x * cellSize;
      ctx.moveTo(at, top + rows.first * cellSize);
      ctx.lineTo(at, top + (rows.last + 1) * cellSize);
    }
    for (let y = Math.ceil(rows.first / step) * step; y <= rows.last; y += step) {
      if (!y) continue;
      const at = top + y * cellSize;
      ctx.moveTo(left + cols.first * cellSize, at);
      ctx.lineTo(left + (cols.last + 1) * cellSize, at);
    }
    ctx.stroke();
  }

  function axisTicks({first, last}, cellSize) {
    if (first > last) return [];
    if ((last - first) * cellSize < 32) {
      return [{at: (first + last) / 2, text: first === last ? String(first) : `${first}–${last}`}];
    }
    const step = [1, 2, 5, 10, 20, 25, 50, 100, 200].find(n => n * cellSize >= 32) || 200;
    const ticks = [];
    for (let n = Math.ceil(first / step) * step; n <= last; n += step) ticks.push({at: n, text: String(n)});
    return ticks;
  }

  function drawAxes(ctx, area, cellSize, size) {
    const {left, top, cols, rows} = area;
    if (cols.first > cols.last || rows.first > rows.last) return;
    ctx.font = '11px system-ui, sans-serif';
    ctx.textBaseline = 'middle';
    ctx.textAlign = 'center';
    const labelY = Math.max(12, top - 16);
    const labelX = Math.max(15, left - 17);
    function label(text, x, y, pinned) {
      if (x < 9 || x > size.width - 9 || y < 8 || y > size.height - 8) return;
      if (pinned) {
        const width = ctx.measureText(text).width + 8;
        ctx.fillStyle = '#f7efdbed';
        ctx.fillRect(x - width / 2, y - 7, width, 14);
      }
      ctx.fillStyle = '#77654d';
      ctx.fillText(text, x, y);
    }
    for (const {at, text} of axisTicks(cols, cellSize)) {
      const x = left + (at + .5) * cellSize;
      if (x >= 25 || labelX > 15) label(text, x, labelY, labelY === 12);
    }
    for (const {at, text} of axisTicks(rows, cellSize)) {
      const y = top + (at + .5) * cellSize;
      if (y >= 23 || labelY > 12) label(text, labelX, y, labelX === 15);
    }
  }

  function drawObservation(ctx, marker, x, y, size) {
    const bars = COVER_BARS[marker.cover] || 0;
    if (size < 7) {
      ctx.fillStyle = bars ? COVER : marker.blocksSight ? BLOCK : HIDE;
      ctx.fillRect(x, y, Math.max(1, size), Math.max(1, size));
      return;
    }
    if (marker.hideAllowed) {
      const corner = Math.max(2, size * .31);
      ctx.fillStyle = HIDE;
      ctx.beginPath();
      ctx.moveTo(x + 1, y + 1);
      ctx.lineTo(x + corner + 1, y + 1);
      ctx.lineTo(x + 1, y + corner + 1);
      ctx.closePath();
      ctx.fill();
    }
    if (marker.blocksSight) {
      const corner = Math.max(2, size * .32);
      ctx.strokeStyle = BLOCK;
      ctx.lineWidth = Math.max(1, size * .04);
      for (const fraction of [.38, .7, 1]) {
        const offset = corner * fraction;
        line(ctx, x + size - offset - 1, y + 1, x + size - 1, y + offset + 1);
      }
    }
    ctx.strokeStyle = COVER;
    ctx.lineWidth = clamp(size * .065, 1, 4);
    const length = size * .19;
    const gap = size * .064;
    const barY = y + size - Math.max(1.5, size * .055);
    for (let i = 0; i < bars; i++) {
      const barX = x + size / 2 + (i - (bars - 1) / 2) * (length + gap) - length / 2;
      line(ctx, barX, barY, barX + length, barY);
    }
  }

  function drawExit(ctx, x, y, size) {
    ctx.strokeStyle = EXIT;
    ctx.lineWidth = Math.max(1, size * .045);
    const pad = size * .14;
    ctx.strokeRect(x + pad, y + pad, size - 2 * pad, size - 2 * pad);
    if (size < 12) return;
    const right = x + size - pad;
    const middle = y + size * .5;
    ctx.beginPath();
    ctx.moveTo(right - size * .12, middle - size * .1);
    ctx.lineTo(right + size * .015, middle);
    ctx.lineTo(right - size * .12, middle + size * .1);
    ctx.stroke();
  }

  function drawUnit(ctx, unit, at, size, active, showName) {
    const radius = clamp(size * .31, 1.5, 27);
    ctx.save();
    if (size >= 15) {
      ctx.shadowColor = '#39291a47';
      ctx.shadowBlur = 4;
      ctx.shadowOffsetY = 2;
    }
    ctx.beginPath();
    ctx.arc(at.x, at.y, radius, 0, Math.PI * 2);
    ctx.fillStyle = unit.kind === 'characters' ? PC : MONSTER;
    ctx.fill();
    ctx.shadowColor = 'transparent';
    ctx.strokeStyle = '#fff9e5';
    ctx.lineWidth = clamp(size * .04, .6, 2);
    ctx.stroke();
    if (active) {
      ctx.beginPath();
      ctx.arc(at.x, at.y, radius + Math.min(3, radius * .35), 0, Math.PI * 2);
      ctx.strokeStyle = GOLD;
      ctx.lineWidth = 2;
      ctx.stroke();
    }
    if (radius >= 5) {
      ctx.fillStyle = '#fffbee';
      ctx.font = `700 ${clamp(radius * 1.05, 8, 28)}px system-ui, sans-serif`;
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      ctx.fillText(unit.glyph, at.x, at.y + .5);
      if (showName && size >= 65) {
        ctx.font = '600 11px system-ui, sans-serif';
        ctx.fillStyle = INK;
        ctx.fillText(ellipsize(ctx, unit.name, size - 16), at.x, at.y + radius + 8);
      }
    }
    ctx.restore();
  }

  function sceneUnits(pack, scene) {
    const units = ['characters', 'monsters'].flatMap(kind => pack[kind].flatMap((unit, index) =>
      unit.scene === scene.key && inside(unit, scene) ? [{...unit, kind, index}] : []));
    const initials = new Set();
    for (const unit of units) {
      const {characters} = displayCharacters(unit.name);
      const glyph = characters.find(letter => /[\p{L}\p{N}]/u.test(letter) && !initials.has(letter));
      unit.glyph = glyph || String(unit.index + 1);
      initials.add(unit.glyph);
    }
    return units;
  }

  function drawScene(ctx, scene, units, view, size, selection, sceneIndex, hover, gesture) {
    const cellSize = UNIT * view.scale;
    const {x: left, y: top} = project({x: 0, y: 0}, view, size);
    const area = {left, top, cols: visibleCells(scene.width, cellSize, left, size.width),
      rows: visibleCells(scene.height, cellSize, top, size.height)};
    drawFrame(ctx, left, top, scene.width * cellSize, scene.height * cellSize);
    drawGrid(ctx, area, cellSize);
    if (hover) {
      ctx.fillStyle = '#c495422a';
      ctx.fillRect(left + hover.x * cellSize, top + hover.y * cellSize, cellSize, cellSize);
    }
    const reservedLabels = new Set();
    for (const marker of scene.observationCells || []) {
      if (inside(marker, scene)) {
        drawObservation(ctx, marker, left + marker.x * cellSize, top + marker.y * cellSize, cellSize);
        if (COVER_BARS[marker.cover]) reservedLabels.add(cellKey(marker));
      }
    }
    if (inside(scene.withdrawalCell, scene)) {
      const {x, y} = scene.withdrawalCell;
      drawExit(ctx, left + x * cellSize, top + y * cellSize, cellSize);
      reservedLabels.add(cellKey(scene.withdrawalCell));
    }
    if (selected(selection, 'cell', sceneIndex) && inside(selection, scene)) {
      ctx.strokeStyle = GOLD;
      ctx.lineWidth = clamp(cellSize / 7, .75, 2);
      const offset = ctx.lineWidth / 2;
      ctx.strokeRect(left + selection.x * cellSize + offset, top + selection.y * cellSize + offset,
        cellSize - ctx.lineWidth, cellSize - ctx.lineWidth);
    }
    if (gesture?.kind === 'brush') {
      ctx.fillStyle = '#ae78284d';
      for (const {x, y} of gesture.cells.values()) {
        ctx.fillRect(left + x * cellSize, top + y * cellSize, cellSize, cellSize);
      }
    }
    for (const unit of units) {
      const moving = gesture?.moved && gesture.kind === 'unit' && selected(gesture.hit, unit.kind, unit.index);
      if (moving) ctx.globalAlpha = .42;
      drawUnit(ctx, unit, project(centerOf(unit), view, size), cellSize, selected(selection, unit.kind, unit.index),
        !reservedLabels.has(cellKey(unit)));
      if (moving) {
        if (hover) drawUnit(ctx, unit, project(centerOf(hover), view, size), cellSize, true, !reservedLabels.has(cellKey(hover)));
        ctx.globalAlpha = 1;
      }
    }
    drawAxes(ctx, area, cellSize, size);
  }

  function create(canvas, handlers) {
    const ctx = canvas.getContext('2d');
    const window = canvas.ownerDocument.defaultView;
    let state = null;
    let scene = null;
    let layout = {nodes: [], edges: []};
    let units = [];
    let views = new Map();
    let key = null;
    let frame = null;
    let gesture = null;
    let hover = null;
    let pointer = null;
    let space = false;
    let lastStatus = '';

    canvas.style.touchAction = 'none';

    function viewport() {
      const box = canvas.getBoundingClientRect();
      return {width: box.width, height: box.height};
    }

    function bounds() {
      return scene ? {left: 0, top: 0, right: scene.width * UNIT, bottom: scene.height * UNIT} : worldBounds(layout.nodes);
    }

    function currentView(size) {
      return views.get(key) || fitView(bounds(), size, scene ? 1.85 : 1.25);
    }

    function draw() {
      frame = null;
      const size = viewport();
      if (!size.width || !size.height) return;
      const dpr = Math.min(3, window.devicePixelRatio || 1);
      const width = Math.max(1, Math.round(size.width * dpr));
      const height = Math.max(1, Math.round(size.height * dpr));
      if (canvas.width !== width) canvas.width = width;
      if (canvas.height !== height) canvas.height = height;
      ctx.setTransform(width / size.width, 0, 0, height / size.height, 0, 0);
      drawBackdrop(ctx, size);
      if (!state) return;
      const view = currentView(size);
      if (scene) {
        drawScene(ctx, scene, units, view, size, state.selection, state.sceneIndex, hover, gesture);
      } else if (state.sceneIndex === -1) {
        const moving = gesture?.kind === 'node' && gesture.moved;
        const preview = moving ? worldLayout({...state, positions: state.pack.nodes.map((_, index) =>
          gesture.hit.index === index ? draggedNode(view) : layout.nodes[index].point)}) : layout;
        drawEdges(ctx, preview, view, size, state.selection);
        for (const node of preview.nodes) drawNode(ctx, node, project(node.point, view, size), view.scale,
          selected(state.selection, 'nodes', node.index), state.routeStart === node.index);
      }
    }

    function scheduleDraw() {
      if (frame === null) frame = window.requestAnimationFrame(draw);
    }

    function pointAt(event) {
      const bounds = canvas.getBoundingClientRect();
      return {x: event.clientX - bounds.left, y: event.clientY - bounds.top};
    }

    function onCanvas(point, size) {
      return point && point.x >= 0 && point.y >= 0 && point.x < size.width && point.y < size.height;
    }

    function updateStatus() {
      const size = viewport();
      const view = currentView(size);
      hover = scene && onCanvas(pointer, size) ? cellAt(pointer, view, size, scene) : null;
      const worldPoint = !scene && state?.sceneIndex === -1 && onCanvas(pointer, size)
        ? unproject(pointer, view, size) : null;
      const x = hover?.x ?? (worldPoint ? Math.round(worldPoint.x) : null);
      const y = hover?.y ?? (worldPoint ? Math.round(worldPoint.y) : null);
      const signature = `${x},${y},${view.scale}`;
      if (signature !== lastStatus) {
        lastStatus = signature;
        handlers.status({x, y, zoom: view.scale});
      }
      scheduleDraw();
    }

    function unitAt(cell) {
      return cell && units.findLast(unit => unit.x === cell.x && unit.y === cell.y);
    }

    function findHit(point, size, view) {
      if (!onCanvas(point, size)) return null;
      if (!scene) return state.sceneIndex === -1 ? hitWorld(point, layout, view, size) : null;
      const cell = cellAt(point, view, size, scene);
      const unit = unitAt(cell);
      if (unit) return {kind: unit.kind, index: unit.index};
      return cell && {kind: 'cell', index: state.sceneIndex, ...cell};
    }

    function updateCursor() {
      if (gesture?.moved && (gesture.kind === 'pan' || gesture.kind === 'node' || gesture.kind === 'unit')) {
        canvas.style.cursor = 'grabbing';
      } else if (state?.tool === 'pan' || space) {
        canvas.style.cursor = 'grab';
      } else {
        canvas.style.cursor = state?.tool === 'select' ? '' : 'crosshair';
      }
    }

    function endGesture(release = true) {
      const id = gesture?.id;
      gesture = null;
      if (release && id != null && canvas.hasPointerCapture(id)) canvas.releasePointerCapture(id);
      updateCursor();
    }

    function addBrushCells(track, to) {
      if (!to) {
        track.lastCell = null;
        return;
      }
      const cells = state.tool === 'exit' ? [to] : lineCells(track.lastCell || to, to);
      if (state.tool === 'exit') track.cells.clear();
      for (const cell of cells) track.cells.set(cellKey(cell), cell);
      track.lastCell = to;
    }

    function draggedNode(view) {
      const start = layout.nodes[gesture.hit.index].point;
      return {
        x: clamp(Math.round(start.x + (pointer.x - gesture.start.x) / view.scale), -100000, 100000),
        y: clamp(Math.round(start.y + (pointer.y - gesture.start.y) / view.scale), -100000, 100000)
      };
    }

    function down(event) {
      if (!state || gesture || (event.button !== 0 && event.button !== 1)) return;
      event.preventDefault();
      canvas.focus({preventScroll: true});
      pointer = pointAt(event);
      const size = viewport();
      const view = currentView(size);
      const hit = findHit(pointer, size, view);
      let kind = 'click';
      if (event.button === 1 || state.tool === 'pan' || space) kind = 'pan';
      else if (scene && BRUSHES.has(state.tool)) kind = 'brush';
      else if (state.tool === 'select' && hit?.kind === 'nodes') kind = 'node';
      else if (state.tool === 'select' && (hit?.kind === 'characters' || hit?.kind === 'monsters')) kind = 'unit';
      else if (!hit || hit.kind === 'cell' || hit.kind === 'links') kind = 'pan';
      if (scene && PLACEMENT.has(state.tool) && event.button === 0 && !space) kind = 'click';
      const forcedPan = event.button === 1 || state.tool === 'pan' || space;
      gesture = {id: event.pointerId, start: pointer, hit, view, kind, forcedPan, moved: false,
        cells: new Map(), lastCell: null};
      if (kind === 'brush') addBrushCells(gesture, cellAt(pointer, view, size, scene));
      canvas.setPointerCapture(event.pointerId);
      updateStatus();
    }

    function move(event) {
      if (!state || (gesture && gesture.id !== event.pointerId)) return;
      pointer = pointAt(event);
      if (gesture) {
        const dx = pointer.x - gesture.start.x;
        const dy = pointer.y - gesture.start.y;
        gesture.moved ||= Math.hypot(dx, dy) >= DRAG_DISTANCE;
        if (gesture.kind === 'pan' && gesture.moved) {
          const {x, y, scale} = gesture.view;
          views.set(key, {x: clamp(x - dx / scale, -MAX_CENTER, MAX_CENTER),
            y: clamp(y - dy / scale, -MAX_CENTER, MAX_CENTER), scale});
        }
        if (gesture.kind === 'brush') {
          const size = viewport();
          addBrushCells(gesture, onCanvas(pointer, size) ? cellAt(pointer, currentView(size), size, scene) : null);
        }
      }
      updateCursor();
      updateStatus();
    }

    function up(event) {
      if (gesture?.id !== event.pointerId) return;
      move(event);
      const track = gesture;
      const {kind, hit, moved} = track;
      const size = viewport();
      const view = currentView(size);
      const landed = onCanvas(pointer, size);
      const cell = scene && landed ? cellAt(pointer, view, size, scene) : null;
      const node = kind === 'node' ? draggedNode(view) : null;
      endGesture();
      if (kind === 'brush') {
        if (track.cells.size) handlers.paint([...track.cells.values()]);
      } else if (kind === 'node' && moved) {
        if (landed) {
          views.set(key, view);
          handlers.moveNode(hit.index, node);
        }
      } else if (kind === 'unit' && moved) {
        const other = unitAt(cell);
        if (!cell) handlers.message('请把单位拖到场景内的格位。');
        else if (other && !selected(hit, other.kind, other.index)) handlers.message('此格已有一个单位。');
        else if (!other) handlers.moveUnit(hit.kind, hit.index, cell);
      } else if (!moved && !track.forcedPan && landed) {
        if (PLACEMENT.has(state.tool) && cell) handlers.paint([cell]);
        else if (!scene && state.tool === 'node' && !hit) {
          const position = unproject(pointer, view, size);
          views.set(key, view);
          handlers.addNode({x: clamp(Math.round(position.x), -100000, 100000),
            y: clamp(Math.round(position.y), -100000, 100000)});
        } else if (hit) handlers.select(hit);
      }
      scheduleDraw();
    }

    function changeZoom(factor, anchor) {
      if (!state || !Number.isFinite(factor) || factor <= 0) return;
      const size = viewport();
      const target = anchor || {x: size.width / 2, y: size.height / 2};
      views.set(key, zoomAt(currentView(size), size, target, factor));
      updateStatus();
    }

    canvas.addEventListener('pointerdown', down);
    canvas.addEventListener('pointermove', move);
    canvas.addEventListener('pointerup', up);
    canvas.addEventListener('pointerleave', () => {
      if (!gesture) {
        pointer = null;
        updateStatus();
      }
    });
    for (const eventName of ['pointercancel', 'lostpointercapture']) {
      canvas.addEventListener(eventName, event => {
        if (gesture?.id === event.pointerId) {
          endGesture(eventName !== 'lostpointercapture');
          pointer = null;
          updateStatus();
        }
      });
    }
    canvas.addEventListener('wheel', event => {
      if (!state) return;
      event.preventDefault();
      if (gesture) return;
      pointer = pointAt(event);
      const delta = event.deltaY * (event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? viewport().height : 1);
      changeZoom(Math.exp(clamp(-delta * .002, -2, 2)), pointer);
    }, {passive: false});
    canvas.addEventListener('keydown', event => {
      if (event.code === 'Space') {
        event.preventDefault();
        space = true;
        updateCursor();
      }
    });
    canvas.addEventListener('keyup', event => {
      if (event.code === 'Space') {
        event.preventDefault();
        space = false;
        updateCursor();
      }
    });
    canvas.addEventListener('blur', () => {
      space = false;
      updateCursor();
    });
    const resize = new window.ResizeObserver(updateStatus);
    resize.observe(canvas);

    function render(next) {
      const local = next.pack.scenes[next.sceneIndex];
      const nextKey = local?.key ?? null;
      if (next.sceneIndex !== state?.sceneIndex || nextKey !== key || next.tool !== state?.tool) endGesture();
      key = nextKey;
      state = next;
      const validDimension = n => Number.isInteger(n) && n >= 1 && n <= 201;
      scene = local && validDimension(local.width) && validDimension(local.height) ? local : null;
      layout = worldLayout(state);
      units = scene ? sceneUnits(state.pack, scene) : [];
      updateCursor();
      updateStatus();
    }

    function locate(selection) {
      if (!state || !selection) return false;
      let point;
      if (scene) {
        const unit = units.find(row => selected(selection, row.kind, row.index));
        if (unit) point = centerOf(unit);
        else if (selected(selection, 'cell', state.sceneIndex) && inside(selection, scene)) point = centerOf(selection);
        else if (selected(selection, 'scenes', state.sceneIndex)) return fit();
      } else if (selection.kind === 'nodes') {
        point = layout.nodes[selection.index]?.point;
      } else if (selection.kind === 'links') {
        const edge = layout.edges.find(edge => edge.index === selection.index);
        if (edge) point = {x: (edge.from.point.x + edge.to.point.x) / 2, y: (edge.from.point.y + edge.to.point.y) / 2};
      } else if (selection.kind === 'pack') {
        return fit();
      }
      if (!point) return false;
      const view = currentView(viewport());
      views.set(key, {...point, scale: Math.max(view.scale, scene ? .78 : .64)});
      updateStatus();
      return true;
    }

    function fit() {
      views.delete(key);
      updateStatus();
      return true;
    }

    function reset() {
      const view = fitView(bounds(), viewport());
      views.set(key, {...view, scale: 1});
      updateStatus();
    }

    function getViews() {
      const keys = new Set([null, ...(state?.pack.scenes ?? []).map(row => row.key)]);
      return [...views].filter(([key]) => keys.has(key)).map(([key, view]) => ({key, ...view}));
    }

    function setViews(records) {
      views = decodeViews(records);
      updateStatus();
    }

    return {render, fit, reset, zoom: changeZoom, locate, getViews, setViews};
  }

  const api = {create, project, unproject, zoomAt, fitView, cellAt, lineCells, hitWorld, decodeViews, ellipsize};
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.PackMap = api;
}(globalThis));
