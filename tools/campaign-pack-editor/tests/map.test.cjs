'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const map = require('../js/map.js');

const size = {width: 900, height: 620};

function near(actual, expected) {
  assert.ok(Math.abs(actual - expected) < 1e-8, `Expected ${actual} to equal ${expected}`);
}

function nearPoint(actual, expected) {
  near(actual.x, expected.x);
  near(actual.y, expected.y);
}

test('screen and world transforms round-trip through scale and pan', () => {
  for (const scale of [.02, .5, 1, 3]) {
    const view = {x: -26, y: 124, scale};
    const position = {x: 162, y: -18.3};
    nearPoint(map.unproject(map.project(position, view, size), view, size), position);
  }
});

test('zoom keeps the world point under the cursor fixed and clamps the scale', () => {
  const anchor = {x: 110, y: 381};
  const initial = {x: 92, y: -871, scale: .7};
  const before = map.unproject(anchor, initial, size);
  const enlarged = map.zoomAt(initial, size, anchor, 1.7);
  nearPoint(map.unproject(anchor, enlarged, size), before);
  const smaller = map.zoomAt(enlarged, size, anchor, 1 / 1.7);
  nearPoint(smaller, initial);
  near(smaller.scale, initial.scale);
  assert.equal(map.zoomAt(initial, size, anchor, 1e6).scale, 5);
});

test('fit centers bounds and keeps all 201 by 201 cells on a narrow canvas', () => {
  const narrow = {width: 170, height: 360};
  const bounds = {left: 0, right: 201 * 52, top: 0, bottom: 201 * 52};
  const view = map.fitView(bounds, narrow);
  const first = map.project({x: bounds.left, y: bounds.top}, view, narrow);
  const last = map.project({x: bounds.right, y: bounds.bottom}, view, narrow);
  assert.ok(first.x > 0 && first.y > 0);
  assert.ok(last.x < narrow.width && last.y < narrow.height);
  near(view.x, bounds.right / 2);
  near(view.y, bounds.bottom / 2);
});

test('cell hit testing uses half-open map boundaries with zero-based coordinates', () => {
  const view = {x: 52, y: 52, scale: 1};
  const scene = {width: 2, height: 2};
  const at = (x, y) => map.cellAt(map.project({x, y}, view, size), view, size, scene);
  assert.deepEqual(at(0, 0), {x: 0, y: 0});
  assert.deepEqual(at(51.999, 52), {x: 0, y: 1});
  assert.deepEqual(at(52, 52), {x: 1, y: 1});
  assert.deepEqual(at(103.999, 103.999), {x: 1, y: 1});
  assert.equal(at(-.01, 52), null);
  assert.equal(at(104, 52), null);
  assert.equal(at(0, 104), null);
});

test('node cards take precedence over routes and segment hits stop at their endpoints', () => {
  const first = {index: 0, point: {x: 0, y: 0}};
  const second = {index: 1, point: {x: 230, y: 0}};
  const layout = {nodes: [first, second], edges: [{index: 4, from: first, to: second}]};
  const view = {x: 100, y: 20, scale: .8};
  const at = (x, y) => map.hitWorld(map.project({x, y}, view, size), layout, view, size);
  assert.deepEqual(at(64, 0), {kind: 'nodes', index: 0});
  assert.deepEqual(at(116, 5), {kind: 'links', index: 4});
  assert.equal(at(116, 14), null);
  assert.equal(at(320, 0), null);
});

test('a sparse pointer path visits intermediate cells in both drag directions', () => {
  const from = {x: 4, y: 6};
  const to = {x: 0, y: 3};
  const path = map.lineCells(from, to);
  assert.deepEqual(path, [{x: 4, y: 6}, {x: 3, y: 5}, {x: 2, y: 5}, {x: 1, y: 4}, {x: 0, y: 3}]);
  assert.deepEqual(map.lineCells(from, from), [from]);
  assert.deepEqual(map.lineCells(to, from), path.toReversed());
});

test('draft view restoration rejects duplicate keys and malformed numeric values', () => {
  const world = {key: null, x: -192, y: 2, scale: 1.25};
  const room = {key: 'old-keep', x: 65, y: 42.5, scale: .9};
  const restored = map.decodeViews([world, room]);
  assert.deepEqual(restored.get(null), {x: -192, y: 2, scale: 1.25});
  assert.deepEqual(restored.get('old-keep'), {x: 65, y: 42.5, scale: .9});
  for (const records of [null, [world, world], [world, {...room, scale: '1'}], [{...room, x: Infinity}],
    [{...room, scale: 0}], [{...room, key: 'OLD-KEEP'}], [{...room, extra: 0}]]) {
    assert.equal(map.decodeViews(records).size, 0);
  }
});

