'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {isDeepStrictEqual, parseArgs} = require('node:util');
const {runAmbush, battleFor, activeActor} = require('./browser-ambush.cjs');
const {resolveJourneyReaction} = require('./browser-journey-reaction.cjs');
const {grantExplorationMovement} = require('./browser-four-player-setup.cjs');
const {focusSpace} = require('./browser-spaces.cjs');
const {characterFacts, historyPage, waitForHistoryCount, waitForLogPage} = require('./browser-action.cjs');

const field = (host, id, key) => host.locator(`#${id} [name="${key}"]`);
const pane = (host, name) => host.locator(`[data-pane="${name}"]`).click();
const current = async table => (await table.hostState()).campaign.domain;
const sceneHistory = (domain, id) => domain.combats.find(row => row.current.combatId === id);
const position = (domain, id) => domain.positions.find(row => row.characterId === id);
const clock = (domain, id) => Number(domain.space.clocks.find(row => row.space.id === id).second);

async function note(table, text) {
  await pane(table.host, 'world');
  await field(table.host, 'domain-note', 'text').fill(text);
  const root = (await table.domainForm('domain-note')).campaign.domain.roots.at(-1);
  assert.equal(root.kind, 'note');
  assert.equal(root.after, text);
  return root;
}

async function check(table, id, skill, dc, passive = false) {
  await pane(table.host, 'actions');
  const input = key => field(table.host, 'domain-check', key);
  await input('characterId').selectOption(id);
  await input('kind').selectOption('SKILL');
  const option = input('proficiency').locator(`option[value$="/proficiency.skill.${skill}"]`);
  await input('proficiency').selectOption(await option.getAttribute('value'));
  await input('difficultyClass').fill(String(dc));
  await input('resolution').selectOption(passive ? 'PASSIVE_CHECK_RESOLVED' : 'CHECK_RESOLVED');
  await input('adjudication').fill('核对当前路线的线索');
  const domain = (await table.domainForm('domain-check')).campaign.domain;
  const root = domain.roots.at(-1);
  assert.equal(root.kind, 'character-command');
  assert.deepEqual(root.rolls.map(row => row.sides), passive ? [] : [20]);
  return domain;
}

async function investigate(table, fixture) {
  await note(table, '已经找到通往下一个地点的路。');
  const intent = '我检查路上的脚印，估计经过的人数。';
  const page = table.players.rogue;
  await page.locator('#player-proposal-text').fill(intent);
  await page.locator('#player-proposal-form button').click();
  const reply = page.locator('#player-proposals .proposal-item').filter({hasText: intent});
  await reply.getByText('等待 DM 裁定').waitFor();
  const rolled = await check(table, fixture.characters.rogue, 'survival', 10);
  const original = rolled.roots.at(-1);
  const proposal = table.host.locator('#host-player-proposals .player-proposal').filter({hasText: intent});
  await table.host.locator('#host-players-refresh').click();
  await proposal.locator('[name="sourceOperationId"]').selectOption(original.operationId);
  await proposal.getByLabel('给玩家的裁定说明（最多 500 个字符）').last().fill('脚印细节按本次检定裁定。');
  await table.governance('proposal-link', () => proposal.getByRole('button', {name: '关联检定结果'}).click());
  const linked = await current(table);
  assert.equal(linked.eventTail, rolled.eventTail + 1);
  assert.equal(linked.roots.at(-1).kind, 'proposal-link-check');
  assert.deepEqual(linked.roots.at(-1).rolls, []);
  assert.deepEqual(characterFacts(linked.characters), characterFacts(rolled.characters));
  await reply.getByText('DM 已关联检定', {exact: true}).waitFor();
  const receipt = (await table.playerState('rogue')).view.proposals.find(row => row.text === intent).adjudication;
  assert.equal(receipt.sourceOperationId, original.operationId);
  assert.deepEqual(receipt.dice, original.rolls.map(row => row.value));
  for (const role of fixture.roles.filter(role => role !== 'rogue')) {
    const {view} = await table.playerState(role);
    assert.ok(view.proposals.every(proposal => proposal.adjudication?.sourceOperationId !== original.operationId));
  }
  const outcome = rolled.characters.find(row => row.id === fixture.characters.rogue).history.events.at(-1).checkResult;
  await note(table, outcome.success ? '辨清足迹，沿路出发。' : '足迹细节不明，沿已发现的路出发。');
  return {d20: outcome.firstD20, success: outcome.success};
}

