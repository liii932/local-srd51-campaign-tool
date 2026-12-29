(function (root) {
  'use strict';

  const C = typeof module === 'object' && module.exports ? require('./contract.js') : root.PackContract;
  const DRAFT_LIMIT = 2 * 1024 * 1024;
  const WORLD_LIMIT = 100000;
  const PACK_KEY = /^[a-z][a-z0-9-]{0,39}$/;
  const UNIT_KINDS = ['characters', 'monsters'];
  const FIELDS = {
    pack: ['name', 'openingScene'],
    nodes: ['key', 'name'],
    links: ['from', 'to'],
    scenes: ['key', 'name', 'node', 'width', 'height'],
    characters: ['name', 'classKey', 'backgroundKey', 'raceKey', 'subraceKey', 'scene', 'x', 'y'],
    monsters: ['name', 'ruleKey', 'scene', 'x', 'y'],
  };

  function fail(message) {
    throw new Error(message);
  }

  function isRecord(value) {
    if (value === null || typeof value !== 'object') return false;
    const prototype = Object.getPrototypeOf(value);
    return prototype === Object.prototype || prototype === null;
  }

  function freeze(value) {
    if (value && typeof value === 'object') {
      Object.values(value).forEach(freeze);
      Object.freeze(value);
    }
    return value;
  }

  function emptyPack() {
    return {
      format: 2, name: '未命名战役', nodes: [], links: [], scenes: [],
      openingScene: '', characters: [], monsters: [],
    };
  }

  function layout(index) {
    const column = index % 3;
    return { x: column * 230, y: Math.floor(index / 3) * 150 + (column === 1 ? 24 : 0) };
  }

  function position(value) {
    const withinWorld = (axis) => Number.isFinite(axis) && Math.abs(axis) <= WORLD_LIMIT;
    if (!isRecord(value) || Object.keys(value).length !== 2 || !withinWorld(value.x) || !withinWorld(value.y)) {
      fail('世界节点位置须包含有效的 x 和 y 坐标。');
    }
    return { x: value.x, y: value.y };
  }

  function checkDimensions(width, height) {
    const valid = (dimension) => Number.isInteger(dimension) && dimension >= 1 && dimension <= C.MAX_DIMENSION;
    if (!valid(width) || !valid(height)) fail(`地图宽高须为 1 至 ${C.MAX_DIMENSION} 的整数。`);
  }

  function sameCell(a, b) {
    return a?.x === b?.x && a?.y === b?.y;
  }

  function cellKey({ x, y }) {
    return `${x},${y}`;
  }

  function gridCell(cell) {
    const valid = (axis) => Number.isInteger(axis) && axis >= 0 && axis < C.MAX_DIMENSION;
    return cell && valid(cell.x) && valid(cell.y);
  }

  function inBounds(scene, cell) {
    return gridCell(cell) && cell.x < scene.width && cell.y < scene.height;
  }

  function checkKeys(rows, label) {
    const keys = new Set();
    for (const { key } of rows) {
      if (!PACK_KEY.test(key)) fail(`${label}键须以小写英文字母开头，最多 40 个字母、数字或连字符。`);
      if (keys.has(key)) fail(`${label}键重复。`);
      keys.add(key);
    }
    return keys;
  }

  function pathKey(from, to) {
    return from < to ? `${from}/${to}` : `${to}/${from}`;
  }

  function checkState(pack, positions) {
    C.assertShape(pack);
    if (pack.format !== 2) fail('编辑器只支持格式 2 战役包。');
    if (!Array.isArray(positions) || positions.length !== pack.nodes.length) fail('草稿中的节点位置与世界节点数量不符。');
    positions.forEach(position);
    for (const [kind, max] of Object.entries(C.MAX_ROWS)) {
      if (pack[kind].length > max) fail(`此类条目最多可有 ${max} 项。`);
    }

    const nodes = checkKeys(pack.nodes, '节点');
    const links = new Set();
    for (const { from, to } of pack.links) {
      if (!nodes.has(from) || !nodes.has(to) || from === to) fail('路线须连接两个不同的已声明节点。');
      const key = pathKey(from, to);
      if (links.has(key)) fail('这两个节点之间已有路线。');
      links.add(key);
    }

    const scenes = checkKeys(pack.scenes, '场景');
    if (scenes.size ? !scenes.has(pack.openingScene) : pack.openingScene !== '') fail('开场须引用已声明的场景。');
    let markerCount = 0;
    for (const scene of pack.scenes) {
      if (!nodes.has(scene.node)) fail('场景须属于已声明的节点。');
      checkDimensions(scene.width, scene.height);
      const cells = new Set();
      for (const cell of scene.observationCells ?? []) {
        if (!gridCell(cell) || cells.has(cellKey(cell))) fail('观察格坐标无效或重复。');
        if (!cell.hideAllowed && !cell.blocksSight && cell.cover === 'NONE') fail('观察格须包含观察或掩护标记。');
        if (!C.covers.includes(cell.cover)) fail('观察格掩护等级无效。');
        cells.add(cellKey(cell));
      }
      if (cells.size > C.MAX_OBSERVATION_CELLS_PER_SCENE) fail(`每张地图最多可标记 ${C.MAX_OBSERVATION_CELLS_PER_SCENE} 个观察格。`);
      markerCount += cells.size;
      if (scene.withdrawalCell && !gridCell(scene.withdrawalCell)) fail('撤出格坐标无效。');
    }
    if (markerCount > C.MAX_OBSERVATION_CELLS_PER_PACK) fail(`每个战役包最多可标记 ${C.MAX_OBSERVATION_CELLS_PER_PACK} 个观察格。`);

    const occupied = new Map(pack.scenes.map(({ key }) => [key, new Set()]));
    for (const unit of [...pack.characters, ...pack.monsters]) {
      const cells = occupied.get(unit.scene);
      if (!cells) fail('单位须属于已声明的场景。');
      if (!gridCell(unit)) fail('单位的起始格坐标无效。');
      if (cells.size >= C.MAX_OCCUPANTS) fail('本场景的单位数量已达上限。');
      const key = cellKey(unit);
      if (cells.has(key)) fail('该格已被其他单位占用。');
      cells.add(key);
    }
  }

  function checkExtra(value, parents = new Set(), depth = 1) {
    if (depth > 32) fail('草稿附加数据嵌套过深。');
    if (value === null || typeof value === 'string' || typeof value === 'boolean' || Number.isFinite(value)) return;
    if ((!Array.isArray(value) && !isRecord(value)) || parents.has(value)) fail('草稿附加数据须使用普通 JSON 数据。');
    parents.add(value);
    const entries = Array.isArray(value) ? value : Object.values(value);
    for (const entry of entries) checkExtra(entry, parents, depth + 1);
    parents.delete(value);
  }

  function checkKind(kind, rootAllowed = false) {
    if (!Object.hasOwn(FIELDS, kind) || (!rootAllowed && kind === 'pack')) fail('无法识别编辑条目的类型。');
  }

  function at(rows, index) {
    if (!Number.isInteger(index) || !Object.hasOwn(rows, index)) fail('该编辑条目已不存在。');
    return rows[index];
  }

  function checkFields(kind, fields) {
    if (!isRecord(fields) || Object.keys(fields).some((key) => !FIELDS[kind].includes(key))) {
      fail('编辑条目包含无效字段。');
    }
  }

  function applyFields(record, fields) {
    Object.assign(record, fields);
    for (const key of ['raceKey', 'subraceKey']) {
      if (Object.hasOwn(fields, key) && fields[key] === undefined) delete record[key];
    }
  }

  function nextKey(rows, prefix) {
    const keys = new Set(rows.map(({ key }) => key));
    let index = 1;
    while (keys.has(`${prefix}-${index}`)) index += 1;
    return `${prefix}-${index}`;
  }

  function nextPosition(positions) {
    const occupied = new Set(positions.map(cellKey));
    let index = positions.length;
    while (occupied.has(cellKey(layout(index)))) index += 1;
    return layout(index);
  }

  function newLink(pack, fields) {
    if (Object.hasOwn(fields, 'from') && Object.hasOwn(fields, 'to')) return { ...fields };
    const keys = pack.nodes.map(({ key }) => key);
    if (keys.length < 2) fail('创建路线前需要两个世界节点。');
    const used = new Set(pack.links.map(({ from, to }) => pathKey(from, to)));
    const fromOptions = Object.hasOwn(fields, 'from') ? [fields.from] : keys;
    const toOptions = Object.hasOwn(fields, 'to') ? [fields.to] : keys;
    for (const from of fromOptions) {
      for (const to of toOptions) {
        if (from !== to && !used.has(pathKey(from, to))) return { from, to };
      }
    }
    fail('没有可用的节点组合可创建路线。');
  }

  function findFreeCell(scene, occupied, origin) {
    const anchor = {
      x: Math.min(origin.x, scene.width - 1), y: Math.min(origin.y, scene.height - 1),
    };
    let best;
    let bestDistance = Infinity;
    for (let y = 0; y < scene.height; y += 1) {
      for (let x = 0; x < scene.width; x += 1) {
        const distance = Math.abs(x - anchor.x) + Math.abs(y - anchor.y);
        if (distance >= bestDistance || occupied.has(cellKey({ x, y }))) continue;
        best = { x, y };
        bestDistance = distance;
        if (distance === 0) return best;
      }
    }
    if (!best) fail('场景没有可放置单位的空格。');
    return best;
  }

  function placeUnit(pack, unit, auto, origin, existing) {
    const scene = pack.scenes.find(({ key }) => key === unit.scene);
    if (!scene) fail('放置单位前请选择已声明的场景。');
    if (!auto && !inBounds(scene, unit)) fail('单位的起始格须位于地图内。');
    const occupied = new Set();
    for (const candidate of [...pack.characters, ...pack.monsters]) {
      if (candidate !== existing && candidate.scene === unit.scene) occupied.add(cellKey(candidate));
    }
    if (occupied.size >= C.MAX_OCCUPANTS) fail('本场景的单位数量已达上限。');
    if (auto) Object.assign(unit, findFreeCell(scene, occupied, origin));
    else if (occupied.has(cellKey(unit))) fail('该格已被其他单位占用。');
  }

  function addUnit(pack, kind, fields, origin = { x: 0, y: 0 }) {
    const template = kind === 'characters'
      ? { name: '新角色', classKey: 'fighter', backgroundKey: 'acolyte' }
      : { name: '新怪物', ruleKey: 'monster.wolf' };
    const unit = { ...template, scene: pack.scenes[0]?.key, x: origin.x, y: origin.y };
    applyFields(unit, fields);
    const auto = !Object.hasOwn(fields, 'x') && !Object.hasOwn(fields, 'y');
    placeUnit(pack, unit, auto, origin);
    return unit;
  }

  function replaceReferences(pack, kind, before, after) {
    if (before === after) return;
    if (kind === 'nodes') {
      for (const scene of pack.scenes) if (scene.node === before) scene.node = after;
      for (const link of pack.links) {
        if (link.from === before) link.from = after;
        if (link.to === before) link.to = after;
      }
    }
    if (kind === 'scenes') {
      if (pack.openingScene === before) pack.openingScene = after;
      for (const unit of [...pack.characters, ...pack.monsters]) if (unit.scene === before) unit.scene = after;
    }
  }

  function itemCounts({ scenes = [], links = [], characters = [], monsters = [] }) {
    return [
      [scenes.length, '张场景'], [links.length, '条路线'], [characters.length, '名角色'], [monsters.length, '只怪物'],
      [scenes.reduce((sum, scene) => sum + (scene.observationCells?.length ?? 0), 0), '个观察格'],
      [scenes.filter((scene) => scene.withdrawalCell).length, '个撤出格'],
    ].filter(([count]) => count).map(([count, label]) => `${count} ${label}`);
  }

  function checkBrush(cells, patch) {
    const valid = ['hideAllowed', 'blocksSight', 'cover', 'withdrawal', 'erase'];
    if (!Array.isArray(cells) || !isRecord(patch) || Object.keys(patch).some((key) => !valid.includes(key))) {
      fail('画笔或格位无效。');
    }
    for (const flag of valid.filter((key) => key !== 'cover')) {
      if (Object.hasOwn(patch, flag) && typeof patch[flag] !== 'boolean') fail('画笔选项须为布尔值。');
    }
    if (Object.hasOwn(patch, 'cover') && !C.covers.includes(patch.cover)) fail('画笔掩护等级无效。');
  }

  function paintCells(scene, cells, patch) {
    const observations = new Map((scene.observationCells ?? []).map((cell) => [cellKey(cell), cell]));
    for (const cell of cells) {
      if (!gridCell(cell) || (!patch.erase && !inBounds(scene, cell))) fail('画笔格位须在地图范围内。');
      const key = cellKey(cell);
      const { x, y } = cell;
      const previous = observations.get(key);
      if (patch.erase) {
        observations.delete(key);
      } else if (Object.hasOwn(patch, 'hideAllowed') || Object.hasOwn(patch, 'blocksSight') || Object.hasOwn(patch, 'cover')) {
        const hideAllowed = patch.hideAllowed ?? previous?.hideAllowed ?? false;
        const blocksSight = patch.blocksSight ?? previous?.blocksSight ?? false;
        const cover = patch.cover ?? previous?.cover ?? 'NONE';
        if (hideAllowed || blocksSight || cover !== 'NONE') {
          if (hideAllowed !== previous?.hideAllowed || blocksSight !== previous?.blocksSight || cover !== previous?.cover) {
            observations.set(key, { x, y, hideAllowed, blocksSight, cover });
          }
        } else {
          observations.delete(key);
        }
      }
      if (patch.withdrawal && !patch.erase && !sameCell(scene.withdrawalCell, cell)) scene.withdrawalCell = { x, y };
      else if ((patch.withdrawal === false || patch.erase) && sameCell(scene.withdrawalCell, cell)) delete scene.withdrawalCell;
    }
    if (observations.size || Object.hasOwn(scene, 'observationCells')) scene.observationCells = [...observations.values()];
  }

  function create(initial = emptyPack()) {
    let current;
    let saved;
    const undo = [];
    const redo = [];

    function snapshot(pack, positions) {
      checkState(pack, positions);
      const state = freeze({ pack, positions });
      return { state, text: JSON.stringify(state) };
    }

    function load(pack, positions) {
      const next = snapshot(pack, positions);
      current = next;
      saved = next;
      undo.length = 0;
      redo.length = 0;
    }

    function change(edit) {
      const { pack, positions } = structuredClone(current.state);
      const result = edit(pack, positions);
      const next = snapshot(pack, positions);
      if (next.text !== current.text) {
        undo.push(current);
        redo.length = 0;
        current = next;
      }
      return result;
    }

    C.assertShape(initial);
    load(structuredClone(initial), initial.nodes.map((_, index) => layout(index)));

    return {
      get pack() { return current.state.pack; },
      get positions() { return current.state.positions; },
      get canUndo() { return undo.length > 0; },
      get canRedo() { return redo.length > 0; },
      get dirty() { return current.text !== saved.text; },
      undo() {
        if (!undo.length) return false;
        redo.push(current);
        current = undo.pop();
        return true;
      },
      redo() {
        if (!redo.length) return false;
        undo.push(current);
        current = redo.pop();
        return true;
      },
      markSaved() { saved = current; },
      open(input) {
        const pack = C.parse(input);
        load(pack, pack.nodes.map((_, index) => layout(index)));
        return pack;
      },
      draft(extra = {}) {
        if (!isRecord(extra)) fail('草稿附加数据须为 JSON 对象。');
        checkExtra(extra);
        const text = JSON.stringify({ version: 1, ...current.state, extra });
        C.parseJSON(text, DRAFT_LIMIT);
        return text;
      },
      restore(input) {
        const draft = C.parseJSON(input, DRAFT_LIMIT);
        const fields = ['version', 'pack', 'positions', 'extra'];
        if (!isRecord(draft) || Object.keys(draft).length !== fields.length || fields.some((key) => !Object.hasOwn(draft, key))
            || draft.version !== 1 || !isRecord(draft.extra)) fail('无法识别编辑器草稿格式。');
        load(draft.pack, draft.positions);
        return draft.extra;
      },
      add(kind, fields = {}, worldPosition) {
        checkKind(kind);
        checkFields(kind, fields);
        return change((pack, positions) => {
          let row;
          switch (kind) {
            case 'nodes':
              row = { key: nextKey(pack.nodes, 'node'), name: '新节点', ...fields };
              positions.push(worldPosition === undefined ? nextPosition(positions) : position(worldPosition));
              break;
            case 'links':
              row = newLink(pack, fields);
              break;
            case 'scenes':
              if (!pack.nodes.length) fail('创建场景前需要一个世界节点。');
              row = {
                key: nextKey(pack.scenes, 'scene'), name: '新场景', node: pack.nodes[0]?.key,
                width: 10, height: 7, ...fields,
              };
              if (!pack.scenes.length) pack.openingScene = row.key;
              break;
            default:
              row = addUnit(pack, kind, fields);
          }
          return pack[kind].push(row) - 1;
        });
      },
      copyMonster(index) {
        return change((pack) => {
          const { x, y, ...fields } = at(pack.monsters, index);
          const suffix = '（副本）';
          fields.name = [...fields.name].slice(0, C.MAX_NAME_CODE_POINTS - [...suffix].length).join('') + suffix;
          return pack.monsters.push(addUnit(pack, 'monsters', fields, { x, y })) - 1;
        });
      },
      update(kind, index, fields) {
        checkKind(kind, true);
        checkFields(kind, fields);
        return change((pack) => {
          if (kind === 'pack') {
            applyFields(pack, fields);
            return;
          }
          const previous = at(pack[kind], index);
          const row = { ...previous };
          applyFields(row, fields);
          if (UNIT_KINDS.includes(kind)) {
            const coordinateChanged = Object.hasOwn(fields, 'x') || Object.hasOwn(fields, 'y');
            if (coordinateChanged || row.scene !== previous.scene) placeUnit(pack, row, !coordinateChanged, previous, previous);
          }
          pack[kind][index] = row;
          replaceReferences(pack, kind, previous.key, row.key);
        });
      },
      remove(kind, index) {
        checkKind(kind);
        return change((pack, positions) => {
          const row = at(pack[kind], index);
          const affected = kind === 'nodes' ? pack.scenes.filter((scene) => scene.node === row.key) : [];
          if (kind === 'scenes') affected.push(row);
          const sceneKeys = new Set(affected.map(({ key }) => key));
          pack[kind].splice(index, 1);
          if (kind === 'nodes') {
            positions.splice(index, 1);
            pack.links = pack.links.filter(({ from, to }) => from !== row.key && to !== row.key);
            pack.scenes = pack.scenes.filter(({ key }) => !sceneKeys.has(key));
          }
          if (sceneKeys.size) {
            for (const units of UNIT_KINDS) pack[units] = pack[units].filter(({ scene }) => !sceneKeys.has(scene));
            if (sceneKeys.has(pack.openingScene)) pack.openingScene = pack.scenes[0]?.key ?? '';
          }
        });
      },
      impact(kind, index) {
        checkKind(kind);
        const { pack } = current.state;
        const row = at(pack[kind], index);
        if (kind !== 'nodes' && kind !== 'scenes') return '';
        const scenes = kind === 'nodes' ? pack.scenes.filter((scene) => scene.node === row.key) : [row];
        const sceneKeys = new Set(scenes.map(({ key }) => key));
        const links = kind === 'nodes' ? pack.links.filter(({ from, to }) => from === row.key || to === row.key) : [];
        const characters = pack.characters.filter(({ scene }) => sceneKeys.has(scene));
        const monsters = pack.monsters.filter(({ scene }) => sceneKeys.has(scene));
        const counts = itemCounts({ scenes, links, characters, monsters });
        if (kind === 'scenes') counts.shift();
        const messages = counts.length ? [`同时删除 ${counts.join('、')}。`] : [];
        if (sceneKeys.has(pack.openingScene)) messages.push('将重新选择开场场景，若无其他场景则清空开场。');
        return messages.join('');
      },
      resizeImpact(index, width, height) {
        const { pack } = current.state;
        const scene = at(pack.scenes, index);
        checkDimensions(width, height);
        const willBeOutside = (cell) => inBounds(scene, cell) && !inBounds({ width, height }, cell);
        const characters = pack.characters.filter((unit) => unit.scene === scene.key && willBeOutside(unit));
        const monsters = pack.monsters.filter((unit) => unit.scene === scene.key && willBeOutside(unit));
        const marks = { observationCells: (scene.observationCells ?? []).filter(willBeOutside) };
        if (willBeOutside(scene.withdrawalCell)) marks.withdrawalCell = scene.withdrawalCell;
        const counts = itemCounts({ scenes: [marks], characters, monsters }).slice(1);
        return counts.length ? `调整地图后，${counts.join('、')}将超出地图。请移动单位或擦除标记。` : '';
      },
      moveNode(index, worldPosition) {
        return change((_, positions) => {
          at(positions, index);
          positions[index] = position(worldPosition);
        });
      },
      paint(index, cells, patch) {
        checkBrush(cells, patch);
        return change((pack) => paintCells(at(pack.scenes, index), cells, patch));
      },
    };
  }

  const api = Object.freeze({ create });
  root.PackModel = api;
  if (typeof module === 'object' && module.exports) module.exports = api;
})(globalThis);
