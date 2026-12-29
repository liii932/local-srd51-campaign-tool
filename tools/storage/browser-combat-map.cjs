#!/usr/bin/env node
'use strict';

// Exercises the packaged Host markup and scripts with intercepted read-only HTTP fixtures.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');

const webapp = path.resolve(__dirname, '../../src/main/webapp');
const origin = 'http://127.0.0.1:8800';
const csp = "default-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'";
const gridPadding = {left: 36, top: 26, right: 18, bottom: 15};
const sceneRef = id => ({kind: 'SCENE', id});
const world = {kind: 'WORLD', id: 'world'};
const arena = {id: 'arena', nodeId: world.id, name: '规则竞技场', resolution: 'RULES', mode: 'COMBAT', width: 8, height: 5};
const field = {id: 'field', nodeId: world.id, name: '裁定场地', resolution: 'DM', mode: 'COMBAT', width: 201, height: 201};
const empty = {id: 'empty', nodeId: world.id, name: '空场景', resolution: 'DM', mode: 'EXPLORATION', width: 1, height: 1};
const character = {id: 'hero', name: '战士', kind: 'PC', active: true, level: 1, hitPoints: 10, maximumHitPoints: 10,
  history: {events: []},
  state: {proficiencyBonus: 2, classes: [], knownCantrips: [], resources: [], equipment: [], proficiencies: [],
    health: {dead: false}, rest: {active: null}}};
const manual = {id: 'manual', name: '<自由卡>', kind: 'NPC', active: true};
const monsterRule = {moduleKey: 'test', ruleType: 'adventure.monster', ruleKey: 'monster.wolf'};
const environment = {moduleKey: 'test', ruleType: 'adventure.environment', ruleKey: 'environment.antimagic'};

const projection = {
  creationNumbers: {wolf: 1, 'other-wolf': 2}, latestChecks: {}, eventTail: 2,
  characters: [character], manual: {characters: [{current: manual}]},
  nodes: [{id: world.id, name: '世界节点', adjacent: []}], items: [],
  roots: [
    {kind: 'monster-create', subjectId: 'wolf', sequence: 1},
    {kind: 'monster-create', subjectId: 'other-wolf', sequence: 2}
  ],
  positions: [
    {characterId: character.id, space: sceneRef(arena.id), side: 0, grid: {x: 0, y: 0}},
    {characterId: 'wolf', space: sceneRef(arena.id), side: 1, grid: {x: 7, y: 0}},
    {characterId: manual.id, space: sceneRef(field.id), side: 2, grid: {x: 200, y: 200}}
  ],
  space: {
    focus: {space: world, generation: 0}, scenes: [arena, field, empty],
    monsters: [{id: 'wolf', name: '狼', disposition: 'FREE'}, {id: 'other-wolf', name: '狼', disposition: 'FREE'}],
    clocks: [world, ...[arena, field, empty].map(scene => sceneRef(scene.id))].map(space => ({space, second: 0}))
  },
  rules: {catalog: [{moduleKey: environment.moduleKey, type: environment.ruleType, key: environment.ruleKey, name: '抗魔区域'}]},
  combats: [{events: [], withdrawals: [], current: {
    combatId: arena.id, status: 'ACTIVE', round: 1, activeOrdinal: 0,
    initiative: [character.id, 'wolf'].map((characterId, i) => ({characterId, rollSource: characterId, d20: 18 - i,
      dexterityModifier: 0, total: 18 - i})),
    combatants: [{characterId: character.id, position: {x: 0, y: 0}, side: 0},
      {characterId: 'wolf', position: {x: 7, y: 0}, side: 1}],
    monsters: [{monsterId: 'wolf', monster: monsterRule, hitPoints: 11, disposition: 'FREE'}], flows: [],
    monsterRests: [], concentrationHolders: [], shields: [], readyPreparations: [], ongoingEffects: [],
    observation: {cells: [{position: {x: 0, y: 0}, hideAllowed: true, blocksSight: true, cover: 'HALF'},
      {position: {x: 7, y: 0}, hideAllowed: false, blocksSight: false, cover: 'THREE_QUARTERS'}], pairs: [], checks: []},
    handoff: {exit: {x: 7, y: 0}, withdrawals: []},
    environmentZones: [
      {rule: environment, center: {x: 7, y: 0}, endedOperationId: null},
      {rule: environment, center: {x: 1, y: 1}, endedOperationId: 'ended'}
    ]
  }}]
};