function journey(table, fixture) {
  const {host} = table;
  const ids = Object.values(fixture.characters);
  const row = (form, id) => host.locator(`#${form}-subjects [data-character="${id}"]`);
  async function transfer(form, destination, configure) {
    await pane(host, 'world');
    if (form === 'domain-scene-enter') await field(host, form, 'sceneId').selectOption(destination);
    for (const id of ids) await row(form, id).locator('[name="join"]').check();
    if (configure) await configure();
    const domain = (await table.domainForm(form)).campaign.domain;
    assert.equal(domain.space.focus.space.id, destination);
    for (const id of ids) {
      assert.deepEqual(domain.positions.filter(p => p.characterId === id).map(p => p.space.id), [destination]);
    }
    return domain;
  }
  async function travel(destination, minutes) {
    const form = 'domain-travel';
    const before = await current(table), origin = before.space.focus.space.id;
    const after = await transfer(form, destination, async () => {
      await field(host, form, 'targetNodeId').selectOption(destination);
      await field(host, form, 'minutes').fill(String(minutes));
      await field(host, form, 'adjudication').fill('整队沿已确认的路线前进');
    });
    assert.equal(clock(after, origin), clock(before, origin) + 60 * minutes);
    assert.equal(clock(after, destination), clock(before, destination));
  }
  async function enter(scene, edit = false) {
    const form = 'domain-scene-enter';
    const before = await current(table);
    const occupied = before.positions.filter(p => p.space.id === scene.id).map(p => p.grid);
    const proposed = new Map();
    const after = await transfer(form, scene.id, async () => {
      const input = (id, key) => row(form, id).locator(`[name="${key}"]`);
      async function readGrid() {
        for (const id of ids) proposed.set(id, {x: Number(await input(id, 'x').inputValue()), y: Number(await input(id, 'y').inputValue())});
        const all = [...occupied, ...proposed.values()];
        assert.equal(new Set(all.map(p => p.x + ',' + p.y)).size, all.length);
      }
      await readGrid();
      if (edit) {
        const set = async grid => {
          for (const key of ['x', 'y']) await input(fixture.characters.rogue, key).fill(String(grid[key]));
        };
        await set(occupied[0]);
        assert.match(await host.locator('#domain-entry-advice').innerText(), /已占用/);
        assert.ok(await host.locator('#domain-scene-enter button').isDisabled());
        await set({x: 6, y: 2});
        await readGrid();
      }
    });
    for (const id of ids) assert.deepEqual(position(after, id).grid, proposed.get(id));
    assert.equal(battleFor(after, scene.id).status, 'EXPLORATION');
    return after;
  }
  return {leave: node => transfer('domain-scene-leave', node), travel, enter};
}

async function spendSupplies(table, fixture) {
  const {host} = table;
  const {fighter, cleric} = fixture.characters;
  const state = (domain, id) => domain.characters.find(card => card.id === id).state;
  const before = await current(table);
  const sword = state(before, fighter).equipment.find(item => item.location === 'MAIN_HAND');
  assert.ok(sword);
  async function selectRule(form, name, key) {
    const select = field(host, form, name);
    await select.selectOption(await select.locator(`option[value$="/${key}"]`).getAttribute('value'));
  }
  await pane(host, 'growth');
  await field(host, 'domain-resource', 'characterId').selectOption(cleric);
  await selectRule('domain-resource', 'resource', 'resource.cleric.slot1');
  await table.domainForm('domain-resource');
  await pane(host, 'magic');
  await field(host, 'domain-health', 'characterId').selectOption(fighter);
  await selectRule('domain-health', 'effect', 'vital_effect.dm_damage');
  await table.domainForm('domain-health');
  await pane(host, 'actions');
  await field(host, 'domain-equipment', 'characterId').selectOption(fighter);
  await field(host, 'domain-equipment', 'kind').selectOption('ITEM_UNEQUIPPED');
  await field(host, 'domain-equipment', 'itemId').selectOption(sword.itemId);
  const after = (await table.domainForm('domain-equipment')).campaign.domain;
  const hp = state(after, fighter).hitPoints;
  const slot = domain => state(domain, cleric).resources.find(row => row.identity.ruleKey === 'resource.cleric.slot1').current;
  assert.ok(hp > 0 && hp < state(before, fighter).hitPoints);
  const remaining = slot(after);
  assert.equal(remaining, slot(before) - 1);
  function verify(domain) {
    assert.equal(state(domain, fighter).hitPoints, hp);
    assert.equal(slot(domain), remaining);
    assert.equal(state(domain, fighter).equipment.find(item => item.itemId === sword.itemId).location, 'CARRIED');
  }
  verify(after);
  return verify;
}

