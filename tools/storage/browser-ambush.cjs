'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {isDeepStrictEqual, parseArgs} = require('node:util');
const {readHistory} = require('./browser-action.cjs');
const {withTable} = require('./browser-four-player.cjs');
const {approveSeats} = require('./browser-four-player-setup.cjs');

const roles = ['rogue', 'cleric', 'wizard', 'fighter'];
const historyFor = (domain, scene) => domain.combats.find(row => row.current.combatId === scene);
const battleFor = (domain, scene) => historyFor(domain, scene).current;
const activeActor = battle => battle.initiative[battle.activeOrdinal].characterId;
const combatant = (battle, id) => battle.combatants.find(row => row.characterId === id);
const field = (page, form, name) => page.locator(`#${form} [name="${name}"]`);
const d20 = value => assert.ok(Number.isInteger(value) && value >= 1 && value <= 20, 'Expected a server d20');

function identifyOpening(domain, pack) {
  const opening = pack.scenes.find(scene => scene.key === pack.openingScene);
  assert.ok(opening, 'The pack must declare an opening scene');
  const actual = domain.space.scenes.find(scene => scene.id === domain.space.focus.space.id);
  assert.ok(actual, 'The pack must place the opening scene');
  const scene = actual.id;
  assert.equal(actual.name, opening.name);
  const openingMonsters = pack.monsters.filter(monster => monster.scene === opening.key);
  const names = Object.fromEntries(pack.characters.map(character =>
    [character.classKey.replace(/^class\./, ''), character.name]));
  const characters = Object.fromEntries(roles.map(role => {
    const card = domain.characters.find(card => card.name === names[role]);
    assert.ok(card, `The pack must contain the ${role} card`);
    assert.deepEqual([card.kind, card.level, card.state.characterClass.ruleKey], ['PC', 1, 'class.' + role]);
    return [role, card.id];
  }));
  const monsters = openingMonsters.map(spec => {
    const monster = domain.space.monsters.find(monster => monster.name === spec.name
      && domain.positions.some(row => row.characterId === monster.id && row.space.id === scene
        && row.grid.x === spec.x && row.grid.y === spec.y));
    assert.ok(monster, `Missing monster ${spec.name} at (${spec.x}, ${spec.y})`);
    assert.equal(monster.rule.ruleKey, 'monster.goblin');
    assert.equal(monster.hitPoints, 7);
    return monster.id;
  });
  const positions = domain.positions.filter(row => row.space.kind === 'SCENE' && row.space.id === scene);
  assert.equal(domain.characters.length, roles.length);
  assert.equal(monsters.length, 4);
  assert.equal(new Set(positions.map(row => row.characterId)).size, 8);
  assert.equal(new Set(positions.map(row => JSON.stringify(row.grid))).size, 8);
  assert.deepEqual(domain.space.focus.space, {kind: 'SCENE', id: scene});
  assert.deepEqual([actual.width, actual.height, actual.resolution, actual.mode],
    [opening.width, opening.height, 'RULES', 'EXPLORATION']);
  for (const character of pack.characters) {
    const id = characters[character.classKey.replace(/^class\./, '')];
    assert.deepEqual(positions.find(row => row.characterId === id).grid, {x: character.x, y: character.y});
  }
  return {roles, characters, monsters, names, scene, sceneName: actual.name,
    monsterNames: openingMonsters.map(monster => monster.name),
    exit: opening.withdrawalCell ?? {x: 11, y: 1}, positions};
}

