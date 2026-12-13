'use strict';
(() => {
  const outputLimit = 100;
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

  window.attachDmCommandLine = (form, run, onOpen) => {
    const input = form.elements.command;
    const helpToggle = form.querySelector('#dm-command-help-toggle');
    const output = document.getElementById('dm-command-output');
    const outputToggle = document.getElementById('dm-command-output-toggle');
    const closeButton = document.getElementById('dm-command-output-close');
    const result = document.getElementById('dm-command-result');
    const help = document.getElementById('dm-command-help');
    const feedback = document.getElementById('dm-command-feedback');
    const notice = document.createElement('li');
    notice.className = 'is-notice';
    let submitting = false;
    let scope;

    function showOutput(open, showHelp = false) {
      if (open) onOpen();
      output.hidden = !open;
      help.hidden = !open || !showHelp;
      feedback.hidden = !help.hidden;
      outputToggle.setAttribute('aria-expanded', String(open));
      helpToggle.setAttribute('aria-expanded', String(open && showHelp));
      if (open) result.scrollTop = showHelp ? 0 : result.scrollHeight;
    }
    function closeOutput() {
      const returnFocus = output.contains(document.activeElement);
      showOutput(false);
      if (returnFocus) outputToggle.focus({preventScroll: true});
    }
    function showNotice(text) {
      notice.textContent = text;
      feedback.append(notice);
    }
    function appendOutput(text, isError = false, open = true, roll = '') {
      if (!scope) return;
      notice.remove();
      if (feedback.childElementCount >= outputLimit) feedback.firstElementChild.remove();
      const row = document.createElement('li');
      if (isError) row.className = 'is-error';
      row.textContent = text;
      if (roll) {
        const summary = document.createElement('span');
        summary.textContent = text;
        row.replaceChildren(summary);
        const details = document.createElement('details');
        const title = document.createElement('summary');
        title.textContent = '掷骰明细';
        details.append(title, document.createTextNode(roll));
        row.append(details);
      }
      feedback.append(row);
      if (open) showOutput(true);
      else if (!output.hidden && help.hidden) result.scrollTop = result.scrollHeight;
    }

    helpToggle.addEventListener('click', () => showOutput(help.hidden, true));
    outputToggle.addEventListener('click', () => {
      showOutput(output.hidden);
      if (!output.hidden) closeButton.focus({preventScroll: true});
    });
    closeButton.addEventListener('click', closeOutput);
    document.addEventListener('keydown', event => {
      if (event.key === 'Escape' && !output.hidden) {
        event.preventDefault();
        closeOutput();
      }
    });
    document.addEventListener('pointerdown', event => {
      if (!output.hidden && !form.contains(event.target) && !output.contains(event.target)
          && !outputToggle.contains(event.target)) showOutput(false);
    });
    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (submitting) return;
      const restoreFocus = document.activeElement === input;
      const submittedScope = scope;
      try {
        const command = parse(input.value);
        if (command.name === 'help') {
          showOutput(true, true);
          input.value = '';
          return;
        }
        submitting = true;
        if (command.name !== 'map') showNotice('正在处理命令…');
        showOutput(command.name !== 'map');
        const outcome = await run(command);
        if (submittedScope !== scope) return;
        if (!outcome) throw new Error('命令未提交，请重新核对当前战役。');
        appendOutput(outcome, false, false);
        input.value = '';
      } catch (error) {
        if (submittedScope !== scope) return;
        appendOutput(error.message || '命令未完成，请检查当前战役。', true);
      } finally {
        submitting = false;
        if (submittedScope === scope && restoreFocus && document.activeElement === document.body) input.focus();
      }
    });
    document.addEventListener('dnd:storage-view', event => {
      const {storage, campaign} = event.detail;
      const next = campaign ? `${storage.runId}:${campaign.campaignId}` : null;
      if (next !== scope) {
        scope = next;
        input.value = '';
        feedback.replaceChildren();
        showNotice('暂无命令输出。');
        showOutput(false);
      }
    });
    return {closeOutput, appendOutput};
  };
})();