async function mapMark(host, scene, expected, absent) {
  await pane(host, 'combat');
  assert.ok((await host.locator('#domain-combat-map-status').innerText()).includes(scene.name));
  const row = host.locator('#domain-combat-map-markers tr').filter({hasText: '观察标记格'}).filter({hasText: '(5, 2)'});
  assert.equal(await row.count(), 1);
  const label = await row.textContent();
  assert.ok(label.includes(expected) && !label.includes(absent), label);
}

async function assertHidden(table, fixture, names) {
  for (const role of fixture.roles) {
    const data = JSON.stringify((await table.playerState(role)).view);
    const page = await table.players[role].locator('body').innerText();
    for (const name of names) {
      assert.ok(!data.includes(name) && !page.includes(name), role + ' saw an undisclosed subject');
    }
  }
}

async function visit(table, fixture, scene, monsters, first) {
  await assertHidden(table, fixture, [scene.name, ...monsters.map(row => row.name)]);
  await table.share(fixture, 'SCENE', scene.id, fixture.roles);
  await assertHidden(table, fixture, monsters.map(row => row.name));
  if (!first) {
    for (const monster of monsters) await table.share(fixture, 'MONSTER', monster.id, fixture.roles);
    return;
  }
  // The guard at (7, 2) is next to the scout. An opaque cell separates the scout from the far side.
  const domain = await current(table);
  const guard = monsters.find(row => isDeepStrictEqual(position(domain, row.id).grid, {x: 7, y: 2}));
  assert.ok(guard, 'Expected a visible guard beside the scout');
  await table.share(fixture, 'MONSTER', guard.id, ['rogue']);
  const views = await table.seatViews(fixture);
  for (const role of fixture.roles) {
    const shared = views[role].shared.scenes;
    assert.ok(shared.some(row => row.name === fixture.sceneName));
    const target = shared.find(row => row.name === scene.name);
    const visible = target.participants.filter(row => row.name === guard.name);
    assert.deepEqual(visible.map(row => row.position), role === 'rogue' ? ['7, 2'] : []);
  }
  return guard;
}

async function retellGuard(table, fixture, scene, guard, departure) {
  const read = async role => (await table.playerState(role)).view.shared.scenes.find(row => row.name === scene.name);
  const observed = (await read('rogue')).observations;
  assert.ok(observed.some(clue => clue.name === guard.name && clue.observer === fixture.names.rogue && clue.position === '7, 2'));
  await table.share(fixture, 'MONSTER', guard.id, ['rogue', 'cleric']);
  assert.deepEqual((await read('cleric')).observations || [], []);
  const text = '侦察者回来说，通路旁留有一名守卫。';
  await table.host.getByText('转述离场线索', {exact: true}).click();
  const form = 'host-player-clue-form';
  await field(table.host, form, 'departureId').selectOption(departure.operationId);
  await field(table.host, form, 'monsterId').selectOption(guard.id);
  await table.host.locator(`#host-player-clue-members input[value="${fixture.members.cleric}"]`).check();
  await field(table.host, form, 'text').fill(text);
  await table.governance('retell-clue', () => table.submit(form));
  await table.players.cleric.locator('.retold-clues').getByText(text).waitFor();
  for (const role of fixture.roles) {
    const local = await read(role);
    assert.deepEqual(local.retellings || [], role === 'cleric' ? [text] : []);
    assert.deepEqual(local.observations || [], role === 'rogue' ? observed : []);
  }
  await table.share(fixture, 'MONSTER', guard.id, ['cleric']);
  assert.deepEqual((await read('rogue')).observations || [], []);
  await table.share(fixture, 'MONSTER', guard.id, ['cleric', 'rogue']);
  assert.deepEqual((await read('rogue')).observations, observed);
}

