'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');
const {observeStorageAction, readHistory, waitForStorageReady} = require('./browser-action.cjs');

async function main() {
  const [flag, storageRoot] = process.argv.slice(2);
  assert.ok(process.argv.length === 4 && flag === '--fresh-root' && path.isAbsolute(storageRoot),
    'Usage: node tools/storage/browser-encounter-opening.cjs --fresh-root /absolute/disposable/store');
  const project = await fs.realpath(path.join(__dirname, '../..'));
  const root = await fs.realpath(storageRoot);
  assert.ok(root !== project && !root.startsWith(project + path.sep));
  assert.equal((await fs.lstat(storageRoot)).isSymbolicLink(), false);
  assert.deepEqual((await fs.readdir(root)).sort(), ['instance.lock', 'runs', 'saves']);
  for (const name of ['runs', 'saves']) assert.deepEqual(await fs.readdir(path.join(root, name)), []);

  const browser = await chromium.launch({headless: true});
  try {
    const host = await browser.newPage({locale: 'zh-CN'});
    const errors = [];
    host.on('pageerror', error => errors.push(error.message));
    await host.goto('http://127.0.0.1:8080/host/storage');
    await waitForStorageReady(host);

    const upload = host.locator('#campaign-pack-file');
    await upload.locator('input[type=file]').setInputFiles(path.join(project, 'docs/examples/ambush.json'));
    const loaded = await observeStorageAction(host, 'pack-upload', () => upload.getByRole('button').click(), {});
    const domain = loaded.body.campaign.domain;
    const scene = domain.space.focus.space.id;
    const sceneHistory = state => state.combats.find(history => history.current.combatId === scene);
    assert.equal(sceneHistory(domain).current.status, 'EXPLORATION');
    const goblins = domain.space.monsters.filter(monster => monster.rule.ruleKey === 'monster.goblin');
    const goblinIds = goblins.map(monster => monster.id);
    const characters = domain.characters.map(card => card.id);
    assert.deepEqual([goblins.length, characters.length], [4, 4]);
    const allParticipants = [...goblinIds, ...characters];

    const form = host.locator('#domain-combat');
    const submit = () => form.getByRole('button', {name: '执行战斗行动', exact: true}).click();
    const settings = host.locator('#domain-combat-opening-settings');
    const opening = host.locator('#domain-opening');
    const row = id => opening.locator(`.opening-participant[data-participant-id="${id}"]`);
    const stealth = id => row(id).getByLabel('开场隐匿', {exact: true});
    const initiative = id => row(id).getByLabel('先攻掷骰', {exact: true});
    const group = () => [{members: [...goblinIds].sort()}];
    const memberGroups = groups => groups.map(({members}) => ({members: [...members].sort()}));

    async function start(trigger, grouped) {
      const posted = await observeStorageAction(host, 'domain', trigger, {});
      assert.equal(posted.request.get('action'), 'combat-command');
      const payload = JSON.parse(posted.request.get('payload'));
      const updated = posted.body.campaign.domain;
      const history = sceneHistory(updated);
      const event = history.events.at(-1);
      assert.equal(payload.combatId, scene);
      assert.equal(payload.command.kind, 'REENTER_COMBAT');
      assert.equal(event.command.kind, 'REENTER_COMBAT');
      assert.deepEqual([...payload.command.tieBreakOrder].sort(), [...allParticipants].sort());
      assert.deepEqual(event.command.tieBreakOrder, payload.command.tieBreakOrder);
      if (grouped) {
        for (const command of [payload.command, event.command]) {
          assert.deepEqual(memberGroups(command.opening.stealthGroups), group());
          assert.deepEqual(memberGroups(command.opening.initiativeGroups), group());
        }
      } else {
        assert.equal(payload.command.opening, null);
        assert.equal(event.command.opening, null);
      }

      const rolls = event.resolution.rolls;
      assert.ok(rolls.every(roll => roll.sides === 20 && Number.isInteger(roll.value) && roll.value >= 1 && roll.value <= 20));
      assert.equal(updated.roots.at(-1).operationId, event.operationId);
      assert.deepEqual(updated.roots.at(-1).rolls, rolls.map(({sides, value}) => ({sides, value})));
      const {current} = history;
      assert.deepEqual([current.status, current.round, current.initiative.length], ['ACTIVE', 1, 8]);
      assert.deepEqual(current.initiative.map(entry => entry.characterId).sort(), [...allParticipants].sort());
      const initiativeRolls = rolls.filter(roll => roll.purpose === 'INITIATIVE');
      const stealthRolls = rolls.filter(roll => roll.purpose === 'OPENING_STEALTH');
      assert.deepEqual([stealthRolls.length, initiativeRolls.length, rolls.length], grouped ? [1, 5, 6] : [0, 8, 8]);
      assert.equal(new Set(initiativeRolls.map(roll => roll.subjectId)).size, initiativeRolls.length);
      const shared = initiativeRolls.find(roll => goblinIds.includes(roll.subjectId));
      const checks = current.observation.checks.filter(check => check.openingOperationId === event.operationId);
      assert.deepEqual(checks.map(check => check.actorId).sort(), grouped ? [...goblinIds].sort() : []);
      for (const check of checks) {
        assert.equal(check.rollSource, stealthRolls[0].subjectId);
        assert.equal(check.roll.firstD20, stealthRolls[0].value);
        assert.equal(check.roll.total, stealthRolls[0].value + 6);
        assert.deepEqual(check.contests.map(contest => contest.counterpartId).sort(), [...characters].sort());
      }

      const order = host.locator(`.opening-initiative[data-combat-id="${scene}"]`);
      if (await order.getAttribute('open') === null) await order.locator('summary').click();
      const rendered = await order.locator('tbody tr').evaluateAll(rows => rows.map(row => [...row.cells].map(cell => cell.textContent)));
      const names = new Map([...goblins, ...domain.characters].map(entry => [entry.id, entry.name]));
      for (const [index, entry] of current.initiative.entries()) {
        const isGoblin = goblinIds.includes(entry.characterId);
        const usesGroup = grouped && isGoblin;
        const source = usesGroup ? shared.subjectId : entry.characterId;
        const raw = initiativeRolls.find(roll => roll.subjectId === source).value;
        assert.equal(entry.rollSource, source);
        assert.equal(entry.d20, raw);
        if (isGoblin) assert.equal(entry.dexterityModifier, 2);
        assert.equal(entry.total, raw + entry.dexterityModifier);
        assert.deepEqual(rendered[index].slice(0, 4), [names.get(entry.characterId), String(entry.total),
          `d20=${raw}，敏捷修正 ${entry.dexterityModifier}`, usesGroup ? `共用（${names.get(source)}）` : '独立']);
        if (index > 0 && current.initiative[index - 1].total === entry.total) {
          assert.ok(event.command.tieBreakOrder.indexOf(current.initiative[index - 1].characterId)
            < event.command.tieBreakOrder.indexOf(entry.characterId));
        }
      }
      return {stealthDraws: stealthRolls.length, initiativeDraws: initiativeRolls.length, participants: current.initiative.length};
    }

    const requests = [];
    host.on('request', request => { if (request.method() === 'POST') requests.push(request.url()); });
    await settings.click();
    assert.equal(await opening.evaluate(el => el.matches('dialog:modal')), true);
    assert.equal(await opening.locator('.opening-participant').count(), 8);
    await opening.getByRole('button', {name: '应用到同类怪物'}).click();
    for (const id of characters) assert.equal(await stealth(id).inputValue(), '');
    const rank = id => row(id).getByLabel('同分顺位', {exact: true});
    const original = await rank(goblinIds[0]).inputValue();
    const other = await rank(goblinIds[3]).inputValue();
    await rank(goblinIds[0]).selectOption(other);
    assert.equal(await rank(goblinIds[3]).inputValue(), original);
    for (const [width, height] of [[1440, 900], [960, 540], [720, 500], [390, 650], [320, 480]]) {
      await host.setViewportSize({width, height});
      const layout = await opening.evaluate(el => {
        const body = el.querySelector('.opening-body');
        return {fits: el.clientWidth >= el.scrollWidth && body.clientWidth >= body.scrollWidth
          && el.getBoundingClientRect().bottom <= innerHeight,
          visibleRows: [...body.querySelectorAll('tbody tr')].filter(r => r.getBoundingClientRect().bottom <= body.getBoundingClientRect().bottom).length};
      });
      assert.ok(layout.fits, JSON.stringify({width, height, layout}));
      if (width === 1440) assert.equal(layout.visibleRows, 8);
      await rank(goblinIds[3]).click();
      await host.keyboard.press('Enter');
      assert.ok(await rank(goblinIds[3]).evaluate(el => el === document.activeElement));
      assert.equal(await rank(goblinIds[0]).inputValue(), other);
    }
    await host.setViewportSize({width: 1280, height: 720});
    await stealth(goblinIds[0]).selectOption('solo');
    await initiative(goblinIds[0]).selectOption('');
    await host.keyboard.press('Escape');
    assert.ok(await settings.evaluate(el => el === document.activeElement));
    await host.locator('[data-pane=world]').click();
    await host.locator('[data-pane=combat]').click();
    await settings.press('Enter');
    assert.equal(await rank(goblinIds[3]).inputValue(), original);
    assert.equal(await stealth(goblinIds[0]).inputValue(), 'solo');
    assert.equal(await initiative(goblinIds[0]).inputValue(), '');
    await stealth(goblinIds[0]).selectOption('1');
    await initiative(goblinIds[0]).selectOption('1');
    for (const id of goblinIds) {
      assert.equal(await stealth(id).inputValue(), '1');
      assert.equal(await initiative(id).inputValue(), '1');
    }
    await host.locator('#domain-opening-done').click();
    assert.match(await host.locator('#domain-opening-summary').innerText(), /共同隐匿 4 人.*共同先攻 4 人/);
    assert.deepEqual(requests, []);
    const grouped = await start(() => host.locator('#domain-combat-start').click(), true);
    assert.match(await readHistory(host), /开场隐匿/);

    await form.locator('[name=kind]').selectOption('CONFIRM_CEASEFIRE');
    const ended = await observeStorageAction(host, 'domain', submit, {});
    assert.equal(sceneHistory(ended.body.campaign.domain).current.status, 'EXPLORATION');
    await settings.click();
    for (const id of goblinIds) {
      assert.equal(await stealth(id).inputValue(), '');
      assert.equal(await initiative(id).inputValue(), '');
    }
    await host.keyboard.press('Escape');
    const independent = await start(submit, false);

    const finished = await observeStorageAction(host, 'end', () => host.locator('#storage-end').click(), {});
    assert.equal(finished.body.storage.state, 'IDLE');
    // A larger roster must keep cohorts separate and allow a single column to be applied.
    const larger = JSON.parse(await fs.readFile(path.join(project, 'docs/examples/ambush.json'), 'utf8'));
    for (let i = 0; i < 4; i++) larger.monsters.push({name: '山狼' + (i + 1), ruleKey: 'monster.wolf', scene: 'bend', x: 6 + i, y: 9});
    await upload.locator('input[type=file]').setInputFiles({name: 'larger.json', mimeType: 'application/json',
      buffer: Buffer.from(JSON.stringify(larger))});
    const second = await observeStorageAction(host, 'pack-upload', () => upload.getByRole('button').click(), {});
    const monsters = second.body.campaign.domain.space.monsters;
    const wolves = monsters.filter(m => m.rule.ruleKey === 'monster.wolf');
    assert.equal(wolves.length, 4);
    requests.length = 0;
    await settings.click();
    assert.equal(await opening.locator('.opening-participant').count(), 12);
    const cohort = host.locator('#opening-cohort');
    assert.equal(await cohort.locator('option').count(), 2);
    await cohort.selectOption(await cohort.locator('option[value$="/monster.wolf"]').getAttribute('value'));
    await stealth(wolves[0].id).selectOption('solo');
    await host.locator('#opening-batch-stealth').selectOption('keep');
    await host.locator('#opening-apply').press('Enter');
    for (const m of monsters) {
      assert.equal(await initiative(m.id).inputValue(), wolves.includes(m) ? '1' : '');
      assert.equal(await stealth(m.id).inputValue(), m === wolves[0] ? 'solo' : '');
    }
    await initiative(wolves[0].id).selectOption('2');
    await host.locator('#domain-opening-done').click();
    await host.locator('#domain-combat-start').click();
    assert.match(await host.locator('#opening-error').innerText(), /共同先攻至少需要两名/);
    await host.keyboard.press('Escape');
    await host.locator('#domain-opening-edit').press('Enter');
    assert.equal(await initiative(wolves[0].id).inputValue(), '2');
    await host.keyboard.press('Escape');
    assert.deepEqual(requests, []);
    await observeStorageAction(host, 'end', () => host.locator('#storage-end').click(), {});
    assert.deepEqual(await fs.readdir(path.join(root, 'runs')), []);
    assert.deepEqual(errors, []);
    console.log(JSON.stringify({result: 'PASSED', grouped, independent}));
  } finally {
    await browser.close();
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
