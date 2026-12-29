'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {isDeepStrictEqual} = require('node:util');
const {chromium} = require('playwright');
const {observeStorageAction, readHistory, waitForStorageReady} = require('./browser-action.cjs');

const origin = 'http://127.0.0.1:8080';
const api = origin + '/api/host/storage/';
const yard = {key: 'yard', name: '风车场', node: 'mill', width: 16, height: 9, withdrawalCell: {x: 13, y: 2}};
const pack = {
  format: 2, name: '风车场演练', nodes: [{key: 'mill', name: '河岸磨坊'}], links: [],
  openingScene: yard.key, scenes: [yard],
  characters: [['露珠', 'cleric', 1, 1], ['齐墨', 'wizard', 1, 3], ['铁砧', 'fighter', 6, 5], ['落叶', 'rogue', 2, 7]]
    .map(([name, classKey, x, y]) => ({name, classKey, scene: yard.key, x, y,
      backgroundKey: ['wizard', 'cleric'].includes(classKey) ? 'acolyte' : 'custom_artisan'})),
  monsters: [['侦骑', 10, 2], ['看守', 6, 6], ['白狼', 9, 4], ['灰狼', 9, 7]]
    .map(([name, x, y]) => ({name, ruleKey: name.endsWith('狼') ? 'monster.wolf' : 'monster.goblin', scene: yard.key, x, y}))
};

