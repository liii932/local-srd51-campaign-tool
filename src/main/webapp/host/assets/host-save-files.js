'use strict';
(() => {
  const byId = id => document.getElementById(id);
  const shortKey = key => key.slice(0, 8);
  const timeFormat = new Intl.DateTimeFormat('zh-CN', {
    year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit',
    hourCycle: 'h23', timeZoneName: 'short'
  });

  function saveTime(file) {
    const date = file.savedAt ? new Date(file.savedAt) : null;
    return date && Number.isFinite(date.getTime()) ? `保存于 ${timeFormat.format(date)}` : '保存时间未知';
  }

  function progress(file) {
    const point = file.progress;
    if (!point) return '未设置执行焦点';
    const mode = {EXPLORATION: '探索', COMBAT: '战斗中', CLOSED: '已关闭'}[point.sceneMode];
    return [point.spaceName, mode || (point.spaceKind === 'WORLD' ? '世界节点' : '场景'), `${point.clockSecond} 秒`].join(' · ');
  }

  function create({endpoint, command}) {
    const form = byId('storage-open');
    const select = byId('storage-files');
    const open = form.querySelector('button[type="submit"]');
    const remove = byId('storage-delete');
    const fileDetail = byId('storage-file-detail');
    const sourceDetail = byId('storage-source-file');
    const runSavedDetail = byId('storage-run-saved-file');
    let files = new Map(), countByPrefix = new Map(), storage, userSelection;
    const keyLabel = key => countByPrefix.get(shortKey(key)) > 1 ? key : shortKey(key);
    const identity = file => `文件 ${keyLabel(file.fileKey)} · ${file.eventTail} 条记录`;
    const description = file => file.available
      ? [file.name, identity(file), saveTime(file), progress(file)].join(' · ')
      : `文件 ${keyLabel(file.fileKey)} · 文件损坏、不可读或版本不受支持`;

    function describeSave(element, label, key, count) {
      const tail = document.createElement('span');
      tail.className = 'save-records';
      tail.textContent = ` · ${count} 条记录`;
      element.replaceChildren(`${label} · ${keyLabel(key)}`, tail);
    }

    function setDownload(link, file, label) {
      link.hidden = !file;
      if (file) {
        link.href = endpoint + 'download?fileKey=' + encodeURIComponent(file.fileKey);
        if (link.id === 'storage-last-download') describeSave(link, label, file.fileKey, file.eventTail);
        else link.textContent = `${label} · ${identity(file)}`;
        link.title = `${file.fileKey} · ${file.eventTail} 条记录 · ${saveTime(file)}`;
      } else {
        link.replaceChildren();
        link.removeAttribute('href');
        link.removeAttribute('title');
      }
    }

    function selectedFile() {
      const file = files.get(select.value);
      return storage?.state === 'IDLE' && file?.available ? file : null;
    }

    function refreshSelection() {
      const file = selectedFile();
      open.disabled = remove.disabled = !file;
      setDownload(byId('storage-download'), file, '下载所选文件');
      if (file) {
        const last = storage.lastSavedFileAvailable && file.fileKey === storage.lastSavedFileKey;
        fileDetail.textContent = `${last ? '上次保存 · ' : ''}${description(file)}`;
      } else if (storage.state !== 'IDLE') {
        fileDetail.textContent = '请先处理未结束的战役。';
      } else if (storage.lastSavedFileKey && !storage.lastSavedFileAvailable) {
        const choice = Array.from(files.values()).some(candidate => candidate.available) ? '请选择存档。' : '没有可用存档。';
        fileDetail.textContent = `上次保存的文件 ${keyLabel(storage.lastSavedFileKey)} 已移除或不可用。${choice}`;
      } else if (!Array.from(files.values()).some(candidate => candidate.available)) {
        fileDetail.textContent = '没有可用存档。';
      } else {
        fileDetail.textContent = '请选择存档。';
      }
    }

    select.addEventListener('change', () => {
      userSelection = select.value;
      refreshSelection();
    });
    form.addEventListener('submit', event => {
      event.preventDefault();
      const file = selectedFile();
      if (file) command('open', {fileKey: [file.fileKey]});
    });
    remove.addEventListener('click', () => {
      const file = selectedFile();
      if (file && window.confirm(`永久删除“${description(file)}”？请先下载需要保留的副本。`))
        command('delete', {fileKey: [file.fileKey]});
    });

    function render(view, preferredFile) {
      if (storage?.state !== view.storage.state || preferredFile) userSelection = undefined;
      storage = view.storage;
      files = new Map(view.savedCampaigns.map(file => [file.fileKey, file]));
      countByPrefix = new Map();
      const known = new Set([...(storage.saveFiles || []), ...files.keys(),
        storage.lastSavedFileKey, storage.sourceFileKey, storage.runSavedFileKey].filter(Boolean));
      for (const key of known) {
        const prefix = shortKey(key);
        countByPrefix.set(prefix, (countByPrefix.get(prefix) || 0) + 1);
      }
      select.replaceChildren();
      if (files.size) select.append(new Option('请选择存档', ''));
      for (const file of files.values()) {
        const last = storage.lastSavedFileAvailable && file.fileKey === storage.lastSavedFileKey;
        // The native collapsed picker truncates long campaign names. Keep the distinguishing key first.
        const label = file.available
          ? [keyLabel(file.fileKey), last ? '上次保存' : null, file.name, `${file.eventTail} 条记录`, saveTime(file), progress(file)].filter(Boolean).join(' · ')
          : description(file);
        const option = new Option(label, file.fileKey);
        option.disabled = !file.available;
        select.append(option);
      }
      select.disabled = !files.size || storage.state !== 'IDLE';
      const candidate = preferredFile || userSelection ||
        (userSelection === undefined && storage.lastSavedFileAvailable ? storage.lastSavedFileKey : '');
      select.value = !select.disabled && files.get(candidate)?.available ? candidate : '';
      if (preferredFile && storage.state === 'IDLE') userSelection = select.value;
      refreshSelection();

      sourceDetail.hidden = !storage.sourceFileKey;
      if (storage.sourceFileKey) {
        describeSave(sourceDetail, '打开来源', storage.sourceFileKey, storage.sourceEventTail);
        sourceDetail.title = `${storage.sourceFileKey} · ${storage.sourceEventTail} 条记录`;
      } else {
        sourceDetail.replaceChildren();
        sourceDetail.removeAttribute('title');
      }
      const saved = storage.lastSavedFileAvailable ? files.get(storage.runSavedFileKey) : null;
      runSavedDetail.hidden = !storage.runSavedFileKey;
      const time = byId('storage-saved-time');
      time.classList.toggle('save-time', !!saved?.available);
      time.textContent = saved?.available ? ` · ${saveTime(saved)}`
        : storage.runSavedFileKey ? `最近保存 · ${keyLabel(storage.runSavedFileKey)}（不可用）` : '';
      setDownload(byId('storage-last-download'), saved?.available ? saved : null, '下载最新');
    }

    return {render};
  }

  window.DndHostSaveFiles = {create};
})();