function reuseTable(table) {
  const {host, hostAction, hostState, governance, playerState} = table;
  const submit = id => host.locator('#' + id).locator('button:not([type]), button[type="submit"]').click();

  async function share(fixture, kind, subject, recipientRoles) {
    const form = 'host-player-share-form';
    if (!(await field(host, form, 'kind').isVisible())) await host.getByText('共享给谁看', {exact: true}).click();
    await field(host, form, 'kind').selectOption(kind);
    await field(host, form, 'subjectId').selectOption(subject);
    await field(host, form, 'audience').selectOption(recipientRoles.length ? 'SELECTED' : 'NONE');
    if (recipientRoles.length) {
      for (const role of roles) {
        await host.locator(`#host-player-share-members input[value="${fixture.members[role]}"]`)
          .setChecked(recipientRoles.includes(role));
      }
    }
    return governance('share', () => submit(form));
  }

  async function seatViews(fixture) {
    return Object.fromEntries(await Promise.all(roles.map(async role => {
      const {session, view} = await playerState(role);
      assert.equal(session.playerKey, fixture.members[role]);
      assert.deepEqual(view.cards.map(card => card.id), [fixture.characters[role]]);
      assert.doesNotMatch(JSON.stringify(view), /openingOperationId|initiativeGroups|stealthGroups|rollSource|OPENING_STEALTH|opposingScore/);
      return [role, {cards: view.cards, shared: view.shared, pending: view.pending,
        proposals: view.proposals.filter(row => row.adjudication)}];
    })));
  }

  async function reopen(fixture) {
    const before = await hostState();
    const views = await seatViews(fixture);
    await hostAction('save', () => host.locator('#storage-save').click());
    const ended = await hostAction('end', () => host.locator('#storage-end').click());
    assert.equal(ended.storage.state, 'IDLE');
    assert.ok(ended.savedFile);
    await host.locator('#storage-files').selectOption(ended.savedFile);
    const reopened = await hostAction('open', () => submit('storage-open'));
    assert.notEqual(reopened.storage.runId, before.storage.runId);
    assert.equal(reopened.campaign.campaignId, before.campaign.campaignId);
    assert.equal(reopened.campaign.revision, 0);
    assert.ok(isDeepStrictEqual(reopened.campaign.domain, before.campaign.domain),
      'The full campaign state must survive the reopen');
    for (const role of roles) {
      const old = await playerState(role);
      assert.ok(['PLAYER_SESSION_REQUIRED', 'PLAYER_SESSION_EXPIRED'].includes(old.code)
        || old.session?.status === 'ANONYMOUS', role + ' must be approved for the new run');
      assert.equal(old.view, undefined, role + ' cannot read the campaign before approval');
    }
    await approveSeats(table, fixture.members, fixture.names);
    assert.deepEqual(await seatViews(fixture), views);
    return reopened;
  }

  return Object.assign(table, {share, submit, seatViews, reopen,
    approveSeats: (fixture, existingMembers) => approveSeats(table, existingMembers, fixture.names)});
}

async function prepareExploration(table, fixture, domain) {
  const {host, hostAction, submit, combat} = table;
  const {scene, positions, monsters, exit} = fixture;
  const battle = battleFor(domain, scene);
  assert.equal(battle.status, 'EXPLORATION');
  assert.deepEqual(battle.initiative, []);
  assert.ok(historyFor(domain, scene).events.every(event => event.resolution.rolls.length === 0));
  await host.locator('[data-pane="actions"]').click();
  const form = 'domain-check';
  await field(host, form, 'characterId').selectOption(fixture.characters.wizard);
  await field(host, form, 'kind').selectOption('SKILL');
  const skill = field(host, form, 'proficiency');
  const value = await skill.locator('option[value$="/proficiency.skill.investigation"]').getAttribute('value');
  await skill.selectOption(value);
  assert.equal(await field(host, form, 'ability').inputValue(), 'ability.intelligence');
  await field(host, form, 'difficultyClass').fill('12');
  await field(host, form, 'adjudication').fill('调查伏击现场');
  const investigated = (await hostAction('domain', () => submit(form))).campaign.domain;
  const row = investigated.characters.find(card => card.id === fixture.characters.wizard);
  const check = row.history.events.at(-1).checkResult;
  d20(check.firstD20);
  assert.equal(check.total, check.selectedD20 + check.abilityModifier + check.proficiencyBonus);
  assert.equal(check.success, check.total >= 12);
  assert.equal(investigated.roots.at(-1).kind, 'character-command');
  assert.deepEqual(investigated.roots.at(-1).rolls, [{sides: 20, value: check.firstD20}]);
  assert.equal(battleFor(investigated, scene).status, 'EXPLORATION');
  assert.deepEqual(battleFor(investigated, scene).initiative, []);
  assert.ok(historyFor(investigated, scene).events.every(event => event.resolution.rolls.length === 0));

  await host.locator('[data-pane="combat"]').click();
  for (const id of monsters) {
    const grid = positions.find(row => row.characterId === id).grid;
    if (battle.observation.cells.some(cell => cell.position.x === grid.x && cell.position.y === grid.y && cell.hideAllowed)) continue;
    const observationForm = 'domain-observation-cell';
    await field(host, observationForm, 'combatId').selectOption(scene);
    await field(host, observationForm, 'x').fill(String(grid.x));
    await field(host, observationForm, 'y').fill(String(grid.y));
    await field(host, observationForm, 'hideAllowed').check();
    const set = (await hostAction('domain', () => submit(observationForm))).campaign.domain;
    assert.ok(battleFor(set, scene).observation.cells.some(cell => cell.hideAllowed
      && cell.position.x === grid.x && cell.position.y === grid.y));
  }
  if (battle.handoff.exit === null) {
    const set = (await combat('SET_SCENE_EXIT', exit)).campaign.domain;
    assert.deepEqual(battleFor(set, scene).handoff.exit, exit);
  } else assert.deepEqual(battle.handoff.exit, exit);
  return {d20: check.firstD20, total: check.total, success: check.success};
}