async function canvasPoint(canvas, scene, x, y) {
  return canvas.evaluate((element, {width, height, x, y, padding}) => {
    const rect = element.getBoundingClientRect();
    const cellWidth = (element.width - padding.left - padding.right) / width;
    const cellHeight = (element.height - padding.top - padding.bottom) / height;
    return {
      x: rect.left + (padding.left + cellWidth * x) * rect.width / element.width,
      y: rect.top + (padding.top + cellHeight * y) * rect.height / element.height
    };
  }, {width: scene.width, height: scene.height, x, y, padding: gridPadding});
}

async function run() {
  const browser = await chromium.launch({headless: true});
  try {
    const page = await browser.newPage({viewport: {width: 1440, height: 1050}, locale: 'zh-CN'});
    page.setDefaultTimeout(7000);
    const errors = [], unexpected = [];
    page.on('pageerror', error => errors.push(error.message));
    page.on('console', message => {
      if (message.type() === 'error') errors.push(message.text());
    });
    await page.addInitScript(() => {
      const fillText = CanvasRenderingContext2D.prototype.fillText;
      window.mapLabels = [];
      window.formSubmits = 0;
      document.addEventListener('submit', () => { window.formSubmits++; }, true);
      CanvasRenderingContext2D.prototype.fillText = function (label, ...rest) {
        if (this.canvas.id === 'domain-combat-map-canvas') window.mapLabels.push(label);
        return fillText.call(this, label, ...rest);
      };
      const strokeRect = CanvasRenderingContext2D.prototype.strokeRect;
      CanvasRenderingContext2D.prototype.strokeRect = function (left, top, width, height) {
        if (this.canvas.id === 'sidebar-combat-map-canvas' && this.strokeStyle === '#797979') {
          window.sidebarGrid = {left, top, width, height};
        }
        strokeRect.call(this, left, top, width, height);
      };
    });

    let stateReads = 0, active = true, nextStateReadBarrier = null;
    const html = await fs.readFile(path.join(webapp, 'WEB-INF/storage.html'), 'utf8');
    const assets = new Set([...html.matchAll(/(?:src|href)="(\/host\/assets\/[\w.-]+)"/g)].map(match => match[1]));
    await page.route('**/*', async route => {
      const request = route.request(), url = new URL(request.url());
      if (url.origin === origin && request.method() === 'GET') {
        if (url.pathname === '/') return route.fulfill({body: html,
          contentType: 'text/html', headers: {'Content-Security-Policy': csp}});
        if (url.pathname === '/api/host/storage/state') {
          stateReads++;
          const barrier = nextStateReadBarrier;
          nextStateReadBarrier = null;
          if (barrier) await barrier;
          return route.fulfill({json: {
            status: 'OK',
            storage: {state: active ? 'ACTIVE' : 'IDLE', runId: active ? 'run' : null,
              epoch: '1', residualRunIds: [], saveFiles: []},
            campaign: active ? {campaignId: 'campaign', name: '地图夹具', revision: 0, history: [], domain: projection} : null,
            savedCampaigns: [], csrf: 'fixture'
          }});
        }
        if (url.pathname === '/api/host/storage/players/state') return route.fulfill({json: {configured: false}});
        if (assets.has(url.pathname))
          return route.fulfill({path: path.join(webapp, url.pathname)});
      }
      unexpected.push(`${request.method()} ${url.pathname}`);
      return route.abort();
    });
    await page.goto(origin, {waitUntil: 'domcontentloaded'});
    await page.getByText('战役已就绪。', {exact: true}).waitFor();
    await page.locator('[data-pane="combat"]').click();
    const map = page.locator('#domain-combat-map');
    const toggle = map.getByRole('button', {name: '战斗地图', exact: true});
    const status = page.locator('#domain-combat-map-status');
    const sidebar = page.locator('#sidebar-combat-map');
    const sidebarCanvas = sidebar.locator('canvas');
    const markerList = page.locator('#domain-combat-map-marker-list');
    const markerTable = markerList.locator('table');
    const rows = page.locator('#domain-combat-map-markers tr');
    const details = page.locator('#domain-combat-map-cell-info');
    const canvas = page.locator('#domain-combat-map-canvas');
    const scroller = page.locator('#workspace-center-scroll');
    const workspace = page.locator('#storage-workspace');
    const actionForm = page.locator('#domain-combat');
    const fieldOf = name => actionForm.locator(`[name="${name}"]`);
    const draft = () => actionForm.evaluate(form => Object.fromEntries(
      ['combatId', 'actorId', 'kind', 'x', 'y', 'path', 'dragPath'].map(name => [name, form.elements[name].value])));
    const assertEmptyMove = async () => {
      const {x, y, path, dragPath} = await draft();
      assert.deepEqual({x, y, path, dragPath}, {x: '', y: '', path: '', dragPath: ''});
      assert.ok(await page.locator('#cancel-map-move').isHidden());
    };
    const cellPoint = (x, y) => canvasPoint(canvas, arena, x + .5, y + .5);
    const clickGrid = async (x, y) => {
      const point = await cellPoint(x, y);
      await page.mouse.click(point.x, point.y);
    };
    const dispatchHiddenClick = point => canvas.dispatchEvent('click', {clientX: point.x, clientY: point.y});
    const refreshStorage = () => page.evaluate(() => document.dispatchEvent(new Event('dnd:storage-refresh')));
    const settled = () => page.locator('#storage-workspace[aria-busy="false"]').waitFor();
    const combatControls = page.locator('#domain-combat-controls');
    const prepare = page.locator('#domain-combat-prepare');
    const nextTurn = page.locator('#domain-combat-next');
    const tab = name => page.locator(`[data-pane="${name}"]`);
    const activeControl = () => page.evaluate(() => `${document.activeElement.id || document.activeElement.form?.id}:${document.activeElement.name || ''}`);
    const nextPaint = () => page.evaluate(() => new Promise(resolve =>
      requestAnimationFrame(() => requestAnimationFrame(resolve))));
    const tabButtons = await page.locator('.tabs [data-pane]').evaluateAll(buttons =>
      buttons.map(button => `.tabs [data-pane="${button.dataset.pane}"]`));
    assert.equal(tabButtons.length, 8);
    const toolbarControls = ['#storage-save', '#storage-end', '#dm-command',
      '#dm-command-line button[type="submit"]', '#dm-command-help-toggle', ...tabButtons];
    const toolbar = ['#storage-campaign-name', '#domain-focus-current', '.tabs', ...toolbarControls];
    const fixed = [...toolbar, '#domain-combat-map-canvas'];
    const measureLayout = () => page.evaluate(selectors => Object.fromEntries(selectors.map(selector => {
      const element = document.querySelector(selector);
      const {x, y, width, height} = element.getBoundingClientRect();
      const hit = element.contains(document.elementFromPoint(x + width / 2, y + height / 2));
      return [selector, {x, y, width, height, hit}];
    })), [...fixed, '#domain-combat-map', '#workspace-center-scroll']);
    const assertLayoutUnchanged = (viewport, before, after, selectors) => {
      for (const selector of selectors) {
        for (const property of ['x', 'y', 'width', 'height']) {
          assert.ok(Math.abs(before[selector][property] - after[selector][property]) <= 1,
            JSON.stringify({viewport, selector, before: before[selector], after: after[selector]}));
        }
      }
    };
    assert.equal(await combatControls.isVisible(), true);
    assert.equal(await prepare.textContent(), '选择规则场景');
    await prepare.press('Enter');
    assert.equal(await activeControl(), 'domain-focus-set:');
    assert.equal(await page.locator('#domain-space-choice').inputValue(), 'SCENE:arena');
    assert.match(await page.locator('#domain-focus-current').textContent(), /世界节点/);
    assert.equal(stateReads, 1);
    await tab('combat').click();
    assert.match(await status.innerText(), /局部场景获得执行焦点/);
    assert.equal(await canvas.isVisible(), false);
    assert.equal(await sidebar.isVisible(), false);
    assert.equal(await map.getByRole('button', {name: '世界地图'}).isDisabled(), true);

    const refresh = async (focus, expected) => {
      projection.space.focus = {space: focus, generation: projection.space.focus.generation + 1};
      await refreshStorage();
      await status.filter({hasText: expected}).waitFor();
      await page.getByText('战役已就绪。', {exact: true}).waitFor();
      await settled();
    };
    await refresh(sceneRef(arena.id), /X 0–7，Y 0–4/);
    assert.equal(await toggle.getAttribute('aria-expanded'), 'false');
    assert.equal(await canvas.isVisible(), false);
    await sidebarCanvas.waitFor();
    assert.match(await sidebar.innerText(), /规则竞技场.*当前回合 战士/);
    const cardsBounds = await page.locator('#character-browser-scroll').boundingBox();
    assert.ok((await sidebar.boundingBox()).y >= cardsBounds.y + cardsBounds.height);
    const collapsedHeight = (await scroller.boundingBox()).height;
    await toggle.click();
    await canvas.waitFor();
    await nextPaint();
    assert.equal(await toggle.getAttribute('aria-expanded'), 'true');
    assert.ok((await scroller.boundingBox()).height < collapsedHeight);
    assert.equal(await prepare.isVisible(), false);
    assert.match(await status.innerText(), /第 1 轮，当前回合 战士/);
    assert.match(await combatControls.innerText(), /第 1 轮 · 当前行动者 战士/);
    assert.equal(await nextTurn.isEnabled(), true);
    assert.equal(await page.locator('#check-submit').isDisabled(), true);
    assert.equal(await markerList.evaluate(element => element.open), false);
    assert.equal(await markerTable.isVisible(), false);
    assert.equal(await scroller.locator('#domain-combat-map-marker-list').count(), 1);
    assert.equal(await scroller.locator('#domain-combat-map').count(), 0);
    await markerList.locator('summary').press('Enter');
    assert.equal(await markerTable.isVisible(), true);
    const markerColumns = await markerTable.locator('thead th').allTextContents();
    assert.deepEqual(markerColumns, ['标记', '对象', '位置 (X, Y)', '状态']);
    assert.ok((await rows.evaluateAll(elements => elements.map(row => row.cells.length))).every(count => count === 4));
    assert.equal(await rows.count(), 6);
    assert.match(await rows.filter({hasText: '抗魔区域'}).innerText(), /\(7, 0\).*环境区域中心/s);
    assert.match(await rows.filter({hasText: '场景撤出格'}).innerText(), /\(7, 0\)/);
    assert.match(await markerList.locator('[data-current-turn]').innerText(), /战士.*\(0, 0\)/s);
    assert.match(await rows.filter({hasText: '狼'}).innerText(), /狼 #1.*\(7, 0\).*怪物/s);
    assert.match(await rows.filter({hasText: '可躲藏'}).innerText(), /\(0, 0\).*可躲藏.*遮挡视线.*半掩护/s);
    assert.match(await rows.filter({hasText: '四分之三掩护'}).innerText(), /\(7, 0\)/);
    await markerList.locator('summary').press('Enter');
    assert.equal(await markerTable.isVisible(), false);
    await page.waitForFunction(({left, top, right, bottom, width, height}) => {
      const canvas = document.getElementById('domain-combat-map-canvas');
      if (canvas.width <= 100) return false;
      const context = canvas.getContext('2d');
      const cellWidth = (canvas.width - left - right) / width;
      const cellHeight = (canvas.height - top - bottom) / height;
      return context.getImageData(left + 2, top + 2, 1, 1).data.join() === '129,80,42,255'
        && context.getImageData(left + cellWidth * .35, top + cellHeight * .43, 1, 1).data.join() === '88,24,13,255';
    }, {...gridPadding, width: arena.width, height: arena.height});

    const overlap = await cellPoint(7, 0);
    await page.mouse.move(overlap.x, overlap.y);
    await details.waitFor();
    assert.deepEqual(await details.locator('thead th').allTextContents(), markerColumns);
    const detailsRows = details.locator('tbody tr');
    assert.equal(await detailsRows.count(), 4);
    assert.deepEqual(await detailsRows.locator('td:nth-child(3)').allTextContents(), Array(4).fill('(7, 0)'));
    for (const name of ['狼 #1', '场景撤出格', '观察标记格', '抗魔区域']) {
      assert.equal(await detailsRows.getByText(name, {exact: true}).count(), 1);
    }
    await page.mouse.move(0, 0);
    await details.waitFor({state: 'hidden'});

    const readsBeforeDraft = stateReads;
    await fieldOf('kind').selectOption('DODGE');
    for (const {viewport, destination} of [
      {viewport: {width: 1440, height: 1050}, destination: [1, 2]},
      {viewport: {width: 2048, height: 1117}, destination: [4, 2]},
      {viewport: {width: 390, height: 844}, destination: [2, 3]},
      {viewport: {width: 1280, height: 480}, destination: [7, 4]}
    ]) {
      await page.setViewportSize(viewport);
      await page.evaluate(() => window.scrollTo(0, 0));
      await scroller.evaluate(element => { element.scrollTop = 0; });
      await nextPaint();
      const before = await measureLayout();
      const pointBefore = await cellPoint(...destination);
      for (const selector of fixed) {
        const {x, y, width, height} = before[selector];
        assert.ok(width > 0 && height > 0 && x >= 0 && y >= 0
          && x + width <= viewport.width + 1 && y + height <= viewport.height + 1,
          JSON.stringify({viewport, selector, bounds: before[selector]}));
      }
      const mapTop = before['#domain-combat-map'].y;
      const formBounds = before['#workspace-center-scroll'];
      assert.ok(formBounds.width > 0 && formBounds.height > 0, JSON.stringify({viewport, formBounds}));
      for (const selector of toolbar) {
        const {y, height} = before[selector];
        assert.ok(y + height <= Math.min(mapTop, formBounds.y) + 1,
          JSON.stringify({viewport, selector, bottom: y + height, mapTop, formTop: formBounds.y}));
      }
      if (viewport.width >= 1440) {
        const campaignName = before['#storage-campaign-name'];
        const focus = before['#domain-focus-current'];
        const save = before['#storage-save'];
        assert.ok(campaignName.x + campaignName.width <= focus.x + 1 && focus.x + focus.width <= save.x + 1
          && Math.max(campaignName.y, focus.y, save.y) < Math.min(
            campaignName.y + campaignName.height, focus.y + focus.height, save.y + save.height),
          JSON.stringify({campaignName, focus, save}));
        assert.ok(before['#dm-command'].width <= before['.tabs'].width * .8,
          JSON.stringify({input: before['#dm-command'], tabs: before['.tabs']}));
      }
      await page.mouse.move(formBounds.x + formBounds.width / 2, formBounds.y + formBounds.height / 2);
      await page.mouse.wheel(0, 640);
      await nextPaint();
      const scrollDistance = await scroller.evaluate(element => element.scrollTop);
      assert.ok(scrollDistance > 0, JSON.stringify({viewport, formBounds}));
      const after = await measureLayout();
      const pointAfter = await cellPoint(...destination);
      assertLayoutUnchanged(viewport, before, after, fixed);
      for (const selector of toolbarControls) {
        assert.ok(after[selector].hit, JSON.stringify({viewport, selector, bounds: after[selector]}));
      }
      assert.ok(Math.abs(pointBefore.x - pointAfter.x) <= 1 && Math.abs(pointBefore.y - pointAfter.y) <= 1);
      await clickGrid(...destination);
      assert.deepEqual(await draft(), {combatId: arena.id, actorId: character.id, kind: 'MOVE',
        x: String(destination[0]), y: String(destination[1]), path: '', dragPath: ''});
      await page.locator('#dm-command').click();
      assert.equal(await activeControl(), 'dm-command:command');
      const combatLayout = await measureLayout();
      await tab('world').click();
      assert.equal(await tab('world').getAttribute('aria-pressed'), 'true');
      assert.equal(await canvas.isVisible(), false);
      assert.equal(await sidebarCanvas.isVisible(), true);
      assertLayoutUnchanged(viewport, combatLayout, await measureLayout(), toolbar);
      await tab('combat').click();
      assert.equal(await tab('combat').getAttribute('aria-pressed'), 'true');
      await canvas.waitFor();
      await nextPaint();
      assertLayoutUnchanged(viewport, combatLayout, await measureLayout(), fixed);
      await fieldOf('path').click();
      assert.equal(await activeControl(), 'domain-combat:path');
    }

    await fieldOf('path').fill('1,0\n2,1\n3,1');
    await clickGrid(3, 2);
    const updatedPath = await draft();
    assert.deepEqual([updatedPath.x, updatedPath.y, updatedPath.path], ['3', '2', '1,0\n2,1\n3,2']);
    assert.match(await page.locator('#domain-combat-map-move-status').innerText(), /路径|末格/);

    const outside = await canvasPoint(canvas, arena, -.25, .5);
    await page.mouse.click(outside.x, outside.y);
    assert.deepEqual(await draft(), updatedPath);
    assert.equal(stateReads, readsBeforeDraft);

    await page.setViewportSize({width: 1440, height: 1050});
    await toggle.click();
    assert.equal(await canvas.isVisible(), false);
    assert.deepEqual(await draft(), updatedPath);
    await nextPaint();
    const sidebarBounds = await sidebarCanvas.boundingBox();
    const board = () => page.evaluate(() => window.sidebarGrid);
    const fitted = await board();
    await sidebar.getByRole('button', {name: '放大地图'}).click();
    const zoomed = await board();
    assert.ok(zoomed.width > fitted.width);
    assert.deepEqual(await draft(), updatedPath);
    const center = {x: sidebarBounds.x + sidebarBounds.width / 2, y: sidebarBounds.y + sidebarBounds.height / 2};
    await page.mouse.move(center.x, center.y);
    await page.mouse.down();
    await page.mouse.move(center.x + 24, center.y + 18, {steps: 4});
    await page.mouse.up();
    await nextPaint();
    const panned = await board();
    assert.ok(panned.left > zoomed.left);
    assert.deepEqual(await draft(), updatedPath);
    await page.mouse.click(sidebarBounds.x + panned.left + panned.width * 4.5 / arena.width,
      sidebarBounds.y + panned.top + panned.height * 2.5 / arena.height);
    const sidebarDraft = await draft();
    assert.deepEqual([sidebarDraft.x, sidebarDraft.y, sidebarDraft.path], ['4', '2', '1,0\n2,1\n4,2']);
    await tab('world').click();
    assert.equal(await sidebarCanvas.isVisible(), true);
    assert.deepEqual(await board(), panned);
    await page.mouse.click(center.x, center.y);
    assert.deepEqual(await draft(), sidebarDraft);
    await tab('combat').click();
    await sidebar.getByRole('button', {name: '适应窗口'}).click();
    assert.deepEqual(await board(), fitted);
    await toggle.click();
    await nextPaint();

    await clickGrid(1, 0);
    const preserved = await draft();
    let resumeStateRead;
    nextStateReadBarrier = new Promise(resolve => { resumeStateRead = resolve; });
    try {
      await refreshStorage();
      await page.waitForFunction(() => document.getElementById('storage-workspace').disabled);
      assert.equal(await workspace.getAttribute('aria-busy'), 'true');
      await clickGrid(4, 0);
      assert.deepEqual(await draft(), preserved);
    } finally {
      resumeStateRead();
      await settled();
    }

    const oldCanvasPoint = await cellPoint(4, 0);
    await tab('world').click();
    assert.equal(await canvas.isVisible(), false);
    await details.waitFor({state: 'hidden'});
    const hiddenDraft = await draft();
    await dispatchHiddenClick(oldCanvasPoint);
    assert.deepEqual(await draft(), hiddenDraft);
    await tab('combat').click();

    projection.combats[0].current.activeOrdinal = 1;
    projection.combats[0].current.handoff.exit = null;
    projection.combats[0].current.environmentZones[0].endedOperationId = 'finished';
    projection.combats[0].current.observation.cells = [];
    projection.positions[1].grid = {x: 5, y: 4};
    projection.combats[0].current.combatants[1].position = projection.positions[1].grid;
    await refresh(sceneRef(arena.id), /当前回合 狼/);
    await assertEmptyMove();
    assert.match(await combatControls.innerText(), /当前行动者 狼/);
    assert.equal(await page.locator('#domain-monster [name="actorId"]').inputValue(), 'wolf');
    assert.match(await markerList.locator('[data-current-turn]').textContent(), /狼.*\(5, 4\)/s);
    assert.equal(await rows.count(), 2);
    await page.waitForFunction(() => {
      const context = document.getElementById('domain-combat-map-canvas').getContext('2d');
      return context.getImageData(38, 28, 1, 1).data.join() === '255,255,255,255';
    });

    const battle = projection.combats[0].current;
    battle.meleeControl = {grapples: [{grappleKey: 'test-grapple', grapplerId: character.id, targetId: 'wolf', hand: 'MAIN_HAND'}], contests: []};
    battle.shields = [{actorId: character.id, status: 'ACTIVE'}];
    battle.readyPreparations = [{actorId: character.id, status: 'ARMED'}];
    await refresh(sceneRef(arena.id), /当前回合 狼/);
    await tab('world').click();
    const leave = page.locator('#domain-leave-blockers');
    assert.match(await leave.innerText(), /战士仍在擒抱狼 #1/);
    for (const issue of [/战士的护盾术.*其下一回合开始/, /战士仍持有预备动作.*其下一回合开始/]) {
      const turn = leave.getByRole('listitem').filter({hasText: issue}).getByRole('link', {name: '下一行动者'});
      assert.equal(await turn.isVisible(), true);
      await turn.click();
      assert.equal(await page.evaluate(() => document.activeElement.id), 'domain-combat-next');
    }
    await leave.getByRole('link', {name: '释放擒抱（无需动作）'}).click();
    assert.equal(await page.evaluate(() => document.activeElement.parentElement.id), 'grapple-status-test-grapple');
    assert.equal(await page.locator('#grapple-status-test-grapple button').isEnabled(), true);

    battle.flows = [{status: 'ACTIVE', frames: [], movements: [], windows: [], attacks: [], casts: []}];
    battle.readyPreparations[0].status = 'PREPARING';
    await refresh(sceneRef(arena.id), /当前回合 狼/);
    assert.equal(await nextTurn.isDisabled(), true);
    await tab('world').click();
    for (const issue of [/战士的护盾术/, /战士的预备动作尚在结算/])
      assert.equal(await leave.getByRole('listitem').filter({hasText: issue}).getByRole('link', {name: '下一步与反应'}).isVisible(), true);
    await tab('combat').click();
    const pendingDraft = await draft();
    await clickGrid(4, 4);
    assert.deepEqual(await draft(), pendingDraft);
    await page.locator('#domain-combat-show-pending').click();
    assert.equal(await page.evaluate(() => document.activeElement.id), 'domain-pending-section');

    battle.flows = [];
    battle.meleeControl = {grapples: [], contests: []};
    battle.shields = [];
    battle.readyPreparations = [];
    battle.status = arena.mode = 'EXPLORATION';
    battle.activeOrdinal = -1;
    character.state.health.dead = true;
    character.state.equipment = [{itemId: 'sword', item: {moduleKey: 'test', ruleType: 'equipment.item', ruleKey: 'item.longsword'},
      location: 'GROUND', groundCombatId: arena.id, groundX: 0, groundY: 0}];
    await refresh(sceneRef(arena.id), /X 0–7，Y 0–4/);
    await tab('world').click();
    const fallen = page.locator('#domain-scene-leave-subjects-hero');
    await fallen.check();
    await page.locator('#domain-scene-leave-subjects-wolf').check();
    assert.match(await leave.innerText(), /战士已死亡，无法取回装备。可取消勾选该角色/);
    const depart = page.locator('#domain-scene-leave button');
    assert.equal(await depart.isDisabled(), true);
    await leave.getByRole('link', {name: '返回该角色的勾选项'}).click();
    assert.equal(await page.evaluate(() => document.activeElement.id), 'domain-scene-leave-subjects-hero');
    await fallen.uncheck();
    assert.equal(await depart.isEnabled(), true);
    character.state.health.dead = false;
    character.state.equipment = [];
    await tab('combat').click();
    assert.equal(await nextTurn.isVisible(), false);
    assert.equal(await page.locator('#domain-combat-start').isEnabled(), true);
    assert.equal(await page.locator('#check-with-effects').isDisabled(), true);
    const explorationDraft = await draft();
    await clickGrid(0, 4);
    assert.deepEqual(await draft(), explorationDraft);
    await fieldOf('kind').selectOption('EXPLORATION_MOVE');
    await fieldOf('path').fill('1,0\n2,0');
    await page.locator('#domain-combat-opening-settings').click();
    assert.equal(await page.locator('#domain-opening').getAttribute('open'), '');
    assert.equal(await page.locator('#domain-opening-roster .opening-participant').count(), 2);
    const stealth = page.locator('[data-participant-id="wolf"] .opening-stealth');
    await stealth.selectOption('solo');
    await page.keyboard.press('Escape');
    assert.equal(await page.locator('#domain-opening').isVisible(), false);
    await toggle.click();
    assert.equal(await canvas.isVisible(), false);
    await sidebar.getByRole('button', {name: '放大地图'}).click();
    assert.equal(await stealth.inputValue(), 'solo');
    await page.locator('#domain-opening-edit').click();
    assert.equal(await page.locator('#domain-opening').getAttribute('open'), '');
    await page.locator('#domain-opening-done').click();
    await toggle.click();
    assert.equal(await stealth.inputValue(), 'solo');

    await page.setViewportSize({width: 390, height: 900});
    await page.evaluate(() => { window.mapLabels = []; });
    await refresh(sceneRef(field.id), /X 0–200，Y 0–200/);
    assert.equal(await prepare.textContent(), '打开裁定模式');
    await assertEmptyMove();
    await prepare.press('Enter');
    assert.equal(await activeControl(), 'domain-scene-mode:mode');
    await tab('combat').click();
    await markerList.locator('summary').press('Enter');
    assert.match(await rows.first().innerText(), /<自由卡>.*\(200, 200\).*自由卡/s);
    assert.equal(await rows.count(), 1);
    assert.doesNotMatch(await status.innerText(), /当前回合/);
    await markerList.getByRole('region', {name: '地图标记与坐标'}).focus();
    assert.equal(await page.evaluate(() => document.activeElement.id), 'domain-combat-map-coordinates');
    await page.waitForFunction(() => window.mapLabels.filter(label => label === '200').length >= 2);
    const mapSize = await map.evaluate(element => ({width: element.scrollWidth, visible: element.clientWidth,
      descendants: element.querySelectorAll('*').length}));
    assert.ok(mapSize.visible > 0 && mapSize.width <= mapSize.visible + 1, JSON.stringify(mapSize));
    assert.ok(mapSize.descendants < 60, JSON.stringify(mapSize));

    await refresh(sceneRef(empty.id), /空场景.*X 0–0，Y 0–0/);
    assert.equal(await rows.count(), 0);
    assert.equal(await page.getByText('场景内没有可标记的对象。').isVisible(), true);
    await page.waitForFunction(() => {
      const canvas = document.getElementById('domain-combat-map-canvas');
      return canvas.width > 0 && canvas.width < 120;
    });
    await refresh(world, /局部场景获得执行焦点/);
    assert.equal(await canvas.isVisible(), false);
    assert.equal(await sidebarCanvas.isVisible(), false);
    assert.equal(await rows.count(), 0);
    projection.space.scenes = [];
    projection.positions = [];
    projection.combats = [];
    await refresh(world, /局部场景获得执行焦点/);
    assert.equal(await prepare.textContent(), '准备战斗场景');
    await prepare.press('Enter');
    assert.equal(await activeControl(), 'domain-scene-create:name');
    await tab('combat').click();
    projection.nodes = [];
    await refresh(null, /局部场景获得执行焦点/);
    assert.match(await combatControls.innerText(), /先建立世界地点/);
    assert.equal(await combatControls.evaluate(element => element.scrollWidth <= element.clientWidth + 1), true);
    await prepare.press('Enter');
    assert.equal(await activeControl(), 'domain-node:name');
    active = false;
    await refreshStorage();
    await page.locator('#storage-idle').waitFor();
    assert.equal(await combatControls.isVisible(), false);
    for (const selector of fixed) {
      assert.equal(await page.locator(selector).isVisible(), false, selector);
    }
    const idleDraft = await draft();
    await dispatchHiddenClick(oldCanvasPoint);
    assert.deepEqual(await draft(), idleDraft);
    assert.equal(stateReads, 13);
    assert.equal(await page.evaluate(() => window.formSubmits), 0);
    assert.deepEqual(unexpected, []);
    assert.deepEqual(errors, []);
    console.log(`Combat map browser checks passed (${browser.version()})`);
  } finally {
    await browser.close();
  }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
