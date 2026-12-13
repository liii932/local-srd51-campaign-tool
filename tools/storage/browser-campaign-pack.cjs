'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const {createInterface} = require('node:readline');
const {chromium} = require('playwright');
const {observeStorageAction, showCharacter, waitForStorageReady} = require('./browser-action.cjs');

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

  const expectedCards = [
    {name: '苔影', className: '游荡者', feature: '偷袭'},
    {name: '晨钟', className: '牧师', feature: '生命领域法术与生命门徒', resource: '牧师一环法术位 2/2', cantrip: '圣火术'},
    {name: '墨羽', className: '法师', feature: '奥术回想', resource: '法师一环法术位 2/2', cantrip: '火焰箭'},
    {name: '石盾', className: '战士', feature: '回气', resource: '战士回气次数 1/1'}
  ];
  const card = page.locator('#storage-characters article');
  for (const {name, className, feature, resource, cantrip} of expectedCards) {
    const character = game.characters.find(entry => entry.name === name);
    assert.ok(character, `Missing kennel character ${name}`);
    await showCharacter(page, 'RULE', character.id);
    await card.getByText(`职业：${className} 1`, {exact: true}).waitFor();
    await card.getByText(/^特性：/).filter({hasText: feature}).waitFor();
    if (resource) await card.getByText(/^资源：/).filter({hasText: resource}).waitFor();
    if (cantrip) await card.getByText(/^已知戏法：/).filter({hasText: `${cantrip}（${className} · 可施放）`}).waitFor();
  }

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
  assert.equal(await page.locator('#domain-cast [name="spell"] option').count(), 0);
  assert.ok(await page.locator('#domain-cast button').isDisabled());

  const combatForm = page.locator('#domain-combat');
  const combatKind = combatForm.locator('[name=kind]');
  const closeOutput = page.locator('#dm-command-output-close');
  const latestFeedback = page.locator('#dm-command-feedback > :last-child');
  const postsBeforeRouting = domainPosts;
  assert.equal(await combatKind.locator('option[value=BEGIN_ATTACK]').count(), 0);
  await combatKind.selectOption('ATTACK');
  await combatForm.getByRole('button', {name: '选择怪物攻击与目标', exact: true}).click();
  await monsterForm.locator('[name=attackAction]:focus').waitFor();
  assert.equal(await monsterForm.locator('[name=actorId]').inputValue(), wolf.id);
  await monsterAction.selectOption({label: '啮咬'});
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
    if (await closeOutput.isVisible()) await closeOutput.click();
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
  await latestFeedback.filter({hasText: '守洞狼 → 石盾'}).filter({hasText: `伤害 ${attack.damageAmount}`})
    .filter({hasText: `目标生命值 ${hitPoints(before)} → ${hitPoints(current)}`}).waitFor();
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

  if (await closeOutput.isVisible()) await closeOutput.click();
  await page.locator('#domain-combat-map-toggle').click();
  const canvas = page.locator('#domain-combat-map-canvas');
  await canvas.waitFor();
  const destination = {x: 5, y: 4};
  const cellPoint = cell => canvas.evaluate((element, cell) => {
    const cellWidth = (element.width - 36 - 18) / 10;
    const cellHeight = (element.height - 26 - 15) / 7;
    const bounds = element.getBoundingClientRect();
    return {x: (36 + (cell.x + 0.5) * cellWidth) * bounds.width / element.width,
      y: (26 + (cell.y + 0.5) * cellHeight) * bounds.height / element.height};
  }, cell);
  const point = await cellPoint(destination);
  const postsBeforeSelection = domainPosts;
  await combatKind.selectOption('DODGE');
  await canvas.click({position: await cellPoint({x: 9, y: 6})});
  assert.equal(domainPosts, postsBeforeSelection);
  const rejectedMove = page.waitForResponse(response =>
    response.url() === origin + '/api/host/storage/domain' && response.request().method() === 'POST');
  await combatForm.getByRole('button', {name: '执行战斗行动', exact: true}).click();
  assert.equal((await rejectedMove).status(), 409);
  await waitForStorageReady(page);
  assert.equal(await combatKind.inputValue(), 'MOVE');
  assert.equal(await combatForm.locator('[name=x]').inputValue(), '9');
  assert.equal(await combatForm.locator('[name=y]').inputValue(), '6');
  assert.equal(domainPosts, postsBeforeSelection + 1);
  const afterRejection = await page.request.get(origin + '/api/host/storage/state');
  assert.deepEqual((await afterRejection.json()).campaign.domain, current);
  const postsBeforeMove = domainPosts;
  await canvas.click({position: point});
  await page.locator('#cancel-map-move').click();
  assert.equal(await combatKind.inputValue(), 'DODGE');
  await canvas.click({position: point});
  assert.equal(await combatKind.inputValue(), 'MOVE');
  assert.equal(await combatForm.locator('[name=actorId]').inputValue(), wolf.id);
  assert.equal(await combatForm.locator('[name=x]').inputValue(), '5');
  assert.equal(await combatForm.locator('[name=y]').inputValue(), '4');
  assert.equal(domainPosts, postsBeforeMove);
  const movement = await observeStorageAction(page, 'domain',
    () => combatForm.getByRole('button', {name: '执行战斗行动', exact: true}).click(), {});
  const move = JSON.parse(movement.request.get('payload')).command;
  assert.equal(move.kind, 'MOVE');
  assert.equal(move.actorId, wolf.id);
  assert.deepEqual(move.path, [{type: 'scene.Position', x: '5', y: '4'}]);
  const moved = movement.body.campaign.domain;
  assert.equal(domainPosts, postsBeforeMove + 1);
  assert.deepEqual(moved.positions.find(row => row.characterId === wolf.id).grid, destination);
  assert.equal(moved.roots.length, current.roots.length + 1);
  assert.equal(wolfBudget(moved.combats[0].current).actionsRemaining, 0);
  assert.equal(await combatKind.inputValue(), 'MOVE');
  assert.equal(await combatForm.locator('[name=x]').inputValue(), '');
  assert.match(await combatForm.locator('.action-receipt').innerText(), /移动.*→ \(5,\s*4\).*剩余移动/);
  assert.match(await combatForm.locator('.next-action').innerText(), /下一次执行.*移动/);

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

  // The uploaded pack gives the fighter a fresh turn unaffected by the built-in wolf's bite.
  current = loaded.campaign.domain;
  const swordsman = current.characters.find(character => character.name === fighter.name);
  const target = current.space.monsters.find(monster => monster.name === wolf.name);
  const equippedItem = key => swordsman.state.equipment.find(item => item.item.ruleKey === key).itemId;
  const longSword = equippedItem('item.longsword');
  const shield = equippedItem('item.shield');
  const fighterBudget = () => current.combats[0].current.combatants.find(row => row.characterId === swordsman.id);
  const targetHitPoints = () => current.space.monsters.find(monster => monster.id === target.id).hitPoints;
  await page.locator('[data-pane="combat"]').click();
  let turn = await battle('#domain-combat-start', 'REENTER_COMBAT');
  for (let step = 0; turn !== swordsman.id && step < current.combats[0].current.initiative.length; step++) {
    turn = await nextTurn();
  }
  assert.equal(turn, swordsman.id);
  assert.equal(fighterBudget().sequence, null);
  assert.equal(fighterBudget().actionsRemaining, 1);
  assert.equal(await combatKind.locator('option[value=BEGIN_ATTACK]').count(), 0);
  const standardSubmit = combatForm.getByRole('button', {name: '执行战斗行动', exact: true});
  const prepareAttack = async itemId => {
    await combatKind.selectOption('ATTACK');
    await combatForm.locator('[name=targetId]').selectOption(target.id);
    await combatForm.locator('[name=itemId]').selectOption(itemId);
  };

  const beforeStrike = current;
  const beforeHp = targetHitPoints();
  const postsBeforeStrike = domainPosts;
  await prepareAttack('');
  await standardSubmit.click();
  await latestFeedback.filter({hasText: '请选择攻击目标和持用的武器'}).waitFor();
  assert.equal(domainPosts, postsBeforeStrike);
  await closeOutput.click();
  await prepareAttack(shield);
  const failedPost = page.waitForResponse(response =>
    response.url() === origin + '/api/host/storage/domain' && response.request().method() === 'POST');
  await standardSubmit.click();
  const failed = await failedPost;
  assert.equal(failed.status(), 409);
  assert.deepEqual(await failed.json(), {status: 'ERROR', code: 'DOMAIN_REJECTED', reason: 'S2_COMBAT_WEAPON_NOT_PREPARED'});
  const failedCommand = JSON.parse(new URLSearchParams(failed.request().postData()).get('payload')).command;
  assert.equal(failedCommand.kind, 'ATTACK');
  assert.equal(failedCommand.itemId, shield);
  await latestFeedback.filter({hasText: '攻击失败'}).filter({hasText: '持用武器'}).waitFor();
  await waitForStorageReady(page);
  const unchanged = await page.request.get(origin + '/api/host/storage/state');
  assert.equal(unchanged.status(), 200);
  assert.deepEqual((await unchanged.json()).campaign.domain, beforeStrike);
  assert.equal(domainPosts, postsBeforeStrike + 1);
  await closeOutput.click();

  await prepareAttack(longSword);
  const strikeTiming = {};
  const strike = await observeStorageAction(page, 'domain', () => standardSubmit.click(), strikeTiming);
  const weaponCommand = JSON.parse(strike.request.get('payload')).command;
  assert.deepEqual([weaponCommand.kind, weaponCommand.actorId, weaponCommand.targetId, weaponCommand.itemId],
    ['ATTACK', swordsman.id, target.id, longSword]);
  current = strike.body.campaign.domain;
  assert.equal(domainPosts, postsBeforeStrike + 2);
  assert.equal(current.roots.length, beforeStrike.roots.length + 1);
  assert.equal(current.roots.at(-1).operationId, strikeTiming.requestId);
  const weaponEvent = current.combats[0].events.at(-1);
  assert.equal(current.combats[0].events.length, beforeStrike.combats[0].events.length + 1);
  assert.equal(weaponEvent.command.kind, 'ATTACK');
  assert.equal(weaponEvent.operationId, strikeTiming.requestId);
  assert.equal(fighterBudget().actionsRemaining, 0);

  if (lastAttack(current).status === 'DAMAGE_PENDING_OUTCOME') {
    await latestFeedback.filter({hasText: '等待'}).waitFor();
    await closeOutput.click();
    const normalDamage = page.locator('#domain-pending').getByRole('button', {name: '按通常伤害结算', exact: true});
    current = (await action('domain', () => normalDamage.click())).campaign.domain;
  }
  const swordAttack = lastAttack(current);
  assert.equal(swordAttack.status, 'RESOLVED');
  assert.equal(swordAttack.actorId, swordsman.id);
  assert.equal(swordAttack.targetId, target.id);
  assert.equal(swordAttack.itemId, longSword);
  assert.equal(swordAttack.attackOrdinal, 0);
  assert.equal(fighterBudget().actionsRemaining, 0);
  assert.deepEqual(fighterBudget().sequence,
    {sequenceKey: swordAttack.sequenceKey, limit: 1, performed: 1, forfeited: 0, closed: true});
  assert.equal(targetHitPoints(), Math.max(0, beforeHp - swordAttack.damageAmount));
  if (!swordAttack.hit) assert.equal(swordAttack.damageAmount, 0);
  const hpText = `目标生命值 ${beforeHp} → ${targetHitPoints()}`;
  await latestFeedback.filter({hasText: hpText}).waitFor();
  const result = (await latestFeedback.locator('span').innerText()).split(' · ');
  const postsBeforeReview = domainPosts;
  await latestFeedback.locator('details summary').click();
  const detail = await latestFeedback.locator('details').innerText();
  assert.ok(detail.includes(`选用 ${swordAttack.selectedD20}`));
  assert.ok(detail.includes(`总值 ${current.combats[0].attackTotals[swordAttack.frameKey]}`));
  assert.ok(detail.includes(`护甲等级 ${swordAttack.finalArmorClass}`));
  assert.equal(domainPosts, postsBeforeReview);
  assert.ok(result.includes(`${swordsman.name} → ${target.name}`));
  assert.ok(result.includes(swordAttack.hit ? (swordAttack.critical ? '命中（重击）' : '命中') : '未命中'));
  assert.ok(result.includes(`伤害 ${swordAttack.damageAmount}`));
  assert.ok(result.includes(hpText));
  console.log(JSON.stringify({weaponAttack: swordAttack.hit ? 'hit' : 'miss', d20: swordAttack.selectedD20,
    damage: swordAttack.damageAmount, targetHitPoints: [beforeHp, targetHitPoints()], rejectedShield: true}));
  await closeOutput.click();
  await prepareAttack(longSword);
  await standardSubmit.click();
  await latestFeedback.filter({hasText: '攻击失败'}).filter({hasText: '没有剩余普通动作'}).waitFor();
  await waitForStorageReady(page);
  const exhausted = await page.request.get(origin + '/api/host/storage/state');
  assert.deepEqual((await exhausted.json()).campaign.domain, current);
  await closeOutput.click();
  await action('end', () => page.locator('#storage-end').click());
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
    console.log('Campaign packs passed: built-in, Chinese character cards, map preparation, initiative, wolf attack, map-selected move, end, file upload, independent identities, single-submit weapon attack and rejected shield.');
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