async function setSeatAccess(table, fixture) {
  const {host, governance, submit, players} = table;
  fixture.members = await table.approveSeats(fixture);
  await host.getByText('角色控制与探索许可', {exact: true}).click();
  for (const role of roles) {
    const form = 'host-player-control-form';
    await field(host, form, 'memberId').selectOption(fixture.members[role]);
    await field(host, form, 'characterId').selectOption(fixture.characters[role]);
    await governance('control', () => submit(form));
  }
  await table.share(fixture, 'SCENE', fixture.scene, roles);
  for (const [index, role] of roles.entries()) {
    await table.share(fixture, 'MONSTER', fixture.monsters[index], [role]);
    // Show one other party member in each view, even if every monster remains hidden.
    await table.share(fixture, 'CHARACTER', fixture.characters[roles[(index + 1) % roles.length]], [role]);
    await players[role].locator('#player-cards').getByRole('heading', {name: fixture.names[role], exact: true}).waitFor();
    await players[role].locator('#player-shared').getByRole('heading', {name: fixture.sceneName, exact: true}).waitFor();
  }
  const views = await table.seatViews(fixture);
  for (const [index, role] of roles.entries()) {
    const shared = views[role].shared.scenes.find(row => row.name === fixture.sceneName);
    assert.deepEqual(shared.participants.map(row => row.name).filter(name => fixture.monsterNames.includes(name)),
      [fixture.monsterNames[index]]);
  }
}

