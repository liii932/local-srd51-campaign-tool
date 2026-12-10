'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const {createInterface} = require('node:readline');
const {chromium} = require('playwright');
const {observeStorageAction, waitForStorageReady} = require('./browser-action.cjs');

const project = path.resolve(__dirname, '../..');
const sample = path.join(project, 'src/main/resources/campaign-packs/phandelver-kennel.json');
const origin = 'http://127.0.0.1:8080';

async function exercise(page) {
  const errors = [];
  let domainPosts = 0;
  page.on('pageerror', error => errors.push(error.message));
  page.on('request', request => {
    if (request.method() === 'POST' && request.url() === origin + '/api/host/storage/domain') domainPosts++;
  });
  await page.goto(origin + '/host/storage');
  await waitForStorageReady(page);
  const action = async (name, trigger) => (await observeStorageAction(page, name, trigger, {})).body;
  const builtin = await action('pack-load', () => page.locator('#campaign-pack-builtin').click());
  const game = builtin.campaign.domain;
  assert.equal(game.characters.length, 4);
  assert.equal(game.nodes.length, 2);
  assert.equal(game.space.monsters.length, 1);
  assert.equal(game.space.scenes.length, 1);
  assert.equal(game.combats[0].current.status, 'EXPLORATION');
  assert.equal(game.positions.length, 5);
  assert.equal(game.space.focus.space.id, game.space.scenes[0].id);
  const shieldItem = page.locator('#domain-equipment [name=item] option[value$="/item.shield"]');
  const shieldSpell = page.locator('#domain-spellbook [name=learned] option[value$="/spell.shield"]');
  assert.equal(await shieldItem.textContent(), '盾牌');
  assert.equal(await shieldSpell.textContent(), '护盾术');

  const wolf = game.space.monsters.find(monster => monster.name === '守洞狼');
  const fighter = game.characters.find(character => character.name === '石盾');
  assert.ok(wolf && fighter, 'The kennel must place the wolf and the adjacent fighter');
  const monsterForm = page.locator('#domain-monster');
  const monsterAction = monsterForm.locator('[name=attackAction]');
  const monsterTarget = monsterForm.locator('[name=targetId]');
  const monsterSubmit = monsterForm.locator('button');
  const monsterNote = page.locator('#domain-monster-note');
  await page.locator('[data-pane="combat"]').click();
  assert.equal(await monsterForm.locator('[name=kind]').inputValue(), 'MONSTER_ATTACK');
  assert.equal(await monsterSubmit.isDisabled(), true);
  await monsterNote.filter({hasText: '请先开始战斗'}).waitFor();

  let current = game;
  const battle = async (button, kind) => {
    const result = await observeStorageAction(page, 'domain', () => page.locator(button).click(), {});
    assert.equal(JSON.parse(result.request.get('payload')).command.kind, kind);
    current = result.body.campaign.domain;
    const state = current.combats[0].current;
    const actor = state.initiative[state.activeOrdinal].characterId;
    assert.equal(await page.locator('#domain-combat [name=actorId]').inputValue(), actor);
    return actor;
  };
  const assertWaitingForWolf = async () => {
    assert.equal(await monsterSubmit.isDisabled(), true);
    await monsterNote.filter({hasText: /当前轮到.*守洞狼的回合/}).waitFor();
  };
  const firstActor = await battle('#domain-combat-start', 'REENTER_COMBAT');
  if (firstActor !== wolf.id) await assertWaitingForWolf();
  const nextTurn = () => battle('#domain-combat-next', 'END_TURN');
  const nextActor = await nextTurn();
  assert.notEqual(firstActor, nextActor);
  if (firstActor === wolf.id) await assertWaitingForWolf();
  let actor = nextActor;
  for (let step = 0; actor !== wolf.id && step < current.combats[0].current.initiative.length; step++) {
    actor = await nextTurn();
  }
  assert.equal(actor, wolf.id);

  const combatForm = page.locator('#domain-combat');
  const combatKind = combatForm.locator('[name=kind]');
  const postsBeforeRouting = domainPosts;
  assert.equal(await combatKind.locator('option[value=BEGIN_ATTACK]').count(), 0);
  await combatKind.selectOption('ATTACK');
  await combatForm.getByRole('button', {name: '选择怪物攻击与目标', exact: true}).click();
  await monsterForm.locator('[name=attackAction]:focus').waitFor();
  assert.equal(await monsterForm.locator('[name=actorId]').inputValue(), wolf.id);
  await monsterAction.selectOption({label: 'Bite'});
  await monsterNote.filter({hasText: '触及 5 尺'}).waitFor();
  assert.deepEqual(await monsterTarget.locator('option').evaluateAll(options =>
    options.filter(option => option.value && !option.disabled).map(option => option.value)), [fighter.id]);
  assert.equal(await monsterSubmit.isDisabled(), true);
  await monsterTarget.selectOption(fighter.id);
  assert.equal(domainPosts, postsBeforeRouting, 'Routing to the monster attack form must not submit a command');

  const before = current;
  const beforeHistory = before.combats[0];
  const timing = {};
  const submitted = await observeStorageAction(page, 'domain', () => monsterSubmit.click(), timing);
  const command = JSON.parse(submitted.request.get('payload')).command;
  assert.equal(command.kind, 'MONSTER_ATTACK');
  assert.equal(command.actorId, wolf.id);
  assert.equal(command.targetId, fighter.id);
  assert.equal(command.monsterAttackInput.action.entryKey, 'bite');
  current = submitted.body.campaign.domain;
  const history = current.combats[0];
  const root = current.roots.at(-1);
  const attackEvent = history.events.at(-1);
  const attackRoots = current.roots.length - before.roots.length;
  assert.equal(attackRoots, 1);
  assert.equal(history.events.length, beforeHistory.events.length + 1);
  assert.equal(root.operationId, timing.requestId);
  assert.equal(attackEvent.operationId, root.operationId);
  assert.equal(root.kind, 'combat-command');
  assert.equal(attackEvent.command.kind, 'MONSTER_ATTACK');
  assert.deepEqual(root.rolls, attackEvent.resolution.rolls.map(({sides, value}) => ({sides, value})));
  const wolfBudget = battle => battle.combatants.find(combatant => combatant.characterId === wolf.id);
  const budget = wolfBudget(beforeHistory.current);
  assert.equal(budget.actionsRemaining, 1);
  assert.deepEqual(wolfBudget(history.current), {...budget, actionsRemaining: 0});

  const lastAttack = state => state.combats[0].current.flows.flatMap(flow => flow.attacks).at(-1);
  let attack = lastAttack(current);
  const resolutionRolls = [...attackEvent.resolution.rolls];
  if (attack.status === 'DAMAGE_PENDING_OUTCOME') {
    const normalDamage = page.getByRole('button', {name: '按通常伤害结算', exact: true});
    current = (await action('domain', () => normalDamage.click())).campaign.domain;
    resolutionRolls.push(...current.combats[0].events.at(-1).resolution.rolls);
    attack = lastAttack(current);
  }
  assert.equal(attack.status, 'RESOLVED');
  assert.equal(attack.actorId, wolf.id);
  assert.equal(attack.targetId, fighter.id);
  assert.equal(attack.opportunityAttack, false);
  assert.equal(attack.monsterAttack.hitBonus, 4);
  assert.equal(attack.monsterAttack.reachFeet, 5);
  assert.ok(attack.firstD20 >= 1 && attack.firstD20 <= 20);
  assert.equal(attack.secondD20, null);
  assert.equal(attack.hit, attack.firstD20 === 20 || (attack.firstD20 !== 1 && attack.firstD20 + 4 >= attack.finalArmorClass));
  const {damageComponents, onHit} = attack.monsterAttack;
  const save = onHit?.savingThrow;
  const rolls = [attack.firstD20, ...damageComponents.flatMap(component => component.dice)];
  if (save) rolls.push(...[save.firstD20, save.secondD20].filter(die => die != null));
  assert.deepEqual(resolutionRolls.map(roll => roll.value), rolls);
  assert.equal(onHit?.difficultyClass ?? null, attack.hit ? 11 : null);
  const hitPoints = state => state.characters.find(character => character.id === fighter.id).hitPoints;
  assert.equal(hitPoints(current), Math.max(0, hitPoints(before) - attack.damageAmount));
  const outcome = attack.hit ? (attack.critical ? ' · 重击 · ' : ' · 命中 · ') : ' · 未命中';
  await page.locator('#domain-combat-summary .monster-attack-result')
    .filter({hasText: '守洞狼 → 石盾'}).filter({hasText: `d20=${attack.firstD20}`})
    .filter({hasText: outcome}).waitFor();
  assert.equal(await monsterSubmit.isDisabled(), true);
  assert.equal(await monsterTarget.isDisabled(), true);
  await monsterNote.filter({hasText: '本回合没有剩余普通动作'}).waitFor();
  console.log(JSON.stringify({browser: page.context().browser().version(), wolfAttack: attack.hit ? 'hit' : 'miss',
    d20: attack.firstD20, damage: attack.damageAmount, fighterHitPoints: hitPoints(current),
    ordinaryActions: [budget.actionsRemaining, wolfBudget(history.current).actionsRemaining],
    reactionAvailable: wolfBudget(history.current).reactionAvailable, attackRoots,
    attackRoot: root.operationId}));

  const ended = await action('end', () => page.locator('#storage-end').click());
  assert.equal(ended.storage.state, 'IDLE');
  assert.ok(ended.savedFile);

  const form = page.locator('#campaign-pack-file');
  const file = form.locator('input');
  await file.setInputFiles({name: 'oversize.json', mimeType: 'application/json', buffer: Buffer.alloc(65537)});
  await form.locator('button').click();
  await form.getByRole('status').filter({hasText: '64 KiB'}).waitFor();

  const pack = JSON.parse(await fs.readFile(sample, 'utf8'));
  pack.name = '狼舍 · 本机文件验收';
  await file.setInputFiles({name: 'party.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(pack))});
  const loaded = await action('pack-upload', () => form.locator('button').click());
  assert.equal(loaded.campaign.name, pack.name);
  assert.notEqual(loaded.campaign.campaignId, builtin.campaign.campaignId);
  assert.equal(loaded.campaign.domain.combats[0].current.status, 'EXPLORATION');
  assert.notEqual(loaded.campaign.domain.characters[0].id, game.characters[0].id);
  assert.deepEqual(errors, []);
}

// Only write after the child launched by this test has bound the DM port with a fresh private root.
async function main() {
  const [parent] = process.argv.slice(2);
  assert.ok(process.argv.length === 3 && path.isAbsolute(parent), 'Expected an absolute parent directory for disposable storage');
  const dependencies = await fs.readFile(path.join(project, 'target/storage-loop-classpath.txt'), 'utf8');
  const root = await fs.mkdtemp(path.join(parent, 'dm-pack-'));
  const native = await fs.mkdtemp(path.join(os.tmpdir(), 'dm-pack-jni-'));
  const cp = ['target/test-classes', 'target/classes', dependencies.trim()].join(path.delimiter);
  const server = spawn('java', ['--enable-native-access=ALL-UNNAMED', '-Djava.io.tmpdir=' + root,
    '-Dorg.sqlite.tmpdir=' + native, '-cp', cp, 'com.dndtool.web.StorageLoopLauncher', path.join(root, 'storage')],
  {cwd: project, stdio: ['ignore', 'pipe', 'inherit']});
  const stopped = once(server, 'close');
  const lines = createInterface({input: server.stdout});
  let browser;
  const timeout = setTimeout(() => server.kill(), 120000);
  try {
    let ready = false;
    for await (const line of lines) {
      if (line.includes('当前战役应用已启动：' + origin + '/host')) { ready = true; break; }
    }
    clearTimeout(timeout);
    assert.ok(ready, 'Disposable application failed to start');
    browser = await chromium.launch({headless: true, executablePath: process.env.DND_BROWSER_EXECUTABLE});
    await exercise(await browser.newPage());
    console.log('Campaign packs passed: built-in, map preparation, initiative, wolf attack, end, file upload, independent identities.');
  } finally {
    clearTimeout(timeout);
    if (browser) await browser.close();
    server.kill();
    await stopped;
    await fs.rm(root, {recursive: true});
    await fs.rm(native, {recursive: true});
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