async function encounter(table, fixture, scene, count) {
  const started = (await table.combat('REENTER_COMBAT')).campaign.domain;
  const battle = battleFor(started, scene.id);
  assert.equal(battle.status, 'ACTIVE');
  assert.equal(battle.round, 1);
  assert.equal(battle.initiative.length, count + fixture.roles.length);
  assert.equal(started.roots.at(-1).rolls.length, battle.initiative.length);
  const seats = new Map(fixture.roles.map(role => [fixture.characters[role], role]));
  let state = battle;
  for (const entry of battle.initiative) {
    const id = activeActor(state), role = seats.get(id);
    assert.equal(id, entry.characterId);
    if (role) {
      const receipt = table.receiptRecovery.recoveredOriginal
        ? await table.playerCommand(role, /^闪避/) : await table.dropReply(role, /^闪避/);
      assert.equal(receipt.outcome, 'COMPLETED');
      const action = (await current(table)).roots.at(-1);
      assert.equal(action.actor.memberId, fixture.members[role]);
      assert.equal(action.actor.characterId, id);
      const card = table.players[role].locator('#player-cards');
      await card.getByText('当前效果', {exact: true}).click();
      await card.getByText('闪避', {exact: true}).waitFor();
      await table.playerCommand(role, /^结束我的回合/);
    } else {
      await table.combat('DODGE', {actorId: id});
      await table.combat('END_TURN', {actorId: id});
    }
    state = battleFor(await current(table), scene.id);
  }
  assert.equal(state.round, 2);
  assert.ok(state.combatants.some(actor => actor.dodging && seats.has(actor.characterId)));
  const end = (await table.combat('CONFIRM_CEASEFIRE')).campaign.domain;
  const exploration = battleFor(end, scene.id);
  assert.equal(exploration.status, 'EXPLORATION');
  assert.ok(exploration.combatants.every(actor => !actor.dodging));
  for (const role of fixture.roles) {
    const page = table.players[role];
    const shared = page.locator('#player-shared .shared-item')
      .filter({has: page.getByRole('heading', {name: scene.name, exact: true})});
    await shared.getByText('探索 · 当前执行空间', {exact: true}).waitFor();
    await page.locator('#player-cards').getByText('闪避', {exact: true}).waitFor({state: 'detached'});
  }
  return battle.initiative.map(entry => entry.d20);
}

async function checkpoint(table, fixture, store, end) {
  const before = await table.hostState(), views = await table.seatViews(fixture);
  const action = end ? 'end' : 'save';
  const saved = await table.hostAction(action, () => table.host.locator('#storage-' + action).click());
  const bytes = (await fs.stat(path.join(store, 'saves', saved.savedFile + '.json'))).size;
  assert.ok(bytes > 0 && bytes < 16 * 1024 * 1024);
  return {file: saved.savedFile, campaign: before.campaign, views, bytes};
}

async function restore(table, fixture, point) {
  await table.host.locator('#storage-files').selectOption(point.file);
  const opened = await table.hostAction('open', () => table.submit('storage-open'));
  assert.equal(opened.campaign.campaignId, point.campaign.campaignId);
  assert.ok(isDeepStrictEqual(opened.campaign.domain, point.campaign.domain), 'The checkpoint must restore the exact saved domain');
  for (const role of fixture.roles) assert.equal((await table.playerState(role)).view, undefined);
  await table.approveSeats(fixture, fixture.members);
  assert.deepEqual(await table.seatViews(fixture), point.views);
}

