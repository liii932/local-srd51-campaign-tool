'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const C = require('../js/contract.js');
const Model = require('../js/model.js');

function populated() {
  const editor = Model.create();
  editor.add('nodes', { key: 'hill', name: '小丘' });
  editor.add('nodes', { key: 'river', name: '河岸' });
  editor.add('links');
  editor.add('scenes', { key: 'orchard', name: '果园', width: 5, height: 5 });
  editor.add('scenes', { key: 'ferry', name: '渡口', node: 'river', width: 5, height: 5 });
  editor.add('characters', { name: '巡林人' });
  editor.add('monsters', { name: '小狼' });
  return editor;
}

test('creates an empty format 2 pack and tracks layout changes through history', () => {
  const editor = Model.create();
  assert.equal(globalThis.PackModel, Model);
  assert.deepEqual(editor.pack, {
    format: 2, name: '未命名战役', nodes: [], links: [], scenes: [], openingScene: '', characters: [], monsters: [],
  });
  assert.equal(editor.canUndo, false);
  assert.equal(editor.canRedo, false);
  assert.equal(editor.dirty, false);
  assert.equal(editor.undo(), false);
  assert.equal(editor.redo(), false);
  assert.throws(() => editor.add('scenes'), /需要一个世界节点/);
  assert.throws(() => editor.add('characters'), /请选择已声明的场景/);

  const position = { x: -38.5, y: 21 };
  assert.equal(editor.add('nodes', { name: '山崖' }, position), 0);
  position.y = 999;
  assert.deepEqual(editor.positions, [{ x: -38.5, y: 21 }]);
  assert.throws(() => { editor.pack.nodes[0].name = '绕过历史'; }, TypeError);
  assert.throws(() => editor.positions.push({ x: 0, y: 0 }), TypeError);
  editor.markSaved();
  editor.moveNode(0, { x: 100, y: 200 });
  assert.equal(editor.dirty, true);
  assert.throws(() => editor.moveNode(0, { x: Infinity, y: 0 }), /节点位置/);
  assert.throws(() => editor.moveNode(0, { x: 100001, y: 0 }), /节点位置/);
  assert.equal(editor.undo(), true);
  assert.deepEqual(editor.positions, [{ x: -38.5, y: 21 }]);
  assert.equal(editor.dirty, false);
  editor.moveNode(0, { x: -38.5, y: 21 });
  assert.equal(editor.canRedo, true);
  editor.redo();
  assert.deepEqual(editor.positions, [{ x: 100, y: 200 }]);
  editor.undo();
  assert.equal(editor.add('nodes'), 1);
  assert.equal(editor.canRedo, false);
  assert.deepEqual(editor.positions[1], { x: 230, y: 24 });
});

test('updates graph references and rolls back duplicate routes and keys', () => {
  const editor = populated();
  assert.equal(editor.pack.openingScene, 'orchard');
  assert.deepEqual(editor.pack.links, [{ from: 'hill', to: 'river' }]);
  assert.throws(() => editor.add('links', { from: 'river', to: 'hill' }), /已有路线/);
  assert.throws(() => editor.update('links', 0, { to: 'hill' }), /两个不同/);
  assert.throws(() => editor.update('nodes', 0, { key: 'river' }), /节点键重复/);
  assert.throws(() => editor.update('scenes', 0, { key: 'ferry' }), /场景键重复/);
  assert.throws(() => editor.update('pack', 0, { openingScene: 'road' }), /开场须引用/);
  editor.update('nodes', 0, { key: 'ridge' });
  assert.deepEqual(editor.pack.links, [{ from: 'ridge', to: 'river' }]);
  assert.equal(editor.pack.scenes[0].node, 'ridge');
  editor.update('scenes', 0, { key: 'farm' });
  assert.equal(editor.pack.openingScene, 'farm');
  assert.equal(editor.pack.characters[0].scene, 'farm');
  assert.equal(editor.pack.monsters[0].scene, 'farm');
  editor.update('pack', null, { openingScene: 'ferry', name: '' });
  assert.equal(editor.pack.openingScene, 'ferry');
  assert.equal(editor.pack.name, '');
  assert.match(C.validate(editor.pack)[0].message, /名称/);
});

test('previews and reverses cascaded node and scene deletion', () => {
  const editor = populated();
  editor.paint(0, [{ x: 1, y: 2 }], { hideAllowed: true, withdrawal: true });
  editor.moveNode(1, { x: 51, y: 23 });
  const before = editor.draft();
  assert.equal(editor.impact('links', 0), '');
  assert.match(editor.impact('nodes', 0), /场景.*路线.*角色.*怪物.*观察格.*撤出格.*开场/);
  editor.remove('nodes', 0);
  assert.deepEqual(editor.pack.nodes.map((node) => node.key), ['river']);
  assert.deepEqual(editor.positions, [{ x: 51, y: 23 }]);
  assert.deepEqual(editor.pack.links, []);
  assert.deepEqual(editor.pack.characters, []);
  assert.deepEqual(editor.pack.monsters, []);
  assert.equal(editor.pack.openingScene, 'ferry');
  editor.undo();
  assert.equal(editor.draft(), before);
  editor.redo();
  assert.match(editor.impact('scenes', 0), /开场/);
  editor.remove('scenes', 0);
  assert.equal(editor.pack.openingScene, '');
  assert.equal(editor.pack.nodes.length, 1);
});

