'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const {createInterface} = require('node:readline');
const {chromium} = require('playwright');
const {observeStorageAction, waitForStorageReady} = require('./browser-action.cjs');
const {createNode, focusSpace} = require('./browser-spaces.cjs');

const project = path.resolve(__dirname, '../..');
const origin = 'http://127.0.0.1:8080';
const saveByKey = (view, key) => view.savedCampaigns.find(file => file.fileKey === key);
const shortKey = key => key.slice(0, 8);

async function download(page, selector, file) {
  const link = page.locator(selector);
  const href = await link.getAttribute('href');
  assert.equal(new URL(href, origin).searchParams.get('fileKey'), file.fileKey);
  assert.match(await link.innerText(), new RegExp(`${shortKey(file.fileKey)}.*${file.eventTail} 条记录`));
  const [receipt] = await Promise.all([page.waitForEvent('download'), link.click()]);
  assert.equal(receipt.suggestedFilename(), `campaign-${file.fileKey}.json`);
  const bytes = await fs.readFile(await receipt.path());
  const archived = JSON.parse(bytes);
  assert.equal(archived.fileKey, file.fileKey);
  assert.equal(Number(archived.campaign.eventTail), file.eventTail);
  return bytes;
}

async function visit(page) {
  const response = await page.goto(origin + '/host/storage');
  assert.equal(response.status(), 200);
  await waitForStorageReady(page);
}