test('long drawing labels use a bounded Unicode prefix and text measurement count', () => {
  const measured = [];
  const context = {measureText(value) {
    const length = Array.from(value).length;
    measured.push(length);
    return {width: length * 13};
  }};
  const long = '𠮷地图'.repeat(100000);
  assert.equal(map.ellipsize(context, long, 39), '𠮷地…');
  assert.ok(measured.length <= 9);
  assert.ok(Math.max(...measured) <= 97);
  assert.equal(map.ellipsize(context, '旅行者', 39), '旅行者');
  assert.equal(map.ellipsize(context, long, 12), '');
  assert.equal(Array.from(map.ellipsize(context, long, 1e6)).length, 97);
});

function fixture(screen = size) {
  const scene = {key: 'hall', node: 'keep', name: '大殿', width: 10, height: 7};
  const state = {pack: {
    nodes: [{key: 'keep', name: '堡垒'}], links: [], scenes: [scene], openingScene: scene.key,
    characters: [{name: '旅行者', scene: scene.key, x: 2, y: 2}], monsters: [{name: '狼', scene: scene.key, x: 3, y: 2}]
  }, positions: [{x: 0, y: 0}], sceneIndex: 0, selection: {kind: 'scenes', index: 0}, tool: 'select', routeStart: null};
  const events = new Map();
  const output = [];
  const commands = [];
  let frame;
  let path = [];
  const handlers = Object.fromEntries(['select', 'moveNode', 'moveUnit', 'paint', 'addNode', 'status', 'message']
    .map(name => [name, (...args) => {
      if (name !== 'status') output.push([name, ...args]);
    }]));
  const context = new Proxy({
    measureText: value => ({width: Array.from(value).length * 7}),
    beginPath() { path = []; },
    moveTo(x, y) { path.push({x, y}); },
    lineTo(x, y) { path.push({x, y}); },
    stroke() { commands.push(['stroke', this.strokeStyle, this.lineWidth, path]); }
  }, {get(target, key) {
    return key in target ? target[key] : (...args) => commands.push([key, ...args]);
  }});
  const canvas = {
    ownerDocument: {defaultView: {requestAnimationFrame: callback => { frame = callback; return 1; },
      ResizeObserver: class { observe() {} }}},
    style: {}, focus() {}, getContext: () => context, getBoundingClientRect: () => ({...screen, left: 9, top: 13}),
    setPointerCapture() {}, releasePointerCapture() {}, hasPointerCapture: () => false,
    addEventListener: (name, listener) => events.set(name, listener)
  };
  const editor = map.create(canvas, handlers);
  editor.render(state);
  editor.reset();
  const view = editor.getViews()[0];
  function fire(name, point, extra = {}) {
    events.get(name)({pointerId: 1, clientX: point.x + 9, clientY: point.y + 13, button: 0, preventDefault() {}, ...extra});
  }
  function screenCell(x, y) {
    return map.project({x: (x + .5) * 52, y: (y + .5) * 52}, view, screen);
  }
  function flushDrawing() {
    frame();
    return commands.splice(0);
  }
  return {editor, state, output, fire, screenCell, flushDrawing};
}

test('select clicks prioritize units and select an empty cell independently', () => {
  const {fire, screenCell, output} = fixture();
  for (const point of [screenCell(2, 2), screenCell(4, 1)]) {
    fire('pointerdown', point);
    fire('pointerup', point);
  }
  assert.deepEqual(output, [['select', {kind: 'characters', index: 0}],
    ['select', {kind: 'cell', index: 0, x: 4, y: 1}]]);
});

test('unit movement rejects an occupied destination and middle drag pans without moving a unit', () => {
  const {editor, fire, screenCell, output} = fixture();
  const unit = screenCell(2, 2);
  fire('pointerdown', unit);
  fire('pointerup', screenCell(3, 2));
  assert.deepEqual(output.map(command => command[0]), ['message']);
  fire('pointerdown', unit);
  fire('pointerup', screenCell(5, 2));
  assert.deepEqual(output.at(-1), ['moveUnit', 'characters', 0, {x: 5, y: 2}]);
  const before = editor.getViews()[0];
  fire('pointerdown', unit, {button: 1});
  fire('pointermove', {x: unit.x + 25, y: unit.y - 10}, {button: 1});
  fire('pointerup', {x: unit.x + 25, y: unit.y - 10}, {button: 1});
  const after = editor.getViews()[0];
  assert.equal(after.x, before.x - 25);
  assert.equal(after.y, before.y + 10);
  assert.equal(output.length, 2);
});

