'use strict';

const assert = require('node:assert/strict');
const {grantExplorationMovement} = require('./browser-four-player-setup.cjs');

const directionSteps = [['向西', -1, 0], ['向北', 0, -1], ['向东', 1, 0], ['向南', 0, 1]];
const equipmentLocations = {CARRIED: '携带', WORN: '穿戴', MAIN_HAND: '主手', OFF_HAND: '副手', BOTH_HANDS: '双手', GROUND: '地面'};
const cell = grid => `(${grid.x}, ${grid.y})`;
const positions = (domain, scene) => domain.positions.filter(row => row.space.kind === 'SCENE' && row.space.id === scene);
const sceneSecond = (domain, scene) => Number(domain.space.clocks.find(row => row.space.kind === 'SCENE' && row.space.id === scene).second);
const routeButton = page => page.getByRole('button', {name: /^规划探索(?:移动|匍匐)路线/});

function handoffRow(domain, encounter, id) {
  const character = domain.characters.find(row => row.id === id);
  const monster = domain.space.monsters.find(row => row.id === id);
  const placement = domain.positions.find(row => row.characterId === id);
  const withdrawal = encounter.handoff.withdrawals.findLast(row => row.actorId === id);
  const equipment = (character?.state.equipment || []).map(item => {
    const rule = domain.rules.catalog.find(row => row.moduleKey === item.item.moduleKey
      && (row.type || row.ruleType) === item.item.ruleType && (row.key || row.ruleKey) === item.item.ruleKey);
    const ground = item.location === 'GROUND' ? ' ' + cell({x: item.groundX, y: item.groundY}) : '';
    return `${rule?.name || item.item.ruleKey} · ${equipmentLocations[item.location]}${ground}`;
  });
  const hp = character?.hitPoints ?? monster.hitPoints;
  const health = character?.state.health || {dead: monster.dead, stable: !monster.dead};
  const condition = health.dead ? '已死亡' : hp > 0 ? '存活' : health.stable ? '昏迷且稳定' : '昏迷 · 未稳定';
  const maximum = character ? ` / ${character.maximumHitPoints}` : '';
  const temporary = health.temporaryHitPoints ? ` · 临时生命值 ${health.temporaryHitPoints}` : '';
  const location = placement.grid ? cell(placement.grid) : domain.nodes.find(row => row.id === placement.space.id).name;
  return [character?.name ?? monster.name, withdrawal ? `已撤出 · 最后场景格 ${cell(withdrawal.position)}` : '留在场景',
    location, `${hp}${maximum} · ${condition}${temporary}`, equipment.join('、') || '—'];
}

