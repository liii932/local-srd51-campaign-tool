'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');
const {observeStorageAction, waitForStorageReady, readHistory} = require('./browser-action.cjs');

// Use a fresh loopback test launcher and the three-scene journey fixture or an equivalent local pack.
async function run() {
  const [flag, root, pack = 'docs/examples/journey.json'] = process.argv.slice(2);
  assert.ok(flag === '--fresh-root' && path.isAbsolute(root) && await fs.realpath(root) === root);
  assert.deepEqual((await fs.readdir(root)).sort(), ['instance.lock', 'runs', 'saves']);
  for (const dir of ['runs', 'saves']) assert.deepEqual(await fs.readdir(path.join(root, dir)), []);
  const definition = JSON.parse(await fs.readFile(pack, 'utf8'));
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage({viewport: {width: 1536, height: 900}, locale: 'zh-CN'});
    const errors = [], writes = [];
    page.on('pageerror', e => errors.push(e.message));
    page.on('request', req => { if (req.method() === 'POST') writes.push(req.url()); });
    const el = id => page.locator('#' + id);
    const field = (id, key) => el('domain-' + id).locator(`[name="${key}"]`);
    const pane = name => page.locator(`[data-pane="${name}"]`).click();
    await page.goto('http://127.0.0.1:8080/host/storage');
    await waitForStorageReady(page);
    const state = await (await page.request.get('http://127.0.0.1:8080/api/host/storage/state')).json();
    assert.equal(state.storage.state, 'IDLE');
    assert.deepEqual(state.savedCampaigns, []);
    let game;
    const post = async (action, trigger) => {
      const {body} = await observeStorageAction(page, action, trigger, {});
      game = body.campaign?.domain;
      if (game) assert.deepEqual(await fs.readdir(path.join(root, 'runs')), [body.storage.runId]);
      assert.deepEqual(errors, []);
      return body;
    };
    const submit = id => post('domain', () => el('domain-' + id).locator('button:not([type]),button[type=submit]').click());
    const latest = async () => {
      await el('campaign-log-toggle').click();
      await require('./browser-action.cjs').waitForLogPage(page);
      const value = await el('storage-history').locator('li').last().textContent();
      await el('campaign-log-close').click();
      return value;
    };
    const upload = el('campaign-pack-file');
    await upload.locator('input').setInputFiles(pack);
    await post('pack-upload', () => upload.locator('button').click());
    const party = game.characters;
    const byClass = role => party.find(row => row.state.characterClass.ruleKey === 'class.' + role);
    const fighter = byClass('fighter'), wizard = byClass('wizard'), cleric = byClass('cleric');
    const [first, second, third] = definition.scenes.map(scene => game.space.scenes.find(row => row.name === scene.name));
    const middle = game.nodes.find(node => node.adjacent.length === 2);
    const battle = () => game.combats.find(row => row.current.combatId === game.space.focus.space.id).current;
    const assertFocus = async scene => {
      await pane('combat');
      const cards = page.locator('#domain-combat-summary > .card');
      assert.equal(await cards.first().getAttribute('data-combat-id'), scene.id);
      assert.equal(await page.locator('.background-scene[open]').count(), 0);
      const titles = await cards.first().locator('h4').allTextContents();
      assert.ok(titles.some(title => title.includes(scene.name) && title.includes('当前参与者')));
      assert.equal(await page.locator('.background-scene').count(), 2);
    };
    await assertFocus(first);
    for (const [form, name, pattern] of [['create','raceKey',/人类/], ['create','backgroundKey',/侍僧/],
      ['check','rule',/属性检定/], ['group-check','rule',/属性检定/]]) {
      assert.match(await field(form, name).textContent(), pattern);
    }
    assert.match(await el('domain-environment').textContent(), /抗魔区域/);
    assert.match(await page.locator('select[data-rules="adventure.monster"]').textContent(), /平民/);
    for (const id of [fighter.id, game.space.monsters.find(m => battle().monsters.some(row => row.monsterId === m.id)).id]) {
      await field('cast','actorId').selectOption(id);
      assert.equal(await field('cast','spell').locator('option').count(), 0);
      assert.ok(await el('domain-cast').locator('button').isDisabled());
    }
    async function checkCastLimits(scene, limits) {
      await pane('combat');
      await field('cast','actorId').selectOption(cleric.id);
      const legal = game.combats.find(row => row.current.combatId === scene.id).castChoices;
      const expected = id => [...new Set(legal.filter(row => row.actorId === id).map(row => row.input.spell.ruleKey))].sort();
      assert.deepEqual([...new Set(legal.filter(row => row.actorId === cleric.id).map(row => row.maxTargets))].sort(), limits);
      for (const actor of [cleric, wizard, fighter]) {
        await field('cast','actorId').selectOption(actor.id);
        const offered = await field('cast','spell').locator('option').evaluateAll(opts => opts.map(o => o.value.split('/').pop()).sort());
        assert.deepEqual(offered, expected(actor.id));
        const targets = field('cast','targets');
        if (!offered.length) {
          assert.ok(await targets.isHidden() && await targets.isDisabled());
          assert.equal(await targets.locator('option').count(), 0);
        }
        for (const key of offered) {
          await field('cast','spell').selectOption(await field('cast','spell').locator(`option[value$="/${key}"]`).getAttribute('value'));
          const limit = legal.find(c => c.actorId === actor.id && c.input.spell.ruleKey === key).maxTargets;
          assert.equal(await targets.isVisible(), limit > 0);
          if (!limit) continue;
          const range = limit === 1 ? '1' : `1 至 ${limit}`;
          assert.equal(await targets.evaluate(select => select.labels[0].firstChild.textContent.trim()), `目标（${range} 个）`);
          const ids = await targets.locator('option').evaluateAll(opts => opts.map(o => o.value));
          if (limit === 3) assert.ok(ids.length >= 4);
          for (const count of new Set([0, 1, Math.min(ids.length, limit), Math.min(ids.length, limit + 1)])) {
            await targets.selectOption(ids.slice(0, count));
            assert.equal(await el('domain-cast-status').innerText(), `已选 ${count} 个目标，请选 ${range} 个。`);
            assert.equal(await el('domain-cast').locator('button').isDisabled(), !count || count > limit);
          }
        }
      }
    }
    await checkCastLimits(first, [1]);
    await pane('actions');
    const check = key => field('check', key);
    await check('characterId').selectOption(wizard.id);
    await check('kind').selectOption('SKILL');
    const investigation = await check('proficiency').locator('option[value$=".investigation"]').getAttribute('value');
    await check('proficiency').selectOption(investigation);
    await check('difficultyClass').fill('12');
    await submit('check');
    const receipt = el('domain-check').locator('.action-receipt');
    for (const label of [wizard.name,'调查','DC 12','选用']) assert.ok((await receipt.innerText()).includes(label));
    await readHistory(page);
    await pane('combat');
    await pane('actions');
    assert.equal(await check('characterId').inputValue(), wizard.id);
    assert.equal(await check('proficiency').inputValue(), investigation);
    assert.equal(await check('difficultyClass').inputValue(), '12');
    await check('characterId').selectOption(fighter.id);
    assert.ok((await receipt.innerText()).includes(wizard.name));
    await pane('combat');
    await post('domain', () => el('domain-combat-start').click());
    const act = async kind => {
      await field('combat','kind').selectOption(kind);
      await submit('combat');
    };
    await act('DODGE');
    assert.match(await latest(), /闪避已生效.*普通动作剩余 0/);
    assert.match(await el('dm-command-feedback').textContent(), /闪避已生效/);
    await post('domain', () => el('domain-combat-next').click());
    assert.match(await latest(), /结束回合 → 第 1 轮/);
    await act('CONFIRM_CEASEFIRE');
    assert.ok(battle().combatants.every(actor => !actor.dodging));
    const transfer = async (id, dest, minutes) => {
      await pane('world');
      if (id === 'scene-enter') await field(id,'sceneId').selectOption(dest.id);
      if (id === 'travel') {
        await field(id,'targetNodeId').selectOption(dest.id);
        await field(id,'minutes').fill(String(minutes));
        await field(id,'adjudication').fill('核对旅行计时');
      }
      for (const actor of party) {
        const row = page.locator(`#domain-${id}-subjects [data-character="${actor.id}"]`);
        await row.locator('[name=join]').check();
        if (id === 'scene-enter') {
          const index = [fighter, byClass('rogue'), cleric, wizard].indexOf(actor);
          await row.locator('[name=x]').fill(String(dest === third ? [1,1,0,0][index] : [2,2,1,1][index]));
          await row.locator('[name=y]').fill(String(dest === third ? [4,2,2,4][index] : [3,2,3,2][index]));
        }
      }
      await submit(id);
      const summary = await latest();
      for (const actor of party) assert.ok(summary.includes(actor.name), summary);
      assert.ok(summary.includes('→') && summary.includes(dest.name), summary);
      if (minutes) assert.ok(summary.includes('核对旅行计时') && summary.includes(minutes + ' 分钟'), summary);
    };
    await transfer('scene-leave', game.nodes.find(node => node.id === first.nodeId));
    // Bless only becomes a candidate when the cleric holds a holy symbol.
    const equipment = key => field('equipment', key);
    await pane('actions');
    await equipment('characterId').selectOption(cleric.id);
    const mace = cleric.state.equipment.find(item => item.item.ruleKey === 'item.mace');
    await equipment('kind').selectOption('ITEM_UNEQUIPPED');
    await equipment('itemId').selectOption(mace.itemId);
    await submit('equipment');
    await equipment('kind').selectOption('ITEM_ACQUIRED');
    await equipment('item').selectOption(await equipment('item').locator('option[value$="/item.holy_symbol"]').getAttribute('value'));
    await submit('equipment');
    const symbol = game.characters.find(actor => actor.id === cleric.id).state.equipment.find(item => item.item.ruleKey === 'item.holy_symbol');
    await equipment('kind').selectOption('ITEM_EQUIPPED');
    await equipment('itemId').selectOption(symbol.itemId);
    await equipment('location').selectOption('MAIN_HAND');
    await submit('equipment');
    await transfer('travel', middle, 10);
    const note = field('note','text'), feedback = el('domain-note-feedback');
    for (const value of ['😀\n第二行', '😀\u0085第二行', '😀'.repeat(4097)]) {
      const before = writes.length;
      await note.fill(value);
      await el('domain-note').locator('button').click();
      assert.equal(writes.length, before);
      assert.equal(await note.inputValue(), value);
      assert.match(await feedback.innerText(), /第 2 个字符|4096/);
    }
    const message = '单行便笺 · <标记> 😀';
    await note.fill(message);
    const beforeNotes = game.eventTail;
    const beforeNotePosts = writes.length;
    await post('domain', () => el('domain-note').evaluate(form => {
      form.requestSubmit();
      form.requestSubmit();
    }));
    assert.equal(writes.length, beforeNotePosts + 1);
    assert.equal(await note.inputValue(), '');
    assert.equal(game.eventTail, beforeNotes + 1);
    assert.equal(game.roots.at(-1).after, message);
    assert.ok((await feedback.innerText()).includes(String(game.eventTail)));
    const a = await post('save', () => el('storage-save').click());
    await field('space-time','minutes').fill('10');
    await field('space-time','adjudication').fill('核对当地计时');
    await submit('space-time');
    assert.match(await latest(), /0 秒 → 600 秒.*核对当地计时/);
    await transfer('travel', game.nodes.find(node => node.id === second.nodeId), 70);
    await transfer('scene-enter', second);
    await assertFocus(second);
    await checkCastLimits(second, [1, 3]);
    await transfer('scene-leave', game.nodes.find(node => node.id === second.nodeId));
    await transfer('scene-enter', third);
    await assertFocus(third);
    await post('domain', () => el('domain-combat-start').click());
    for (const ignored of battle().initiative) await post('domain', () => el('domain-combat-next').click());
    assert.match(await latest(), /第 2 轮.*0 秒 → 6 秒/);
    await act('CONFIRM_CEASEFIRE');
    const b = await post('end', () => el('storage-end').click());
    async function open(file) {
      await el('storage-files').selectOption(file);
      await post('open', () => el('storage-open').locator('button[type=submit]').click());
      assert.ok((await el('storage-source-file').innerText()).includes(file.slice(0,8)));
    }
    await open(a.savedFile);
    assert.equal(game.space.focus.space.id, middle.id);
    assert.equal(game.roots.at(-1).after, message);
    await post('end', () => el('storage-end').click());
    await open(b.savedFile);
    await assertFocus(third);
    await field('combat','kind').selectOption('EXPLORATION_MOVE');
    await field('combat','actorId').selectOption(fighter.id);
    await field('combat','x').fill('2');
    await field('combat','y').fill('4');
    await submit('combat');
    assert.match(await latest(), /探索移动.*\(1,\s*4\) → \(2,\s*4\).*12 秒 → 18 秒/);
    const c = await post('end', () => el('storage-end').click());
    await page.reload();
    await waitForStorageReady(page);
    assert.equal(await el('storage-files').inputValue(), c.savedFile);
    await open(c.savedFile);
    assert.match(await readHistory(page), /探索移动.*12 秒 → 18 秒/);
    assert.deepEqual(game.positions.find(p => p.characterId === fighter.id).grid, {x: 2, y: 4});
    await pane('world');
    await note.fill('保留已确认的内容');
    await post('domain', () => el('domain-note').evaluate(form => {
      form.requestSubmit();
      form.elements.text.value = '新的草稿';
    }));
    assert.equal(await note.inputValue(), '新的草稿');
    assert.equal(game.roots.at(-1).after, '保留已确认的内容');
    await post('end', () => el('storage-end').click());
    console.log('Passed check draft and receipt, cast candidates, dodge, turn, clock, transfers, notes and three save branches.');
  } finally { await browser.close(); }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
