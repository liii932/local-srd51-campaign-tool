// Inline paths keep controls legible when the page is opened directly from disk.
(() => {
  'use strict';
  const paths = {
    new: 'M14 2H5v20h14V7Zm0 0v6h5M9 14h6m-3-3v6',
    open: 'M2 18V5h7l3 3h8v3M2 20l3-9h17l-3 9Z',
    save: 'M4 3h13l4 4v14H3V3Zm3 0v6h9V3M8 21v-8h8v8',
    restore: 'M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v6l4 2',
    undo: 'M9 4 3 10l6 6M4 10h10a7 7 0 0 1 7 7v2',
    redo: 'm15 4 6 6-6 6m5-6H10a7 7 0 0 0-7 7v2',
    check: 'm12 2 8 3v6c0 6-5 9-8 11-3-2-8-5-8-11V5Zm-4 9 3 3 5-6',
    export: 'M12 2v13m-5-5 5 5 5-5M3 15v6h18v-6',
    help: 'M12 2a10 10 0 1 0 .01 0M9 9a3 3 0 1 1 4 3q-1 .5-1 2m0 3h.01',
    layers: 'm12 2 10 5-10 5L2 7Zm-10 10 10 5 10-5M2 17l10 5 10-5',
    collapse: 'M3 4h18v16H3Zm6 0v16m7-11-3 3 3 3',
    expand: 'M3 4h18v16H3Zm12 0v16M8 9l3 3-3 3',
    sliders: 'M3 6h5m4 0h9M3 18h9m4 0h5M3 12h11m4 0h3M8 4v4h4V4Zm6 6v4h4v-4Zm-2 6v4h4v-4Z',
    world: 'm2 5 7-3 6 3 7-3v17l-7 3-6-3-7 3ZM9 2v17m6-14v17',
    grid: 'M3 3h18v18H3Zm0 6h18M3 15h18M9 3v18m6-18v18',
    plus: 'M5 12h14M12 5v14', minus: 'M5 12h14',
    fit: 'M8 3H3v5m13-5h5v5M3 16v5h5m8 0h5v-5M8 8h8v8H8Z',
    down: 'm6 9 6 6 6-6', next: 'm9 6 6 6-6 6',
    code: 'm7 6-6 6 6 6m10-12 6 6-6 6M14 3l-4 18',
    pack: 'M6 3h13v18H6q-3 0-3-3V6q0-3 3-3Zm-3 15q0-3 3-3h13M8 3v12m3-7h5',
    nodes: 'M12 22S4 14 4 9a8 8 0 1 1 16 0c0 5-8 13-8 13Zm0-16a3 3 0 1 0 .01 0',
    links: 'M5 15a3 3 0 1 0 .01 0M19 3a3 3 0 1 0 .01 0M8 18h10a3 3 0 0 0 0-6H6a3 3 0 0 1 0-6h10',
    scenes: 'M3 3h18v18H3Zm0 8h8v10m0-6h10M15 3v7h6',
    characters: 'M12 3a4 4 0 1 0 .01 0M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2Z',
    monsters: 'M6 16a8 8 0 0 1-3-6 9 8 0 1 1 18 0 8 8 0 0 1-3 6v5H6Zm4 2v3m4-3v3M9 10a1.5 1.5 0 1 0 .01 0M15 10a1.5 1.5 0 1 0 .01 0',
    cell: 'M4 22V3m0 1c6-5 10 5 16 0v10c-6 5-10-5-16 0',
    select: 'm4 3 17 8-8 2-2 8Z', pan: 'M7 12V6a1.6 1.6 0 0 1 3.2 0v5-7a1.6 1.6 0 0 1 3.2 0v7-6a1.6 1.6 0 0 1 3.2 0v7-4a1.6 1.6 0 0 1 3.2 0v7q0 4-3 6H9l-6-8q-1-4 2-3Z',
    hide: 'M12 3 5 12h3l-5 6h18l-5-6h3Zm0 15v4',
    block: 'M2 3l20 18M3 10l-1 2q6 9 14 6M8 6q8-3 14 6l-3 4m-9-6a3 3 0 0 0 4 4',
    cover: 'M3 5h18v14H3Zm0 7h18M9 5v7m6 0v7',
    exit: 'M12 3H4v18h8M9 12h13m-5-5 5 5-5 5',
    erase: 'm3 14 11-11 7 7-11 11H9Zm5-5 7 7m-5 5h12',
    copy: 'M9 9h12v12H9Zm6-4V3H3v12h2',
    remove: 'M3 6h18M9 6V3h6v3M6 6l1 15h10l1-15m-8 4v7m4-7v7',
    locate: 'M12 4a8 8 0 1 0 .01 0M12 1v6m0 10v6M1 12h6m10 0h6',
    ok: 'M12 2a10 10 0 1 0 .01 0M7 12l3 3 7-7',
    warning: 'M12 3 1 21h22ZM12 9v5m0 3h.01',
    error: 'M12 2a10 10 0 1 0 .01 0M12 7v6m0 4h.01',
    file: 'M6 2h8l5 5v15H5V2Zm8 0v6h5M9 12h6m-6 4h6'
  };
  globalThis.packIcon = name => '<svg class="icon" aria-hidden="true" viewBox="0 0 24 24"><path d="' + paths[name] + '"/></svg>';
  document.querySelectorAll('i[data-icon]').forEach(el => { el.outerHTML = packIcon(el.dataset.icon); });
})();
