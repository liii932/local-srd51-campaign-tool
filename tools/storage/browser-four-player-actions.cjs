'use strict';

const assert = require('node:assert/strict');

const domain = state => state.campaign.domain;
const history = (state, fixture) => domain(state).combats.find(entry => entry.current.combatId === fixture.scene);
const battle = (state, fixture) => history(state, fixture).current;
const combatant = (state, fixture, id) => battle(state, fixture).combatants.find(actor => actor.characterId === id);
const monster = (state, fixture, id) => battle(state, fixture).monsters.find(entry => entry.monsterId === id);
const character = (state, id) => domain(state).characters.find(entry => entry.id === id);
const resource = (state, id, key) => character(state, id).state.resources.find(entry => entry.identity.ruleKey === key);
const actionButtons = page => page.locator('#player-actions');
const playerReceipt = page => page.locator('#player-receipt');
const firstRankSlots = (state, wizard) => resource(state, wizard, 'resource.wizard.slot1').current;

function assertPlayerAction(state, fixture, role, kind) {
  const event = history(state, fixture).events.at(-1);
  const root = domain(state).roots.at(-1);
  assert.equal(event.command.kind, kind);
  assert.equal(event.command.actorId, fixture.characters[role]);
  assert.equal(root.operationId, event.operationId);
  assert.deepEqual(root.actor, {
    kind: 'PLAYER',
    memberId: fixture.members[role],
    representedMemberId: null,
    characterId: fixture.characters[role]
  });
  return event;
}

async function ownCard(table, fixture, role) {
  const {view} = await table.playerState(role);
  assert.deepEqual(view.cards.map(card => card.id), [fixture.characters[role]]);
  return view.cards[0];
}

function assertAccepted(receipt, outcome = 'COMPLETED') {
  assert.equal(receipt.state, 'ACCEPTED');
  assert.equal(receipt.outcome, outcome);
}

function assertDie(value, sides) {
  assert.ok(Number.isInteger(value) && value >= 1 && value <= sides, `Expected a d${sides} result, got ${value}`);
}

function assertPrivate(value, trustedOnly, secretNames = []) {
  const json = JSON.stringify(value);
  assert.doesNotMatch(json, trustedOnly);
  for (const name of secretNames) assert.ok(!json.includes(name), 'Player projection exposed a private target');
}

async function actionSurge(table, fixture) {
  const {fighter} = fixture.characters;
  await table.advanceTo(fighter);
  const page = table.players.fighter;
  assert.equal((await ownCard(table, fixture, 'fighter')).turnBudget.actionsRemaining, 1);
  assertAccepted(await table.playerCommand('fighter', /^闪避/));
  const before = await table.hostState();
  assertPlayerAction(before, fixture, 'fighter', 'DODGE');
  assert.equal(combatant(before, fixture, fighter).dodging, true);
  assert.equal(combatant(before, fixture, fighter).actionsRemaining, 0);
  const beforeUses = resource(before, fighter, 'resource.fighter.action_surge').current;
  assert.equal(beforeUses, 1);
  const beforeBudget = (await ownCard(table, fixture, 'fighter')).turnBudget;
  assert.equal(beforeBudget.actionsRemaining, 0);

  assertAccepted(await table.dropReply('fighter', /^动作如潮/));
  const after = await table.hostState();
  const surge = assertPlayerAction(after, fixture, 'fighter', 'ACTION_SURGE');
  assert.deepEqual(surge.resolution.rolls, []);
  assert.equal(domain(after).roots.length, domain(before).roots.length + 1);
  const afterUses = resource(after, fighter, 'resource.fighter.action_surge').current;
  assert.equal(afterUses, 0);
  assert.equal(combatant(after, fixture, fighter).actionsRemaining, 1);
  const afterBudget = (await ownCard(table, fixture, 'fighter')).turnBudget;
  assert.deepEqual(afterBudget, {...beforeBudget, actionsRemaining: 1});
  await page.locator('#player-cards .turn-budget').filter({hasText: '普通动作 1'}).waitFor();
  await actionButtons(page).getByRole('button', {name: /^动作如潮/}).waitFor({state: 'detached'});

  return {usesBefore: beforeUses, usesAfter: afterUses, actionsBefore: beforeBudget.actionsRemaining, actionsAfter: afterBudget.actionsRemaining};
}

