'use strict';

const assert = require('node:assert/strict');
const {waitForStorageReady} = require('./browser-action.cjs');
const {createNode, focusSpace, placeAtFocus, createScene, enterScene} = require('./browser-spaces.cjs');

const roles = ['fighter', 'rogue', 'cleric', 'wizard'];
const names = {
  fighter: '守门战士', rogue: '巡路游荡者', cleric: '生命牧师', wizard: '塑能法师',
  wolf: '门前灰狼', skeleton: '荒路骷髅', coneWolf: '林间灰狼'
};
const sceneName = '林地路口';
const field = (page, form, name) => page.locator(`#${form} [name="${name}"]`);
const submit = (page, form) => page.locator(`#${form} button`).click();
const cardFor = (domain, id) => domain.characters.find(card => card.id === id);

async function selectRules(page, form, name, ...keys) {
  const select = field(page, form, name);
  const options = await select.locator('option').evaluateAll(rows => rows.map(row => row.value));
  const selected = keys.map(key => {
    const value = options.find(option => option.endsWith('/' + key));
    assert.ok(value, `${form}.${name} must offer ${key}`);
    return value;
  });
  await select.selectOption(selected);
}

function assertResource(card, key, expected) {
  const resource = card.state.resources.find(row => row.identity.ruleKey === key);
  assert.ok(resource, `${card.name} must have ${key}`);
  assert.deepEqual([resource.current, resource.maximum], [expected, expected], key);
}

async function grantExplorationMovement(table, characterId) {
  const {host, governance} = table;
  const form = 'host-player-exploration-form';
  const character = field(host, form, 'characterId');
  if (!(await character.isVisible())) await host.getByText('角色控制与探索许可', {exact: true}).click();
  await character.selectOption(characterId);
  await field(host, form, 'enabled').selectOption('true');
  for (const action of ['CHARACTER_COMMAND', 'EXPLORATION_MOVE', 'END_CONCENTRATION']) {
    await host.locator(`#${form} [value="${action}"]`).setChecked(action === 'EXPLORATION_MOVE');
  }
  await governance('exploration', () => submit(host, form));
}

async function approveSeats(table, existingMembers, seatNames = Object.fromEntries(roles.map(role => [role, names[role]]))) {
  const {host, players, governance, playerState} = table;
  const seats = Object.keys(seatNames);
  await governance('invite', () => host.locator('#host-players-invite').click());
  const invitation = await host.locator('#host-player-link').getAttribute('href');
  assert.ok(invitation);
  for (const role of seats) {
    const page = players[role];
    if (existingMembers) await page.goto('about:blank');
    await page.goto(invitation);
    await page.getByText('加入一场新的冒险', {exact: true}).waitFor();
    await page.locator('#player-nickname').fill(seatNames[role]);
    await submit(page, 'player-join-form');
    await page.locator('#player-waiting').waitFor();
    assert.equal(await page.locator('#player-cards').innerText(), '');
  }
  await host.locator('#host-players-refresh').click();
  await host.locator('#host-player-applications .player-application').nth(seats.length - 1).waitFor();

  const members = {};
  for (const role of seats) {
    const application = host.locator('#host-player-applications .player-application')
      .filter({has: host.getByRole('heading', {name: seatNames[role], exact: true})});
    if (existingMembers) await application.getByRole('combobox').selectOption(existingMembers[role]);
    await governance('approve', () => application.getByRole('button', {name: '核对并批准', exact: true}).click());
    const page = players[role];
    await page.locator('#player-table').waitFor();
    const {session} = await playerState(role);
    assert.equal(session.status, 'APPROVED');
    assert.ok(session.playerKey);
    members[role] = session.playerKey;
    await page.getByText('此设备当前只读', {exact: true}).waitFor();
    await page.locator('#player-takeover').click();
    await page.locator('#player-status-title').filter({hasText: /^(你的席位已就绪|等待可用行动)$/}).waitFor();
    await page.locator('#player-takeover').waitFor({state: 'hidden'});
  }
  assert.equal(new Set(Object.values(members)).size, seats.length);
  if (existingMembers) assert.deepEqual(members, existingMembers);
  return members;
}