test('a brush commits one deduplicated gesture and placement ignores a drag', () => {
  const {editor, state, fire, screenCell, output} = fixture();
  const start = screenCell(1, 2);
  const end = screenCell(4, 2);
  editor.render({...state, tool: 'hide'});
  fire('pointerdown', start);
  fire('pointermove', end);
  fire('pointermove', start);
  assert.deepEqual(output, []);
  fire('pointerup', start);
  assert.deepEqual(output, [['paint', [{x: 1, y: 2}, {x: 2, y: 2}, {x: 3, y: 2}, {x: 4, y: 2}]]]);
  editor.render({...state, tool: 'monster'});
  fire('pointerdown', start);
  fire('pointerup', end);
  assert.equal(output.length, 1);
  fire('pointerdown', end);
  fire('pointerup', end);
  assert.deepEqual(output.at(-1), ['paint', [{x: 4, y: 2}]]);
});

test('draft views remain independent per scene and reset when cleared', () => {
  const {editor, state} = fixture();
  const local = editor.getViews()[0];
  editor.render({...state, sceneIndex: -1});
  editor.reset();
  editor.zoom(.6);
  assert.deepEqual(editor.getViews(), [local, {key: null, x: 0, y: 0, scale: .6}]);
  assert.equal(editor.locate({kind: 'nodes', index: 0}), true);
  assert.equal(editor.getViews()[1].scale, .64);
  editor.setViews(null);
  assert.deepEqual(editor.getViews(), []);
});

test('node dragging or adding preserves the current world view across a bounds change', () => {
  const {editor, state, fire, output} = fixture();
  const world = {...state, sceneIndex: -1};
  editor.render(world);
  editor.fit();
  const center = {x: size.width / 2, y: size.height / 2};
  const moved = {x: center.x + 50, y: center.y + 25};
  fire('pointerdown', center);
  fire('pointerup', moved);
  assert.deepEqual(output.at(-1), ['moveNode', 0, {x: 40, y: 20}]);
  const expected = {key: null, x: 0, y: 0, scale: 1.25};
  assert.deepEqual(editor.getViews().at(-1), expected);
  editor.render({...world, positions: [{x: 40, y: 20}], tool: 'node'});
  editor.fit();
  const blank = {x: 100, y: 110};
  fire('pointerdown', blank);
  fire('pointerup', blank);
  assert.deepEqual(output.at(-1), ['addNode', {x: -240, y: -140}]);
  assert.deepEqual(editor.getViews().at(-1), {...expected, x: 40, y: 20});
});

test('cover bars are visible and pawn names leave room for cover and withdrawal marks', () => {
  const {editor, state, flushDrawing} = fixture();
  const scene = state.pack.scenes[0];
  state.pack.monsters[0].name = '守门狼';
  editor.render(state);
  editor.zoom(1.4);
  const visibleNames = flushDrawing().filter(([op]) => op === 'fillText').map(([, text]) => text);
  assert.ok(visibleNames.includes('旅行者') && visibleNames.includes('守门狼'));
  scene.observationCells = ['HALF', 'THREE_QUARTERS', 'TOTAL'].map((cover, n) => ({x: [2, 4, 5][n], y: 2, cover}));
  scene.withdrawalCell = {x: 3, y: 2};
  editor.render(state);
  const drawing = flushDrawing();
  const labels = drawing.filter(([op]) => op === 'fillText').map(([, text]) => text);
  assert.ok(labels.includes('旅') && labels.includes('守'));
  assert.ok(!labels.includes('旅行者') && !labels.includes('守门狼'));
  const bars = drawing.filter(([op, color]) => op === 'stroke' && color === '#a87631');
  assert.equal(bars.length, 1 + 2 + 3);
  for (const [, , width, [start, end]] of bars) {
    assert.ok(width >= 3);
    assert.ok(end.x - start.x >= 12);
  }
});

test('a maximum grid keeps sparse axis values and avoids drawing a full cell matrix', () => {
  const {editor, state, flushDrawing} = fixture({width: 170, height: 360});
  Object.assign(state.pack.scenes[0], {width: 201, height: 201});
  editor.render(state);
  editor.fit();
  const fitted = flushDrawing();
  const axes = fitted.filter(([op, text]) => op === 'fillText' && text === '100');
  assert.equal(axes.length, 2);
  assert.ok(axes[0][2] > axes[1][2] && axes[0][3] < axes[1][3]);
  assert.ok(fitted.length < 310);
  editor.zoom(1e-6);
  const tiny = flushDrawing();
  assert.equal(tiny.filter(([op, text]) => op === 'fillText' && text === '0–200').length, 2);
  assert.ok(tiny.length < 260);
});