async function exercise(browser) {
  const errors = [];
  const page = await browser.newPage();
  page.on('pageerror', error => errors.push(error.message));
  await visit(page);
  const initial = await (await page.request.get(origin + '/api/host/storage/state')).json();
  assert.equal(initial.storage.state, 'IDLE');
  assert.deepEqual(initial.savedCampaigns, [], 'Refusing to operate on pre-existing campaigns');
  assert.equal(await page.locator('#storage-open button[type=submit]').isDisabled(), true);
  assert.equal(await page.locator('#storage-delete').isDisabled(), true);

  const action = async (name, trigger) => (await observeStorageAction(page, name, trigger, {})).body;
  const click = (name, selector) => action(name, () => page.locator(selector).click());
  const save = () => click('save', '#storage-save');
  const end = () => click('end', '#storage-end');
  const picker = page.locator('#storage-files');
  const detail = page.locator('#storage-file-detail');
  await click('pack-load', '#campaign-pack-builtin');
  const first = await save();
  const a = saveByKey(first, first.savedFile);
  const originalA = await download(page, '#storage-last-download', a);
  const same = await save();
  const duplicate = saveByKey(same, same.savedFile);
  assert.deepEqual(same.savedCampaigns.map(file => file.fileKey), [same.savedFile]);
  assert.ok(same.storage.saveFiles.includes(a.fileKey));
  assert.notEqual(duplicate.fileKey, a.fileKey);
  assert.equal(duplicate.name, a.name);
  assert.equal(duplicate.eventTail, a.eventTail);
  assert.equal(same.storage.lastSavedFileKey, duplicate.fileKey);
  assert.ok(Number.isFinite(Date.parse(duplicate.savedAt)));

  const tab = await browser.newPage();
  tab.on('pageerror', error => errors.push(error.message));
  const api = origin + '/api/host/storage/';
  const reads = [];
  tab.on('request', request => {
    if (request.url().startsWith(api)) reads.push(request);
  });
  await tab.clock.install();
  const [reply] = await Promise.all([tab.waitForResponse(api + 'state'), visit(tab)]);
  assert.equal(reply.headers()['preference-applied'], 'active-saves');
  const resumed = await reply.json();
  assert.deepEqual(resumed.campaign, same.campaign);
  assert.deepEqual(resumed.savedCampaigns, [duplicate]);
  assert.equal(resumed.storage.runId, same.storage.runId);
  assert.equal(await tab.locator('#storage-last-download').isVisible(), true);
  await tab.locator('#host-players-message').filter({hasText: '尚未配置'}).waitFor({state: 'attached'});
  await tab.clock.fastForward(9000);
  await tab.waitForLoadState('networkidle');
  for (const path of ['state', 'players/state'])
    assert.equal(reads.filter(request => request.url() === api + path).length, 1, path);
  await Promise.all([tab.waitForResponse(api + 'players/state'), tab.locator('#host-players-refresh').click()]);
  await tab.clock.fastForward(9000);
  await tab.waitForLoadState('networkidle');
  assert.equal(reads.filter(request => request.url() === api + 'players/state').length, 2);
  assert.equal(reads.filter(request => request.url() === api + 'state').length, 1);
  assert.ok(reads.every(request => request.method() === 'GET'));
  await tab.close();

  const world = await createNode(page, action, '存档验证营地');
  await focusSpace(page, action, 'WORLD', world);
  const advanced = await end();
  const b = saveByKey(advanced, advanced.savedFile);
  assert.ok(b.eventTail > a.eventTail);
  assert.equal(await picker.inputValue(), b.fileKey);
  for (const file of [a, duplicate, b]) {
    const label = await picker.locator(`option[value="${file.fileKey}"]`).textContent();
    assert.equal(label.slice(0, 8), shortKey(file.fileKey));
    assert.ok(label.includes(file.name));
  }
  assert.match(await detail.innerText(), /上次保存.*保存于.*存档验证营地.*0 秒/);

  const fresh = await browser.newPage();
  fresh.on('pageerror', error => errors.push(error.message));
  await visit(fresh);
  assert.equal(await fresh.locator('#storage-files').inputValue(), b.fileKey);
  await fresh.close();

  await picker.selectOption(a.fileKey);
  assert.match(await detail.innerText(), new RegExp(`${shortKey(a.fileKey)}.*${a.eventTail} 条记录.*保存于.*探索.*秒`));
  assert.deepEqual(await download(page, '#storage-download', a), originalA);
  const opened = await click('open', '#storage-open button[type=submit]');
  assert.equal(opened.storage.sourceFileKey, a.fileKey);
  assert.equal(opened.storage.sourceEventTail, a.eventTail);
  assert.equal(opened.campaign.domain.eventTail, a.eventTail);
  assert.match(await page.locator('#storage-source-file').innerText(), new RegExp(`打开来源.*${shortKey(a.fileKey)}.*${a.eventTail} 条记录`));
  assert.equal(await page.locator('#storage-last-download').isVisible(), false);
  assert.equal(await page.locator('#storage-last-download').getAttribute('href'), null);

  const alternate = await save();
  const branch = saveByKey(alternate, alternate.savedFile);
  assert.equal(branch.eventTail, a.eventTail);
  assert.notEqual(branch.fileKey, a.fileKey);
  assert.match(await page.locator('#storage-source-file').innerText(), new RegExp(shortKey(a.fileKey)));
  assert.match(await page.locator('#storage-run-saved-file').innerText(), new RegExp(shortKey(branch.fileKey)));
  await download(page, '#storage-last-download', branch);
  const final = await end();
  const c = saveByKey(final, final.savedFile);
  assert.equal(c.eventTail, a.eventTail);
  await visit(page);
  assert.equal(await picker.inputValue(), c.fileKey, 'The recently saved smaller history wins on a new page');
  const originalC = await download(page, '#storage-download', c);

  let deletePrompt;
  page.once('dialog', dialog => {
    deletePrompt = dialog.message();
    return dialog.accept();
  });
  const removed = await click('delete', '#storage-delete');
  assert.match(deletePrompt, new RegExp(shortKey(c.fileKey)));
  assert.equal(removed.storage.lastSavedFileKey, c.fileKey);
  assert.equal(removed.storage.lastSavedFileAvailable, false);
  for (const file of [a, duplicate, b, branch]) assert.equal(saveByKey(removed, file.fileKey).available, true);
  await visit(page);
  assert.equal(await picker.inputValue(), '');
  assert.equal(await page.locator('#storage-open button[type=submit]').isDisabled(), true);
  assert.equal(await page.locator('#storage-delete').isDisabled(), true);
  assert.equal(await page.locator('#storage-download').isVisible(), false);
  assert.match(await detail.innerText(), new RegExp(`上次保存的文件 ${shortKey(c.fileKey)} 已移除或不可用`));
  await picker.selectOption(a.fileKey);
  assert.equal(await page.locator('#storage-open button[type=submit]').isEnabled(), true);
  assert.equal(await page.locator('#storage-delete').isEnabled(), true);
  assert.deepEqual(await download(page, '#storage-download', a), originalA);

  await page.locator('#storage-import input[type=file]').setInputFiles({
    name: `campaign-${c.fileKey}.json`, mimeType: 'application/json', buffer: originalC
  });
  const imported = await click('import', '#storage-import button[type=submit]');
  assert.equal(imported.importedFile, c.fileKey);
  assert.equal(imported.storage.lastSavedFileAvailable, true);
  assert.equal(saveByKey(imported, c.fileKey).savedAt, c.savedAt);
  await visit(page);
  assert.equal(await picker.inputValue(), c.fileKey);
  assert.deepEqual(await download(page, '#storage-download', c), originalC);
  assert.deepEqual(errors, []);
}

// Only operate after a service with this fixture's private root binds the loopback port.
async function main() {
  const [parent] = process.argv.slice(2);
  assert.ok(process.argv.length === 3 && path.isAbsolute(parent), 'Expected an absolute parent directory for disposable storage');
  const dependencies = await fs.readFile(path.join(project, 'target/storage-loop-classpath.txt'), 'utf8');
  const root = await fs.mkdtemp(path.join(parent, 'dm-save-files-'));
  const native = await fs.mkdtemp(path.join(os.tmpdir(), 'dm-save-files-jni-'));
  const cp = ['target/test-classes', 'target/classes', dependencies.trim()].join(path.delimiter);
  const server = spawn('/usr/bin/java', ['--enable-native-access=ALL-UNNAMED', '-Djava.io.tmpdir=' + root,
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
    await exercise(browser);
    console.log('Save picker, earlier branches, downloads, fresh page preselection, and removed latest save passed.');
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