test('places and copies units in the nearest free grid cell', () => {
  const editor = populated();
  assert.deepEqual(editor.pack.characters[0], {
    name: '巡林人', classKey: 'fighter', backgroundKey: 'acolyte', scene: 'orchard', x: 0, y: 0,
  });
  assert.deepEqual(editor.pack.monsters[0], { name: '小狼', ruleKey: 'monster.wolf', scene: 'orchard', x: 1, y: 0 });
  assert.equal(editor.copyMonster(0), 1);
  assert.deepEqual(editor.pack.monsters[1], { name: '小狼（副本）', ruleKey: 'monster.wolf', scene: 'orchard', x: 2, y: 0 });
  editor.add('monsters', { scene: 'ferry', x: 1, y: 0 });
  editor.update('monsters', 0, { scene: 'ferry' });
  assert.deepEqual(editor.pack.monsters[0], { name: '小狼', ruleKey: 'monster.wolf', scene: 'ferry', x: 0, y: 0 });
  const before = editor.draft();
  assert.throws(() => editor.update('characters', 0, { scene: 'ferry', x: 0, y: 0 }), /已被其他单位占用/);
  assert.throws(() => editor.update('characters', 0, { x: 0.5 }), /起始格/);
  assert.throws(() => editor.add('monsters', { x: -1, y: 0 }), /起始格/);
  assert.throws(() => editor.add('monsters', { scene: 'missing' }), /请选择已声明的场景/);
  assert.equal(editor.draft(), before);
  editor.update('characters', 0, { raceKey: 'dwarf', subraceKey: 'hill_dwarf' });
  editor.update('characters', 0, { raceKey: 'human', subraceKey: undefined });
  assert.equal(Object.hasOwn(editor.pack.characters[0], 'subraceKey'), false);
  assert.equal(C.validate(editor.pack).length, 0);
});

test('paints a stroke atomically and preserves other marks and unit placement', () => {
  const editor = populated();
  const cells = [{ x: 0, y: 0 }, { x: 1, y: 0 }, { x: 2, y: 0 }];
  editor.paint(0, cells, { hideAllowed: true });
  assert.equal(editor.pack.scenes[0].observationCells.length, 3);
  assert.equal(editor.pack.scenes[0].observationCells[0].cover, 'NONE');
  assert.equal(editor.pack.scenes[0].observationCells[0].blocksSight, false);
  editor.undo();
  assert.equal(editor.pack.scenes[0].observationCells, undefined);
  editor.redo();
  editor.paint(0, [cells[0]], { cover: 'HALF', blocksSight: true, withdrawal: true });
  editor.paint(0, [cells[0]], { blocksSight: false });
  assert.deepEqual(editor.pack.scenes[0].observationCells[0], {
    x: 0, y: 0, hideAllowed: true, blocksSight: false, cover: 'HALF',
  });
  assert.deepEqual(editor.pack.scenes[0].withdrawalCell, cells[0]);

  const before = editor.draft();
  assert.throws(() => editor.paint(0, [cells[0], { x: 6, y: 2 }], { cover: 'TOTAL' }), /地图范围/);
  assert.throws(() => editor.paint(0, cells, { cover: 'UNKNOWN' }), /掩护等级/);
  assert.equal(editor.draft(), before);
  editor.paint(0, [cells[0]], { erase: true });
  assert.equal(editor.pack.scenes[0].observationCells.length, 2);
  assert.equal(editor.pack.scenes[0].withdrawalCell, undefined);
  assert.equal(editor.pack.characters[0].x, 0);
  assert.equal(editor.pack.characters[0].y, 0);
  editor.undo();
  assert.equal(editor.draft(), before);
});

test('runs collection and observation budget checks before changing history', () => {
  const editor = populated();
  editor.update('scenes', 0, { width: 40 });
  editor.markSaved();
  const cells = Array.from({ length: 33 }, (_, x) => ({ x, y: 0 }));
  assert.throws(() => editor.paint(0, cells, { hideAllowed: true }), /最多可标记 32/);
  assert.equal(editor.pack.scenes[0].observationCells, undefined);
  assert.equal(editor.dirty, false);
  editor.paint(0, cells.slice(0, -1), { hideAllowed: true });
  assert.equal(editor.pack.scenes[0].observationCells.length, 32);
  for (let i = editor.pack.nodes.length; i < C.MAX_ROWS.nodes; i += 1) editor.add('nodes');
  assert.throws(() => editor.add('nodes'), /最多可有 16 项/);
  assert.equal(editor.positions.length, C.MAX_ROWS.nodes);
});

