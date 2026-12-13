'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {isDeepStrictEqual} = require('node:util');
const {chromium} = require('playwright');
const {observeStorageAction, waitForHistoryCount, waitForStorageReady} = require('./browser-action.cjs');
const {setupCampaign, approveSeats} = require('./browser-four-player-setup.cjs');
const {runClassActions, openOpportunity} = require('./browser-four-player-actions.cjs');
const {finishBattle} = require('./browser-four-player-handoff.cjs');

const hostOrigin = 'http://127.0.0.1:8080';
const playerOrigin = 'https://127.0.0.1:8443';
const roles = ['fighter', 'rogue', 'cleric', 'wizard'];
const commandUrl = playerOrigin + '/api/player/command';
const receiptUrl = playerOrigin + '/api/player/receipt';
const timeout = 120000;

async function checkFreshStore(root) {
  assert.ok(root && path.isAbsolute(root), 'Expected an absolute disposable storage root');
  assert.equal(await fs.realpath(root), path.resolve(root), 'Use the actual storage path');
  const repo = await fs.realpath(path.resolve(__dirname, '../..'));
  assert.ok(root !== repo && !root.startsWith(repo + path.sep));
  assert.deepEqual((await fs.readdir(root)).sort(), ['instance.lock', 'runs', 'saves']);
  for (const name of ['runs', 'saves']) {
    const dir = path.join(root, name);
    assert.ok((await fs.lstat(dir)).isDirectory());
    assert.deepEqual(await fs.readdir(dir), [], 'Start the test launcher on an empty store');
  }
}

