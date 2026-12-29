'use strict';

const assert = require('node:assert/strict');
const { resolve } = require('node:path');
const { pathToFileURL } = require('node:url');
const { test } = require('node:test');
const { chromium } = require('playwright');
const C = require('../js/contract.js');

const editorUrl = pathToFileURL(resolve(__dirname, '../index.html')).href;

async function openEditor(t) {
  const browser = await chromium.launch();
  const network = [];
  const errors = [];
  t.after(async () => {
    await browser.close();
    assert.deepEqual(network, [], 'The editor must never request network resources');
    assert.deepEqual(errors, [], 'The editor must run without browser exceptions');
  });
  const context = await browser.newContext({ acceptDownloads: true, offline: true, viewport: { width: 1600, height: 950 } });
  await context.route(/^https?:/i, (route) => {
    network.push(route.request().url());
    return route.abort();
  });
  const page = await context.newPage();
  page.setDefaultTimeout(6000);
  page.on('pageerror', (error) => errors.push(error.message));
  await page.goto(editorUrl);
  await page.locator('#objectName').waitFor();
  return page;
}

const action = (page, name) => page.locator(`#actions [data-action="${name}"]`);
const field = (page, name) => page.locator(`#properties [name="${name}"]`);
const item = (page, kind, index) => page.locator(`#tree [data-go="${kind}"][data-index="${index}"]`);
const add = (page, kind) => page.locator(`#tree .group [data-action="add"][data-kind="${kind}"]`).click();
const properties = (page) => page.locator('#properties');

async function setName(page, name) {
  await field(page, 'name').fill(name);
  await field(page, 'name').press('Enter');
  assert.equal(await page.locator('#objectName').textContent(), name);
}

async function packPreview(page) {
  const drawer = page.locator('#drawer');
  if (await drawer.isHidden() || !(await page.locator('#drawerTitle').textContent()).includes('JSON')) {
    await page.getByRole('button', { name: 'JSON 预览', exact: true }).click();
  }
  const data = JSON.parse(await page.locator('#report pre').textContent());
  await drawer.getByRole('button', { name: '收起面板' }).click();
  return data;
}

async function chooseFile(page, name, buffer, kind) {
  const [chooser] = await Promise.all([page.waitForEvent('filechooser'), action(page, kind).click()]);
  await chooser.setFiles({ name, mimeType: 'application/json', buffer: Buffer.from(buffer) });
}

async function download(page, kind) {
  const [event] = await Promise.all([page.waitForEvent('download'), action(page, kind).click()]);
  const stream = await event.createReadStream();
  const chunks = [];
  for await (const chunk of stream) chunks.push(chunk);
  const buffer = Buffer.concat(chunks);
  assert.equal(await event.failure(), null);
  return { name: event.suggestedFilename(), buffer };
}