async function finishBattle(table, fixture) {
  const {host, players, hostState, playerState, combat, playerCommand} = table;
  const {characters, members, scene, wolf, skeleton, coneWolf, names} = fixture;
  const roles = Object.keys(characters);
  const getHistory = domain => domain.combats.find(row => row.current.combatId === scene);
  const before = (await hostState()).campaign;
  assert.equal(getHistory(before.domain).current.status, 'ACTIVE');
  await combat('CONFIRM_CEASEFIRE');
  const stopped = (await hostState()).campaign;
  const domain = stopped.domain, history = getHistory(domain), encounter = history.current;
  const grid = domain.space.scenes.find(row => row.id === scene);
  assert.equal(encounter.status, 'EXPLORATION');
  assert.equal(grid.mode, 'EXPLORATION');
  assert.equal(domain.roots.length, before.domain.roots.length + 1);
  assert.equal(history.events.at(-1).command.kind, 'CONFIRM_CEASEFIRE');
  assert.equal(domain.roots.at(-1).operationId, history.events.at(-1).operationId);
  assert.equal(domain.roots.at(-1).actor.kind, 'DM');

  const summary = host.locator('#domain-combat-summary .combat-handoff');
  await summary.getByRole('heading', {name: '停战记录 · 恢复探索', exact: true}).waitFor();
  const shown = await summary.locator('tbody tr').evaluateAll(rows => rows.map(row => Array.from(row.cells, cell => cell.textContent)));
  const expected = [...Object.values(characters), wolf, skeleton, coneWolf].map(id => handoffRow(domain, encounter, id));
  assert.deepEqual(Object.fromEntries(shown.map(row => [row[0], row])), Object.fromEntries(expected.map(row => [row[0], row])));
  assert.equal(shown.length, expected.length);

  const opportunity = encounter.flows.flatMap(flow => flow.attacks).findLast(attack => attack.opportunityAttack
    && attack.actorId === characters.fighter && attack.targetId === wolf);
  assert.ok(opportunity, 'Fighter opportunity attack must appear in the finished battle');
  const shot = encounter.flows.flatMap(flow => flow.attacks).findLast(attack => attack.actorId === characters.rogue && attack.targetId === skeleton);
  assert.ok(shot?.rangedAttack, 'Rogue shortbow attack must appear in the finished battle');
  const turn = history.events.findLast(row => row.command.kind === 'TURN_UNDEAD' && row.command.actorId === characters.cleric);
  const save = turn?.resolution.turnUndeadSaves.find(row => row.targetId === skeleton)?.check;
  assert.ok(save, 'Skeleton must attempt a real Turn Undead save');
  const turnOutcome = save.success ? 'SAVED' : 'TURNED';
  const turnText = save.success ? '上次驱散豁免成功' : '上次驱散豁免失败';
  const burningHands = encounter.saveDamageBatches.findLast(batch => batch.sourceId === characters.wizard && batch.status === 'COMPLETED');
  assert.ok(burningHands?.spellSource.sculptedTargets.includes(characters.cleric), 'Sculpt Spells must protect the cleric');
  const conePacket = burningHands.packets.find(packet => burningHands.targetProof.targets[packet.targetOrdinal].creatureId === coneWolf);
  assert.ok(conePacket, 'Burning Hands must resolve against the cone wolf');
  const clericResult = {name: names.cleric, outcome: 'PROTECTED', damage: 0};

  for (const role of roles) {
    const page = players[role];
    const shared = page.locator('#player-shared .shared-item').filter({has: page.getByRole('heading', {name: grid.name, exact: true})});
    await shared.getByText('探索 · 当前执行空间', {exact: true}).waitFor();
    if (role === 'cleric' || role === 'rogue') {
      await shared.getByRole('listitem').filter({hasText: names.skeleton}).filter({hasText: turnText}).waitFor();
    }
    if (role === 'wizard') await page.locator('#player-cards .burning-hands-result')
      .filter({hasText: `${names.cleric} · 法术塑形 · 自动豁免成功 · 0 点伤害`}).waitFor();

    const {view} = await playerState(role);
    assert.deepEqual(view.cards.map(card => card.id), [characters[role]]);
    const participants = view.shared.scenes.find(row => row.name === grid.name).participants;
    const visible = name => participants.find(row => row.name === name);
    for (const [subject, audience] of [['wolf', ['fighter']], ['skeleton', ['cleric', 'rogue']], ['coneWolf', ['wizard']]]) {
      assert.equal(Boolean(visible(names[subject])), audience.includes(role), `${role} may view ${subject} only when authorized`);
    }
    if (role === 'fighter') {
      const wolfPosition = positions(domain, scene).find(row => row.characterId === wolf).grid;
      const wolfState = domain.space.monsters.find(row => row.id === wolf);
      assert.equal(visible(names.wolf).position, `${wolfPosition.x}, ${wolfPosition.y}`);
      assert.equal(visible(names.wolf).condition, wolfState.hitPoints ? undefined : wolfState.dead ? 'DEAD' : 'STABLE');
    } else {
      assert.ok(!JSON.stringify(view).includes(names.wolf));
    }
    if (role === 'cleric' || role === 'rogue') assert.equal(visible(names.skeleton).turnUndeadOutcome, turnOutcome);
    if (role === 'wizard') {
      const result = view.cards[0].lastBurningHands;
      const coneOutcome = burningHands.spellSource.sculptedTargets.includes(coneWolf) ? 'PROTECTED'
        : burningHands.checks[conePacket.saveCheckIndex].success ? 'SAVED' : 'FAILED_SAVE';
      assert.deepEqual(result.targets.sort((left, right) => left.name.localeCompare(right.name)),
        [clericResult, {name: names.coneWolf, outcome: coneOutcome, damage: conePacket.damageAmount}]
          .sort((left, right) => left.name.localeCompare(right.name)));
    }
    const permission = domain.participation.exploration.find(row => row.characterId === characters[role]);
    assert.equal(permission.active, false, `${role} exploration permission must be inactive after battle`);
    assert.ok(!view.candidates.some(candidate => candidate.route), `${role} needs a new exploration permission`);
  }

  for (const role of roles) await grantExplorationMovement(table, characters[role]);
  const authorized = (await hostState()).campaign;
  const grants = authorized.domain.roots.slice(domain.roots.length);
  assert.deepEqual(grants.map(root => [root.kind, root.actor.kind, root.subjectId]),
    roles.map(role => ['exploration-set', 'DM', characters[role]]));
  assert.equal(sceneSecond(authorized.domain, scene), sceneSecond(domain, scene));
  for (const role of roles) {
    const old = domain.participation.exploration.find(row => row.characterId === characters[role]);
    const permission = authorized.domain.participation.exploration.find(row => row.characterId === characters[role]);
    assert.deepEqual(permission, {...old, active: true, version: old.version + 1});
    await routeButton(players[role]).waitFor();
  }

  const exploration = {};
  let campaign = authorized;
  for (const [index, role] of roles.entries()) {
    const page = players[role];
    const nextPage = players[roles[index + 1]];
    const nextOldButton = nextPage ? await routeButton(nextPage).elementHandle() : null;
    const beforePositions = positions(campaign.domain, scene);
    const from = beforePositions.find(row => row.characterId === characters[role]).grid;
    const choices = directionSteps.map(([name, dx, dy]) => ({name, grid: {x: from.x + dx, y: from.y + dy}}));
    const planned = choices.find(({grid: to}) => to.x >= 0 && to.x < grid.width && to.y >= 0 && to.y < grid.height
      && !beforePositions.some(row => row.grid.x === to.x && row.grid.y === to.y));
    assert.ok(planned, `No vacant neighboring grid cell for ${role}`);
    const route = page.getByRole('region', {name: '探索路线'});
    await routeButton(page).click();
    await route.getByRole('button', {name: planned.name, exact: true}).click();
    assert.ok((await route.getByRole('status').innerText()).includes(`终点（${planned.grid.x}, ${planned.grid.y}）`));
    const receipt = await playerCommand(role, route.getByRole('button', {name: '提交整段路线', exact: true}));
    assert.equal(receipt.outcome, 'COMPLETED');
    const after = (await hostState()).campaign;
    const root = after.domain.roots.at(-1), move = getHistory(after.domain).events.at(-1);
    assert.equal(after.domain.roots.length, campaign.domain.roots.length + 1);
    assert.equal(after.revision, campaign.revision + 1);
    assert.deepEqual(root.actor, {kind: 'PLAYER', memberId: members[role], representedMemberId: null, characterId: characters[role]});
    assert.equal(move.operationId, root.operationId);
    assert.equal(move.command.kind, 'EXPLORATION_MOVE');
    assert.deepEqual(move.command.path, [planned.grid]);
    assert.deepEqual(move.resolution.rolls, []);
    for (const position of positions(after.domain, scene)) {
      const expected = position.characterId === characters[role] ? planned.grid : beforePositions.find(row => row.characterId === position.characterId).grid;
      assert.deepEqual(position.grid, expected);
    }
    const second = sceneSecond(after.domain, scene);
    assert.equal(second, sceneSecond(campaign.domain, scene) + 6);
    const ownPlacement = page.locator('#player-shared li').filter({hasText: names[role]});
    await ownPlacement.filter({hasText: `${planned.grid.x}, ${planned.grid.y}`}).waitFor();
    exploration[role] = {from, to: planned.grid, sceneSecond: second};
    campaign = after;
    if (nextOldButton) await nextPage.waitForFunction(button => !button.isConnected, nextOldButton);
  }
  assert.deepEqual(await summary.locator('tbody tr').evaluateAll(rows => rows.map(row => Array.from(row.cells, cell => cell.textContent))), shown);
  assert.equal(sceneSecond(campaign.domain, scene) - sceneSecond(domain, scene), roles.length * 6);
  return {
    results: {
      fighter: {opportunityD20: opportunity.firstD20, hit: opportunity.hit, damage: opportunity.damageAmount},
      rogue: {attackD20: shot.firstD20, hit: shot.hit, damage: shot.damageAmount},
      cleric: {skeletonSaveD20: save.firstD20, outcome: turnOutcome},
      wizard: {sharedDice: burningHands.sharedRoll.dice, protectedClericDamage: 0, coneWolfDamage: conePacket.damageAmount}
    },
    handoff: shown,
    exploration,
    explorationGrants: grants.length,
    explorationMovementRoots: campaign.domain.roots.length - authorized.domain.roots.length,
    sceneSecondsAdded: roles.length * 6,
    rootsAdded: campaign.domain.roots.length - before.domain.roots.length
  };
}

module.exports = {finishBattle};
