'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');
const {observeStorageAction, waitForStorageReady, waitForHistoryCount} = require('./browser-action.cjs');
const {createNode, focusSpace, placeAtFocus, createScene, enterScene} = require('./browser-spaces.cjs');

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
    const output = form('dm-command-output');
    const outputToggle = form('dm-command-output-toggle');
    const outputScroll = form('dm-command-result');
    const outputRows = page.locator('#dm-command-feedback > li');
    const logToggle = form('campaign-log-toggle');
    const logOverlay = form('campaign-log-overlay');
    const logScroll = form('storage-history');
    const logRows = page.locator('#storage-history > li');
    const commandHelp = form('dm-command-help-toggle');
    const scroll = form('workspace-center-scroll');
    const enter = async command => { await input.fill(command); await input.press('Enter'); };
    const feedback = text => outputRows.last().filter({hasText: text}).waitFor();
    const scrollToTop = pane => pane.evaluate(element => { element.scrollTop = 0; });
    const assertAtBottom = async pane => {
      const {top, max} = await pane.evaluate(element => ({
        top: element.scrollTop, max: element.scrollHeight - element.clientHeight
      }));
      assert.ok(max > 0, 'The test must exercise an overflowing pane');
      assert.ok(Math.abs(top - max) <= 1, `Expected scroll position ${max}, received ${top}`);
    };
    const create = page.getByRole('form', {name: '空白战役'}).getByRole('button', {name: '开始新战役', exact: true});
    await create.waitFor();
    assert.equal(await create.isDisabled(), true);
    await field('storage-create', 'name').fill('命令行定向验收');
    const created = await action('create', () => create.click());
    assert.deepEqual(await fs.readdir(path.join(root, 'runs')), [created.storage.runId]);

    const beforeHelp = writes.length;
    assert.equal(await output.isVisible(), false);
    assert.equal(await outputToggle.getAttribute('aria-expanded'), 'false');
    await scroll.evaluate(element => { element.scrollTop = 120; });
    const scrollTop = await scroll.evaluate(element => element.scrollTop);
    const formArea = await scroll.boundingBox();
    await enter('help');
    await form('dm-command-help').waitFor();
    assert.equal(await commandHelp.getAttribute('aria-expanded'), 'true');
    assert.equal(await outputToggle.getAttribute('aria-expanded'), 'true');
    assert.deepEqual(await scroll.boundingBox(), formArea);
    await page.keyboard.press('Escape');
    assert.equal(await output.isVisible(), false);
    assert.equal(await commandHelp.getAttribute('aria-expanded'), 'false');
    assert.equal(await input.evaluate(element => element === document.activeElement), true);
    await commandHelp.click();
    await form('dm-command-help').waitFor();
    await commandHelp.click();
    assert.equal(await output.isVisible(), false);
    await enter('exec ls');
    await feedback(/help/);
    assert.equal(await form('dm-command-help').isVisible(), false);
    await enter('check "探路者 艾拉" wisdom 31');
    await feedback(/0–30/);
    assert.deepEqual(await outputRows.allTextContents(), ['请输入 help 查看可用命令。', 'DC 须为 0–30 的整数。']);
    await outputToggle.click();
    assert.equal(await output.isVisible(), false);
    await outputToggle.click();
    await feedback(/0–30/);
    await form('dm-command-output-close').click();
    assert.equal(await outputToggle.evaluate(element => element === document.activeElement), true);
    assert.equal(await input.inputValue(), 'check "探路者 艾拉" wisdom 31');
    assert.equal(await scroll.evaluate(element => element.scrollTop), scrollTop);
    assert.deepEqual(await scroll.boundingBox(), formArea);
    assert.equal(writes.length, beforeHelp, 'Help and invalid commands must never send a write');

    const characters = ['探路者 艾拉', '<em>守卫</em>'];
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
    await page.locator('[data-pane="actions"]').click();
    for (const id of ids) {
      const equipment = name => field('domain-equipment', name);
      await equipment('characterId').selectOption(id);
      await equipment('kind').selectOption('ITEM_ACQUIRED');
      await equipment('item').selectOption(await equipment('item').locator('option[value$="/item.dagger"]').getAttribute('value'));
      current = await submit('domain-equipment');
      const dagger = current.campaign.domain.characters.find(actor => actor.id === id).state.equipment
        .find(item => item.item.ruleKey === 'item.dagger');
      await equipment('kind').selectOption('ITEM_EQUIPPED');
      await equipment('itemId').selectOption(dagger.itemId);
      await equipment('location').selectOption('MAIN_HAND');
      current = await submit('domain-equipment');
    }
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

    const scene = await createScene(page, action, '交战场景', 'RULES');
    current = await enterScene(page, action, scene, [[ids[0], 1, 1, 0], [ids[1], 2, 1, 1]]);
    const beforeActors = writes.length;
    await enter('actors');
    await feedback(/探路者 艾拉/);
    assert.ok((await outputRows.last().textContent()).includes(characters[1]));
    assert.equal(await outputRows.last().locator('em').count(), 0);
    await commandHelp.click();
    await form('dm-command-help').waitFor();
    await page.keyboard.press('Escape');
    await outputToggle.click();
    await feedback(/探路者 艾拉/);
    await logToggle.click();
    await logOverlay.waitFor();
    assert.equal(await output.isVisible(), false);
    await outputToggle.click();
    assert.equal(await logOverlay.isVisible(), false);
    await feedback(/探路者 艾拉/);
    await page.keyboard.press('Escape');
    assert.equal(await outputToggle.getAttribute('aria-expanded'), 'false');
    assert.equal(writes.length, beforeActors);
    current = await action('domain', () => enter(`check ${ids[0]} wisdom 11`));
    await feedback(/DC 11/);
    assert.equal(current.campaign.domain.characters.find(actor => actor.id === ids[0]).history.events.at(-1)
      .command.checkInput.difficultyClass, 11);
    await page.locator('[data-pane="actions"]').click();
    const checkForm = name => field('domain-check', name);
    await checkForm('characterId').selectOption(ids[0]);
    await checkForm('kind').selectOption('SKILL');
    await checkForm('proficiency').selectOption(await checkForm('proficiency')
      .locator('option[value$="/proficiency.skill.perception"]').getAttribute('value'));
    assert.equal(await checkForm('withEffects').isDisabled(), true);
    assert.equal(await checkForm('resolution').locator('option[value="PASSIVE_CHECK_RESOLVED"]').evaluate(option => option.disabled), true);
    current = await submit('domain-check');
    assert.equal(current.campaign.domain.characters.find(actor => actor.id === ids[0]).history.events.at(-1)
      .command.checkInput.proficiency.ruleKey, 'proficiency.skill.perception');
    const battleOf = body => body.campaign.domain.combats.at(-1).current;
    const activeOf = battle => battle.initiative[battle.activeOrdinal].characterId;
    const latestCommand = () => JSON.parse(new URLSearchParams(writes.at(-1).postData()).get('payload')).command;
    const turnLabel = form('domain-combat-turn');
    const nextTurn = form('domain-combat-next');
    const activeName = id => characters[ids.indexOf(id)];
    const assertActive = async body => {
      const battle = battleOf(body), id = activeOf(battle);
      assert.match(await turnLabel.textContent(), new RegExp(`第 ${battle.round} 轮.*当前行动者 ${activeName(id)}`));
      assert.equal(await field('domain-combat', 'actorId').inputValue(), id);
    };
    const startCombat = form('domain-combat-start');
    assert.equal(battleOf(current).status, 'EXPLORATION');
    assert.equal(await startCombat.isEnabled(), true);
    await form('domain-combat-opening-settings').click();
    const opening = form('domain-opening');
    assert.equal(await opening.getAttribute('open'), '');
    const ranks = opening.locator('.opening-rank');
    await ranks.first().selectOption('2');
    const tieBreakOrder = await ranks.evaluateAll(selects => selects.toSorted((a, b) => a.value - b.value)
      .map(select => select.closest('.opening-participant').dataset.participantId));
    await form('domain-opening-done').click();
    await page.locator('[data-pane="world"]').click();
    current = await action('domain', () => startCombat.click());
    assert.equal(latestCommand().kind, 'REENTER_COMBAT');
    assert.deepEqual(latestCommand().tieBreakOrder, tieBreakOrder);
    assert.equal(await startCombat.isVisible(), false);
    await assertActive(current);
    assert.equal(await form('check-submit').isDisabled(), true);
    const beforeCombatCheck = writes.length;
    await enter(`check ${ids[0]} wisdom 11`);
    await feedback(/恢复探索/);
    assert.equal(writes.length, beforeCombatCheck);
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
    assert.equal(battleOf(current).turnNumber, before.turnNumber);

    const away = start.x + Math.sign(start.x - other.x);
    current = await action('domain', () => enter(`move ${active} ${away},0`));
    assert.ok(battleOf(current).flows.some(flow => flow.status === 'ACTIVE'));
    assert.equal(battleOf(current).turnNumber, before.turnNumber);
    assert.equal(await nextTurn.isDisabled(), true);
    const pendingWrites = writes.length;
    await nextTurn.evaluate(button => button.click());
    await form('domain-combat-show-pending').click();
    const pending = form('domain-pending-section');
    assert.equal(await pending.evaluate(section => section === document.activeElement), true);
    assert.equal(writes.length, pendingWrites);
    current = await action('domain', () => pending.getByRole('button', {name: '放弃反应', exact: true}).click());
    if (battleOf(current).flows.some(flow => flow.status === 'ACTIVE')) {
      current = await action('domain', () => pending.getByRole('button', {name: '继续结算行动', exact: true}).click());
    }
    assert.equal(battleOf(current).turnNumber, before.turnNumber);
    assert.equal(await nextTurn.isEnabled(), true);

    const beforeRejectedTurn = writes.length;
    await enter(`end-turn ${ids.find(id => id !== active)}`);
    await feedback(/当前行动者为/);
    assert.equal(writes.length, beforeRejectedTurn);
    current = await action('domain', () => enter(`end-turn ${active}`));
    assert.notEqual(activeOf(battleOf(current)), active);
    await feedback(/回合已结束/);
    await assertActive(current);

    const second = battleOf(current);
    await page.setViewportSize({width: 390, height: 844});
    await page.locator('[data-pane="people"]').click();
    assert.equal(await nextTurn.isVisible(), true);
    current = await action('domain', () => nextTurn.click());
    assert.equal(latestCommand().kind, 'END_TURN');
    assert.equal(latestCommand().actorId, activeOf(second));
    assert.equal(battleOf(current).turnNumber, second.turnNumber + 1);
    assert.equal(battleOf(current).round, second.round + 1);
    assert.equal(activeOf(battleOf(current)), active);
    await assertActive(current);

    await page.locator('[data-pane="people"]').click();
    const beforeMap = writes.length;
    await enter('map');
    await form('domain-combat-map').waitFor();
    assert.equal(await form('domain-combat-map').evaluate(map => document.activeElement === map), true);
    assert.equal(await output.isVisible(), false);
    const grid = await form('domain-combat-map-canvas').boundingBox();
    await outputToggle.click();
    await feedback(/已打开战斗地图/);
    assert.deepEqual(await form('domain-combat-map-canvas').boundingBox(), grid);
    await page.keyboard.press('Escape');
    assert.equal(await output.isVisible(), false);

    // Read-only commands exercise the real form and overflow without adding audited operations.
    for (let index = 0; index < 100; index++) {
      await enter('actors');
      await feedback(/^当前行动者 /);
    }
    const recentOutput = await outputRows.allTextContents();
    assert.equal(recentOutput.length, 100);
    assert.ok(recentOutput.every(row => row.startsWith('当前行动者 ')));
    await assertAtBottom(outputScroll);
    await scrollToTop(outputScroll);
    await form('dm-command-output-close').click();
    await outputToggle.click();
    await assertAtBottom(outputScroll);
    await scrollToTop(outputScroll);
    await enter('actors');
    await feedback(/^当前行动者 /);
    await assertAtBottom(outputScroll);
    assert.equal(await outputRows.count(), 100);
    assert.equal(writes.length, beforeMap);

    // Give only the read endpoint synthetic pages. Opening the overlay must trigger the first request.
    let notes = 101, totalRoots, requests = 0;
    await page.route(prefix + 'state', async route => {
      const response = await route.fetch();
      const state = await response.json();
      totalRoots = state.campaign.domain.eventTail += notes;
      await route.fulfill({response, json: state});
    });
    await page.route(prefix + 'history?*', async route => {
      requests++;
      const response = await route.fetch();
      const history = await response.json();
      const sequence = history.eventTail;
      history.eventTail = totalRoots;
      history.roots = Array.from({length: 100}, (_, i) => {
        const index = notes - 99 + i;
        return {kind: 'note', sequence: sequence + index, after: `滚动夹具第 ${index} 条`};
      });
      history.olderBefore = history.roots[0].sequence;
      await route.fulfill({response, json: history});
    });
    const refreshLog = async () => {
      const refreshed = page.waitForResponse(reply => reply.url() === prefix + 'state');
      await page.evaluate(() => document.dispatchEvent(new CustomEvent('dnd:storage-refresh')));
      await refreshed;
      await waitForHistoryCount(page, totalRoots);
      await waitForStorageReady(page);
    };
    await refreshLog();
    assert.equal(requests, 0);
    assert.equal(await logRows.count(), 0);
    await logToggle.click();
    await logOverlay.waitFor();
    await require('./browser-action.cjs').waitForLogPage(page);
    assert.equal(requests, 1);
    assert.equal(await logRows.count(), 100);
    assert.match(await logRows.first().textContent(), /滚动夹具第 2 条$/);
    assert.equal(await output.isVisible(), false);
    await assertAtBottom(logScroll);
    await scrollToTop(logScroll);
    await form('campaign-log-close').click();
    await logToggle.click();
    await require('./browser-action.cjs').waitForLogPage(page);
    await assertAtBottom(logScroll);
    await scrollToTop(logScroll);
    notes++;
    await refreshLog();
    await require('./browser-action.cjs').waitForLogPage(page);
    assert.equal(await logRows.count(), 100);
    assert.match(await logRows.first().textContent(), /滚动夹具第 3 条$/);
    await assertAtBottom(logScroll);
    await outputToggle.click();
    assert.equal(await logOverlay.isVisible(), false);
    await assertAtBottom(outputScroll);
    assert.equal(writes.length, beforeMap);
    await page.unroute(prefix + 'state');
    await page.unroute(prefix + 'history?*');

    await action('end', () => form('storage-end').click());
    assert.equal(await outputToggle.isVisible(), false);
    assert.equal(await output.isVisible(), false);
    assert.deepEqual(await outputRows.allTextContents(), ['暂无命令输出。']);
    assert.equal(await logRows.count(), 0);
    assert.deepEqual(pageErrors, []);
    console.log('DM command line verified 100-row scrollback for output and campaign log, exploration checks, first initiative, movement, pending reactions, round wrap, and map navigation');
  } finally { await browser.close(); }
}

main().catch(failure => { console.error(failure); process.exitCode = 1; });