test('authors a new campaign through the resource tree and inspector', async (t) => {
  const page = await openEditor(t);
  await action(page, 'new').click();
  assert.equal(await page.locator('#filename').textContent(), '未命名战役.json');
  assert.match(await page.locator('#empty').textContent(), /从一个世界节点开始/);
  assert.equal(await item(page, 'nodes', 0).count(), 0);
  await setName(page, '风车与渡船');

  await add(page, 'nodes');
  await field(page, 'name').fill('旧风车');
  await add(page, 'scenes');
  assert.equal(await item(page, 'nodes', 0).getAttribute('title'), '旧风车');
  assert.equal(await field(page, 'node').count(), 1, 'The first tree click after a rename should add the scene');
  assert.equal(await field(page, 'node').inputValue(), 'node-1');
  await setName(page, '磨坊院');
  assert.match(await properties(page).locator('.starting').textContent(), /当前为初始场景/);

  await add(page, 'characters');
  await setName(page, '寻路人');
  await field(page, 'classKey').selectOption('wizard');
  await field(page, 'backgroundKey').selectOption('custom_artisan');
  await field(page, 'raceKey').selectOption('dwarf');
  await field(page, 'subraceKey').selectOption('hill_dwarf');
  assert.equal(await field(page, 'subraceKey').inputValue(), 'hill_dwarf');
  await field(page, 'raceKey').selectOption('human');
  assert.equal(await field(page, 'subraceKey').inputValue(), '');
  await field(page, 'raceKey').selectOption('dwarf');
  await field(page, 'subraceKey').selectOption('hill_dwarf');

  await add(page, 'monsters');
  await setName(page, '守门者');
  await field(page, 'ruleKey').selectOption('monster.goblin');
  assert.equal(await field(page, 'x').inputValue(), '1');
  await properties(page).getByRole('button', { name: '编辑脚下格位' }).click();
  await field(page, 'hideAllowed').check();
  await field(page, 'cover').selectOption('HALF');
  await field(page, 'withdrawal').check();
  await item(page, 'monsters', 0).click();
  await properties(page).getByRole('button', { name: '复制实例' }).click();
  assert.equal(await page.locator('#objectName').textContent(), '守门者（副本）');
  assert.equal(await field(page, 'x').inputValue(), '2');

  await add(page, 'nodes');
  await setName(page, '石渡口');
  await add(page, 'scenes');
  await setName(page, '船棚');
  assert.equal(await field(page, 'node').inputValue(), 'node-2');
  await item(page, 'monsters', 1).click();
  await field(page, 'scene').selectOption('scene-2');
  assert.equal(await page.locator('#sceneChoice').inputValue(), '1');
  assert.equal(await field(page, 'x').inputValue(), '2');

  await item(page, 'scenes', 1).click();
  await field(page, 'width').fill('2');
  assert.match(await page.locator('#pending p').textContent(), /超出地图.*守门者（副本）/);
  await properties(page).getByRole('button', { name: '应用尺寸' }).click();
  assert.equal(await field(page, 'width').inputValue(), '2');
  assert.match(await page.locator('#issues').textContent(), /1 个错误/);
  await action(page, 'export').click();
  assert.equal(await page.locator('#drawerTitle').textContent(), '离线校验');
  assert.match(await page.locator('#report').textContent(), /请修复错误后再导出/);
  await page.locator('#drawer').getByRole('button', { name: '收起面板' }).click();
  await action(page, 'undo').click();
  assert.equal(await field(page, 'width').inputValue(), '10');
  await action(page, 'redo').click();
  assert.equal(await field(page, 'width').inputValue(), '2');
  await item(page, 'monsters', 1).click();
  await field(page, 'x').fill('1');
  await properties(page).getByRole('button', { name: '移动到此格' }).click();
  assert.match(await page.locator('#issues').textContent(), /校验通过/);

  const beforeDelete = await packPreview(page);
  assert.deepEqual(C.validate(beforeDelete), []);
  assert.equal(beforeDelete.characters[0].subraceKey, 'hill_dwarf');
  assert.deepEqual(beforeDelete.scenes[0].observationCells, [{ x: 1, y: 0, hideAllowed: true, blocksSight: false, cover: 'HALF' }]);
  assert.deepEqual(beforeDelete.scenes[0].withdrawalCell, { x: 1, y: 0 });
  assert.equal(beforeDelete.monsters[0].ruleKey, 'monster.goblin');
  assert.equal(beforeDelete.monsters[0].scene, 'scene-1');
  assert.equal(beforeDelete.monsters[1].scene, 'scene-2');

  await item(page, 'nodes', 0).click();
  const removeNode = properties(page).getByRole('button', { name: '删除世界节点' });
  await removeNode.click();
  const dialog = page.getByRole('dialog', { name: '删除世界节点？' });
  assert.match(await dialog.locator('#modalText').textContent(), /旧风车.*场景.*角色.*怪物.*观察格.*撤出格.*开场/);
  await dialog.getByRole('button', { name: '取消' }).click();
  assert.deepEqual(await packPreview(page), beforeDelete);

  await removeNode.click();
  await dialog.getByRole('button', { name: '确认删除' }).click();
  await properties(page).getByRole('button', { name: '载入示例' }).waitFor();
  const afterDelete = await packPreview(page);
  assert.deepEqual(afterDelete.nodes.map(({ name }) => name), ['石渡口']);
  assert.deepEqual(afterDelete.scenes.map(({ name }) => name), ['船棚']);
  assert.equal(afterDelete.openingScene, 'scene-2');
  assert.equal(afterDelete.characters.length, 0);
  assert.equal(afterDelete.monsters.length, 1);
  await action(page, 'undo').click();
  assert.deepEqual(await packPreview(page), beforeDelete);
  await action(page, 'redo').click();
  assert.deepEqual(await packPreview(page), afterDelete);
});

