'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');
const {observeStorageAction, waitForStorageReady} = require('./browser-action.cjs');

async function main() {
  const [flag, storageRoot] = process.argv.slice(2);
  assert.ok(process.argv.length === 4 && flag === '--fresh-root' && path.isAbsolute(storageRoot),
    'Usage: node tools/storage/browser-dodge-feedback.cjs --fresh-root /absolute/disposable/store');
  const project = await fs.realpath(path.join(__dirname, '../..'));
  const root = await fs.realpath(storageRoot);
  assert.ok(root !== project && !root.startsWith(project + path.sep));
  assert.equal((await fs.lstat(storageRoot)).isSymbolicLink(), false);
  assert.deepEqual((await fs.readdir(root)).sort(), ['instance.lock', 'runs', 'saves']);
  for (const name of ['runs', 'saves']) assert.deepEqual(await fs.readdir(path.join(root, name)), []);

  const pack = JSON.parse(await fs.readFile(path.join(project, 'docs/examples/ambush.json'), 'utf8'));
  pack.characters = pack.characters.filter(character => character.classKey === 'fighter');
  pack.monsters = pack.monsters.slice(0, 1);
  assert.deepEqual([pack.characters.length, pack.monsters.length], [1, 1]);
  assert.equal(pack.monsters[0].ruleKey, 'monster.goblin');

  const browser = await chromium.launch({headless: true});
  try {
    const host = await browser.newPage({locale: 'zh-CN'});
    const errors = [], posts = [];
    host.on('pageerror', error => errors.push(error.message));
    host.on('request', request => {
      if (request.method() === 'POST') posts.push(request.url());
    });
    await host.goto('http://127.0.0.1:8080/host/storage');
    await waitForStorageReady(host);

    const upload = host.locator('#campaign-pack-file');
    await upload.locator('input[type=file]').setInputFiles({name: 'ambush-dodge.json', mimeType: 'application/json',
      buffer: Buffer.from(JSON.stringify(pack))});
    const loaded = await observeStorageAction(host, 'pack-upload', () => upload.getByRole('button').click(), {});
    let domain = loaded.body.campaign.domain;
    const fighter = domain.characters.find(character => character.name === pack.characters[0].name);
    const goblin = domain.space.monsters.find(monster => monster.name === pack.monsters[0].name);
    assert.ok(fighter && goblin);
    const scene = domain.space.focus.space.id;
    const history = () => domain.combats.find(row => row.current.combatId === scene);
    const active = () => history().current.initiative[history().current.activeOrdinal].characterId;
    const defender = () => history().current.combatants.find(actor => actor.characterId === fighter.id);
    const submit = form => form.locator('button:not([type]), button[type=submit]').click();

    async function combat(kind, trigger) {
      const posted = await observeStorageAction(host, 'domain', trigger, {});
      assert.equal(posted.request.get('action'), 'combat-command');
      const payload = JSON.parse(posted.request.get('payload'));
      domain = posted.body.campaign.domain;
      const event = history().events.at(-1);
      const record = domain.roots.at(-1);
      assert.equal(payload.combatId, scene);
      assert.equal(payload.command.kind, kind);
      assert.equal(event.command.kind, kind);
      assert.equal(event.operationId, record.operationId);
      assert.equal(record.actor.kind, 'DM');
      return {event, record};
    }

    await host.locator('[data-pane="combat"]').click();
    await combat('REENTER_COMBAT', () => host.locator('#domain-combat-start').click());
    const endTurn = () => combat('END_TURN', () => host.locator('#domain-combat-next').click());
    if (active() === goblin.id) await endTurn();
    assert.equal(active(), fighter.id);

    const fight = host.locator('#domain-combat');
    await fight.locator('[name=kind]').selectOption('DODGE');
    const dodge = await combat('DODGE', () => submit(fight));
    assert.equal(dodge.event.command.actorId, fighter.id);
    assert.deepEqual([defender().dodging, defender().actionsRemaining], [true, 0]);
    const dodged = `${fighter.name} · 闪避已生效 · 普通动作剩余 0`;
    await fight.locator('.action-receipt').filter({hasText: dodged}).waitFor();
    await endTurn();
    assert.equal(active(), goblin.id);
    assert.equal(defender().dodging, true);

    const monsterForm = host.locator('#domain-monster');
    await monsterForm.locator('[name=kind]').selectOption('MONSTER_ATTACK');
    const action = monsterForm.locator('[name=attackAction]');
    await action.selectOption(await action.locator('option').filter({hasText: '短弓'}).getAttribute('value'));
    await monsterForm.locator('[name=targetId]').selectOption(fighter.id);
    const beforeAttack = history().current;
    const {event, record} = await combat('MONSTER_ATTACK', () => submit(monsterForm));
    assert.equal(event.command.monsterAttackInput.action.entryKey, 'shortbow');
    assert.equal(event.before, beforeAttack.version);
    assert.equal(beforeAttack.combatants.find(actor => actor.characterId === fighter.id).dodging, true);
    const attack = event.resolution.after.flows.at(-1).attacks.at(-1);
    assert.deepEqual([attack.status, attack.actorId, attack.targetId], ['RESOLVED', goblin.id, fighter.id]);
    assert.deepEqual([attack.advantage, attack.disadvantage, attack.targetSeesAttacker], [false, true, true]);
    const dice = [attack.firstD20, attack.secondD20];
    assert.ok(dice.every(die => Number.isInteger(die) && die >= 1 && die <= 20));
    assert.deepEqual(event.resolution.rolls.slice(0, 2).map(({purpose, subjectId, sides, value}) =>
      ({purpose, subjectId, sides, value})), dice.map((value, index) => ({
      purpose: index ? 'ATTACK_D20_SECOND' : 'ATTACK_D20', subjectId: goblin.id, sides: 20, value
    })));
    assert.deepEqual(record.rolls, event.resolution.rolls.map(({sides, value}) => ({sides, value})));
    const selected = Math.min(...dice);
    const modifier = attack.monsterAttack.hitBonus;
    const total = selected + modifier;
    assert.equal(attack.selectedD20, selected);
    assert.equal(modifier, 4);
    assert.equal(history().attackTotals[attack.frameKey], total);
    assert.equal(attack.finalArmorClass, fighter.armorClass);
    assert.equal(attack.hit, selected === 20 || selected !== 1 && total >= fighter.armorClass);

    const rollText = `劣势 · d20=${dice.join(' / ')}，选用 ${selected}，命中修正 ${modifier}，总值 ${total}，护甲等级 ${fighter.armorClass}，目标当时处于闪避状态`;
    const currentPosts = posts.length;
    const output = host.locator('#dm-command-feedback > li').last();
    await output.filter({hasText: `${goblin.name} → ${fighter.name}`}).waitFor();
    const details = output.locator('details');
    const detailToggle = details.locator('summary').filter({hasText: '掷骰明细'});
    assert.equal(await details.getAttribute('open'), null);
    await detailToggle.click();
    assert.notEqual(await details.getAttribute('open'), null);
    assert.ok((await details.innerText()).includes(rollText));
    await detailToggle.click();
    assert.equal(await details.getAttribute('open'), null);
    await host.locator('#dm-command-output-close').click();

    await host.locator('#campaign-log-toggle').click();
    const log = host.locator('#storage-history > li');
    const forRecord = rootEvent => log.filter({hasText: new RegExp(`^${rootEvent.sequence}\\. `)});
    assert.ok((await forRecord(dodge.record).innerText()).includes(dodged));
    const attackLog = await forRecord(record).innerText();
    assert.ok(attackLog.includes(`${goblin.name} → ${fighter.name}`));
    assert.ok(attackLog.includes(rollText));
    await host.locator('#campaign-log-close').click();
    assert.equal(posts.length, currentPosts, 'Reading recorded dice must not issue a POST');

    const finished = await observeStorageAction(host, 'end', () => host.locator('#storage-end').click(), {});
    assert.equal(finished.body.storage.state, 'IDLE');
    assert.deepEqual(await fs.readdir(path.join(root, 'runs')), []);
    assert.deepEqual(errors, []);
    console.log(JSON.stringify({result: 'PASSED', dice, selected, total, armorClass: fighter.armorClass,
      disadvantage: attack.disadvantage, expansionPosts: 0}));
  } finally {
    await browser.close();
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