async function turnUndead(table, fixture) {
  const {cleric} = fixture.characters;
  const {skeleton, names} = fixture;
  await table.advanceTo(cleric);
  const before = await table.hostState();
  const usesBefore = resource(before, cleric, 'resource.channel_divinity').current;
  assert.equal(usesBefore, 1);
  assert.equal(combatant(before, fixture, cleric).actionsRemaining, 1);
  const receipt = await table.playerCommand('cleric', /^引导神力：驱散亡灵/);
  assertAccepted(receipt);
  const after = await table.hostState();
  const event = assertPlayerAction(after, fixture, 'cleric', 'TURN_UNDEAD');
  const saves = event.resolution.turnUndeadSaves;
  assert.deepEqual(saves.map(save => save.targetId), [skeleton]);
  const [{check: save, sawCaster, heardCaster}] = saves;
  assert.ok(sawCaster || heardCaster);
  assert.equal(save.mode, 'ROLL');
  assertDie(save.firstD20, 20);
  assert.deepEqual(event.resolution.rolls, [{purpose: 'TURN_UNDEAD_WIS_D20', subjectId: skeleton, sides: 20, value: save.firstD20}]);
  assert.equal(save.total, save.firstD20 + save.abilityModifier + save.proficiencyBonus);
  assert.equal(save.success, save.total >= save.difficultyClass);
  assert.equal(Boolean(monster(after, fixture, skeleton).turned), !save.success);
  const outcome = save.success ? 'SAVED' : 'TURNED';
  assert.deepEqual(receipt.channelDivinityResult, {option: 'TURN_UNDEAD', targets: [{name: names.skeleton, outcome}]});
  const usesAfter = resource(after, cleric, 'resource.channel_divinity').current;
  assert.equal(usesAfter, 0);
  assert.equal(combatant(after, fixture, cleric).actionsRemaining, 0);
  const card = await ownCard(table, fixture, 'cleric');
  assert.equal(card.turnBudget.actionsRemaining, 0);
  assert.equal(card.resources.find(entry => entry.label === 'Cleric Channel Divinity').current, 0);
  await playerReceipt(table.players.cleric).filter({hasText: `驱散亡灵已完成 · ${names.skeleton} ${save.success ? '豁免成功' : '被驱散'}`}).waitFor();
  await table.host.locator('.turn-undead-result').filter({hasText: `${save.total} 对 DC ${save.difficultyClass}`}).waitFor();

  return {d20: save.firstD20, total: save.total, dc: save.difficultyClass, outcome, usesBefore, usesAfter};
}

async function advanceAfterTurnUndead(table, fixture, target) {
  const {skeleton} = fixture;
  const state = await table.hostState();
  const {initiative, activeOrdinal} = battle(state, fixture);
  const upcoming = [...initiative.slice(activeOrdinal), ...initiative.slice(0, activeOrdinal)]
    .map(entry => entry.characterId);
  const skeletonPosition = combatant(state, fixture, skeleton).position;
  if (monster(state, fixture, skeleton).turned && skeletonPosition.x === 7 && skeletonPosition.y === 6
      && upcoming.indexOf(skeleton) < upcoming.indexOf(target)) {
    await table.advanceTo(skeleton);
    // A turned creature must flee as far as it can before it can end the turn.
    const retreated = await table.combat('MOVE', {actorId: skeleton, path: '8,6\n9,7\n9,8\n9,9'});
    assert.deepEqual(combatant(retreated, fixture, skeleton).position, {x: 9, y: 9});
    assert.equal(battle(retreated, fixture).flows.some(flow => flow.status === 'ACTIVE'), false);
  }
  await table.advanceTo(target);
}