test('keeps a dirty campaign after rejected imports and round-trips draft and formal downloads', async (t) => {
  const page = await openEditor(t);
  await item(page, 'pack', 0).click();
  await setName(page, '雾林 · 文件检查');
  const edited = await packPreview(page);
  assert.match(await page.locator('#saved').textContent(), /未保存/);
  assert.equal(await action(page, 'undo').isEnabled(), true);

  const failedFile = page.getByRole('dialog', { name: '无法打开文件' });
  await chooseFile(page, 'invalid.json', '{"format":2,"format":2}', 'open');
  await failedFile.waitFor();
  assert.match(await failedFile.locator('#modalText').textContent(), /重复字段.*当前编辑内容已保留/s);
  await failedFile.getByRole('button', { name: '知道了' }).click();
  await failedFile.waitFor({ state: 'hidden' });
  assert.deepEqual(await packPreview(page), edited);
  assert.equal(await action(page, 'undo').isEnabled(), true);
  assert.match(await page.locator('#saved').textContent(), /未保存/);

  const draft = await download(page, 'save');
  assert.equal(draft.name, '雾林 · 文件检查.draft.json');
  const editorDraft = JSON.parse(draft.buffer.toString('utf8'));
  assert.equal(editorDraft.version, 1);
  assert.deepEqual(editorDraft.pack, edited);
  assert.equal(editorDraft.positions.length, edited.nodes.length);
  assert.ok(editorDraft.extra.views);
  assert.doesNotMatch(await page.locator('#saved').textContent(), /未保存/);

  await setName(page, '未保存的第二次修改');
  const corrupt = structuredClone(editorDraft);
  corrupt.extra.folded = [{ toString: null, valueOf: null }];
  await chooseFile(page, draft.name, JSON.stringify(corrupt), 'restore');
  await failedFile.waitFor();
  assert.match(await failedFile.locator('#modalText').textContent(), /折叠状态无效/);
  await failedFile.getByRole('button', { name: '知道了' }).click();
  assert.equal((await packPreview(page)).name, '未保存的第二次修改');
  const replacement = page.getByRole('dialog', { name: '替换当前战役包？' });
  await chooseFile(page, draft.name, draft.buffer, 'restore');
  await replacement.getByRole('button', { name: '取消' }).click();
  assert.equal((await packPreview(page)).name, '未保存的第二次修改');
  await chooseFile(page, draft.name, draft.buffer, 'restore');
  await replacement.getByRole('button', { name: '继续替换' }).click();
  await page.locator('#toast').getByText('已恢复草稿').waitFor();
  assert.deepEqual(await packPreview(page), edited);
  assert.equal(await action(page, 'undo').isEnabled(), false);

  const formal = await download(page, 'export');
  assert.equal(formal.name, '雾林 · 文件检查.json');
  assert.deepEqual(C.parse(formal.buffer), edited);
  assert.deepEqual(Object.keys(JSON.parse(formal.buffer.toString('utf8'))).sort(), [
    'characters', 'format', 'links', 'monsters', 'name', 'nodes', 'openingScene', 'scenes',
  ]);
  await action(page, 'new').click();
  await page.locator('#empty').waitFor();
  await chooseFile(page, formal.name, formal.buffer, 'open');
  await page.locator('#toast').getByText('已载入战役包').waitFor();
  assert.equal(await page.locator('#filename').textContent(), formal.name);
  assert.deepEqual(await packPreview(page), edited);
});