test('shrinks a scene with dangling map content and allows repair', () => {
  const editor = populated();
  editor.paint(0, [{ x: 4, y: 4 }], { blocksSight: true, withdrawal: true });
  assert.equal(editor.resizeImpact(0, 5, 5), '');
  assert.match(editor.resizeImpact(0, 1, 4), /怪物.*观察格.*撤出格/);
  editor.update('scenes', 0, { width: 1, height: 4 });
  assert.equal(editor.pack.monsters[0].x, 1);
  assert.equal(editor.pack.scenes[0].observationCells[0].x, 4);
  assert.ok(C.validate(editor.pack).length > 0);
  assert.throws(() => editor.update('scenes', 0, { width: 0 }), /地图宽高/);
  editor.paint(0, [{ x: 4, y: 4 }], { erase: true });
  editor.update('monsters', 0, { x: 0, y: 1 });
  assert.deepEqual(C.validate(editor.pack), []);
});

test('leaves edits and history intact when an opening attempt fails', () => {
  const editor = populated();
  const formal = C.stringify(editor.pack);
  editor.markSaved();
  editor.moveNode(0, { x: 900, y: 20 });
  editor.add('monsters');
  editor.undo();
  const previous = editor.draft();
  assert.throws(() => editor.open('{"format":2,"format":2}'), /重复字段/);
  assert.throws(() => editor.open(new Uint8Array([0xff])), /无效的 UTF-8/);
  assert.equal(editor.draft(), previous);
  assert.equal(editor.canUndo, true);
  assert.equal(editor.canRedo, true);
  assert.equal(editor.dirty, true);
  editor.open(new TextEncoder().encode(formal));
  assert.equal(editor.dirty, false);
  assert.equal(editor.canUndo, false);
  assert.equal(editor.canRedo, false);
  assert.deepEqual(editor.positions, [{ x: 0, y: 0 }, { x: 230, y: 24 }]);
  assert.equal(C.stringify(editor.pack), formal);
});

test('recovers invalid authoring state in drafts while keeping editor metadata out of exports', () => {
  const editor = populated();
  editor.update('scenes', 0, { width: 1 });
  editor.update('pack', 0, { name: '' });
  editor.moveNode(0, { x: -180.25, y: 430 });
  const view = { scale: 1.2, selected: 'orphan', layers: ['units', 'marks'] };
  const draft = editor.draft(view);
  const restored = Model.create();
  assert.deepEqual(restored.restore(new TextEncoder().encode(draft)), view);
  assert.deepEqual(restored.pack, editor.pack);
  assert.deepEqual(restored.positions, editor.positions);
  assert.equal(restored.canUndo, false);
  assert.equal(restored.dirty, false);
  assert.throws(() => C.parse(draft));
  assert.throws(() => C.stringify(restored.pack), /名称/);
  restored.update('pack', null, { name: '战役' });
  restored.update('scenes', 0, { width: 2 });
  const output = C.stringify(restored.pack);
  assert.deepEqual(C.parse(output), restored.pack);
  assert.deepEqual(Object.keys(JSON.parse(output)).sort(), [
    'characters', 'format', 'links', 'monsters', 'name', 'nodes', 'openingScene', 'scenes',
  ]);
});

test('rejects invalid or oversized drafts without replacing the current editor state', () => {
  const editor = populated();
  const before = editor.draft();
  const changedDraft = (mutate) => {
    const data = JSON.parse(before);
    mutate(data);
    return JSON.stringify(data);
  };
  assert.throws(() => editor.restore(changedDraft((data) => { data.version = 2; })), /草稿格式/);
  assert.throws(() => editor.restore(changedDraft((data) => { data.pack.format = 1; })), /格式 2/);
  assert.throws(() => editor.restore(changedDraft((data) => { data.positions.pop(); })), /节点位置/);
  assert.throws(() => editor.restore(changedDraft((data) => { data.pack.monsters[0].scene = 'missing'; })), /单位须属于/);
  assert.throws(() => editor.restore(changedDraft((data) => { data.extra = []; })), /草稿格式/);
  assert.throws(() => editor.draft({ text: '藤'.repeat(700000) }), /大小上限/);
  assert.throws(() => editor.restore(' '.repeat(2 * 1024 * 1024 + 1)), /大小上限/);
  const cyclic = {};
  cyclic.cycle = cyclic;
  assert.throws(() => editor.draft(cyclic), /普通 JSON 数据/);
  assert.throws(() => editor.draft({ bad: NaN }), /普通 JSON 数据/);
  assert.equal(editor.draft(), before);
  assert.equal(editor.dirty, true);
  assert.equal(editor.canUndo, true);
});