async function explore(table, fixture, scene) {
  for (const role of fixture.roles) await grantExplorationMovement(table, fixture.characters[role]);
  for (const role of fixture.roles) {
    const before = await current(table), id = fixture.characters[role], page = table.players[role];
    const from = position(before, id).grid;
    assert.equal(from.y, 0);
    await page.getByRole('button', {name: /^规划探索移动路线/}).click();
    const route = page.getByRole('region', {name: '探索路线'});
    await route.getByRole('button', {name: '向南', exact: true}).click();
    const receipt = await table.playerCommand(role, route.getByRole('button', {name: '提交整段路线', exact: true}));
    assert.equal(receipt.outcome, 'COMPLETED');
    const after = await current(table);
    assert.equal(after.roots.at(-1).actor.memberId, fixture.members[role]);
    assert.deepEqual(position(after, id).grid, {x: from.x, y: 1});
    assert.equal(clock(after, scene.id), clock(before, scene.id) + 6);
  }
}

async function readNotes(table, first, origin, scene) {
  let domain = await current(table);
  const places = domain.positions;
  while (domain.eventTail - first.sequence <= 100) {
    await focusSpace(table.host, table.hostAction, 'WORLD', origin);
    domain = (await focusSpace(table.host, table.hostAction, 'SCENE', scene)).campaign.domain;
  }
  assert.deepEqual(domain.positions, places);
  await waitForHistoryCount(table.host, domain.eventTail);
  await table.host.locator('#campaign-log-toggle').click();
  await waitForLogPage(table.host);
  assert.ok(!(await table.host.locator('#storage-history').innerText()).includes(first.after));
  await table.host.locator('#campaign-log-older').click();
  await waitForLogPage(table.host);
  assert.ok((await table.host.locator('#storage-history li').count()) > 0);
  await table.host.locator('#campaign-log-newer').click();
  await waitForLogPage(table.host);
  await table.host.locator('#campaign-notes-toggle').click();
  await waitForLogPage(table.host);
  const notes = (await historyPage(table.host, await table.hostState(), 0, 'notes')).roots;
  assert.ok(notes.some(row => row.sequence === first.sequence && row.after === first.after));
  assert.deepEqual(await table.host.locator('#storage-notes li').allTextContents(), notes.map(row => row.sequence + '. ' + row.after));
  await table.host.locator('#campaign-log-close').click();
  assert.ok(isDeepStrictEqual(await current(table), domain), 'Reading notes must have no game effects');
  return notes.length;
}