function tableFor(host, players, store) {
  const receiptRecovery = {};
  // The player page also polls. Retry only a read, never a command or a missing receipt.
  async function read(page, endpoint) {
    const deadline = Date.now() + 12000;
    for (;;) {
      const result = await page.evaluate(async url => {
        let response;
        try { response = await fetch(url, {cache: 'no-store'}); }
        catch (error) { return {failure: error.message}; }
        return {status: response.status, body: await response.json()};
      }, endpoint);
      if (!result.failure && !(result.status === 429 && result.body.code === 'PLAYER_RATE_LIMITED')) return result.body;
      assert.ok(Date.now() < deadline, endpoint + ' ' + (result.failure || result.body.code));
      await new Promise(resolve => setTimeout(resolve, 1000));
    }
  }
  const hostState = () => read(host, '/api/host/storage/state');
  const playerState = role => read(players[role], '/api/player/state');
  const button = (role, label) => typeof label === 'string' || label instanceof RegExp
    ? players[role].getByRole('button', {name: label}) : label;
  async function hostPost(endpoint, trigger) {
    const [response] = await Promise.all([
      host.waitForResponse(r => r.url() === hostOrigin + '/api/host/storage/' + endpoint
        && r.request().method() === 'POST', {timeout}), trigger()
    ]);
    const body = await response.json();
    assert.equal(response.status(), 200, endpoint + ' ' + (body.code || ''));
    assert.equal(body.status, 'OK');
    return body;
  }
  async function hostAction(action, trigger) {
    const load = ['open', 'pack-load', 'pack-upload'].includes(action);
    const body = load ? (await observeStorageAction(host, action, trigger, {}, timeout)).body
      : await hostPost(action, trigger);
    await waitForStorageReady(host);
    if (action === 'create' || load) {
      assert.deepEqual(await fs.readdir(path.join(store, 'runs')), [body.storage.runId],
        'The browser and the disposable launcher must use the same storage root');
    }
    return body;
  }
  const domainForm = id => hostAction('domain', () => host.locator('#' + id).locator('button[type="submit"], button:not([type])').click());
  async function governance(action, trigger) {
    const body = await hostPost('players/' + action, trigger);
    await host.locator('#host-players[aria-busy="false"]').waitFor();
    return body;
  }
  async function combat(kind, fields = {}) {
    await host.locator('[data-pane="combat"]').click();
    const form = host.locator('#domain-combat');
    await form.locator('[name="kind"]').selectOption(kind);
    for (const [name, value] of Object.entries(fields)) {
      const field = form.locator('[name="' + name + '"]');
      if (await field.evaluate(node => node.tagName === 'SELECT')) await field.selectOption(value);
      else await field.fill(String(value));
    }
    return domainForm('domain-combat');
  }
  async function advanceTo(id) {
    let state = await hostState();
    const current = () => state.campaign.domain.combats.find(entry => entry.current.status === 'ACTIVE').current;
    const active = () => current().initiative[current().activeOrdinal].characterId;
    const turns = current().initiative.length;
    for (let turn = 0; active() !== id && turn < turns; turn++)
      state = await combat('END_TURN', {actorId: active()});
    assert.equal(active(), id, 'The DM must advance to the requested participant');
  }
  async function playerCommand(role, label) {
    const page = players[role];
    let requestId;
    const onRequest = request => {
      if (request.url() === commandUrl && request.method() === 'POST') requestId = request.postDataJSON().requestId;
    };
    page.on('request', onRequest);
    try {
      const [reply] = await Promise.all([
        page.waitForResponse(r => [commandUrl, receiptUrl].includes(r.url()) && r.request().method() === 'POST'
          && requestId && r.request().postDataJSON().requestId === requestId, {timeout}), button(role, label).click()
      ]);
      const body = await reply.json();
      assert.equal(reply.status(), 200, role + ' ' + label + ' ' + (body.code || ''));
      assert.equal(body.receipt.state, 'ACCEPTED');
      assert.equal(body.receipt.requestId, requestId);
      await page.waitForFunction(() => sessionStorage.getItem('dnd.player.pending') === null);
      await waitForHistoryCount(host, (await hostState()).campaign.domain.roots.length);
      return body.receipt;
    } finally { page.off('request', onRequest); }
  }
  async function dropReply(role, label) {
    const page = players[role], before = (await hostState()).campaign;
    const cdp = await page.context().newCDPSession(page);
    await cdp.send('Fetch.enable', {patterns: [{urlPattern: commandUrl, requestStage: 'Response'}]});
    const commands = [];
    const onRequest = request => {
      if (request.url() === commandUrl && request.method() === 'POST') commands.push(request.postDataJSON());
    };
    page.on('request', onRequest);
    try {
      // Read the server's accepted receipt in the test driver; the page receives a failed response.
      const interrupted = new Promise((resolve, reject) => cdp.once('Fetch.requestPaused', async event => {
        try {
          assert.equal(event.responseStatusCode, 200);
          const result = await cdp.send('Fetch.getResponseBody', {requestId: event.requestId});
          const original = JSON.parse(result.base64Encoded ? Buffer.from(result.body, 'base64').toString() : result.body).receipt;
          assert.equal(original.state, 'ACCEPTED');
          await cdp.send('Fetch.failRequest', {requestId: event.requestId, errorReason: 'Failed'});
          await cdp.send('Fetch.disable');
          resolve(original);
        } catch (error) { reject(error); }
      }));
      const [original, lookup] = await Promise.all([interrupted,
        page.waitForResponse(r => r.url() === receiptUrl && r.request().method() === 'POST', {timeout}),
        button(role, label).click()]);
      assert.equal(lookup.status(), 200);
      const receipt = (await lookup.json()).receipt;
      assert.deepEqual(receipt, original, 'The player recovered the exact accepted receipt');
      assert.equal(commands.length, 1);
      const {requestId, candidateId, precondition} = commands[0];
      assert.equal(receipt.requestId, requestId);
      assert.deepEqual(lookup.request().postDataJSON(), {requestId, candidateId, precondition});
      await page.waitForFunction(() => sessionStorage.getItem('dnd.player.pending') === null);
      await page.locator('#player-receipt').filter({hasText: '行动已完成'}).waitFor();
      const after = (await hostState()).campaign;
      assert.equal(after.revision, before.revision + 1);
      assert.equal(after.domain.roots.length, before.domain.roots.length + 1);
      assert.equal(commands.length, 1);
      await waitForHistoryCount(host, after.domain.roots.length);
      Object.assign(receiptRecovery, {player: role, commandPosts: commands.length, recoveredOriginal: true,
        newRoots: after.domain.roots.length - before.domain.roots.length, revisionDelta: after.revision - before.revision});
      return receipt;
    } finally {
      page.off('request', onRequest);
      await cdp.detach();
    }
  }
  return {host, players, hostState, playerState, hostAction, governance, domainForm, combat, advanceTo, playerCommand, dropReply, receiptRecovery};
}

