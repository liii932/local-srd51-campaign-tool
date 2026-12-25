'use strict';

// Observe only browser traffic: read-only API probes must not satisfy the UI's session refresh.
const assert = require('node:assert/strict');
const ORIGIN = 'http://127.0.0.1:8080';

const waitForStorageReady = page => page.locator('#storage-workspace[aria-busy="false"]:enabled').waitFor({state: 'attached'});

function waitForExactText(page, selector, expected) {
  const escaped = expected.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return page.locator(selector).filter({hasText: new RegExp('^\\s*' + escaped + '\\s*$')}).waitFor({state: 'attached'});
}

function waitForHistoryCount(page, expected) {
  // The workspace always exposes the verified tail. History lists are mounted only on demand.
  return page.locator('#storage-history[data-event-tail="' + expected + '"]').waitFor({state: 'attached'});
}

function waitForLogPage(page) {
  return page.locator('#campaign-log-overlay[aria-busy="false"]:not([hidden])').waitFor();
}

async function historyPage(page, state, before = 0, filter = 'all') {
  const query = new URLSearchParams({runId: state.storage.runId, epoch: state.campaign.epoch,
    revision: state.campaign.revision, before, filter});
  const response = await page.request.get(ORIGIN + '/api/host/storage/history?' + query);
  assert.equal(response.status(), 200);
  const result = await response.json();
  assert.equal(result.eventTail, state.campaign.domain.eventTail);
  return result;
}

// Card browsing is independent of the working form. Never refresh state to select a card.
async function showCharacter(page, source, id) {
  assert.ok(['RULE', 'MANUAL'].includes(source), `Unknown character source ${source}`);
  const cards = page.locator('#character-browser-scroll [data-character-source]');
  const matches = () => cards.evaluateAll((rows, expected) => rows.some(row =>
    row.dataset.characterSource === expected.source && row.dataset.characterId === expected.id), {source, id});
  if (await matches()) return;
  const previous = page.locator('#character-browser-previous'), next = page.locator('#character-browser-next');
  while (await previous.isEnabled()) await previous.click();
  for (;;) {
    if (await matches()) return;
    assert.ok(await next.isEnabled(), `Character ${source}:${id} is not in the browser`);
    const position = await page.locator('#character-browser-position').textContent();
    await next.click();
    assert.notEqual(await page.locator('#character-browser-position').textContent(), position, 'Next must advance the browser');
  }
}

async function readHistory(page) {
  const overlay = page.locator('#campaign-log-overlay');
  const wasOpen = await overlay.isVisible();
  if (!wasOpen) await page.locator('#campaign-log-toggle').click();
  await waitForLogPage(page);
  const text = await page.locator('#storage-history').innerText();
  if (!wasOpen) await page.locator('#campaign-log-close').click();
  return text;
}

async function observeStorageAction(page, name, trigger, timing, timeout = 120000, phase = () => {}) {
  const started = Date.now(), posts = new Set(), states = new Set();
  let resolvePost, resolveState;
  const post = new Promise(resolve => { resolvePost = resolve; });
  const state = new Promise(resolve => { resolveState = resolve; });
  async function within(promise, label) {
    let timer;
    try {
      return await Promise.race([promise, new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error(`Timed out waiting for ${label}`)), timeout);
      })]);
    } finally { clearTimeout(timer); }
  }
  const observeRequest = request => {
    if (request.method() === 'POST' && request.url() === `${ORIGIN}/api/host/storage/${name}`) {
      posts.add(request);
      timing.postRequestMs = Date.now() - started;
      timing.requestId = request.headers()['x-request-id'] || null;
      const fields = new URLSearchParams(request.postData());
      if (fields.has('fileKey')) timing.fileKey = fields.get('fileKey');
      if (fields.has('action')) timing.domainAction = fields.get('action');
    } else if (posts.size && request.method() === 'GET' && request.url() === `${ORIGIN}/api/host/storage/state`) {
      states.add(request);
      timing.stateRequestMs = Date.now() - started;
    }
  };
  const observeResponse = response => {
    const request = response.request();
    if (posts.has(request)) {
      timing.postResponseMs = Date.now() - started; timing.postStatus = response.status();
      resolvePost(response);
    } else if (states.has(request)) {
      timing.stateResponseMs = Date.now() - started; timing.stateStatus = response.status();
      resolveState(response);
    }
  };
  page.on('request', observeRequest);
  page.on('response', observeResponse);
  try {
    phase('trigger'); await trigger();
    phase('post-response'); const response = await within(post, `POST /${name}`);
    const minimalLoad = ['open', 'pack-load', 'pack-upload', 'recover'].includes(name) && response.ok();
    phase('post-body');
    let body;
    if (minimalLoad) {
      assert.equal(response.status(), 204);
      assert.equal(response.headers()['preference-applied'], 'return=minimal');
    } else body = await response.json();
    timing.postMs = Date.now() - started - (timing.postRequestMs || 0);
    const epoch = response.request().headers()['x-host-state-epoch'];
    timing.epochChanged = Boolean(body?.storage) && String(body.storage.epoch) !== epoch;
    timing.stateRefreshRequired = minimalLoad || !response.ok() || timing.epochChanged;
    if (timing.stateRefreshRequired) {
      phase('session-refresh'); const refreshed = await within(state, 'GET /state');
      assert.equal(refreshed.status(), 200, `${name} did not refresh its session`);
      await refreshed.finished();
      if (minimalLoad) {
        body = await refreshed.json();
        timing.epochChanged = String(body.storage.epoch) !== epoch;
      }
      timing.stateMs = Date.now() - started - (timing.stateRequestMs || 0);
    }
    phase('render');
    await waitForStorageReady(page);
    assert.equal(posts.size, 1, `${name} must submit once without retrying`);
    assert.equal(states.size, timing.stateRefreshRequired ? 1 : 0,
      `${name} must refresh the session only after an epoch change or a failed command`);
    assert.equal(response.status(), minimalLoad ? 204 : 200, `${name} failed: ${JSON.stringify(body)}`);
    assert.equal(body.status, 'OK', `${name} returned an invalid state response`);
    return {body, request: new URLSearchParams(response.request().postData())};
  } finally {
    page.off('request', observeRequest);
    page.off('response', observeResponse);
  }
}

// Linking a proposal can move the feedback window without changing any character.
function characterFacts(cards) {
  return cards.map(({history, ...card}) => ({
    ...card, history: history && {current: history.current, eventCount: history.eventCount}
  }));
}

module.exports = {characterFacts, historyPage, waitForLogPage, observeStorageAction, waitForStorageReady, waitForExactText, waitForHistoryCount, showCharacter, readHistory};