async function startAmbush(table, fixture) {
  const {host, hostAction, submit} = table;
  const {scene, monsters, monsterNames, characters} = fixture;
  await host.locator('#domain-combat-opening-settings').click();
  const opening = host.locator('#domain-opening');
  const row = name => opening.locator('.opening-participant').filter({has: host.getByText(name, {exact: true})});
  for (const name of monsterNames) {
    await row(name).getByLabel('开场隐匿', {exact: true}).selectOption({label: '共同隐匿 · 组 1'});
    await row(name).getByLabel('先攻掷骰', {exact: true}).selectOption({label: '共同先攻 · 组 1'});
  }
  await host.locator('#domain-opening-done').click();
  const domain = (await hostAction('domain', () => submit('domain-combat'))).campaign.domain;
  const history = historyFor(domain, scene);
  const event = history.events.at(-1);
  const battle = history.current;
  assert.equal(event.command.kind, 'REENTER_COMBAT');
  assert.deepEqual([battle.status, battle.round, battle.activeOrdinal], ['ACTIVE', 1, 0]);
  for (const groups of [event.command.opening.stealthGroups, event.command.opening.initiativeGroups]) {
    assert.equal(groups.length, 1);
    assert.deepEqual([...groups[0].members].sort(), [...monsters].sort());
  }
  const rolls = event.resolution.rolls;
  assert.deepEqual(rolls.map(roll => roll.purpose), ['OPENING_STEALTH', ...Array(5).fill('INITIATIVE')]);
  const sharedInitiative = rolls.filter(roll => roll.purpose === 'INITIATIVE' && monsters.includes(roll.subjectId));
  assert.equal(sharedInitiative.length, 1);
  for (const roll of rolls) {
    assert.equal(roll.sides, 20);
    d20(roll.value);
  }
  assert.deepEqual(domain.roots.at(-1).rolls, rolls.map(({sides, value}) => ({sides, value})));
  assert.equal(domain.roots.at(-1).operationId, event.operationId);

  const initiative = id => battle.initiative.find(entry => entry.characterId === id);
  const checks = battle.observation.checks.filter(check => check.openingOperationId === event.operationId);
  assert.deepEqual(checks.map(check => check.actorId).sort(), [...monsters].sort());
  for (const [index, id] of monsters.entries()) {
    const check = checks.find(check => check.actorId === id);
    assert.equal(check.rollSource, rolls[0].subjectId);
    assert.equal(check.roll.firstD20, rolls[0].value);
    assert.equal(check.roll.secondD20, null);
    assert.deepEqual(check.contests.map(contest => contest.counterpartId).sort(), Object.values(characters).sort());
    for (const contest of check.contests) assert.equal(contest.hiddenAfter, check.roll.total > contest.opposingScore);
    assert.equal(initiative(id).rollSource, sharedInitiative[0].subjectId);
    assert.equal(initiative(id).d20, sharedInitiative[0].value);
    assert.equal(initiative(id).surprised, false);
    assert.deepEqual(combatant(battle, id).position, fixture.positions.find(row => row.characterId === id).grid);
    assert.equal(battle.monsters.find(monster => monster.monsterId === id).hitPoints, 7, monsterNames[index]);
  }
  const tieOrder = event.command.tieBreakOrder;
  const ordered = battle.initiative.slice().sort((a, b) => b.total - a.total
    || tieOrder.indexOf(a.characterId) - tieOrder.indexOf(b.characterId));
  assert.deepEqual(battle.initiative, ordered);
  assert.equal(battle.initiative.length, 8);
  const views = await table.seatViews(fixture);
  for (const [index, role] of roles.entries()) {
    const id = characters[role];
    assert.equal(initiative(id).rollSource, id);
    assert.equal(initiative(id).d20, rolls.find(roll => roll.purpose === 'INITIATIVE' && roll.subjectId === id).value);
    assert.equal(initiative(id).surprised, checks.every(check =>
      check.contests.find(contest => contest.counterpartId === id).hiddenAfter));
    assert.equal(views[role].cards[0].turnBudget.surprised, initiative(id).surprised);
    const sceneView = views[role].shared.scenes.find(row => row.name === fixture.sceneName);
    const visible = sceneView.participants.filter(row => monsterNames.includes(row.name));
    const goblin = monsters[index];
    const pair = battle.observation.pairs.find(row => row.observerId === id && row.subjectId === goblin);
    const known = pair?.hideOperationId ? pair.lastKnownPosition : combatant(battle, goblin).position;
    assert.deepEqual(visible.map(row => [row.name, row.position, Boolean(row.lastKnown)]),
      known ? [[monsterNames[index], `${known.x}, ${known.y}`, Boolean(pair?.hideOperationId)]] : []);
  }
  const summary = host.locator('#domain-combat-summary');
  await summary.getByText('先攻顺序与开场状态', {exact: true}).click();
  assert.equal(await summary.locator('.opening-initiative tbody tr').filter({hasText: '共用'}).count(), 4);
  assert.match(await readHistory(host), /开场隐匿/);
  return {domain, stealth: rolls[0].value, initiative: sharedInitiative[0].value,
    surprised: roles.filter(role => initiative(characters[role]).surprised)};
}