async function shortbow(table, fixture) {
  const {rogue} = fixture.characters;
  const {skeleton, names} = fixture;
  await advanceAfterTurnUndead(table, fixture, rogue);
  const page = table.players.rogue;
  const budgetBefore = (await ownCard(table, fixture, 'rogue')).turnBudget;
  assert.equal(budgetBefore.actionsRemaining, 1);
  assert.equal(budgetBefore.bonusActionsRemaining, 1);
  assert.ok(budgetBefore.movementRemainingHalfFeet > 0);
  assertAccepted(await table.playerCommand('rogue', /^灵巧动作：疾走/));
  const dashed = await table.hostState();
  assert.deepEqual(assertPlayerAction(dashed, fixture, 'rogue', 'CUNNING_DASH').resolution.rolls, []);
  const budgetDashed = (await ownCard(table, fixture, 'rogue')).turnBudget;
  assert.deepEqual(budgetDashed, {...budgetBefore, bonusActionsRemaining: 0, movementRemainingHalfFeet: budgetBefore.movementRemainingHalfFeet * 2});
  await page.locator('#player-cards .turn-budget').filter({hasText: `剩余移动 ${budgetDashed.movementRemainingHalfFeet / 2} 尺`}).waitFor();

  assertAccepted(await table.playerCommand('rogue', /^开始攻击动作/));
  const before = await table.hostState();
  assertPlayerAction(before, fixture, 'rogue', 'BEGIN_ATTACK');
  assert.equal(combatant(before, fixture, rogue).actionsRemaining, 0);
  const equipment = character(before, rogue).state.equipment;
  const bow = equipment.find(item => item.item.ruleKey === 'item.shortbow');
  const arrows = equipment.filter(item => item.item.ruleKey === 'item.arrow' && item.location === 'CARRIED');
  const hpBefore = monster(before, fixture, skeleton).hitPoints;
  assert.equal(bow?.location, 'BOTH_HANDS');
  assert.ok(arrows.length > 0 && hpBefore > 0);
  const {x, y} = combatant(before, fixture, skeleton).position;
  const roguePosition = combatant(before, fixture, rogue).position;
  const distanceFeet = Math.max(Math.abs(x - roguePosition.x), Math.abs(y - roguePosition.y)) * 5;
  const shot = actionButtons(page).getByRole('button', {name: /^射击 /})
    .filter({hasText: `${names.skeleton}（${x}, ${y}） · Shortbow · ${distanceFeet} 尺（正常射程）`});
  const receipt = await table.playerCommand('rogue', shot);
  assertAccepted(receipt);
  const after = await table.hostState();
  const event = assertPlayerAction(after, fixture, 'rogue', 'ATTACK');
  assert.equal(domain(after).roots.length, domain(before).roots.length + 1);
  const attack = battle(after, fixture).flows.at(-1).attacks[0];
  assert.equal(attack.actorId, rogue);
  assert.equal(attack.targetId, skeleton);
  assert.equal(attack.itemId, bow.itemId);
  assert.equal(attack.rangedAttack.distanceFeet, distanceFeet);
  assert.ok(arrows.some(arrow => arrow.itemId === attack.rangedAttack.ammunitionItemId));
  assert.deepEqual(event.resolution.ammunitionUses.map(use => use.itemId), [attack.rangedAttack.ammunitionItemId]);
  const afterEquipment = character(after, rogue).state.equipment;
  assert.deepEqual(afterEquipment, equipment.filter(item => item.itemId !== attack.rangedAttack.ammunitionItemId));
  const shots = [attack.firstD20, attack.secondD20].filter(die => die != null);
  for (const value of shots) assertDie(value, 20);
  assert.ok(shots.includes(attack.selectedD20));
  assert.deepEqual(event.resolution.rolls.filter(roll => /^ATTACK_D20/.test(roll.purpose)).map(roll => roll.value), shots);
  assert.deepEqual(event.resolution.rolls.filter(roll => roll.purpose === 'DAMAGE').map(roll => roll.value), attack.damageDice);
  const hpAfter = monster(after, fixture, skeleton).hitPoints;
  assert.equal(hpAfter, Math.max(0, hpBefore - attack.damageAmount));
  assert.deepEqual(receipt.attackResult, {hit: attack.hit, damage: attack.damageAmount, dropped: hpAfter === 0});
  assert.equal(combatant(after, fixture, rogue).sequence.performed, 1);
  assert.deepEqual((await ownCard(table, fixture, 'rogue')).turnBudget, {...budgetDashed, actionsRemaining: 0});
  assertPrivate(receipt, /firstD20|selectedD20|damageDice|armorClass|hitPoints/i, [skeleton, fixture.wolf, names.wolf]);
  await playerReceipt(page).filter({hasText: `上次攻击${attack.hit ? '命中' : '未命中'}，造成 ${attack.damageAmount} 点伤害`}).waitFor();
  await table.host.locator('.character-shot-result').filter({hasText: `已用 1 支箭 · d20=${shots.join(' / ')}`}).waitFor();

  return {
    movementBeforeFeet: budgetBefore.movementRemainingHalfFeet / 2,
    movementAfterDashFeet: budgetDashed.movementRemainingHalfFeet / 2,
    remainingActions: 0,
    remainingBonusActions: 0,
    arrowsBefore: arrows.length,
    arrowsAfter: afterEquipment.filter(item => item.item.ruleKey === 'item.arrow' && item.location === 'CARRIED').length,
    attackDice: shots,
    selectedD20: attack.selectedD20,
    distanceFeet,
    damageDice: attack.damageDice,
    hpBefore,
    hpAfter,
    ...receipt.attackResult
  };
}

