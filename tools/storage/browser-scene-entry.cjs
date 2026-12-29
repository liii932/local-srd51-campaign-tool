#!/usr/bin/env node
'use strict';

// Loads the workbench with intercepted assets and state. No application or database is required.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');

const webapp = path.resolve(__dirname, '../../src/main/webapp');
const origin = 'http://127.0.0.1:8800';
const anchor = {kind: 'WORLD', id: 'anchor'};
const sceneRef = id => ({kind: 'SCENE', id});
const scenes = ['full', 'visited', 'dm'].map(id => ({id, name: id, nodeId: anchor.id, width: 12, height: 8,
  resolution: id === 'dm' ? 'DM' : 'RULES', mode: 'EXPLORATION'}));
const ruleCards = ['returning', 'former', 'newcomer'].map(id => ({id, name: id, kind: 'PC', active: true, level: 1,
  history: {events: []},
  hitPoints: 10, maximumHitPoints: 10, state: {proficiencyBonus: 2, classes: [], equipment: [], resources: [],
    proficiencies: [], knownCantrips: [], health: {dead: false}, rest: {active: null}}}));
const manual = {id: 'manual', name: '自由卡', kind: 'NPC', active: true};
const resident = {id: 'resident', name: '已在场的自由卡', kind: 'NPC', active: true};
const monsterRule = {moduleKey: 'fixture', ruleType: 'adventure.monster', ruleKey: 'monster.wolf'};
const fullRoster = Array.from({length: 64}, (_, n) => ({monsterId: `wolf-${n}`, monster: monsterRule,
  disposition: n === 63 ? 'CAPTURED' : 'FREE', hitPoints: 11}));
const battle = (id, monsters, members) => ({events: [], withdrawals: [], members: members.map(characterId => ({characterId})),
  current: {combatId: id, status: 'EXPLORATION', version: 0, initiative: [], flows: [], monsterRests: [],
    concentrationHolders: [], shields: [], readyPreparations: [], ongoingEffects: [], environmentZones: [], monsters,
    observation: {cells: [], pairs: [], checks: []},
    combatants: monsters.map(({monsterId: characterId}, n) => ({characterId, side: 1,
      position: {x: n % 12, y: Math.floor(n / 12)}}))}});
const combats = [battle('full', fullRoster, []), battle('visited', [], ['returning', 'former'])];
const projection = {
  // Small character and batch limits let the fixture exercise both with a few participants.
  sceneAdmissionLimits: {ruleSubjects: 64, ruleCharacters: 2, transferSubjects: 2},
  creationNumbers: {}, latestChecks: {}, eventTail: 0,
  characters: ruleCards, manual: {characters: [manual, resident].map(current => ({current}))}, combats, roots: [], items: [],
  participation: {members: [], controls: [], shares: [], exploration: []},
  rules: {catalog: []}, nodes: [{id: anchor.id, name: '锚点', adjacent: []}],
  positions: [...ruleCards, manual].map(({id: characterId}) => ({characterId, space: anchor, version: 3, grid: null, side: 0}))
    .concat({characterId: resident.id, space: sceneRef('full'), version: 1, grid: {x: 4, y: 5}, side: 0})
    .concat(combats[0].current.combatants.map(({characterId, side, position: grid}) =>
      ({characterId, space: sceneRef('full'), version: 1, grid, side}))),
  space: {focus: {space: anchor, generation: 3}, scenes,
    monsters: fullRoster.map(({monsterId: id, disposition}) => ({id, name: id, disposition})),
    clocks: [anchor, ...scenes.map(scene => sceneRef(scene.id))].map(space => ({space, second: 0}))}
};

