'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');
const {observeStorageAction, waitForStorageReady, waitForHistoryCount, readHistory} = require('./browser-action.cjs');
const {createNode, focusSpace, placeAtFocus, createScene, enterScene} = require('./browser-spaces.cjs');

const hostOrigin = 'http://127.0.0.1:8080';
const playerOrigin = 'https://127.0.0.1:8443';
const knockoutLabel = '击昏并使目标稳定';
const normalDamageLabel = '按通常伤害结算';
const withdrawLabel = '从场景出口撤出';

async function main() {
  const [flag, storageRoot, scenario] = process.argv.slice(2);
  assert.ok(flag === '--fresh-root' && path.isAbsolute(storageRoot) && ['victory', 'loss', 'recovery'].includes(scenario),
    'Usage: node tools/storage/browser-combat-handoff.cjs --fresh-root /absolute/disposable/store victory|loss|recovery');
  const root = await fs.realpath(storageRoot), repository = await fs.realpath(path.join(__dirname, '../..'));
  assert.ok(root !== repository && !root.startsWith(repository + path.sep));
  assert.equal((await fs.lstat(storageRoot)).isSymbolicLink(), false);
  assert.deepEqual((await fs.readdir(root)).sort(), ['instance.lock', 'runs', 'saves']);
  for (const name of ['runs', 'saves']) {
    assert.ok((await fs.lstat(path.join(root, name))).isDirectory());
    assert.deepEqual(await fs.readdir(path.join(root, name)), []);
  }

  const args = [];
  if (process.env.DND_PLAYER_TEST_SPKI) {
    assert.match(process.env.DND_PLAYER_TEST_SPKI, /^[A-Za-z0-9+/]{43}=$/);
    args.push('--ignore-certificate-errors-spki-list=' + process.env.DND_PLAYER_TEST_SPKI);
  }
  const browser = await chromium.launch({headless: true, args});
  const victory = scenario === 'victory';
  const recover = scenario === 'recovery';
  let owned = false, host, state;
  let phase = 'open DM workbench';
  const errors = [];
  try {
    async function page() {
      const result = await browser.newPage({locale: 'zh-CN', viewport: {width: 1440, height: 1000}});
      result.setDefaultTimeout(30000);
      result.on('pageerror', error => errors.push(error.message));
      result.on('console', event => {
        if (/Content Security Policy|violates.*directive/i.test(event.text())) errors.push(event.text());
      });
      return result;
    }
    host = await page();
    const player = await page(), companion = await page();
    const form = id => host.locator('#' + id);
    const field = (id, name) => form(id).locator('[name="' + name + '"]');
    const submit = id => form(id).locator('button[type="submit"], button:not([type])');
    const pane = name => host.locator('[data-pane="' + name + '"]').click();
    const readHost = () => host.evaluate(async () => (await fetch('/api/host/storage/state')).json());
    const readPlayer = seat => seat.evaluate(async () => (await fetch('/api/player/state')).json());
    const domain = () => state.campaign.domain;
    const person = id => domain().characters.find(row => row.id === id);
    const monster = id => domain().space.monsters.find(row => row.id === id);
    const position = id => domain().positions.find(row => row.characterId === id);
    const pending = form('domain-pending');
    const history = () => domain().combats.find(row => row.current.combatId === scene);
    const battle = () => history().current;
    const sceneSecond = () => Number(domain().space.clocks.find(row => row.space.kind === 'SCENE' && row.space.id === scene).second);
    const active = () => battle().initiative[battle().activeOrdinal]?.characterId;
    const actor = id => battle().combatants.find(row => row.characterId === id);
    const flow = () => battle().flows.find(row => row.status === 'ACTIVE');

    async function action(name, click) {
      try {
        state = (await observeStorageAction(host, name, click, {})).body;
      } catch (failure) {
        throw new Error(`${name}: ${failure.message}`, {cause: failure});
      }
      return state;
    }
    const domainAction = id => action('domain', () => submit(id).click());
    async function selectRule(id, name, key) {
      const selector = field(id, name);
      const option = await selector.locator('option').evaluateAll((rows, suffix) => rows.find(row => row.value.endsWith('/' + suffix))?.value, key);
      assert.ok(option, key);
      await selector.selectOption(option);
    }
    async function createFighter(name) {
      await pane('people');
      await field('domain-create', 'name').fill(name);
      await selectRule('domain-create', 'classKey', 'class.fighter');
      await selectRule('domain-create', 'fightingStyleKey', 'feature.fighter_defense');
      await domainAction('domain-create');
      return domain().characters.find(row => row.name === name).id;
    }
    async function equip(id, key, location) {
      await pane('actions');
      const equipment = 'domain-equipment';
      await field(equipment, 'characterId').selectOption(id);
      await field(equipment, 'kind').selectOption('ITEM_ACQUIRED');
      await selectRule(equipment, 'item', key);
      await domainAction(equipment);
      const item = person(id).state.equipment.find(row => row.item.ruleKey === key).itemId;
      await field(equipment, 'kind').selectOption('ITEM_EQUIPPED');
      await field(equipment, 'itemId').selectOption(item);
      await field(equipment, 'location').selectOption(location);
      await domainAction(equipment);
      return item;
    }
    async function governance(name, trigger) {
      const [response] = await Promise.all([
        host.waitForResponse(r => r.url() === hostOrigin + '/api/host/storage/players/' + name && r.request().method() === 'POST'),
        trigger()
      ]);
      assert.equal(response.status(), 200, name + ' ' + ((await response.json()).code || ''));
      await host.locator('#host-players[aria-busy="false"]').waitFor();
    }
    async function share(kind, id, member) {
      const shareForm = 'host-player-share-form';
      await field(shareForm, 'kind').selectOption(kind);
      await field(shareForm, 'subjectId').selectOption(id);
      await field(shareForm, 'audience').selectOption(member ? 'SELECTED' : 'ALL');
      if (member) await form('host-player-share-members').locator('input[value="' + member + '"]').check();
      await governance('share', () => submit(shareForm).click());
    }
    async function playerAction(seat, label) {
      const button = seat.locator('#player-actions button').filter({has: seat.locator('strong', {hasText: label})});
      const [response] = await Promise.all([
        seat.waitForResponse(r => r.url() === playerOrigin + '/api/player/command' && r.request().method() === 'POST', {timeout: 120000}),
        button.click()
      ]);
      const body = await response.json();
      assert.equal(response.status(), 200, String(label) + ': ' + (body.code || ''));
      assert.equal(body.receipt.state, 'ACCEPTED');
      state = await readHost();
      await waitForHistoryCount(host, domain().roots.length);
      return body.receipt;
    }
    async function combat(kind, values = {}) {
      const command = 'domain-combat';
      await field(command, 'kind').selectOption(kind);
      for (const [name, value] of Object.entries(values)) {
        if (name === 'targetId' || name === 'itemId') await field(command, name).selectOption(value);
        else await field(command, name).fill(String(value));
      }
      await domainAction(command);
    }
    async function turnFor(id) {
      for (let turn = 0; active() !== id && turn < battle().initiative.length; turn++) await combat('END_TURN');
      assert.equal(active(), id);
    }
    async function resolvePending() {
      for (let count = 0; flow() && count < 8; count++) {
        assert.equal(await pending.getByRole('button', {name: knockoutLabel, exact: true}).count(), 0);
        const pass = pending.getByRole('button', {name: '放弃反应', exact: true});
        const next = await pass.count() ? pass : pending.getByRole('button', {name: '继续结算行动', exact: true});
        await action('domain', () => next.click());
      }
      assert.equal(flow(), undefined);
    }

    await host.goto(hostOrigin + '/host/storage');
    await waitForStorageReady(host);
    assert.equal((await readHost()).storage.state, 'IDLE');
    await field('storage-create', 'name').fill(victory ? '胜利后恢复探索' : '败退后恢复探索');
    await action('create', () => submit('storage-create').click());
    owned = true;
    phase = 'prepare encounter';
    const fighter = await createFighter('持剑战士'), ally = await createFighter('撤出战士');
    const sword = await equip(fighter, 'item.longsword', 'MAIN_HAND');
    const anchorName = '林间营地';
    const anchor = await createNode(host, action, anchorName);
    await focusSpace(host, action, 'WORLD', anchor);
    await placeAtFocus(host, action, [fighter, ally]);
    await field('domain-item', 'characterId').selectOption(ally);
    await field('domain-item', 'name').fill('行囊');
    await field('domain-item', 'quantity').fill('3');
    await domainAction('domain-item');
    if (!victory) {
      await pane('magic');
      await field('domain-health', 'characterId').selectOption(fighter);
      await selectRule('domain-health', 'effect', 'vital_effect.dm_damage');
      await domainAction('domain-health');
      assert.equal(person(fighter).hitPoints, 6);
    }
    await pane('world');
    const wolfName = '阵前灰狼';
    await field('domain-monster-create', 'name').fill(wolfName);
    await selectRule('domain-monster-create', 'monster', 'monster.wolf');
    await domainAction('domain-monster-create');
    const wolf = domain().space.monsters.find(row => row.name === wolfName).id;
    const scene = await createScene(host, action, '林地路口', 'RULES');
    await enterScene(host, action, scene, [[fighter, 1, 1, 0], [wolf, 2, 1, 1], [ally, 1, 3, 0]]);

    phase = 'approve and authorize player seats';
    await governance('invite', () => form('host-players-invite').click());
    const invitation = await form('host-player-link').getAttribute('href');
    const seats = [[player, '持剑者', fighter], [companion, '撤出者', ally]];
    for (const [seat, name] of seats) {
      await seat.goto(invitation);
      await seat.locator('#player-nickname').fill(name);
      await seat.locator('#player-join-form button').click();
      await seat.locator('#player-waiting').waitFor();
    }
    await host.getByRole('button', {name: '刷新席位', exact: true}).click();
    const members = [];
    for (const [seat, name, id] of seats) {
      const application = form('host-player-applications').locator('.player-application')
        .filter({has: host.getByRole('heading', {name, exact: true})});
      await governance('approve', () => application.getByRole('button', {name: '核对并批准', exact: true}).click());
      await seat.locator('#player-table').waitFor();
      const member = (await readPlayer(seat)).session.playerKey;
      members.push(member);
      const control = 'host-player-control-form';
      if (!(await field(control, 'memberId').isVisible())) await host.getByText('角色控制与探索许可', {exact: true}).click();
      await field(control, 'memberId').selectOption(member);
      await field(control, 'characterId').selectOption(id);
      await governance('control', () => submit(control).click());
      await seat.locator('#player-takeover').click();
    }
    await host.getByText('共享给谁看', {exact: true}).click();
    await share('SCENE', scene);
    await share('MONSTER', wolf, members[0]);
    await player.locator('#player-shared li').filter({hasText: wolfName}).waitFor();
    await companion.locator('#player-shared').getByRole('heading', {name: '林地路口'}).waitFor();

    phase = victory ? 'win with a stable knockout' : 'retreat while under attack';
    await pane('combat');
    await combat('SET_SCENE_EXIT', {x: 0, y: 3});
    await combat('REENTER_COMBAT');
    async function withdrawCompanion() {
      await turnFor(ally);
      await companion.locator('#player-shared .scene-exit').filter({hasText: '(0, 3)'}).waitFor();
      assert.ok(!(await readPlayer(companion)).view.candidates.some(option => option.label === withdrawLabel));
      await playerAction(companion, /^向西移动一格$/);
      assert.deepEqual(position(ally).grid, {x: 0, y: 3});
      const withdrawn = await playerAction(companion, /^从场景出口撤出$/);
      assert.equal(withdrawn.withdrawn, true);
      assert.deepEqual(position(ally).space, {kind: 'WORLD', id: anchor});
      assert.equal(position(ally).grid, null);
      assert.equal(actor(ally), undefined);
      await companion.locator('#player-receipt').filter({hasText: '已从场景出口撤出战斗'}).waitFor();
    }
    let attempts = 0;
    if (victory) {
      await turnFor(fighter);
      while (attempts++ < 14) {
        const priorHp = monster(wolf).hitPoints;
        await playerAction(player, /^开始攻击动作$/);
        const receipt = await playerAction(player, /^攻击 阵前灰狼/);
        if (flow()) {
          const attack = flow().attacks.at(-1);
          assert.equal(attack.status, 'DAMAGE_PENDING_OUTCOME');
          assert.ok(attack.damageAmount >= priorHp && priorHp > 0);
          assert.equal(monster(wolf).hitPoints, priorHp);
          assert.equal(receipt.outcome, 'WAITING');
          break;
        }
        await combat('END_TURN');
        await turnFor(fighter);
      }
      assert.ok(flow(), 'No qualifying final melee hit within bounded attempts');
      const observer = JSON.stringify((await readPlayer(companion)).view);
      assert.doesNotMatch(observer, /阵前灰狼|击昏并使目标稳定|按通常伤害结算/);
      assert.ok(!observer.includes(wolf));
      await pending.getByRole('button', {name: knockoutLabel, exact: true}).waitFor();
      const receipt = await playerAction(player, /^击昏并使目标稳定$/);
      assert.equal(receipt.knockoutResult?.disposition, 'KNOCKED_OUT');
      await resolvePending();
      assert.equal(monster(wolf).hitPoints, 0);
      assert.equal(monster(wolf).dead, false);
      assert.ok(monster(wolf).stableRecoverySecond > 0);
      await player.locator('#player-shared li').filter({hasText: /阵前灰狼.*昏迷且稳定/}).waitFor();
      await withdrawCompanion();
      await turnFor(fighter);
      await playerAction(player, /^向西南移动一格$/);
      await playerAction(player, /^向南移动一格$/);
      await playerAction(player, /^从场景出口撤出$/);
      assert.deepEqual(battle().combatants.map(row => row.characterId), [wolf]);
    } else {
      await withdrawCompanion();
      await turnFor(fighter);
      await combat('SET_SCENE_EXIT', {x: 0, y: 1});
      const decision = recover ? knockoutLabel : normalDamageLabel;
      while (attempts++ < 14) {
        const oldHp = person(fighter).hitPoints;
        assert.ok(oldHp > 0);
        await combat('MOVE', {path: '0,1'});
        assert.deepEqual(actor(fighter).position, {x: 1, y: 1});
        assert.equal(await field('domain-combat', 'kind').locator('option[value="WITHDRAW"]').count(), 0);
        await action('domain', () => pending.getByRole('button', {name: /^借机攻击 · /}).click());
        const outcome = pending.getByRole('button', {name: decision, exact: true});
        if (await outcome.count()) {
          assert.equal(person(fighter).hitPoints, oldHp);
          assert.ok(flow().attacks.at(-1).opportunityAttack);
          await action('domain', () => outcome.click());
          await resolvePending();
          const attack = battle().flows.flatMap(row => row.attacks).at(-1);
          assert.equal(attack.knockout.disposition, recover ? 'KNOCKED_OUT' : 'DECLINED');
          if (recover) assert.ok(attack.knockout.recoveryD4 >= 1 && attack.knockout.recoveryD4 <= 4);
          break;
        }
        await resolvePending();
        if (actor(fighter).prone) await combat('STAND_UP');
        await combat('MOVE', {path: '1,1'});
        await resolvePending();
        await combat('END_TURN');
        await turnFor(fighter);
      }
      assert.equal(person(fighter).hitPoints, 0);
      assert.equal(person(fighter).state.health.stable, recover);
      if (recover) assert.equal(person(fighter).state.health.dead, false);
      assert.deepEqual(position(fighter).grid, {x: 1, y: 1});
      assert.equal(battle().flows.flatMap(row => row.movements).at(-1).status, 'STOPPED');
      assert.ok(monster(wolf).hitPoints > 0);
      const condition = recover ? '昏迷且稳定' : person(fighter).state.health.dead ? '死亡' : '昏迷 · 未稳定';
      await player.locator('#player-cards .character-card').filter({hasText: condition}).waitFor();
    }

    phase = 'confirm ceasefire, save and reopen';
    await combat('CONFIRM_CEASEFIRE');
    const summary = form('domain-combat-summary').locator('.combat-handoff');
    await summary.getByRole('heading', {name: '停战记录 · 恢复探索'}).waitFor();
    const confirmedText = await summary.innerText();
    assert.match(confirmedText, /撤出战士\s+已撤出 · 最后场景格 \(0, 3\)\s+林间营地/);
    if (victory) {
      assert.match(confirmedText, /阵前灰狼\s+留在场景\s+\(2, 1\)\s+0 · 昏迷且稳定/);
      assert.ok(confirmedText.includes(`恢复期限为所在空间第 ${monster(wolf).stableRecoverySecond} 秒`));
    } else {
      const {dead, stableRecoveryMinute, stableRecoverySecond} = person(fighter).state.health;
      const condition = recover ? `昏迷且稳定 · 恢复期限为个人经历第 ${stableRecoveryMinute * 60 + stableRecoverySecond} 秒`
        : dead ? '已死亡' : '昏迷 · 未稳定';
      const fallen = summary.getByRole('row').filter({hasText: '持剑战士'});
      const cells = await fallen.getByRole('cell').allInnerTexts();
      assert.deepEqual(cells.slice(0, 4), ['持剑战士', '留在场景', '(1, 1)', `0 / ${person(fighter).maximumHitPoints} · ${condition}`]);
    }
    assert.equal(battle().status, 'EXPLORATION');
    assert.equal(domain().space.scenes.find(row => row.id === scene).mode, 'EXPLORATION');
    assert.equal(domain().items.find(item => item.name === '行囊').quantity, 3);
    const retainedSword = person(fighter).state.equipment.find(item => item.itemId === sword);
    assert.equal(retainedSword?.location, victory ? 'MAIN_HAND' : 'GROUND');
    if (!victory) {
      assert.equal(retainedSword.groundCombatId, scene);
      assert.deepEqual([retainedSword.groundX, retainedSword.groundY], [1, 1]);
    }
    assert.match(await readHistory(host), /确认停战，恢复探索/);

    const beforeSave = domain();
    await action('save', () => form('storage-save').click());
    const closed = await action('end', () => form('storage-end').click());
    owned = false;
    await form('storage-files').selectOption(closed.savedFile);
    await action('open', () => submit('storage-open').click());
    owned = true;
    assert.deepEqual(domain(), beforeSave);
    await pane('combat');
    assert.equal(await summary.innerText(), confirmedText);
    const fighterGear = summary.getByRole('row').filter({hasText: '持剑战士'}).getByRole('cell').last();
    assert.equal(await fighterGear.innerText(), victory ? '长剑 · 主手' : '长剑 · 地面 (1, 1)');
    await pane('world');
    const pack = form('domain-world-summary').getByRole('row').filter({hasText: '行囊'});
    assert.deepEqual(await pack.getByRole('cell').allInnerTexts(), ['行囊', '撤出战士', '3']);
    if (victory) {
      await pane('combat');
      const before = sceneSecond(), recovery = monster(wolf).stableRecoverySecond;
      await field('domain-captive', 'actorId').selectOption(wolf);
      await domainAction('domain-captive');
      assert.equal(monster(wolf).disposition, 'CAPTURED');
      assert.match(await form('domain-combat-map-markers').locator('tr').filter({hasText: wolfName}).textContent(), /看押中/);
      assert.equal(await form('domain-combat-start').isDisabled(), true);
      assert.equal(await form('domain-opening-roster').locator(`[data-participant-id="${wolf}"]`).count(), 0);
      await combat('EXPLORATION_ADVANCE_TIME', {seconds: 60});
      assert.equal(sceneSecond(), before + 60);
      assert.equal(monster(wolf).hitPoints, 0);
      assert.equal(monster(wolf).stableRecoverySecond, recovery);
      assert.ok((await form('domain-combat-summary').locator('.handoff-next').innerText())
        .includes(`稳定恢复还需 ${recovery - sceneSecond()} 秒`));
      assert.equal(await summary.innerText(), confirmedText);
      await combat('EXPLORATION_ADVANCE_TIME', {seconds: recovery - sceneSecond()});
      assert.equal(monster(wolf).hitPoints, 1);
      assert.equal(monster(wolf).disposition, 'CAPTURED');
      assert.equal(monster(wolf).stableRecoverySecond, null);
      await focusSpace(host, action, 'WORLD', anchor);
      await enterScene(host, action, scene, [[fighter, 1, 1, 0]]);
      await pane('combat');
      assert.equal(await form('domain-combat-start').isDisabled(), true, 'Only the returning fighter can enter initiative');
      phase = 'release the recovered captive with the fighter present';
      await field('domain-captive', 'kind').selectOption('EXPLORATION_RELEASE_MONSTER');
      await field('domain-captive', 'actorId').selectOption(wolf);
      await domainAction('domain-captive');
      assert.equal(monster(wolf).disposition, 'FREE');
      assert.equal(await form('domain-combat-start').isEnabled(), true);
      assert.equal(await form('domain-opening-roster').locator(`[data-participant-id="${wolf}"]`).count(), 1);
    } else if (recover) {
      phase = 'recover the fallen fighter and retrieve the original sword';
      const dropPanel = form('domain-dropped-items');
      const takeSword = dropPanel.locator(`button[data-item-id="${sword}"]`);
      assert.match(await dropPanel.innerText(), /持剑战士 · 长剑 · \(1, 1\) · 角色当前无法行动/);
      assert.equal(await takeSword.isEnabled(), false);
      await pane('combat');
      const advice = form('domain-combat-summary').locator('.handoff-next').filter({hasText: '持剑战士'});
      const deadline = domain().deadlines.find(entry => entry.subjectId === fighter).spaceDeadline;
      assert.ok(deadline > sceneSecond());
      await combat('EXPLORATION_ADVANCE_TIME', {seconds: 60});
      assert.ok((await advice.innerText()).includes(`稳定恢复还需 ${deadline - sceneSecond()} 秒`));
      assert.equal(person(fighter).hitPoints, 0);
      assert.equal(actor(fighter).prone, true);

      const health = 'domain-environment';
      await field(health, 'kind').selectOption('EXPLORATION_HEALTH');
      await field(health, 'actorId').selectOption(fighter);
      await field(health, 'targetId').selectOption(fighter);
      await selectRule(health, 'healthRule', 'health.srd2014');
      await selectRule(health, 'effect', 'vital_effect.dm_healing');
      await domainAction(health);
      assert.ok(person(fighter).hitPoints > 0);
      assert.equal(person(fighter).state.health.stableRecoveryMinute, null);
      assert.equal(actor(fighter).prone, true);
      await pane('world');
      assert.match(await dropPanel.innerText(), /请先起身/);
      assert.equal(await takeSword.isEnabled(), false);
      await pane('combat');
      await combat('STAND_UP');
      assert.equal(actor(fighter).prone, false);
      assert.equal(await summary.innerText(), confirmedText);

      await pane('world');
      const leave = 'domain-scene-leave', fighterForDeparture = form('domain-scene-leave-subjects')
        .locator(`[data-character="${fighter}"] [name="join"]`);
      const beforeLeave = domain();
      await fighterForDeparture.check();
      const blockers = form('domain-leave-blockers');
      assert.match(await blockers.innerText(), /持剑战士的长剑仍掉在 \(1, 1\)/);
      assert.equal(await submit(leave).isDisabled(), true);
      await blockers.getByRole('link', {name: '待取回装备'}).click();
      assert.deepEqual((await readHost()).campaign.domain, beforeLeave);
      assert.equal(await takeSword.isEnabled(), true);
      await action('domain', () => takeSword.click());
      const carried = person(fighter).state.equipment;
      assert.deepEqual(carried, [{...retainedSword, location: 'CARRIED', groundCombatId: null, groundX: null, groundY: null}]);
      assert.equal(await dropPanel.count(), 0);
      await form('campaign-log-toggle').click();
      await form('storage-history').getByText(/持剑战士 从 林地路口 \(1, 1\) 取回长剑/).waitFor();
      await form('campaign-log-close').click();
      await fighterForDeparture.check();
      await domainAction(leave);
      assert.deepEqual(position(fighter).space, {kind: 'WORLD', id: anchor});
      assert.equal(position(fighter).grid, null);
      assert.deepEqual(person(fighter).state.equipment, carried);

      phase = 'explain last scene subject, numbered destination and the party member left at rest';
      const zonedScene = await createScene(host, action, '终点测试场景', 'RULES');
      await enterScene(host, action, zonedScene, [[fighter, 1, 1, 0], [ally, 0, 1, 0]]);
      await pane('combat');
      const environment = 'domain-environment';
      await field(environment, 'actorId').selectOption(fighter);
      await field(environment, 'kind').selectOption('CREATE_ENVIRONMENT_ZONE');
      await selectRule(environment, 'rule', 'environment.antimagic_zone');
      await domainAction(environment);
      const zone = domain().combats.find(row => row.current.combatId === zonedScene).current.environmentZones.at(-1);
      await pane('world');
      const allyForDeparture = form('domain-scene-leave-subjects').locator(`[data-character="${ally}"] [name="join"]`);
      await fighterForDeparture.check();
      assert.equal(await submit(leave).isEnabled(), true);
      await allyForDeparture.check();
      assert.match(await blockers.innerText(), /最后一批规则主体.*antimagic area.*\(0, 0\)/);
      assert.equal(await submit(leave).isDisabled(), true);
      await blockers.getByRole('link', {name: /结束环境区域/}).click();
      assert.equal(await field(environment, 'kind').inputValue(), 'END_ENVIRONMENT_ZONE');
      assert.equal(await field(environment, 'zoneKey').inputValue(), zone.zoneKey);
      await domainAction(environment);
      await pane('world');
      await domainAction(leave);
      assert.equal(position(fighter).space.id, anchor);
      assert.equal(position(ally).space.id, anchor);

      await createNode(host, action, anchorName);
      const destination = domain().nodes.find(row => row.id !== anchor && row.name === anchorName).id;
      await field('domain-link', 'to').selectOption(destination);
      await domainAction('domain-link');
      const locationOption = id => form('domain-space-choice').locator(`option[value="WORLD:${id}"]`);
      const originLabel = (await locationOption(anchor).textContent()).match(/林间营地 #\d+/)[0];
      const destinationLabel = (await locationOption(destination).textContent()).match(/林间营地 #\d+/)[0];
      assert.notEqual(originLabel, destinationLabel);
      assert.equal(await field('domain-travel', 'targetNodeId').locator(`option[value="${destination}"]`).textContent(), destinationLabel);
      await pane('growth');
      const rest = 'domain-rest';
      await field(rest, 'characterId').selectOption(ally);
      await field(rest, 'kind').selectOption('REST_STARTED');
      await field(rest, 'restKind').selectOption('SHORT_REST');
      await domainAction(rest);
      await field(rest, 'kind').selectOption('TIME_ADVANCED');
      await field(rest, 'activity').selectOption('LIGHT');
      await field(rest, 'minutes').fill('60');
      await domainAction(rest);
      await field(rest, 'kind').selectOption('REST_COMPLETED');
      await domainAction(rest);
      assert.equal(person(ally).state.rest.active.phase, 'SPENDING_HIT_DICE');
      await pane('world');
      const travel = 'domain-travel';
      await form('domain-travel-subjects').locator(`[data-character="${fighter}"] [name="join"]`).check();
      await field(travel, 'adjudication').fill('验证分开转场与留守休息');
      assert.equal(await submit(travel).isEnabled(), true);
      await field(travel, 'minutes').fill('1');
      const travelBlockers = form('domain-travel-blockers');
      assert.match(await travelBlockers.innerText(), /撤出战士留在出发节点，仍在花费生命骰.*推进出发节点的时间/);
      assert.equal(await submit(travel).isDisabled(), true);
      await travelBlockers.getByRole('link', {name: /结束休息/}).click();
      assert.equal(await field(rest, 'characterId').inputValue(), ally);
      assert.equal(await field(rest, 'kind').inputValue(), 'REST_ENDED');
      await domainAction(rest);
      await pane('world');
      await domainAction(travel);
      assert.equal(position(fighter).space.id, destination);
      assert.equal(position(ally).space.id, anchor);
    }
    await action('end', () => form('storage-end').click());
    owned = false;
    assert.deepEqual(errors, []);
    console.log(JSON.stringify({result: 'PASSED', scenario, attempts, controlledPlayers: seats.length,
      knockout: victory || recover, opportunityStoppedBeforeExit: !victory, withdrewThroughExit: true,
      reopenedExactDomain: true, recoveredOriginalItemAndLeft: recover,
      explainedLastSubjectAndSourceRest: recover, captiveExcludedFromOpening: victory}));
  } catch (failure) {
    throw new Error(`${phase}: ${failure.message}`, {cause: failure});
  } finally {
    if (owned && host && await host.locator('#storage-end').isEnabled().catch(() => false)) {
      await observeStorageAction(host, 'end', () => host.locator('#storage-end').click(), {}).catch(() => {});
    }
    await browser.close();
  }
}

main().catch(error => {
  console.error(String(error.stack || error).replace(/([#?&]invite=)[^\s"'&]+/g, '$1[redacted]'));
  process.exitCode = 1;
});