async function finishFirstRound(table, fixture, started) {
  const {hostState, playerCommand, playerState, combat} = table;
  const {scene, characters, monsters, names, monsterNames} = fixture;
  const nameById = Object.fromEntries([...roles.map(role => [characters[role], names[role]]),
    ...monsters.map((id, index) => [id, monsterNames[index]])]);
  const initial = battleFor(started, scene);
  let domain = started;
  const turnOrder = [];
  for (const entry of initial.initiative) {
    const id = entry.characterId;
    const before = battleFor(domain, scene);
    const role = roles.find(role => characters[role] === id);
    assert.equal(before.round, 1);
    assert.equal(activeActor(before), id);
    turnOrder.push(nameById[id]);
    if (entry.surprised) {
      assert.ok(role, 'Each goblin noticed an unhidden party member');
      assert.deepEqual(historyFor(domain, scene).turnBudgets[id], {actionsRemaining: 0, bonusActionsRemaining: 0,
        reactionAvailable: false, movementRemainingHalfFeet: 0, surprised: true});
      const {view} = await playerState(role);
      assert.deepEqual(view.candidates.map(row => row.label), ['结束我的回合']);
    } else {
      assert.equal(combatant(before, id).actionsRemaining, 1);
      if (role) {
        await playerCommand(role, /^闪避/);
        domain = (await hostState()).campaign.domain;
      } else domain = (await combat('DODGE', {actorId: id})).campaign.domain;
      const spent = battleFor(domain, scene);
      assert.deepEqual(combatant(spent, id), {...combatant(before, id), actionsRemaining: 0, dodging: true});
      for (const other of monsters.filter(monster => monster !== id))
        assert.deepEqual(combatant(spent, other), combatant(before, other), 'A group never spends another monster’s budget');
    }
    if (role) {
      const receipt = await playerCommand(role, /^结束我的回合/);
      domain = (await hostState()).campaign.domain;
      assert.equal(domain.roots.at(-1).operationId, receipt.requestId);
      assert.deepEqual(domain.roots.at(-1).actor,
        {kind: 'PLAYER', memberId: fixture.members[role], representedMemberId: null, characterId: id});
    } else domain = (await combat('END_TURN', {actorId: id})).campaign.domain;
    const budget = historyFor(domain, scene).turnBudgets[id];
    assert.equal(budget.surprised, false);
    if (entry.surprised) assert.equal(budget.reactionAvailable, true);
  }
  const next = battleFor(domain, scene);
  assert.equal(next.round, 2);
  assert.equal(next.activeOrdinal, 0);
  assert.deepEqual(next.initiative, initial.initiative);
  assert.deepEqual(next.monsters, initial.monsters);
  return {round: next.round, currentActor: nameById[activeActor(next)], turnOrder};
}

async function runAmbush({store, pack, continueCampaign, onExploration}) {
  const packBytes = await fs.readFile(pack);
  const definition = JSON.parse(packBytes.toString('utf8'));
  return withTable(store, roles, async rawTable => {
    const table = reuseTable(rawTable);
    const {host, hostState, hostAction, submit} = table;
    assert.equal((await hostState()).storage.state, 'IDLE');
    const form = 'campaign-pack-file';
    await host.locator('#' + form + ' input[type="file"]').setInputFiles({
      name: path.basename(pack), mimeType: 'application/json', buffer: packBytes
    });
    console.error('载入、探索与调查');
    const loaded = await hostAction('pack-upload', () => submit(form));
    assert.equal(loaded.campaign.name, definition.name);
    const fixture = identifyOpening(loaded.campaign.domain, definition);
    if (onExploration) await onExploration({table, fixture});
    const check = await prepareExploration(table, fixture, loaded.campaign.domain);
    console.error('审批四席并逐人揭示');
    await setSeatAccess(table, fixture);
    console.error('共同隐匿、分组先攻与首轮行动');
    const {domain, stealth, initiative, surprised} = await startAmbush(table, fixture);
    const turns = await finishFirstRound(table, fixture, domain);
    console.error('保存、结束、重开与重新审批');
    await table.reopen(fixture);
    const continuation = continueCampaign ? await continueCampaign({table, fixture}) : undefined;
    const ended = await hostAction('end', () => host.locator('#storage-end').click());
    assert.equal(ended.storage.state, 'IDLE');
    assert.deepEqual(await fs.readdir(path.join(store, 'runs')), []);
    return {result: 'PASSED', playerSessions: roles.length, reapproved: roles.length,
      check, stealth, initiative, surprised, ...turns, continuation};
  });
}

async function main() {
  const {values} = parseArgs({options: {'fresh-root': {type: 'string'}, pack: {type: 'string'}}});
  assert.ok(values['fresh-root'] && values.pack,
    'Usage: node tools/storage/browser-ambush.cjs --fresh-root /absolute/disposable/store --pack path/to/ambush.json');
  console.log(JSON.stringify(await runAmbush({store: values['fresh-root'], pack: values.pack})));
}

if (require.main === module) main().catch(error => { console.error(error); process.exitCode = 1; });

module.exports = {runAmbush, battleFor, activeActor};