async function seatCheckpoint(table, role, fixture) {
  const {view, session} = await table.playerState(role);
  assert.equal(session.playerKey, fixture.members[role]);
  assert.deepEqual(view.cards.map(card => card.id), [fixture.characters[role]]);
  const canReact = role === 'fighter';
  assert.equal(view.pending?.own === true, canReact);
  assert.equal(view.candidates.some(row => row.label.startsWith('借机攻击')), canReact);
  assert.equal(JSON.stringify(view).includes(fixture.names.wolf), canReact);
  // Candidate proofs are issued for the current connection. These projected game facts survive a new run.
  return {cards: view.cards, shared: view.shared, pending: view.pending};
}

async function restoreAndReact(table, fixture, window) {
  const {host, players, hostState, hostAction, playerCommand} = table;
  const before = await hostState(), retained = before.campaign.domain;
  const checkpoints = {};
  for (const role of roles) checkpoints[role] = await seatCheckpoint(table, role, fixture);
  await hostAction('save', () => host.locator('#storage-save').click());
  const ended = await hostAction('end', () => host.locator('#storage-end').click());
  assert.equal(ended.storage.state, 'IDLE');
  await host.locator('#storage-files').selectOption(ended.savedFile);
  const reopened = await hostAction('open', () => host.locator('#storage-open button[type="submit"]').click());
  assert.notEqual(reopened.storage.runId, before.storage.runId);
  assert.equal(reopened.campaign.campaignId, before.campaign.campaignId);
  assert.ok(isDeepStrictEqual(reopened.campaign.domain, retained), 'Full domain, dice, inventory, positions and pending reaction must survive OPEN');
  for (const role of roles) {
    const old = await table.playerState(role);
    const expired = ['PLAYER_SESSION_REQUIRED', 'PLAYER_SESSION_EXPIRED'].includes(old.code);
    assert.ok(expired || (old.status === 'OK' && old.session?.status === 'ANONYMOUS'), role + ' needs fresh device approval');
    assert.equal(old.view, undefined, role + ' cannot read the campaign before approval');
  }
  await approveSeats(table, fixture.members);
  for (const role of roles)
    assert.deepEqual(await seatCheckpoint(table, role, fixture), checkpoints[role], role + ' restored game view');

  const battle = domain => domain.combats.find(row => row.current.combatId === fixture.scene).current;
  const movement = domain => battle(domain).flows.find(flow => flow.flowKey === window.flowKey);
  const wolf = domain => domain.space.monsters.find(row => row.id === fixture.wolf);
  await players.fighter.getByText(fixture.names.wolf + '（2, 0）将离开你的触及范围。', {exact: false}).waitFor();
  const beforeAttack = (await hostState()).campaign.domain;
  const originalHp = wolf(beforeAttack).hitPoints;
  const receipt = await playerCommand('fighter', /^借机攻击/);
  const decided = (await hostState()).campaign.domain;
  const decision = decided.roots.at(-1);
  assert.equal(decided.roots.length, beforeAttack.roots.length + 1);
  assert.equal(decision.actor.memberId, fixture.members.fighter);
  assert.equal(decision.actor.characterId, fixture.characters.fighter);
  let hit = receipt.attackResult;
  if (!hit) {
    // A lethal melee hit can leave the attacker the normal-damage/knockout choice.
    const choice = await playerCommand('fighter', /^按通常伤害结算/);
    assert.equal(choice.knockoutResult.disposition, 'DECLINED');
    hit = {hit: true, damage: choice.knockoutResult.damage, dropped: true};
  }
  const afterAttack = (await hostState()).campaign.domain;
  const flow = movement(afterAttack);
  assert.equal(flow.attacks.length, 1);
  assert.equal(flow.attacks[0].actorId, fixture.characters.fighter);
  assert.equal(flow.attacks[0].targetId, fixture.wolf);
  assert.equal(flow.attacks[0].hit, hit.hit);
  assert.equal(flow.attacks[0].damageAmount, hit.damage);
  assert.equal(wolf(afterAttack).hitPoints, Math.max(0, originalHp - hit.damage));
  assert.equal(battle(afterAttack).combatants.find(row => row.characterId === fixture.characters.fighter).reactionAvailable, false);
  await host.locator('[data-pane="combat"]').click();
  const continued = await hostAction('domain', () => host.getByRole('button', {name: '继续结算行动', exact: true}).click());
  const end = continued.campaign.domain, complete = movement(end);
  assert.equal(end.roots.length, afterAttack.roots.length + 1);
  assert.equal(end.roots.at(-1).actor.kind, 'DM');
  assert.deepEqual(complete.attacks, flow.attacks);
  assert.equal(complete.status, 'COMPLETED');
  const steps = hit.dropped ? 1 : 3;
  assert.equal(complete.movements[0].cursor, steps);
  assert.equal(complete.movements[0].spentHalfFeet, steps * 10);
  assert.deepEqual(battle(end).combatants.find(row => row.characterId === fixture.wolf).position, {x: hit.dropped ? 2 : 4, y: 0});
  assert.equal(wolf(end).hitPoints, wolf(afterAttack).hitPoints);
  const party = {};
  for (const role of roles) {
    const card = checkpoints[role].cards[0];
    const id = fixture.characters[role], character = retained.characters.find(row => row.id === id);
    party[role] = {hp: card.currentHp, position: retained.positions.find(row => row.characterId === id).grid,
      budget: card.turnBudget};
    if (role === 'wizard') party[role].slots = character.state.resources.find(row => row.identity.ruleKey === 'resource.wizard.slot1').current;
    if (role === 'rogue') party[role].arrows = character.state.equipment.filter(row => row.item.ruleKey === 'item.arrow').length;
  }
  return {reapprovedPlayers: roles.length, restoredFullDomain: true, restoredViews: roles.length, party,
    initiativeDice: battle(retained).initiative.map(entry => entry.d20),
    paidStepsAtSave: window.cursor, reaction: hit, d20: complete.attacks[0].firstD20, finalSteps: steps};
}