async function burningHands(table, fixture) {
  const {wizard, cleric} = fixture.characters;
  const {coneWolf, names} = fixture;
  await advanceAfterTurnUndead(table, fixture, wizard);
  const page = table.players.wizard;
  const before = await table.hostState();
  const slotsBefore = firstRankSlots(before, wizard);
  const clericHp = character(before, cleric).hitPoints;
  const wolfHpBefore = monster(before, fixture, coneWolf).hitPoints;
  assert.ok(slotsBefore > 0 && clericHp > 0 && wolfHpBefore > 0);

  const spell = 'Burning Hands';
  await actionButtons(page).getByRole('button', {name: /^Burning Hands · 东 · 1环/}).click();
  const targets = page.locator('#player-sculpt-targets');
  await targets.getByRole('checkbox', {name: names.cleric, exact: true}).check();
  assert.equal(await targets.getByRole('checkbox', {name: names.coneWolf, exact: true}).isChecked(), false);
  await page.locator('#player-sculpt-count').filter({hasText: '1 / 2'}).waitFor();
  const declaration = await table.playerCommand('wizard', page.locator('#player-sculpt-submit'));
  assertAccepted(declaration, 'WAITING');

  const declared = await table.hostState();
  const cast = assertPlayerAction(declared, fixture, 'wizard', 'CAST');
  assert.deepEqual(cast.command.castInput.sculptedTargets, [cleric]);
  const rolled = battle(declared, fixture).saveDamageBatches.at(-1);
  assert.equal(rolled.status, 'ROLLED');
  assert.equal(rolled.targetProof.direction, 0);
  assert.deepEqual(rolled.targetProof.targets.map(target => target.creatureId).sort(), [cleric, coneWolf].sort());
  assert.deepEqual(rolled.spellSource.sculptedTargets, [cleric]);
  const damageDice = rolled.sharedRoll.dice;
  assert.equal(damageDice.length, 3);
  for (const die of damageDice) assertDie(die, 6);
  assert.equal(rolled.sharedRoll.rawTotal, damageDice.reduce((total, die) => total + die, 0));
  assert.deepEqual(cast.resolution.rolls, damageDice.map(value => ({purpose: 'SPELL_SHARED_DAMAGE', subjectId: wizard, sides: 6, value})));
  assert.equal(firstRankSlots(declared, wizard), slotsBefore - 1);
  assert.equal(combatant(declared, fixture, wizard).actionsRemaining, 0);

  const receipt = await table.playerCommand('wizard', /^继续结算当前行动/);
  assertAccepted(receipt);
  const after = await table.hostState();
  const completion = assertPlayerAction(after, fixture, 'wizard', 'CONTINUE_FLOW');
  const finished = battle(after, fixture).saveDamageBatches.at(-1);
  assert.equal(finished.batchKey, rolled.batchKey);
  assert.equal(finished.status, 'COMPLETED');
  assert.deepEqual(finished.sharedRoll, rolled.sharedRoll);
  assert.equal(firstRankSlots(after, wizard), slotsBefore - 1);

  function targetResult(id) {
    const ordinal = finished.targetProof.targets.findIndex(target => target.creatureId === id);
    const packet = finished.packets.find(row => row.targetOrdinal === ordinal);
    return {packet, save: finished.checks[packet.saveCheckIndex]};
  }

  const protectedCleric = targetResult(cleric);
  assert.equal(protectedCleric.save.mode, 'AUTO_SUCCESS');
  assert.equal(protectedCleric.save.firstD20, null);
  assert.equal(protectedCleric.packet.damageAmount, 0);
  assert.equal(character(after, cleric).hitPoints, clericHp);
  assert.equal((await ownCard(table, fixture, 'cleric')).currentHp, clericHp);

  const {packet, save} = targetResult(coneWolf);
  assert.equal(save.mode, 'ROLL');
  assertDie(save.firstD20, 20);
  assert.deepEqual(completion.resolution.rolls, [{purpose: 'SPELL_DEX_D20', subjectId: coneWolf, sides: 20, value: save.firstD20}]);
  assert.equal(save.success, save.total >= save.difficultyClass);
  assert.equal(packet.damageAmount, save.success ? Math.floor(rolled.sharedRoll.rawTotal / 2) : rolled.sharedRoll.rawTotal);
  const wolfHpAfter = monster(after, fixture, coneWolf).hitPoints;
  assert.equal(wolfHpAfter, Math.max(0, wolfHpBefore - packet.damageAmount));

  const outcome = save.success ? 'SAVED' : 'FAILED_SAVE';
  assert.equal(receipt.burningHandsResult.spell, spell);
  assert.deepEqual(receipt.burningHandsResult.targets.slice().sort((a, b) => a.name.localeCompare(b.name)), [
    {name: names.cleric, outcome: 'PROTECTED', damage: 0},
    {name: names.coneWolf, outcome, damage: packet.damageAmount}
  ].sort((a, b) => a.name.localeCompare(b.name)));
  assert.deepEqual((await ownCard(table, fixture, 'wizard')).lastBurningHands, receipt.burningHandsResult);
  await playerReceipt(page).filter({hasText: `${names.cleric} · 法术塑形 · 自动豁免成功 · 0 点伤害`})
    .filter({hasText: `${names.coneWolf} · 豁免${save.success ? '成功' : '失败'} · ${packet.damageAmount} 点伤害`}).waitFor();
  assertPrivate(receipt, /targetProof|sharedRoll|SPELL_SHARED_DAMAGE|SPELL_DEX|saveCheckIndex/, [fixture.wolf, names.wolf]);

  return {
    slotsBefore,
    slotsAfter: firstRankSlots(after, wizard),
    sharedDamageDice: damageDice,
    clericHpBefore: clericHp,
    clericHpAfter: protectedCleric.packet.afterHitPoints,
    wolf: {d20: save.firstD20, total: save.total, dc: save.difficultyClass, outcome, damage: packet.damageAmount, hpBefore: wolfHpBefore, hpAfter: wolfHpAfter}
  };
}