async function run() {
  const html = await fs.readFile(path.join(webapp, 'WEB-INF/storage.html'), 'utf8');
  const assets = new Set([...html.matchAll(/(?:src|href)="(\/host\/assets\/[\w.-]+)"/g)].map(match => match[1]));
  const browser = await chromium.launch({headless: true});
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(6000);
    const errors = [], submissions = [];
    page.on('pageerror', error => errors.push(error.message));
    const state = {status: 'OK', storage: {state: 'ACTIVE', runId: 'run', epoch: '1', residualRunIds: [], saveFiles: []},
      campaign: {campaignId: 'fixture', name: '入场夹具', revision: 2, history: [], domain: projection},
      savedCampaigns: [], csrf: 'fixture'};
    await page.route('**/*', async route => {
      const request = route.request(), {origin: requestOrigin, pathname} = new URL(request.url());
      if (requestOrigin === origin && request.method() === 'GET') {
        if (pathname === '/') return route.fulfill({body: html, contentType: 'text/html'});
        if (pathname === '/api/host/storage/state') return route.fulfill({json: state});
        if (pathname === '/api/host/storage/players/state') return route.fulfill({json: {configured: false}});
        if (assets.has(pathname)) return route.fulfill({path: path.join(webapp, pathname)});
      }
      if (requestOrigin === origin && request.method() === 'POST' && pathname === '/api/host/storage/domain') {
        const body = new URLSearchParams(request.postData());
        const payload = JSON.parse(body.get('payload'));
        submissions.push({action: body.get('action'), payload});
        const requestId = request.headers()['x-request-id'];
        const space = sceneRef(payload.sceneId);
        const after = {...projection.space, focus: {space, generation: 4}};
        const positions = projection.positions.map(row => {
          const entry = payload.subjects.find(subject => subject.id === row.characterId);
          return entry ? {...row, space, version: row.version + 1, side: Number(entry.side),
            grid: {x: Number(entry.x), y: Number(entry.y)}} : row;
        });
        const root = {kind: 'scene-enter', operationId: requestId, sequence: 1, space: {
          before: projection.space, after, beforePositions: projection.positions, afterPositions: positions, request: body.get('payload')}};
        return route.fulfill({json: {...state, commandResult: {requestId, sequence: root.sequence, replayed: false},
          campaign: {...state.campaign, revision: 3, domain: {...projection, space: after, positions, eventTail: root.sequence, roots: [root]}}}});
      }
      return route.abort();
    });
    const metrics = await page.context().newCDPSession(page);
    const layouts = [];
    const name = '同名战役与原来进度'.repeat(15);
    const source = '12345678-1111-4000-8000-000000000001', saved = '87654321-1111-4000-8000-000000000002';
    state.campaign.name = name;
    Object.assign(state.storage, {sourceFileKey: source, sourceEventTail: 91});
    state.savedCampaigns = [source, saved].map(fileKey => ({fileKey, name, available: true, eventTail: 91,
      savedAt: '2026-08-10T00:00:00Z'}));
    for (const withSave of [false, true]) {
      if (withSave) Object.assign(state.storage, {lastSavedFileAvailable: true, lastSavedFileKey: saved, runSavedFileKey: saved});
      await page.goto(origin);
      await page.getByText('战役已就绪。', {exact: true}).waitFor();
      await page.locator('[data-pane="world"]').click();
      assert.equal(await page.locator('#storage-last-download').isVisible(), withSave);
      assert.match(await page.locator('#storage-source-file').textContent(), /12345678/);
      if (withSave) assert.equal(new URL(await page.locator('#storage-last-download').getAttribute('href'), origin)
        .searchParams.get('fileKey'), saved);
      for (const [width, height, scale] of [[1920,1080,1], [1536,864,1.25], [1280,720,1.5], [960,540,2],
        [1011,606,2], [990,480,1], [901,500,1], [720,520,1], [390,600,1], [320,500,1]]) {
        await metrics.send('Emulation.setDeviceMetricsOverride', {width, height, deviceScaleFactor: scale, mobile: false});
        const layout = await page.evaluate(() => {
          const bar = document.getElementById('campaign-toolbar');
          const controls = Array.from(bar.querySelectorAll('button, a:not([hidden]), input, h1, #domain-focus-current'));
          return {toolbar: bar.offsetHeight, remaining: document.getElementById('workspace-center-scroll').clientHeight,
            overflow: Math.max(0, bar.scrollWidth - bar.clientWidth, document.documentElement.scrollWidth - innerWidth),
            blocked: controls.filter(el => {
              const r = el.getBoundingClientRect();
              return !r.width || !el.contains(document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2));
            }).map(el => el.id || el.dataset.pane || el.textContent),
            download: document.getElementById('storage-last-download').offsetHeight};
        });
        layouts.push({width, height, scale, withSave, ...layout});
        const label = JSON.stringify(layouts.at(-1));
        assert.equal(layout.overflow, 0, label);
        assert.deepEqual(layout.blocked, [], label);
        assert.ok(layout.download <= 36 && layout.remaining >= 170, label);
        if (height <= 640) assert.ok(layout.toolbar <= 190, label);
        if (withSave) assert.ok(layout.toolbar <= layouts.find(row => row.width === width).toolbar + 36, label);
      }
      await metrics.send('Emulation.clearDeviceMetricsOverride');
    }
    console.log(JSON.stringify(layouts));
    // A shared short prefix must not turn two different files into indistinguishable links.
    const collision = saved.replace('87654321', '12345678');
    state.savedCampaigns[1].fileKey = state.storage.runSavedFileKey = state.storage.lastSavedFileKey = collision;
    await page.setViewportSize({width: 320, height: 500});
    await page.goto(origin);
    await page.getByText('战役已就绪。', {exact: true}).waitFor();
    for (const [id, key] of [['storage-source-file', source], ['storage-last-download', collision]]) {
      const field = page.locator('#' + id);
      assert.ok((await field.textContent()).includes(key));
      assert.ok((await field.getAttribute('title')).includes(key));
    }
    assert.equal(new URL(await page.locator('#storage-last-download').getAttribute('href'), origin).searchParams.get('fileKey'), collision);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth
      && document.getElementById('workspace-center-scroll').clientHeight >= 100));
    await page.locator('#storage-last-download').click({trial: true});
    // Active responses can omit the details of another file with the same short key.
    state.storage.saveFiles = [source, saved, saved.replace(/2$/, '3')];
    state.savedCampaigns = [{...state.savedCampaigns[1], fileKey: saved}];
    state.storage.runSavedFileKey = state.storage.lastSavedFileKey = saved;
    await page.goto(origin);
    await page.getByText('战役已就绪。', {exact: true}).waitFor();
    assert.ok((await page.locator('#storage-last-download').textContent()).includes(saved));
    await page.setViewportSize({width: 1280, height: 720});
    await page.goto(origin);
    await page.getByText('战役已就绪。', {exact: true}).waitFor();
    await page.locator('[data-pane="world"]').click();
    const form = page.locator('#domain-scene-enter');
    const select = id => form.locator('[name="sceneId"]').selectOption(id);
    const field = (id, name) => form.locator(`[data-character="${id}"] [name="${name}"]`);
    const join = id => field(id, 'join');
    const button = form.getByRole('button');
    const advice = form.locator('#domain-entry-advice');

    await select('full');
    await join('returning').check();
    assert.match(await advice.innerText(), /剩余 31 格.*最多容纳 64 个规则主体/);
    assert.ok(await button.isDisabled());
    await join('returning').uncheck();
    await join('manual').check();
    assert.ok(await button.isEnabled());
    assert.deepEqual(await Promise.all(['x', 'y'].map(name => field('manual', name).inputValue())), ['5', '5']);

    await select('visited');
    await join('returning').check();
    assert.ok(await button.isEnabled());
    await join('newcomer').check();
    assert.match(await advice.innerText(), /历史最多记录 2 名规则角色/);
    assert.ok(await button.isDisabled());

    await select('dm');
    await join('returning').check();
    await join('newcomer').check();
    await join('manual').check();
    assert.match(await advice.innerText(), /每次最多可安排 2 个主体入场/);
    assert.ok(await button.isDisabled());
    await join('newcomer').uncheck();
    await field('returning', 'x').fill('10.5');
    assert.match(await advice.innerText(), /坐标须为地图范围内的整数/);
    assert.ok(await button.isDisabled());
    await field('returning', 'x').fill('1e1');
    await field('returning', 'y').fill('00');
    await field('returning', 'side').fill('16');
    assert.match(await advice.innerText(), /阵营编号须为 0 至 15 的整数/);
    assert.ok(await button.isDisabled());
    await field('returning', 'side').fill('01');
    assert.ok(await button.isEnabled());
    const coordinates = () => Promise.all(['returning', 'manual'].map(id =>
      Promise.all(['side', 'x', 'y'].map(name => field(id, name).inputValue()))));
    const entered = await coordinates();
    for (const {width, columns, wrapped} of [
      {width: 2080, columns: 5, wrapped: true},
      {width: 1180, columns: 1, wrapped: false},
      {width: 390, columns: 1, wrapped: true},
      {width: 320, columns: 1, wrapped: true}
    ]) {
      await page.setViewportSize({width, height: 950});
      assert.equal(await form.evaluate(element => getComputedStyle(element.parentElement).gridTemplateColumns.split(' ').length), columns);
      for (const key of ['side', 'x', 'y']) {
        const input = field('returning', key);
        await input.scrollIntoViewIfNeeded();
        await input.click();
        assert.equal(await input.evaluate(element => element === document.activeElement), true);
      }
      const layout = await form.locator('#domain-scene-enter-subjects').evaluate(fieldset => {
        const bounds = fieldset.getBoundingClientRect();
        const rows = Array.from(fieldset.querySelectorAll('.deployment'));
        return {
          contained: rows.every(row => Array.from(row.querySelectorAll('label, input')).every(element => {
            const rect = element.getBoundingClientRect();
            return rect.left >= bounds.left + 5 && rect.right <= bounds.right - 5 && rect.width > 0;
          })),
          wrapped: rows.every(row => row.firstElementChild.getBoundingClientRect().bottom
            <= row.children[1].getBoundingClientRect().top)
        };
      });
      assert.deepEqual(layout, {contained: true, wrapped}, `${width}px viewport`);
      assert.deepEqual(await coordinates(), entered);
      assert.equal(await join('returning').isChecked(), true);
      assert.equal(await join('manual').isChecked(), true);
    }
    // Model the CSS viewport and device pixel ratio of a 1920px display at different browser zoom levels.
    for (const scale of [1.25, 1.5, 2]) {
      await metrics.send('Emulation.setDeviceMetricsOverride', {
        width: Math.floor(1920 / scale), height: Math.floor(1080 / scale), deviceScaleFactor: scale, mobile: false
      });
      for (const key of ['side', 'x', 'y']) {
        const input = field('manual', key);
        await input.click();
        assert.ok(await input.evaluate(el => {
          const rect = el.getBoundingClientRect(), card = el.closest('form').getBoundingClientRect();
          return el === document.activeElement && rect.left > card.left && rect.right < card.right
            && document.elementFromPoint(rect.left + rect.width / 2, rect.top + rect.height / 2) === el;
        }), `Input ${key} at scale ${scale}`);
      }
      assert.deepEqual(await coordinates(), entered);
    }
    await metrics.send('Emulation.clearDeviceMetricsOverride');
    await field('manual', 'x').fill('10');
    await field('manual', 'y').fill('0');
    assert.match(await advice.innerText(), /自由卡的落点已占用（returning）/);
    assert.ok(await button.isDisabled());
    await field('manual', 'x').fill('0');
    assert.ok(await button.isEnabled());
    assert.deepEqual(submissions, []);
    await button.click();
    await page.locator('#storage-message').filter({hasText: /第 1 条.*锚点 → dm.*returning \(10, 0\).*自由卡 \(0, 0\)/}).waitFor();
    assert.deepEqual(submissions, [{action: 'scene-enter', payload: {sceneId: 'dm',
      subjects: [{id: 'returning', version: '3', x: '10', y: '0', side: '1'},
        {id: 'manual', version: '3', x: '0', y: '0', side: '0'}], focus: {space: anchor, generation: '3'}}}]);
    assert.deepEqual(errors, []);
    console.log('Scene entry passed for responsive coordinates, clashes, rule and batch capacity, returning members and manual cards.');
  } finally {
    await browser.close();
  }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