async function withTable(store, seats, exercise) {
  await checkFreshStore(store);
  const args = [];
  if (process.env.DND_PLAYER_TEST_SPKI) {
    assert.match(process.env.DND_PLAYER_TEST_SPKI, /^[A-Za-z0-9+/]{43}=$/);
    args.push('--ignore-certificate-errors-spki-list=' + process.env.DND_PLAYER_TEST_SPKI);
  }
  const browser = await chromium.launch({headless: true, args});
  const errors = [];
  async function openPage() {
    const context = await browser.newContext({locale: 'zh-CN', viewport: {width: 1440, height: 1000}});
    const page = await context.newPage();
    page.setDefaultTimeout(45000);
    page.on('pageerror', error => errors.push(error.message));
    page.on('console', entry => {
      if (/Content Security Policy|violates.*directive/i.test(entry.text())) errors.push(entry.text());
    });
    return page;
  }
  try {
    const host = await openPage(), players = {};
    for (const role of seats) players[role] = await openPage();
    const table = tableFor(host, players, store);
    await host.goto(hostOrigin + '/host/storage');
    await waitForStorageReady(host);
    const result = await exercise(table);
    assert.deepEqual(errors, []);
    return result;
  } finally { await browser.close(); }
}

async function main() {
  const [flag, store] = process.argv.slice(2);
  assert.ok(process.argv.length === 4 && flag === '--fresh-root', 'Usage: node browser-four-player.cjs --fresh-root /absolute/disposable/store');
  let phase = '建档与四席审批';
  function progress(next) {
    phase = next;
    console.error(phase);
  }
  try {
    const result = await withTable(store, roles, async table => {
      const {host} = table;
      progress(phase);
      const fixture = await setupCampaign(table);
      progress('四项职业行动与丢失响应');
      const actions = await runClassActions(table, fixture);
      progress('等待借机反应');
      const window = await openOpportunity(table, fixture);
      progress('同版重开、重新审批与继续原反应');
      const recovery = await restoreAndReact(table, fixture, window);
      progress('停战与四人探索');
      const exploration = await finishBattle(table, fixture);
      const ended = await table.hostAction('end', () => host.locator('#storage-end').click());
      assert.equal(ended.storage.state, 'IDLE');
      assert.deepEqual(await fs.readdir(path.join(store, 'runs')), []);
      return {result: 'PASSED', playerSessions: roles.length, actions, receiptRecovery: table.receiptRecovery, recovery, exploration};
    });
    console.log(JSON.stringify(result));
  } catch (error) {
    throw new Error(phase + ' / ' + error.message, {cause: error});
  }
}

if (require.main === module) main().catch(error => { console.error(error); process.exitCode = 1; });

module.exports = {withTable};