async function run() {
  const [flag, root] = process.argv.slice(2);
  assert.ok(flag === '--fresh-root' && path.isAbsolute(root) && await fs.realpath(root) === root);
  assert.deepEqual((await fs.readdir(root)).sort(), ['instance.lock', 'runs', 'saves']);
  for (const dir of ['runs', 'saves']) assert.deepEqual(await fs.readdir(path.join(root, dir)), []);

  const browser = await chromium.launch();
  try {
    const context = await browser.newContext({viewport: {width: 1536, height: 960}, locale: 'zh-CN'});
    await context.grantPermissions(['clipboard-read', 'clipboard-write'], {origin});
    const page = await context.newPage();
    const errors = [], posts = [], reads = [], failures = [];
    page.on('pageerror', e => errors.push(e.message));
    page.on('console', entry => {
      if (entry.type() === 'error' && entry.text().includes('工作台状态更新失败')) failures.push(entry.text());
    });
    page.on('request', req => {
      if (req.method() === 'POST') posts.push(req.url());
      if (req.url() === api + 'state') reads.push(req.url());
    });
    const el = id => page.locator('#' + id);
    const form = name => el('domain-' + name);
    const field = (name, key) => form(name).locator('[name="' + key + '"]');
    const move = key => field('combat', key);
    const button = name => form(name).locator('button:not([type]),button[type="submit"]');
    const panel = () => page.locator('[data-pane="combat"]').click();
    const state = async () => (await (await page.request.get(api + 'state')).json()).campaign.domain;
    await page.goto(origin + '/host/storage');
    await waitForStorageReady(page);
    assert.ok(await el('storage-idle').isVisible());
    const initial = await (await page.request.get(api + 'state')).json();
    assert.equal(initial.storage.state, 'IDLE');
    assert.deepEqual(initial.savedCampaigns, []);

    let game;
    const scene = () => game.combats[0];
    const battle = () => scene().current;
    const active = () => battle().initiative[battle().activeOrdinal].characterId;
    const actor = id => battle().combatants.find(row => row.characterId === id);
    const resources = id => game.characters.find(c => c.id === id).state.resources;
    const post = async (action, trigger) => {
      const {body} = await observeStorageAction(page, action, trigger, {});
      if (body.campaign) {
        assert.deepEqual(await fs.readdir(path.join(root, 'runs')), [body.storage.runId]);
        game = body.campaign.domain;
      }
      assert.deepEqual(errors, []);
      return body;
    };
    const upload = el('campaign-pack-file');
    await upload.locator('input').setInputFiles({name: 'windmill.json', mimeType: 'application/json',
      buffer: Buffer.from(JSON.stringify(pack))});
    await post('pack-upload', () => upload.locator('button').click());
    const id = name => [...game.characters, ...game.space.monsters].find(row => row.name === name).id;
    const cleric = id('露珠'), wizard = id('齐墨'), fighter = id('铁砧'), scout = id('侦骑'), guard = id('看守');
    const action = async (name, trigger = () => button(name).click()) => {
      const tail = game.eventTail;
      const {commandResult} = await post('domain', trigger);
      const event = scene().events.at(-1);
      assert.equal(game.eventTail, tail + 1);
      assert.equal(commandResult.requestId, event.operationId);
      assert.equal(commandResult.requestId, game.roots.at(-1).operationId);
      assert.equal(commandResult.sequence, game.eventTail);
      const receipt = form(name).locator('.action-receipt');
      assert.ok((await receipt.textContent()).includes('第 ' + game.eventTail + ' 条'));
      if (await el('dm-command-output').isVisible()) await el('dm-command-output-close').click();
      return event;
    };
    const advanceTo = async target => {
      const count = battle().initiative.length;
      for (let i = 0; i < count && active() !== target; i++)
        await action('combat', () => el('domain-combat-next').click());
      assert.equal(active(), target);
    };
    const emptyMove = async () => {
      for (const key of ['path', 'dragPath', 'x', 'y']) assert.equal(await move(key).inputValue(), '', key);
      assert.ok(await el('cancel-map-move').isHidden());
      assert.doesNotMatch(await el('domain-combat-map-move-status').textContent(), /已更新|已填写/);
    };
    const checkSummary = async tab => {
      const card = tab.locator('#domain-combat-summary > article');
      assert.ok(await card.locator('.opening-initiative').isVisible());
      assert.equal(await card.locator('.opening-initiative tbody tr').count(), battle().initiative.length);
      const rows = card.locator('h4 + .table-scroll tbody tr');
      const people = await rows.evaluateAll(list => list.map(row => [...row.cells].map(cell => cell.textContent)));
      assert.equal(people.length, battle().combatants.length);
      for (const person of battle().combatants) {
        const budget = scene().turnBudgets[person.characterId];
        const who = [...game.characters, ...game.space.monsters].find(row => row.id === person.characterId);
        const row = people.find(cells => cells[0] === who.name);
        assert.equal(row[1], person.position.x + ', ' + person.position.y);
        assert.equal(row[4], budget.movementRemainingHalfFeet / 2 + ' 尺');
        assert.equal(row[5], String(budget.actionsRemaining));
      }
      assert.ok((await tab.locator('#domain-pending').innerText()).trim());
      assert.equal(await tab.locator('#storage-history').getAttribute('data-event-tail'), String(game.eventTail));
    };
    const reopen = async () => {
      const previous = game;
      const {savedFile} = await post('end', () => el('storage-end').click());
      await el('storage-files').selectOption(savedFile);
      const opened = await post('open', () => el('storage-open').locator('button[type=submit]').click());
      assert.equal(opened.storage.sourceFileKey, savedFile);
      assert.ok(isDeepStrictEqual(game, previous), 'Reopening must preserve the entire DM domain');
      await panel();
      await checkSummary(page);
      await emptyMove();
    };
    const paste = async value => {
      await page.evaluate(value => navigator.clipboard.writeText(value), value);
      await move('path').focus();
      await move('path').press('Control+a');
      await move('path').press('Control+v');
      assert.equal(await move('path').inputValue(), value);
    };
    const cantrip = async (caster, target) => {
      await advanceTo(caster);
      const before = resources(caster);
      await field('cantrip', 'targetId').selectOption(target);
      await action('cantrip');
      const flow = battle().flows.at(-1), cast = flow.casts[0];
      assert.equal(cast.status, 'RESOLVED');
      assert.equal(cast.slotLevel, 0);
      assert.equal(cast.slotResource, null);
      assert.deepEqual(resources(caster), before);
      assert.equal(scene().turnBudgets[caster].actionsRemaining, 0);
      await checkSummary(page);
      const log = await readHistory(page);
      const receipt = await form('cantrip').locator('.action-receipt').innerText();
      const summary = await page.locator('.cast-result').innerText();
      assert.match(summary, /零环戏法，不消耗法术位/);
      assert.equal(await page.locator('.character-shot-result').count(), 0);
      const save = cast.sacredFlame?.savingThrow, attack = flow.attacks[0];
      const spell = save ? '圣火术' : '火焰箭';
      const outcome = save ? save.success ? '豁免成功' : '豁免失败' : !attack.hit ? '未命中' : attack.critical ? '重击' : '命中';
      const roll = save ? '敏捷豁免 ' + save.firstD20 : 'd20=' + attack.firstD20;
      for (const text of [summary, receipt, log.trim().split('\n').at(-1)]) {
        assert.ok(text.includes(spell) && text.includes(outcome) && text.includes(roll), text);
        if (save || attack.hit) assert.ok(text.includes('实际伤害 ' + (save ? cast.sacredFlame.damage?.effectiveDamage ?? 0 : attack.damageAmount)));
      }
      console.log(spell, outcome, roll, game.eventTail);
      return summary;
    };

    const reload = async () => {
      const submitted = posts.length;
      await page.reload();
      await waitForStorageReady(page);
      await panel();
      await checkSummary(page);
      assert.equal(posts.length, submitted);
    };
    const selectCell = async (x, y) => {
      const canvas = el('domain-combat-map-canvas');
      if (!await canvas.isVisible()) await el('domain-combat-map-toggle').click();
      const position = await canvas.evaluate((c, {x, y, width, height}) => {
        const r = c.getBoundingClientRect();
        return {x: (36 + (x + .5) * (c.width - 54) / width) * r.width / c.width,
          y: (26 + (y + .5) * (c.height - 41) / height) * r.height / c.height};
      }, {...yard, x, y});
      await canvas.click({position});
      assert.equal(await move('x').inputValue(), String(x));
      assert.equal(await move('y').inputValue(), String(y));
    };
    const submitMove = async (who, x, y) => {
      await action('combat');
      assert.deepEqual(actor(who).position, {x, y});
      await emptyMove();
    };
    const failedCommand = async (trigger, status) => {
      const before = [posts.length, reads.length];
      const [res] = await Promise.all([page.waitForResponse(api + 'domain'), trigger()]);
      assert.equal(res.status(), status);
      await waitForStorageReady(page);
      assert.deepEqual([posts.length, reads.length], before.map(n => n + 1));
      return el('storage-message').innerText();
    };

    await panel();
    await move('kind').selectOption('EXPLORATION_MOVE');
    await move('actorId').selectOption(wizard);
    await paste('2,3\n3,3');
    await move('actorId').selectOption(cleric);
    await emptyMove();
    await move('actorId').selectOption(wizard);
    await move('path').fill('2,3\n8,8');
    assert.match(await failedCommand(() => button('combat').click(), 409), /已重新读取当前战役/);
    assert.equal((await state()).eventTail, game.eventTail);
    assert.equal(await move('path').inputValue(), '2,3\n8,8');
    await paste('2,3\n3,3');
    await submitMove(wizard, 3, 3);
    await action('combat', () => el('domain-combat-start').click());
    const flame = await cantrip(cleric, id('白狼'));
    await reload();
    assert.equal(await page.locator('.cast-result').innerText(), flame);
    const tab = await context.newPage();
    await tab.goto(origin + '/host/storage');
    await waitForStorageReady(tab);
    await tab.locator('[data-pane="combat"]').click();
    await checkSummary(tab);
    assert.equal(await tab.locator('.cast-result').innerText(), flame);
    await tab.close();

    await move('kind').selectOption('MOVE');
    await move('path').fill('2,1\n3,1');
    await submitMove(cleric, 3, 1);
    await selectCell(4, 1);
    await submitMove(cleric, 4, 1);
    await paste('4,2\n5,3');
    await selectCell(5, 2);
    assert.equal(await move('path').inputValue(), '4,2\n5,2');
    await submitMove(cleric, 5, 2);
    await paste('6,2\n7,2');
    await move('x').fill('6');
    assert.equal(await move('path').inputValue(), '');
    await move('y').fill('2');
    await submitMove(cleric, 6, 2);
    await paste('7,2');
    await advanceTo(scout);
    await emptyMove();
    await field('monster', 'targetId').selectOption(id('落叶'));
    await action('monster');
    assert.match(await page.locator('.monster-attack-result').innerText(), /侦骑/);
    await move('kind').selectOption('MOVE');
    await paste('11,2\n12,2\n13,2');
    await submitMove(scout, 13, 2);
    await move('kind').selectOption('WITHDRAW');
    await action('combat');
    const withdrawal = '侦骑 从 (13, 2) 撤出战斗';
    assert.ok((await form('combat').locator('.action-receipt').innerText()).includes(withdrawal));
    assert.ok((await readHistory(page)).trim().split('\n').at(-1).includes(withdrawal));
    await checkSummary(page);

    await advanceTo(guard);
    await emptyMove();
    await move('kind').selectOption('MOVE');
    await paste('7,6\n10,6');
    assert.match(await failedCommand(() => button('combat').click(), 409), /已重新读取当前战役/);
    assert.equal(await move('path').inputValue(), '7,6\n10,6');
    assert.equal((await state()).eventTail, game.eventTail);
    await paste('7,6\n8,6');
    await submitMove(guard, 7, 6);
    const movement = () => battle().flows.at(-1).movements[0];
    const pending = async () => {
      assert.equal(movement().status, 'PENDING');
      assert.equal(movement().actorId, guard);
      assert.equal(movement().cursor, 1);
      assert.equal(movement().spentHalfFeet, 10);
      assert.match(await form('pending').locator('.pending-movement').innerText(), /看守.*7, ?6.*已用 5 尺.*剩余路径.*8, ?6/);
      assert.match(await form('pending').innerText(), /铁砧.*反应/);
      assert.ok(await el('domain-combat-next').isDisabled() || await el('domain-combat-next').isHidden());
    };
    const resolve = name => action('combat', () => form('pending').getByRole('button', {name, exact: true}).click());
    await pending();
    await reopen();
    await pending();
    await resolve('放弃反应');
    await resolve('继续结算行动');
    assert.equal(movement().cursor, 2);
    assert.equal(movement().spentHalfFeet, 20);
    assert.deepEqual(actor(guard).position, {x: 8, y: 6});
    assert.equal(await form('pending').locator('.pending-movement').count(), 0);
    await emptyMove();

    // Crossing a trigger square opens a different window, after paying for that square.
    await advanceTo(fighter);
    const sword = game.characters.find(c => c.id === fighter).state.equipment.find(e => e.item.ruleKey === 'item.longsword');
    const ready = name => field('ready', name);
    await ready('actorId').selectOption(fighter);
    await ready('responseKind').selectOption('ATTACK');
    await ready('triggerKind').selectOption('CREATURE_ENTER_CELL_AFTER');
    await ready('subjectId').selectOption(guard);
    await ready('targetId').selectOption(guard);
    await ready('itemId').selectOption(sword.itemId);
    await ready('x').fill('7');
    await ready('y').fill('5');
    await action('combat', () => button('ready').click());
    await advanceTo(guard);
    await move('kind').selectOption('MOVE');
    await move('path').fill('7,5\n7,4');
    await submitMove(guard, 7, 5);
    assert.match(await form('pending').innerText(), /释放预备动作/);
    assert.match(await form('pending').locator('.pending-movement').innerText(), /已用 5 尺.*剩余路径.*7, ?4/);
    await resolve('放弃反应');
    await resolve('继续结算行动');
    assert.deepEqual(actor(guard).position, {x: 7, y: 4});
    assert.equal(movement().spentHalfFeet, 20);
    await emptyMove();

    const chooseCure = async () => {
      await advanceTo(cleric);
      const option = field('cast', 'spell').locator('option[value$="/spell.cure_wounds"]');
      await field('cast', 'spell').selectOption(await option.getAttribute('value'));
      await field('cast', 'targets').selectOption(cleric);
    };
    const slots = () => resources(cleric).find(row => row.identity.ruleKey === 'resource.cleric.slot1').current;
    await chooseCure();
    assert.equal(slots(), 2);
    await action('cast');
    assert.equal(slots(), 1);
    assert.match(await page.locator('.cast-result').innerText(), /疗伤术.*d8=.*1 环法术位当前 1\/2/);
    const bolt = await cantrip(wizard, id('灰狼'));
    await reopen();
    assert.equal(await page.locator('.cast-result').innerText(), bolt);
    assert.deepEqual(failures, []);

    // Force a DOM failure after the server accepted a real slot expenditure.
    await chooseCure();
    await el('domain-combat-summary').evaluate(node => {
      node.append = () => { throw new Error('测试摘要挂载失败'); };
    });
    const tail = game.eventTail;
    await post('domain', () => button('cast').click());
    assert.equal(game.eventTail, tail + 1);
    assert.equal(slots(), 0);
    const warning = await el('storage-message').innerText();
    assert.ok(warning.includes('已提交（第 ' + game.eventTail + ' 条）') && warning.includes('渲染失败'));
    assert.ok(failures.some(text => text.includes('测试摘要挂载失败')));
    assert.equal(await page.locator('.action-receipt').count(), 0);
    assert.ok(await button('cast').isDisabled());
    assert.match((await readHistory(page)).trim().split('\n').at(-1), /疗伤术/);
    await reload();
    assert.deepEqual((await state()).combats[0].current.flows.at(-1), battle().flows.at(-1));
    assert.match(await page.locator('.cast-result').innerText(), /1 环法术位当前 0\/2/);

    // A 409 with an uncertain commit is not an ordinary validation rejection.
    await page.route(api + 'domain', route => route.fulfill({status: 409,
      json: {status: 'ERROR', code: 'COMMIT_UNKNOWN'}}));
    assert.match(await failedCommand(() => el('domain-combat-next').click(), 409), /结果尚未确认.*不要重复提交/);
    await page.unroute(api + 'domain');
    assert.ok(await el('domain-combat-next').isDisabled());
    await reload();
    assert.equal((await state()).eventTail, game.eventTail);

    // Lose a real success response in the browser. Only the state read may follow.
    await page.evaluate(() => {
      const fetch = window.fetch;
      window.fetch = async (...args) => {
        const response = await fetch(...args);
        return response.url.endsWith('/storage/domain') ? new Response('{') : response;
      };
    });
    const last = game.eventTail;
    assert.match(await failedCommand(() => el('domain-combat-next').click(), 200), /结果尚未确认.*不要重复提交/);
    game = await state();
    assert.equal(game.eventTail, last + 1);
    assert.equal(scene().events.at(-1).command.kind, 'END_TURN');
    await reload();

    // Opening is already accepted at HTTP 204, even if the session read then fails.
    const {savedFile} = await post('end', () => el('storage-end').click());
    await el('storage-files').selectOption(savedFile);
    await page.route(api + 'state', route => route.fulfill({status: 503, json: {status: 'ERROR'}}));
    const before = [posts.length, reads.length];
    const [opened] = await Promise.all([page.waitForResponse(api + 'open'),
      el('storage-open').locator('button[type=submit]').click()]);
    assert.equal(opened.status(), 204);
    await waitForStorageReady(page);
    assert.match(await el('storage-message').innerText(), /操作已提交.*未能读回.*不要重复提交/);
    assert.deepEqual([posts.length, reads.length], before.map(n => n + 1));
    await page.unroute(api + 'state');
    await reload();
    assert.ok(isDeepStrictEqual(await state(), game));
    await post('end', () => el('storage-end').click());
    console.log('DM combat browser checks passed', browser.version());
  } finally {
    await browser.close();
  }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