async function main() {
  const {values} = parseArgs({options: {'fresh-root': {type: 'string'}, pack: {type: 'string'}}});
  const store = values['fresh-root'], pack = values.pack;
  assert.ok(store && pack, 'Usage: node browser-journey.cjs --fresh-root /absolute/disposable/store --pack path/to/journey.json');
  const definition = JSON.parse(await fs.readFile(pack, 'utf8'));
  let first;
  const result = await runAmbush({store, pack,
    onExploration: async ({table}) => { first = await note(table, '已确认出发点，待调查沿途线索。'); },
    continueCampaign: async ({table, fixture}) => {
      console.error('待决反应重开与原路径续走');
      const reaction = await resolveJourneyReaction(table, fixture);
      const initial = (await table.combat('CONFIRM_CEASEFIRE')).campaign.domain;
      assert.equal(battleFor(initial, fixture.scene).status, 'EXPLORATION');
      const scenes = definition.scenes.map(s => initial.space.scenes.find(row => row.name === s.name));
      const [opening, courtyard, hall] = scenes;
      const monsters = scene => initial.space.monsters.filter(m => position(initial, m.id)?.space.id === scene.id);
      const mid = initial.nodes.find(row => row.adjacent.length === 2).id;
      assert.equal(initial.space.monsters.length, definition.monsters.length);
      assert.equal(courtyard.nodeId, hall.nodeId);
      const party = journey(table, fixture);
      await mapMark(table.host, opening, '可躲藏', '遮挡视线');
      console.error('现场调查、关联原骰、分段旅行与途中保存');
      const tracks = await investigate(table, fixture);
      await party.leave(opening.nodeId);
      const verifySupplies = await spendSupplies(table, fixture);
      await party.travel(mid, 10);
      await check(table, fixture.characters.cleric, 'perception', 12, true);
      await note(table, '第一段已查验，下一步检查第二段。');
      const halfway = await checkpoint(table, fixture, store, false);
      await field(table.host, 'domain-space-time', 'minutes').fill('10');
      await field(table.host, 'domain-space-time', 'adjudication').fill('沿途寻找第二处异常');
      await table.domainForm('domain-space-time');
      await check(table, fixture.characters.rogue, 'perception', 15);
      await note(table, '第二段已查验，整队前行。');
      await party.travel(courtyard.nodeId, 70);
      console.error('建议落位、逐席揭示与同一锚点换场');
      await party.enter(courtyard, true);
      await mapMark(table.host, courtyard, '遮挡视线', '可躲藏');
      const guard = await visit(table, fixture, courtyard, monsters(courtyard), true);
      await note(table, '队伍绕过驻守者，经同一地点转入下一场。');
      const departed = await party.leave(courtyard.nodeId);
      await retellGuard(table, fixture, courtyard, guard, departed.roots.at(-1));
      await party.enter(hall);
      await visit(table, fixture, hall, monsters(hall), false);
      console.error('第二次先攻、四席行动、丢失响应与停战');
      const initiative = await encounter(table, fixture, hall, monsters(hall).length);
      await note(table, '第二场已停战，下次从这里继续探索。');
      const last = await checkpoint(table, fixture, store, true);
      assert.notEqual(halfway.file, last.file);
      console.error('分别重开中途和终点，核对四席');
      await restore(table, fixture, halfway);
      verifySupplies(await current(table));
      await assertHidden(table, fixture, [courtyard.name, hall.name]);
      await table.hostAction('end', () => table.host.locator('#storage-end').click());
      await restore(table, fixture, last);
      verifySupplies(await current(table));
      console.error('重新许可四人探索、回访、早期便笺与再次保存');
      await explore(table, fixture, hall);
      await party.leave(hall.nodeId);
      await party.travel(mid, 70);
      await party.travel(opening.nodeId, 20);
      const returned = await party.enter(opening);
      for (const id of fixture.monsters) {
        assert.deepEqual(position(returned, id), position(initial, id));
        assert.deepEqual(returned.space.monsters.find(row => row.id === id), initial.space.monsters.find(row => row.id === id));
      }
      const previous = sceneHistory(initial, opening.id);
      const state = await table.hostState();
      let cursor = 0;
      const retained = [];
      do {
        const page = await historyPage(table.host, state, cursor);
        const scene = page.combats.find(c => c.events[0].resolution.after.combatId === opening.id);
        if (scene) retained.unshift(...scene.events);
        cursor = page.olderBefore;
      } while (cursor);
      assert.equal(retained.length, sceneHistory(returned, opening.id).eventCount);
      for (const event of previous.events) assert.deepEqual(retained[event.resolution.after.version], event);
      await check(table, fixture.characters.wizard, 'investigation', 12);
      const notes = await readNotes(table, first, opening.nodeId, opening.id);
      const again = await checkpoint(table, fixture, store, false);
      const domain = again.campaign.domain;
      const cards = fixture.roles.map(role => domain.characters.find(c => c.id === fixture.characters[role]));
      assert.ok(cards.every(card => card.level === 1));
      const characters = cards.map(card => card.history.eventCount);
      const battles = scenes.map(scene => sceneHistory(domain, scene.id).eventCount);
      assert.ok(cards.every(card => card.history.eventCount === Number(card.history.current.version) + 1));
      assert.ok(battles.every(n => n > 0 && n <= domain.eventTail));
      return {reaction, tracks, initiative, receiptRecovery: table.receiptRecovery, notes, roots: domain.eventTail,
        bytes: {pack: (await fs.stat(pack)).size, halfway: halfway.bytes, final: last.bytes, revisit: again.bytes},
        events: {characters, battles}};
    }});
  console.log(JSON.stringify(result));
}

main().catch(error => { console.error(error); process.exitCode = 1; });
