#!/usr/bin/env node
'use strict';

// Exercises the packaged Host markup and scripts with intercepted read-only HTTP fixtures.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');

const webapp = path.resolve(__dirname, '../../src/main/webapp');
const origin = 'http://dm-map.test';
const csp = "default-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'";
const sceneRef = id => ({kind: 'SCENE', id});
const world = {kind: 'WORLD', id: 'world'};
const arena = {id: 'arena', nodeId: world.id, name: '规则竞技场', resolution: 'RULES', mode: 'COMBAT', width: 8, height: 5};
const field = {id: 'field', nodeId: world.id, name: '裁定场地', resolution: 'DM', mode: 'COMBAT', width: 201, height: 201};
const empty = {id: 'empty', nodeId: world.id, name: '空场景', resolution: 'DM', mode: 'EXPLORATION', width: 1, height: 1};
const character = {id: 'hero', name: '战士', kind: 'PC', active: true, level: 1, hitPoints: 10, maximumHitPoints: 10,
  state: {proficiencyBonus: 2, classes: [], knownCantrips: [], resources: [], equipment: [], proficiencies: [], health: {dead: false}}};
const manual = {id: 'manual', name: '<自由卡>', kind: 'NPC', active: true};
const monsterRule = {moduleKey: 'test', ruleType: 'adventure.monster', ruleKey: 'monster.wolf'};
const environment = {moduleKey: 'test', ruleType: 'adventure.environment', ruleKey: 'environment.antimagic'};

