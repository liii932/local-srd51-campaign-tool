'use strict';

window.attachHostCampaignPack = function (container, command) {
  container.innerHTML = `
    <h3>从战役包开始</h3>
    <fieldset disabled>
      <legend class="visually-hidden">加载战役包</legend>
      <p>凡度尔的失落矿坑 · 狼舍</p>
      <p>从三猪小径到克拉格莫藏身处。游荡者、牧师、法师和战士已在狼舍就位，前方是一只守洞狼。</p>
      <button type="button" id="campaign-pack-builtin">开始狼舍战役</button>
      <form id="campaign-pack-file">
        <label>本机战役包（JSON，最多 64 KiB）<input name="file" type="file" accept=".json,application/json" required></label>
        <button type="submit">从文件开始战役</button>
        <p role="status" aria-live="polite"></p>
      </form>
    </fieldset>`;
  const controls = container.querySelector('fieldset');
  const form = container.querySelector('form');
  const feedback = form.querySelector('[role="status"]');
  let idleEpoch = null;
  let reading = false;
  const update = () => { controls.disabled = reading || idleEpoch === null; };
  document.addEventListener('dnd:storage-view', event => {
    const storage = event.detail.storage;
    idleEpoch = storage.state === 'IDLE' ? storage.epoch : null;
    feedback.textContent = '';
    update();
  });
  container.querySelector('#campaign-pack-builtin').addEventListener('click', () => {
    if (!controls.disabled) command('pack-load', {packKey: ['phandelver-kennel']});
  });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (controls.disabled) return;
    const file = form.elements.file.files[0];
    if (!file || !file.size || file.size > 65536) {
      feedback.textContent = '请选择非空且不超过 64 KiB 的 JSON 战役包。';
      return;
    }
    const epoch = idleEpoch;
    reading = true;
    update();
    try {
      feedback.textContent = '正在读取战役包…';
      const bytes = await file.arrayBuffer();
      const hash = await crypto.subtle.digest('SHA-256', bytes);
      if (idleEpoch !== epoch) return;
      const hex = Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, '0')).join('');
      feedback.textContent = '';
      await command('pack-upload', {fileSha256: [hex]}, bytes);
    } catch {
      feedback.textContent = '无法读取所选文件，请重新选择战役包。';
    } finally {
      reading = false;
      update();
    }
  });
};