async function setupCampaign(table) {
  const {host, players, hostAction, domainForm, governance, hostState, playerState} = table;
  await waitForStorageReady(host);
  assert.equal((await hostState()).storage.state, 'IDLE');
  await field(host, 'storage-create', 'name').fill('四人战斗端到端验收');
  await hostAction('create', () => host.locator('#storage-create button[type="submit"]').click());

  const characters = {};
  const create = 'domain-create';
  await host.locator('[data-pane="people"]').click();
  for (const role of roles) {
    await field(host, create, 'name').fill(names[role]);
    await selectRules(host, create, 'classKey', 'class.' + role);
    if (role === 'fighter') await selectRules(host, create, 'fightingStyleKey', 'feature.fighter_defense');
    if (role === 'rogue') {
      await selectRules(host, create, 'backgroundKey', 'background.acolyte');
      await selectRules(host, create, 'skillKeys', ...['acrobatics', 'athletics', 'perception', 'stealth']
        .map(skill => 'proficiency.skill.' + skill));
      await selectRules(host, create, 'expertiseKeys', 'proficiency.skill.stealth', 'tool.thieves_tools');
    }
    if (role === 'cleric') await selectRules(host, create, 'cantripKeys', 'spell.sacred_flame', 'spell.guidance', 'spell.light');
    if (role === 'wizard') await selectRules(host, create, 'cantripKeys', 'spell.fire_bolt', 'spell.mage_hand', 'spell.prestidigitation');
    const created = (await domainForm(create)).campaign.domain.characters.find(card => card.name === names[role]);
    assert.equal(created.level, 1);
    characters[role] = created.id;
  }

  const book = 'domain-spellbook';
  await host.locator('[data-pane="magic"]').click();
  await field(host, book, 'characterId').selectOption(characters.wizard);
  await selectRules(host, book, 'castingRule', 'spellcasting.wizard');
  await selectRules(host, book, 'learned', ...['shield', 'burning_hands', 'alarm', 'charm_person', 'color_spray', 'comprehend_languages']
    .map(spell => 'spell.' + spell));
  await selectRules(host, book, 'prepared', 'spell.shield', 'spell.burning_hands');
  const wizardBefore = cardFor((await domainForm(book)).campaign.domain, characters.wizard);
  assertResource(wizardBefore, 'resource.wizard.slot1', 2);

  const growth = 'domain-growth';
  await host.locator('[data-pane="growth"]').click();
  for (const role of roles) {
    await field(host, growth, 'characterId').selectOption(characters[role]);
    await selectRules(host, growth, 'class', 'class.' + role);
    if (role === 'wizard') await selectRules(host, growth, 'subclass', 'subclass.evocation');
    const advanced = cardFor((await domainForm(growth)).campaign.domain, characters[role]);
    assert.equal(advanced.level, 2, role);
  }
  await host.locator('[data-pane="magic"]').click();
  await field(host, book, 'characterId').selectOption(characters.wizard);
  await field(host, book, 'kind').selectOption('SPELLBOOK_ADVANCED');
  await selectRules(host, book, 'learned', 'spell.detect_magic', 'spell.disguise_self');
  const wizard = cardFor((await domainForm(book)).campaign.domain, characters.wizard);
  assert.equal(wizard.state.spellbook.learnedThroughLevel, 2);
  assert.deepEqual(wizard.state.spellbook.prepared.map(spell => spell.ruleKey).sort(), ['spell.burning_hands', 'spell.shield']);
  assert.ok(wizard.state.features.some(row => row.feature.ruleKey === 'feature.sculpt_spells' && row.acquiredAtClassLevel === 2));
  assertResource(wizard, 'resource.wizard.slot1', 3);

  const world = await createNode(host, hostAction, '林地营地');
  await focusSpace(host, hostAction, 'WORLD', world);
  await placeAtFocus(host, hostAction, Object.values(characters));

  const equipment = 'domain-equipment';
  await host.locator('[data-pane="actions"]').click();
  for (const [role, key, location] of [
    ['fighter', 'item.longsword', 'MAIN_HAND'], ['fighter', 'item.chain_mail', 'WORN'],
    ['rogue', 'item.shortbow', 'BOTH_HANDS'], ['rogue', 'item.arrow'], ['rogue', 'item.arrow'],
    ['cleric', 'item.holy_symbol', 'MAIN_HAND']
  ]) {
    const id = characters[role];
    await field(host, equipment, 'characterId').selectOption(id);
    await field(host, equipment, 'kind').selectOption('ITEM_ACQUIRED');
    await selectRules(host, equipment, 'item', key);
    const acquired = cardFor((await domainForm(equipment)).campaign.domain, id);
    const item = acquired.state.equipment.find(row => row.item.ruleKey === key);
    assert.ok(item, key);
    if (!location) continue;
    await field(host, equipment, 'kind').selectOption('ITEM_EQUIPPED');
    await field(host, equipment, 'itemId').selectOption(item.itemId);
    await field(host, equipment, 'location').selectOption(location);
    const equipped = cardFor((await domainForm(equipment)).campaign.domain, id);
    assert.equal(equipped.state.equipment.find(row => row.itemId === item.itemId).location, location);
  }
  const roster = (await hostState()).campaign.domain;
  const fighter = cardFor(roster, characters.fighter);
  assert.equal(fighter.armorClass, 17);
  assertResource(fighter, 'resource.fighter.action_surge', 1);
  assertResource(fighter, 'resource.fighter.second_wind', 1);
  const rogue = cardFor(roster, characters.rogue);
  assert.ok(rogue.state.features.some(row => row.feature.ruleKey === 'feature.rogue_cunning_action' && row.acquiredAtClassLevel === 2));
  assert.deepEqual(rogue.expertise.map(row => row.proficiencyContribution), [4, 4]);
  assert.equal(rogue.state.equipment.filter(row => row.item.ruleKey === 'item.arrow').length, 2);
  assertResource(cardFor(roster, characters.cleric), 'resource.channel_divinity', 1);

  await host.locator('[data-pane="world"]').click();
  const monsters = {};
  const monsterForm = 'domain-monster-create';
  for (const [subject, key] of [['wolf', 'monster.wolf'], ['skeleton', 'monster.skeleton'], ['coneWolf', 'monster.wolf']]) {
    await field(host, monsterForm, 'name').fill(names[subject]);
    await selectRules(host, monsterForm, 'monster', key);
    const created = (await domainForm(monsterForm)).campaign.domain.space.monsters.find(row => row.name === names[subject]);
    monsters[subject] = created.id;
  }
  const {wolf, skeleton, coneWolf} = monsters;
  await field(host, 'domain-scene-create', 'width').fill('10');
  await field(host, 'domain-scene-create', 'height').fill('10');
  const scene = await createScene(host, hostAction, sceneName, 'RULES');
  const placements = [
    [characters.fighter, 1, 1, 0], [wolf, 2, 1, 1], [characters.wizard, 3, 3, 0], [coneWolf, 4, 3, 1],
    [characters.cleric, 5, 4, 0], [skeleton, 7, 6, 1], [characters.rogue, 7, 8, 0]
  ];
  const placed = (await enterScene(host, hostAction, scene, placements)).campaign.domain;
  const grid = placed.space.scenes.find(row => row.id === scene);
  assert.deepEqual([grid.width, grid.height, grid.mode], [10, 10, 'EXPLORATION']);
  for (const [id, x, y] of placements) {
    const position = placed.positions.find(row => row.characterId === id);
    assert.deepEqual(position.space, {kind: 'SCENE', id: scene});
    assert.deepEqual(position.grid, {x, y});
  }

  const members = await approveSeats(table);
  await host.getByText('角色控制与探索许可', {exact: true}).click();
  const control = 'host-player-control-form';
  for (const role of roles) {
    await field(host, control, 'memberId').selectOption(members[role]);
    await field(host, control, 'characterId').selectOption(characters[role]);
    await governance('control', () => submit(host, control));
    await grantExplorationMovement(table, characters[role]);
  }

  await host.getByText('共享给谁看', {exact: true}).click();
  const share = 'host-player-share-form';
  for (const [kind, subject, recipients] of [
    ['SCENE', scene, roles], ['MONSTER', wolf, ['fighter']], ['MONSTER', skeleton, ['rogue', 'cleric']],
    ['MONSTER', coneWolf, ['wizard']], ['CHARACTER', characters.cleric, ['wizard']]
  ]) {
    await field(host, share, 'kind').selectOption(kind);
    await field(host, share, 'subjectId').selectOption(subject);
    await field(host, share, 'audience').selectOption('SELECTED');
    for (const role of roles) {
      const checkbox = host.locator(`#host-player-share-members input[value="${members[role]}"]`);
      await checkbox.setChecked(recipients.includes(role));
    }
    await governance('share', () => submit(host, share));
  }

  const participation = (await hostState()).campaign.domain.participation;
  for (const role of roles) {
    assert.ok(participation.controls.some(row => row.characterId === characters[role] && row.memberId === members[role]));
    const permission = participation.exploration.find(row => row.characterId === characters[role]);
    assert.equal(permission.sceneId, scene);
    assert.equal(permission.active, true);
    assert.deepEqual(permission.actions, ['EXPLORATION_MOVE']);
    const page = players[role];
    await page.locator('#player-cards').getByRole('heading', {name: names[role], exact: true}).waitFor();
    await page.locator('#player-shared').getByRole('heading', {name: sceneName, exact: true}).waitFor();
    await page.getByRole('button', {name: /规划探索移动路线/}).waitFor();
    const {view} = await playerState(role);
    assert.deepEqual(view.cards.map(card => card.id), [characters[role]]);
    const shared = view.shared.scenes.find(row => row.name === sceneName);
    const visibleNames = shared.participants.map(row => row.name);
    for (const [subject, readers] of [['wolf', ['fighter']], ['skeleton', ['rogue', 'cleric']], ['coneWolf', ['wizard']]]) {
      assert.equal(visibleNames.includes(names[subject]), readers.includes(role), `${role} visibility of ${subject}`);
    }
    assert.deepEqual(view.shared.cards.map(card => card.name), role === 'wizard' ? [names.cleric] : []);
  }
  return {characters, members, scene, wolf, skeleton, coneWolf, names};
}

module.exports = {setupCampaign, approveSeats, grantExplorationMovement};