async function runClassActions(table, fixture) {
  await table.host.locator('[data-pane="combat"]').click();
  const started = await table.combat('REENTER_COMBAT');
  const encounter = battle(started, fixture);
  assert.equal(encounter.status, 'ACTIVE');
  assert.equal(history(started, fixture).events.at(-1).command.kind, 'REENTER_COMBAT');
  assert.deepEqual(encounter.initiative.map(entry => entry.characterId).sort(),
    [...Object.values(fixture.characters), fixture.wolf, fixture.skeleton, fixture.coneWolf].sort());
  for (const entry of encounter.initiative) assertDie(entry.d20, 20);

  const fighter = await actionSurge(table, fixture);
  const cleric = await turnUndead(table, fixture);
  const rogue = await shortbow(table, fixture);
  const wizard = await burningHands(table, fixture);
  return {fighter, cleric, rogue, wizard};
}

async function openOpportunity(table, fixture) {
  const {wolf, names, characters: {fighter}} = fixture;
  await advanceAfterTurnUndead(table, fixture, wolf);
  const before = await table.hostState();
  assert.equal(combatant(before, fixture, fighter).reactionAvailable, true);
  assert.equal(combatant(before, fixture, wolf).movementSpentHalfFeet, 0);
  const path = [{x: 2, y: 0}, {x: 3, y: 0}, {x: 4, y: 0}];
  const stopped = await table.combat('MOVE', {actorId: wolf, path: path.map(cell => `${cell.x},${cell.y}`).join('\n')});
  const encounter = battle(stopped, fixture);
  const flow = encounter.flows.find(entry => entry.status === 'ACTIVE');
  const [movement] = flow.movements;
  const [window] = flow.windows;
  const [opportunity] = window.opportunities;
  const position = combatant(stopped, fixture, wolf).position;
  const reactionAvailable = combatant(stopped, fixture, fighter).reactionAvailable;
  assert.deepEqual(movement.path, path);
  assert.equal(movement.actorId, wolf);
  assert.equal(movement.cursor, 1);
  assert.equal(movement.spentHalfFeet, 10);
  assert.equal(combatant(stopped, fixture, wolf).movementSpentHalfFeet, 10);
  assert.deepEqual(position, path[0]);
  assert.equal(reactionAvailable, true);
  assert.equal(flow.windows.length, 1);
  assert.equal(window.status, 'OPEN');
  assert.equal(window.trigger.kind, 'MOVEMENT_LEAVE_REACH_BEFORE');
  assert.equal(window.trigger.subjectId, wolf);
  assert.deepEqual(window.trigger.position, path[1]);
  assert.equal(window.boundaryIndex, 1);
  assert.equal(window.opportunities.length, 1);
  assert.equal(opportunity.actorId, fighter);
  assert.equal(opportunity.status, 'PENDING');
  assert.equal(opportunity.selectionFrameKey, flow.leafFrameKey);
  assert.deepEqual(opportunity.options.map(option => option.kind), ['OPPORTUNITY_ATTACK']);
  const move = history(stopped, fixture).events.at(-1);
  assert.equal(move.command.kind, 'MOVE');
  assert.deepEqual(move.resolution.rolls, []);
  assert.equal(domain(stopped).roots.at(-1).actor.kind, 'DM');

  const owner = table.players.fighter;
  await owner.locator('#player-pending').filter({hasText: `${names.wolf}（2, 0）将离开你的触及范围`}).waitFor();
  const reactionLabel = /^(借机攻击|放弃本次反应)/;
  for (const label of [/^借机攻击/, /^放弃本次反应/]) {
    const button = actionButtons(owner).getByRole('button', {name: label});
    await button.waitFor();
    assert.equal(await button.isEnabled(), true);
  }
  for (const role of ['rogue', 'cleric', 'wizard']) {
    const {view} = await table.playerState(role);
    assert.equal(view.pending.own, false);
    assert.equal(view.candidates.some(candidate => reactionLabel.test(candidate.label)), false);
    assert.equal(await actionButtons(table.players[role]).getByRole('button', {name: reactionLabel}).count(), 0);
    assertPrivate(view, /MOVEMENT_LEAVE_REACH_BEFORE/, [wolf, names.wolf]);
  }

  return {
    flowKey: flow.flowKey,
    leafKey: flow.leafFrameKey,
    windowKey: window.windowKey,
    opportunityKey: opportunity.opportunityKey,
    position,
    cursor: movement.cursor,
    spentHalfFeet: movement.spentHalfFeet,
    reactionAvailable
  };
}

module.exports = {runClassActions, openOpportunity};