const projection = {
  characters: [character], manual: {characters: [{current: manual}]},
  nodes: [{id: world.id, name: '世界节点', adjacent: []}], roots: [], items: [],
  positions: [
    {characterId: character.id, space: sceneRef(arena.id), side: 0, grid: {x: 0, y: 0}},
    {characterId: 'wolf', space: sceneRef(arena.id), side: 1, grid: {x: 7, y: 4}},
    {characterId: manual.id, space: sceneRef(field.id), side: 2, grid: {x: 200, y: 200}}
  ],
  space: {
    focus: {space: world, generation: 0}, scenes: [arena, field, empty],
    monsters: [{id: 'wolf', name: '狼'}],
    clocks: [world, ...[arena, field, empty].map(scene => sceneRef(scene.id))].map(space => ({space, second: 0}))
  },
  rules: {catalog: [{moduleKey: environment.moduleKey, type: environment.ruleType, key: environment.ruleKey, name: '抗魔区域'}]},
  combats: [{events: [], current: {
    combatId: arena.id, status: 'ACTIVE', round: 1, activeOrdinal: 0,
    initiative: [character.id, 'wolf'].map((characterId, i) => ({characterId, rollSource: characterId, d20: 18 - i,
      dexterityModifier: 0, total: 18 - i})),
    combatants: [{characterId: character.id, position: {x: 0, y: 0}, side: 0},
      {characterId: 'wolf', position: {x: 7, y: 4}, side: 1}],
    monsters: [{monsterId: 'wolf', monster: monsterRule, hitPoints: 11}], flows: [],
    observation: {cells: [{position: {x: 0, y: 0}, hideAllowed: true, blocksSight: true, cover: 'HALF'},
      {position: {x: 7, y: 0}, hideAllowed: false, blocksSight: false, cover: 'THREE_QUARTERS'}], pairs: [], checks: []},
    handoff: {exit: {x: 7, y: 0}, withdrawals: []},
    environmentZones: [
      {rule: environment, center: {x: 4, y: 2}, endedOperationId: null},
      {rule: environment, center: {x: 1, y: 1}, endedOperationId: 'ended'}
    ]
  }}]
};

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
      CanvasRenderingContext2D.prototype.fillText = function (label, ...rest) {
        if (this.canvas.id === 'domain-combat-map-canvas') window.mapLabels.push(label);
        return fillText.call(this, label, ...rest);
      };
    });

    let stateReads = 0, active = true;
    const html = await fs.readFile(path.join(webapp, 'WEB-INF/storage.html'), 'utf8');
    const assets = new Set([...html.matchAll(/(?:src|href)="(\/host\/assets\/[\w.-]+)"/g)].map(match => match[1]));
    await page.route('**/*', async route => {
      const request = route.request(), url = new URL(request.url());
      if (url.origin === origin && request.method() === 'GET') {
        if (url.pathname === '/') return route.fulfill({body: html,
          contentType: 'text/html', headers: {'Content-Security-Policy': csp}});
        if (url.pathname === '/api/host/storage/state') {
          stateReads++;
          return route.fulfill({json: {storage: {state: active ? 'ACTIVE' : 'IDLE', runId: active ? 'run' : null,
            residualRunIds: [], saveFiles: []}, campaign: active ? {campaignId: 'campaign', name: '地图夹具', domain: projection} : null,
            savedCampaigns: []}});
        }
        if (url.pathname === '/api/host/storage/players/state') return route.fulfill({json: {configured: false}});
        if (assets.has(url.pathname))
          return route.fulfill({path: path.join(webapp, url.pathname)});
      }
      unexpected.push(`${request.method()} ${url.pathname}`);
      return route.abort();
    });
    await page.goto(origin);
    await page.getByText('战役已就绪。', {exact: true}).waitFor();
    await page.locator('[data-pane="combat"]').click();
    const map = page.locator('#domain-combat-map');
    const status = map.getByRole('status');
    const rows = map.locator('tbody tr');
    const canvas = map.locator('canvas');
    const combatControls = page.locator('#domain-combat-controls');
    const prepare = page.locator('#domain-combat-prepare');
    const nextTurn = page.locator('#domain-combat-next');
    const tab = name => page.locator(`[data-pane="${name}"]`);
    const activeControl = () => page.evaluate(() => `${document.activeElement.id || document.activeElement.form?.id}:${document.activeElement.name || ''}`);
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

    const refresh = async (focus, expected) => {
      projection.space.focus = {space: focus, generation: projection.space.focus.generation + 1};
      await page.evaluate(() => document.dispatchEvent(new Event('dnd:storage-refresh')));
      await status.filter({hasText: expected}).waitFor();
      await page.getByText('战役已就绪。', {exact: true}).waitFor();
      await page.waitForFunction(() => !document.getElementById('storage-workspace').disabled);
    };
    await refresh(sceneRef(arena.id), /X 0–7，Y 0–4/);
    assert.equal(await prepare.isVisible(), false);
    assert.match(await status.innerText(), /第 1 轮，当前回合 战士/);
    assert.match(await combatControls.innerText(), /第 1 轮 · 当前行动者 战士/);
    assert.equal(await nextTurn.isEnabled(), true);
    assert.equal(await page.locator('#check-submit').isDisabled(), true);
    assert.equal(await rows.count(), 6);
    assert.match(await rows.filter({hasText: '抗魔区域'}).innerText(), /\(4, 2\).*环境区域中心/s);
    assert.match(await rows.filter({hasText: '场景撤出格'}).innerText(), /\(7, 0\)/);
    assert.match(await map.locator('[data-current-turn]').innerText(), /战士.*\(0, 0\)/s);
    assert.match(await rows.filter({hasText: '狼'}).innerText(), /\(7, 4\).*怪物/s);
    assert.match(await rows.filter({hasText: '可躲藏'}).innerText(), /\(0, 0\).*可躲藏.*遮挡视线.*半掩护/s);
    assert.match(await rows.filter({hasText: '四分之三掩护'}).innerText(), /\(7, 0\)/);
    assert.equal(await canvas.getAttribute('aria-hidden'), 'true');
    await page.waitForFunction(() => {
      const canvas = document.getElementById('domain-combat-map-canvas');
      if (canvas.width <= 100) return false;
      const context = canvas.getContext('2d');
      return context.getImageData(38, 28, 1, 1).data.join() === '129,80,42,255'
        && context.getImageData(52, 46, 1, 1).data.join() === '88,24,13,255';
    });

    projection.combats[0].current.activeOrdinal = 1;
    projection.combats[0].current.handoff.exit = null;
    projection.combats[0].current.environmentZones[0].endedOperationId = 'finished';
    projection.combats[0].current.observation.cells = [];
    projection.positions[1].grid = {x: 5, y: 4};
    projection.combats[0].current.combatants[1].position = projection.positions[1].grid;
    await refresh(sceneRef(arena.id), /当前回合 狼/);
    assert.match(await combatControls.innerText(), /当前行动者 狼/);
    assert.equal(await page.locator('#domain-monster [name="actorId"]').inputValue(), 'wolf');
    assert.match(await map.locator('[data-current-turn]').innerText(), /狼.*\(5, 4\)/s);
    assert.equal(await rows.count(), 2);
    await page.waitForFunction(() => {
      const context = document.getElementById('domain-combat-map-canvas').getContext('2d');
      return context.getImageData(38, 28, 1, 1).data.join() === '255,255,255,255';
    });

    const battle = projection.combats[0].current;
    battle.flows = [{status: 'ACTIVE', frames: [], movements: [], windows: [], attacks: [], casts: []}];
    await refresh(sceneRef(arena.id), /当前回合 狼/);
    assert.equal(await nextTurn.isDisabled(), true);
    await page.locator('#domain-combat-show-pending').click();
    assert.equal(await page.evaluate(() => document.activeElement.id), 'domain-pending-section');

    battle.flows = [];
    battle.status = arena.mode = 'EXPLORATION';
    battle.activeOrdinal = -1;
    await refresh(sceneRef(arena.id), /X 0–7，Y 0–4/);
    assert.equal(await nextTurn.isVisible(), false);
    assert.equal(await page.locator('#domain-combat-start').isEnabled(), true);
    assert.equal(await page.locator('#check-with-effects').isDisabled(), true);
    await page.locator('#domain-combat-opening-settings').click();
    assert.equal(await page.locator('#domain-opening').getAttribute('open'), '');
    assert.equal(await page.locator('#domain-opening-roster .opening-participant').count(), 2);

    await page.setViewportSize({width: 390, height: 900});
    await page.evaluate(() => { window.mapLabels = []; });
    await refresh(sceneRef(field.id), /X 0–200，Y 0–200/);
    assert.equal(await prepare.textContent(), '打开裁定模式');
    await prepare.press('Enter');
    assert.equal(await activeControl(), 'domain-scene-mode:mode');
    await tab('combat').click();
    assert.match(await rows.first().innerText(), /<自由卡>.*\(200, 200\).*自由卡/s);
    assert.equal(await rows.count(), 1);
    assert.doesNotMatch(await status.innerText(), /当前回合/);
    await map.getByRole('region', {name: '地图标记与坐标'}).focus();
    assert.equal(await page.evaluate(() => document.activeElement.id), 'domain-combat-map-coordinates');
    await page.waitForFunction(() => window.mapLabels.filter(label => label === '200').length >= 2);
    const mapSize = await map.evaluate(element => ({width: element.scrollWidth, visible: element.clientWidth,
      descendants: element.querySelectorAll('*').length}));
    assert.ok(mapSize.visible > 0 && mapSize.width <= mapSize.visible + 1, JSON.stringify(mapSize));
    assert.ok(mapSize.descendants < 32, JSON.stringify(mapSize));

    await refresh(sceneRef(empty.id), /空场景.*X 0–0，Y 0–0/);
    assert.equal(await rows.count(), 0);
    assert.equal(await map.getByText('场景内没有可标记的对象。').isVisible(), true);
    await page.waitForFunction(() => {
      const canvas = document.getElementById('domain-combat-map-canvas');
      return canvas.width > 0 && canvas.width < 120;
    });
    await refresh(world, /局部场景获得执行焦点/);
    assert.equal(await canvas.isVisible(), false);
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
    await page.evaluate(() => document.dispatchEvent(new Event('dnd:storage-refresh')));
    await page.locator('#storage-idle').waitFor();
    assert.equal(await combatControls.isVisible(), false);
    assert.equal(stateReads, 11);
    assert.deepEqual(unexpected, []);
    assert.deepEqual(errors, []);
    console.log(`Combat map browser checks passed (${browser.version()})`);
  } finally {
    await browser.close();
  }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
