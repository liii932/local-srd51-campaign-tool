'use strict';
(() => {
  const usage = {
    help: 'help',
    actors: 'actors',
    check: 'check "角色名或 UUID" 属性 DC',
    move: 'move "当前行动者名或 UUID" X,Y',
    'end-turn': 'end-turn "当前行动者名或 UUID"',
    map: 'map'
  };

  function parse(source) {
    if ([...source].length > 256 || /[\u0000-\u001f\u007f-\u009f]/u.test(source))
      throw new Error('命令须在 256 个字符以内，且不能包含控制字符。');
    const input = source.trim();
    const words = [];
    let end = 0;
    // Double quotes allow spaces in exact names. Inside quotes only \" and \\ are escapes.
    for (const match of input.matchAll(/"((?:[^"\\]|\\["\\])*)"|([^\s"\\]+)/gu)) {
      if (words.length ? !/^\s+$/u.test(input.slice(end, match.index)) : match.index !== 0)
        throw new Error('请用空格分隔参数，含空格的角色名称须放入双引号。');
      const [, quoted, plain] = match;
      words.push((quoted === undefined ? plain : quoted.replace(/\\(["\\])/gu, '$1')).normalize('NFC'));
      end = match.index + match[0].length;
    }
    if (end !== input.length) throw new Error('请检查命令的双引号或转义。');
    const [name, ...args] = words;
    if (!name || !Object.hasOwn(usage, name)) throw new Error('请输入 help 查看可用命令。');
    const count = {check: 3, move: 2, 'end-turn': 1}[name] ?? 0;
    if (args.length !== count || args.some(arg => !arg.trim())) throw new Error(`用法 ${usage[name]}`);
    if (name === 'check' && !/^(?:[0-9]|[12][0-9]|30)$/u.test(args[2]))
      throw new Error('DC 须为 0–30 的整数。');
    return {name, args};
  }

  window.attachDmCommandLine = (form, run) => {
    const input = form.elements.command;
    const help = form.querySelector('#dm-command-help');
    const toggle = form.querySelector('#dm-command-help-toggle');
    const feedback = form.querySelector('#dm-command-feedback');
    const showHelp = open => {
      help.hidden = !open;
      toggle.setAttribute('aria-expanded', String(open));
    };
    let submitting = false;
    toggle.addEventListener('click', () => showHelp(help.hidden));
    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (submitting) return;
      const restoreFocus = document.activeElement === input;
      feedback.textContent = '';
      try {
        const command = parse(input.value);
        if (command.name === 'help') {
          showHelp(true);
          input.value = '';
          return;
        }
        submitting = true;
        feedback.textContent = '正在处理命令…';
        const outcome = await run(command);
        feedback.textContent = outcome || '命令未提交，请重新核对当前战役。';
        input.value = '';
      } catch (error) {
        feedback.textContent = error.message || '命令未完成，请检查当前战役。';
      } finally {
        submitting = false;
        if (restoreFocus && document.activeElement === document.body) input.focus();
      }
    });
    let scope;
    document.addEventListener('dnd:storage-view', event => {
      const next = event.detail.storage.runId;
      if (next !== scope) {
        scope = next;
        input.value = '';
        feedback.textContent = '';
        showHelp(false);
      }
    });
  };
})();
