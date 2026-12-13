'use strict';

const assert = require('node:assert/strict');
const {activeActor, battleFor} = require('./browser-ambush.cjs');

async function resolveJourneyReaction(table, fixture) {
  const {host, players, hostState, hostAction, share, combat, advanceTo, playerState, playerCommand, reopen} = table;
  const {scene, roles, members, characters: {fighter}} = fixture;
  const battle = domain => battleFor(domain, scene);
  const actor = (domain, id) => battle(domain).combatants.find(row => row.characterId === id);
  const event = domain => domain.combats.find(row => row.current.combatId === scene).events.at(-1);
  const resources = domain => domain.characters.map(({id, state}) => [id, state.resources]);
  const position = (domain, id) => domain.positions.find(row => row.characterId === id).grid;

  const initial = (await hostState()).campaign.domain;
  const origin = {x: 5, y: 7};
  const mover = fixture.monsters.find(id => {
    const grid = position(initial, id);
    return grid.x === origin.x && grid.y === origin.y;
  });
  assert.ok(mover, 'The near goblin must still be at (5, 7)');
  assert.deepEqual(position(initial, fighter), {x: 4, y: 5});
  assert.deepEqual([battle(initial).status, battle(initial).round], ['ACTIVE', 2]);
  const goblin = domain => domain.space.monsters.find(monster => monster.id === mover);
  const name = goblin(initial).name;
  const originalShare = initial.participation.shares.find(row =>
    row.active && row.kind === 'MONSTER' && row.subjectId === mover);
  assert.ok(originalShare, 'The goblin must already have a seat-specific reveal');
  if (originalShare.audience.kind !== 'ALL' && !originalShare.audience.memberIds.includes(members.fighter)) {
    const viewers = roles.filter(role => role === 'fighter' || originalShare.audience.memberIds.includes(members[role]));
    await share(fixture, 'MONSTER', mover, viewers);
  }

  await advanceTo(mover);
  const before = (await hostState()).campaign.domain;
  assert.deepEqual([battle(before).round, activeActor(battle(before))], [2, mover]);
  assert.equal(actor(before, fighter).reactionAvailable, true);
  assert.equal(actor(before, mover).movementSpentHalfFeet, 0);
  const path = [{x: 5, y: 6}, {x: 6, y: 7}, {x: 7, y: 7}];
  const waiting = (await combat('MOVE', {actorId: mover, path: path.map(({x, y}) => `${x},${y}`).join('\n')})).campaign.domain;
  const flow = battle(waiting).flows.find(row => row.status === 'ACTIVE');
  assert.ok(flow, 'The goblin must pause before it leaves the fighter’s reach');
  const currentFlow = domain => battle(domain).flows.find(row => row.flowKey === flow.flowKey);
  const [movement] = flow.movements;
  const [window] = flow.windows;
  const [opportunity] = window.opportunities;
  assert.deepEqual(movement.origin, origin);
  assert.deepEqual(movement.path, path);
  assert.deepEqual([movement.actorId, movement.cursor, movement.spentHalfFeet], [mover, 1, 10]);
  assert.deepEqual(position(waiting, mover), path[0]);
  assert.equal(actor(waiting, mover).movementSpentHalfFeet, 10);
  assert.deepEqual(actor(waiting, fighter), actor(before, fighter));
  assert.deepEqual(window.opportunities.map(row => row.actorId), [fighter]);
  assert.deepEqual([window.status, window.boundaryIndex, window.trigger.kind, window.trigger.subjectId],
    ['OPEN', 1, 'MOVEMENT_LEAVE_REACH_BEFORE', mover]);
  assert.deepEqual(window.trigger.position, path[1]);
  assert.deepEqual([opportunity.status, opportunity.selectionFrameKey], ['PENDING', flow.leafFrameKey]);
  assert.equal(waiting.roots.length, before.roots.length + 1);
  assert.deepEqual(event(waiting).resolution.rolls, []);
  assert.deepEqual(resources(waiting), resources(before));
  assert.equal(goblin(waiting).hitPoints, goblin(before).hitPoints);

  await players.fighter.locator('#player-pending').filter({hasText: name + '（5, 6）将离开你的触及范围'}).waitFor();
  async function checkDecisionOwner() {
    for (const role of roles) {
      const {view} = await playerState(role);
      const owns = role === 'fighter';
      assert.equal(view.pending.own, owns, role);
      assert.equal(view.candidates.some(row => row.label.startsWith('借机攻击')), owns, role);
    }
  }
  await checkDecisionOwner();
  const restored = (await reopen(fixture)).campaign.domain;
  assert.deepEqual(currentFlow(restored), flow);
  assert.equal(activeActor(battle(restored)), mover);
  await checkDecisionOwner();

  const receipt = await playerCommand('fighter', /^借机攻击/);
  const decided = (await hostState()).campaign.domain;
  const attackEvent = event(decided);
  const attackRoot = decided.roots.at(-1);
  assert.equal(decided.roots.length, restored.roots.length + 1);
  assert.equal(attackRoot.operationId, receipt.requestId);
  assert.deepEqual(attackRoot.actor, {kind: 'PLAYER', memberId: members.fighter, representedMemberId: null, characterId: fighter});
  assert.equal(attackEvent.command.kind, 'DECLARE_OPPORTUNITY_ATTACK');
  assert.deepEqual(attackRoot.rolls, attackEvent.resolution.rolls.map(({sides, value}) => ({sides, value})));
  assert.equal(actor(decided, fighter).reactionAvailable, false);
  assert.deepEqual(actor(decided, fighter), {...actor(restored, fighter), reactionAvailable: false});

  let resolved = decided;
  let result = receipt.attackResult;
  const lethalChoice = !result;
  if (lethalChoice) {
    assert.equal(receipt.outcome, 'WAITING');
    const choice = await playerCommand('fighter', /^按通常伤害结算/);
    assert.equal(choice.knockoutResult.disposition, 'DECLINED');
    resolved = (await hostState()).campaign.domain;
    assert.equal(resolved.roots.length, decided.roots.length + 1);
    assert.equal(resolved.roots.at(-1).operationId, choice.requestId);
    assert.deepEqual(resolved.roots.at(-1).actor, attackRoot.actor);
    assert.equal(event(resolved).command.kind, 'DECLINE_KNOCKOUT');
    assert.deepEqual(event(resolved).resolution.rolls, []);
    result = {hit: true, damage: choice.knockoutResult.damage, dropped: true};
  }
  const resolvedFlow = currentFlow(resolved);
  assert.equal(resolvedFlow.attacks.length, 1);
  const [attack] = resolvedFlow.attacks;
  assert.deepEqual([attack.actorId, attack.targetId, attack.opportunityAttack, attack.status],
    [fighter, mover, true, 'RESOLVED']);
  assert.deepEqual(attackEvent.resolution.rolls.filter(roll => roll.purpose.startsWith('ATTACK_D20')).map(roll => roll.value),
    [attack.firstD20, attack.secondD20].filter(value => value != null));
  assert.ok(attack.firstD20 >= 1 && attack.firstD20 <= 20);
  assert.deepEqual(attackEvent.resolution.rolls.filter(roll => roll.purpose === 'DAMAGE').map(roll => roll.value), attack.damageDice);
  assert.deepEqual(result, {hit: attack.hit, damage: attack.damageAmount, dropped: goblin(resolved).dead});
  assert.equal(goblin(resolved).hitPoints, Math.max(0, goblin(before).hitPoints - result.damage));
  assert.deepEqual(resources(resolved), resources(before));
  assert.equal(resolvedFlow.movements[0].cursor, 1);
  assert.equal(resolvedFlow.movements[0].spentHalfFeet, 10);

  const afterRoll = (await reopen(fixture)).campaign.domain;
  assert.deepEqual(currentFlow(afterRoll), resolvedFlow);
  assert.deepEqual(afterRoll.roots.find(root => root.operationId === receipt.requestId), attackRoot);
  assert.equal(actor(afterRoll, fighter).reactionAvailable, false);
  assert.deepEqual(position(afterRoll, mover), path[0]);
  await host.locator('[data-pane="combat"]').click();
  const continued = (await hostAction('domain', () => host.getByRole('button', {name: '继续结算行动', exact: true}).click())).campaign.domain;
  const complete = currentFlow(continued);
  const steps = result.dropped ? 1 : path.length;
  assert.equal(continued.roots.length, afterRoll.roots.length + 1);
  assert.equal(continued.roots.at(-1).actor.kind, 'DM');
  assert.equal(event(continued).command.kind, 'CONTINUE_MOVEMENT');
  assert.deepEqual(event(continued).resolution.rolls, []);
  assert.deepEqual(complete.attacks, resolvedFlow.attacks);
  assert.equal(complete.status, 'COMPLETED');
  assert.deepEqual([complete.movements[0].cursor, complete.movements[0].spentHalfFeet], [steps, steps * 10]);
  assert.equal(actor(continued, mover).movementSpentHalfFeet, steps * 10);
  assert.deepEqual(position(continued, mover), path[steps - 1]);
  assert.equal(actor(continued, fighter).reactionAvailable, false);
  assert.deepEqual(resources(continued), resources(before));
  assert.equal(battle(continued).status, 'ACTIVE');

  return {reaction: result, d20: attack.firstD20, lethalChoice, paidStepsAtSave: 1, finalSteps: steps,
    reapprovedPlayers: roles.length};
}

module.exports = {resolveJourneyReaction};
