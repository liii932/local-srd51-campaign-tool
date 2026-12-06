'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');
const {observeStorageAction, waitForStorageReady} = require('./browser-action.cjs');
const {createNode, focusSpace, placeAtFocus, beginBattle} = require('./browser-spaces.cjs');

const origin = 'http://127.0.0.1:8080';
const prefix = origin + '/api/host/storage/';
const [flag, rootArgument] = process.argv.slice(2);
assert.ok(process.argv.length === 4 && flag === '--fresh-root' && path.isAbsolute(rootArgument || ''),
  'Usage: node tools/storage/browser-dm-command-line.cjs --fresh-root /absolute/disposable/storage-root');

async function main() {
  const root = await fs.realpath(rootArgument);
  const repository = path.resolve(__dirname, '../..');
  assert.notEqual(root, repository);
  assert.ok(!root.startsWith(repository + path.sep));
  assert.deepEqual((await fs.readdir(root)).sort(), ['instance.lock', 'runs', 'saves']);
  assert.deepEqual(await fs.readdir(path.join(root, 'runs')), [], 'Disposable storage must be fresh');
  assert.deepEqual(await fs.readdir(path.join(root, 'saves')), [], 'Disposable storage must be fresh');

  const browser = await chromium.launch({headless: true, executablePath: process.env.DND_BROWSER_EXECUTABLE});
  try {
    const page = await browser.newPage({viewport: {width: 1440, height: 900}});
    const pageErrors = [];
    const writes = [];
    page.on('pageerror', error => pageErrors.push(error.message));
    page.on('request', request => {
      if (request.method() === 'POST' && request.url().startsWith(prefix)) writes.push(request);
    });
    const initial = page.waitForResponse(reply => reply.url() === prefix + 'state');
    await page.goto(origin + '/host/storage');
    assert.equal((await (await initial).json()).storage.state, 'IDLE');
    await waitForStorageReady(page);
    const action = async (name, trigger) => (await observeStorageAction(page, name, trigger, {})).body;
    const form = id => page.locator('#' + id);
    const field = (id, name) => form(id).locator(`[name="${name}"]`);
    const submit = id => action('domain', () => form(id).locator('button[type="submit"], button:not([type])').click());
    const input = form('dm-command');
    const enter = async command => { await input.fill(command); await input.press('Enter'); };
    const feedback = async (text) => form('dm-command-feedback').filter({hasText: text}).waitFor();
    await field('storage-create', 'name').fill('命令行定向验收');
    const created = await action('create', () => form('storage-create').locator('[type="submit"]').click());
    assert.deepEqual(await fs.readdir(path.join(root, 'runs')), [created.storage.runId]);

    const beforeHelp = writes.length;
    await enter('help');
    await form('dm-command-help').waitFor();
    assert.equal(await form('dm-command-help-toggle').getAttribute('aria-expanded'), 'true');
    await enter('exec ls');
    await feedback(/help/);
    await enter('check "探路者 艾拉" wisdom 31');
    await feedback(/0–30/);
    assert.equal(writes.length, beforeHelp, 'Help and invalid commands must never send a write');

    const characters = ['探路者 艾拉', '守卫'];
    let current;
    for (const [index, name] of characters.entries()) {
      await field('domain-create', 'name').fill(name);
      await field('domain-create', 'kind').selectOption(index ? 'NPC' : 'PC');
      for (const [fieldName, key] of [['classKey', 'class.fighter'], ['fightingStyleKey', 'feature.fighter_defense']]) {
        const select = field('domain-create', fieldName);
        const value = await select.locator(`option[value$="/${key}"]`).getAttribute('value');
        await select.selectOption(value);
      }
      current = await submit('domain-create');
    }
    const idFor = name => current.campaign.domain.characters.find(actor => actor.name === name).id;
    const ids = characters.map(idFor);
    const node = await createNode(page, action, '验收地点');
    await focusSpace(page, action, 'WORLD', node);
    await placeAtFocus(page, action, ids);
    current = await action('domain', () => enter('check "探路者 艾拉" wisdom 12'));
    const check = current.campaign.domain.characters.find(actor => actor.id === ids[0]).history.events.at(-1).checkResult;
    assert.ok(check.selectedD20 >= 1 && check.selectedD20 <= 20);
    assert.equal(check.success, check.total >= 12);
    await feedback(/探路者 艾拉.*DC 12/);
    const checkRequest = writes.at(-1);
    assert.equal(new URLSearchParams(checkRequest.postData()).get('action'), 'character-command');
    assert.ok(checkRequest.headers()['x-csrf-token']);
    assert.equal(JSON.parse(new URLSearchParams(checkRequest.postData()).get('payload')).focus.space.id, node);

    current = await beginBattle(page, action, [[ids[0], 1, 1, 0], [ids[1], 2, 1, 1]]);
    const battleOf = body => body.campaign.domain.combats.at(-1).current;
    const activeOf = battle => battle.initiative[battle.activeOrdinal].characterId;
    const before = battleOf(current);
    const active = activeOf(before);
    const positionOf = (state, id) => state.campaign.domain.positions.find(position => position.characterId === id).grid;
    const start = positionOf(current, active);
    const other = positionOf(current, ids.find(id => id !== active));
    assert.equal(start.y, 1);
    assert.equal(other.y, start.y);
    assert.equal(Math.abs(other.x - start.x), 1);
    const turnMarker = form('domain-combat-map-markers').locator('[data-current-turn]');
    assert.equal(await turnMarker.locator('td').nth(2).textContent(), `(${start.x}, ${start.y})`);
    const beforeMalformedMove = writes.length;
    await enter(`move ${active} -1,0`);
    await feedback(/非负整数格位/);
    assert.equal(writes.length, beforeMalformedMove);
    current = await action('domain', () => enter(`move ${active} ${start.x},0`));
    assert.equal(activeOf(battleOf(current)), active);
    assert.equal(positionOf(current, active).x, start.x);
    assert.equal(positionOf(current, active).y, 0);
    const actor = state => state.combatants.find(actor => actor.characterId === active);
    assert.equal(actor(battleOf(current)).movementSpentHalfFeet - actor(before).movementSpentHalfFeet, 10);
    assert.equal(await turnMarker.locator('td').nth(2).textContent(), `(${start.x}, 0)`);
    await feedback(/已移到/);

    const beforeRejectedTurn = writes.length;
    await enter(`end-turn ${ids.find(id => id !== active)}`);
    await feedback(/当前行动者为/);
    assert.equal(writes.length, beforeRejectedTurn);
    current = await action('domain', () => enter(`end-turn ${active}`));
    assert.notEqual(activeOf(battleOf(current)), active);
    await feedback(/回合已结束/);

    await page.locator('[data-pane="people"]').click();
    const beforeMap = writes.length;
    await enter('map');
    await form('domain-combat-map').waitFor();
    assert.equal(await form('domain-combat-map').evaluate(map => document.activeElement === map), true);
    assert.equal(writes.length, beforeMap);
    assert.deepEqual(pageErrors, []);
    console.log('DM command line verified help, allowlist, real DC12 check, map movement, guarded end-turn, and map navigation');
  } finally { await browser.close(); }
}

main().catch(failure => { console.error(failure); process.exitCode = 1; });
