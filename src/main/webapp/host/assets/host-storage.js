'use strict';
(() => {
  const endpoint = '/api/host/storage/';
  const byId = id => document.getElementById(id);
  let view = null;
  let busy = false;
  let commandBlock = '';
  const savedFiles = window.DndHostSaveFiles.create({endpoint, command});
  let manualSelected = null;
  let workspaceScope;
  let characterBrowserKey = null;
  let characterBrowserIndex = 0;
  let campaignLogScroll = null;
  let logRequest = null, logCursors = [0], logOlder = 0;
  let combatMapDraft = null;
  let movementOwner = null, localMoveOwner = null;
  let library = null;
  let libraryBusy = false;
  let reviewedRule = null;
  let selectedRules = [];
  let previewedRules = null;
  let namedSubjects = new Map();
  let namedSpaces = new Map();
  const messages = {
    STORAGE_ROOT_INVALID: '存储目录配置无效，请检查运行账号使用的绝对路径。',
    STORAGE_ROOT_IN_USE: '另一个实例正在使用此存储目录。',
    STORAGE_UNAVAILABLE: '战役存储暂不可用，请检查应用配置。',
    RUN_EXISTS: '已有战役，请先保存并结束当前战役。',
    RESIDUAL_RUN_EXISTS: '有未结束的战役，请先恢复。',
    RESIDUAL_RUN: '有未结束的战役，请先恢复。',
    PREPARATION_INCOMPLETE: '本次准备尚未保存完整输入，无法恢复；请精确放弃所选残留后重新创建或打开。',
    STORAGE_INTEGRITY: '战役材料未通过一致性核验，现有文件和运行已保留。请检查存储材料。',
    FILE_CONFLICT: '这个文件身份已经存在，或暂存材料不一致。现有文件已保留。',
    INVALID_FILE: '文件或字段未通过完整校验，请检查所选文件和输入。',
    INVALID_CAMPAIGN_PACK: '战役包格式或预设内容无效，请检查文件。',
    CAMPAIGN_PACK_UNAVAILABLE: '所选内置战役包不可用。',
    INVALID_DOMAIN_DOCUMENT: '操作字段与当前支持的规则不符，请检查选择。',
    RULE_LIBRARY_COMMIT_UNKNOWN: '规则库提交结果未知，请查证原操作。',
    RULE_LIBRARY_BLOCKED: '规则库已有待查证的写入。',
    RULE_LIBRARY_UNAVAILABLE: '暂时无法读取本机规则库。',
    RULE_PACKAGE_MISSING: '缺少所需规则原包，请导入准确版本。',
    RULE_PACKAGE_NOT_ACCEPTED: '所需准确规则版本尚未在本机接受。',
    RULE_PACKAGE_CORRUPT: '本机原包未通过完整性校验。',
    RULE_PACKAGE_IDENTITY_CONFLICT: '本机同版本已绑定其他原包。',
    RULE_PACKAGE_INVALID: '规则 ZIP 未通过严格校验。',
    BUNDLED_RULES_UNAVAILABLE: '应用交付的规则原包不可用。',
    RULE_COMPOSITION_UNSUPPORTED: '组合声明超出当前应用支持的规则范围。',
    RULE_COMPOSITION_MISMATCH: '本机原包组合与战役冻结材料不同。',
    RULE_MEMBER_MISMATCH: '本机规则包与所需准确版本不同。',
    DOMAIN_INVALID: '此操作不满足当前规则或状态，请检查角色、装备与待处理行动。',
    STALE_FOCUS: '执行焦点已变化。请同步并重新选择当前行动。',
    STALE_POSITION: '角色的安置已变化，请同步后重新选择格位。',
    SPACE_FROZEN: '该主体所在的空间已冻结。先切换执行焦点。',
    SUBJECT_UNPLACED: '请先在世界节点安置该主体。',
    GROUP_CHECK_WORLD_REQUIRED: '请将团队属性检定所在的世界节点设为执行焦点。',
    GROUP_CHECK_DUPLICATE_PARTICIPANT: '团队属性检定中每名角色只能选择一次。',
    GROUP_CHECK_RULE_UNSUPPORTED: '请选择当前战役的检定规则。',
    CONTEST_CHECK_WORLD_REQUIRED: '请将对抗所在的世界节点设为执行焦点。',
    CONTEST_CHECK_DUPLICATE_PARTICIPANT: '发起方与应对方须为不同角色。',
    CONTEST_CHECK_RULE_UNSUPPORTED: '请选择当前战役的检定规则。',
    SCENE_FOCUS_REQUIRED: '请先将局部场景设为执行焦点。',
    RULE_SCENE_OWNER_REQUIRED: '请使用当前规则场景允许的动作。',
    ACTION_FLOW_BUSY: '请先继续结算当前待处理行动。',
    ACTION_FLOW_LIMIT_EXCEEDED: '当前行动已达到可处理的步骤上限。',
    ACTION_FLOW_RESERVATION_INSUFFICIENT: '当前行动没有足够的结算空间，请先完成待处理行动。',
    S2_COMBAT_REQUIRED: '请先开始战斗。',
    S2_COMBAT_CHARACTER_NOT_FOUND: '找不到所选参战者，请重新选择。',
    S2_HEALTH_DEAD: '所选生物已经死亡。',
    S2_MONSTER_ACTION_UNSUPPORTED: '请从怪物动作表单选择可用的攻击。',
    S2_COMBAT_ACTION_UNAVAILABLE: '本回合没有剩余普通动作。',
    S2_COMBAT_ACTOR_INACTIVE: '当前行动者无法行动。',
    S2_COMBAT_NOT_CURRENT_TURN: '尚未轮到所选行动者。',
    S2_COMBAT_TARGET: '请选择当前场景中的敌对目标。',
    S2_COMBAT_TARGET_UNKNOWN: '当前行动者无法确定目标位置。',
    S2_COMBAT_OUT_OF_REACH: '目标超出近战触及范围。',
    S2_COMBAT_OUT_OF_RANGE: '目标超出射程。',
    S2_COMBAT_TOTAL_COVER: '目标受到全掩护。',
    S2_COMBAT_AMMUNITION_UNAVAILABLE: '没有可用的弹药。',
    S2_COMBAT_WEAPON_NOT_PREPARED: '所选物品不是可用的持用武器，请核对装备和持用方式。',
    S2_EQUIPMENT_ON_GROUND: '掉落的物品须在场景中取回。',
    S2_EXPLORATION_DROPPED_ITEM_UNAVAILABLE: '所选角色在本场景没有这件待取回物品。',
    S2_EXPLORATION_DROPPED_ITEM_PRONE: '请先让角色起身。',
    S2_EXPLORATION_DROPPED_ITEM_WRONG_CELL: '请先让角色移动到物品的掉落格。',
    SCENE_GRID_BOUNDS: '所选格位超出场景范围。',
    SCENE_CELL_OCCUPIED: '所选格位已有主体。',
    SPACE_ANCHOR_MISMATCH: '先回到目标场景所属的世界节点，再安排入场。',
    SCENE_PATH_INVALID: '路径须使用相邻空格。',
    SPACE_OBLIGATION_PENDING: '请先结清本次转移涉及的场景、行动或持续义务。',
    S2_SCENE_OBLIGATIONS_PENDING: '请核对转场表单列出的场景义务。',
    WORLD_ROUTE_INVALID: '目的节点须从出发节点沿有效有向路线到达。',
    S2_CHARACTER_CAPACITY: '角色历史余量不足。请先取回掉落物并保存，避免继续增加个人事件。',
    S2_COMBAT_CAPACITY: '角色或场景历史余量不足。请先处理待决行动、停战或离场，并保存当前进度。',
    S2_COMBAT_TIME_CAPACITY: '场景或个人时钟余量不足。请缩短时间跨度，或先保存当前进度。',
    CAPACITY: '相关记录已达容量上限。请先保存当前进度。',
    SAVE_CAPACITY: '此操作会超出完整存档的字节或 JSON 节点上限。可在战役记录中查看用量。',
    REPLAY_CAPACITY: '本卷派生量或大记录的额外用量将超出上限。保存与重开会保留全部历史和用量。',
    HANDOFF_CAPACITY: '此操作会占用停战、取物、离场或回访所需的余量。当前进度已保留，可在战役记录中查看用量。',
    DOMAIN_REJECTED: '此操作不满足当前规则或状态，请检查角色、装备、轮次与待处理行动。',
    SCENE_ACTIVE: '请通过当前战斗或探索场景处理这项操作，关闭场景后再修改队伍与位置。',
    STALE_COMBAT: '战斗已更新，本次行动没有提交。',
    INACTIVE_ROSTER: '请先恢复所有离队角色，再开始共享场景。',
    ROSTER_ALREADY_STARTED: '时间已经开始推进，当前模型需要先创建完整队伍。',
    CLEANUP_BLOCKED: '清理尚未完成。未知文件或链接已保留，请检查存储目录。',
    RUN_DISCARDED: '这个运行已经开始放弃，请继续“放弃未保存进度”。',
    RUN_NOT_FOUND: '所选未结束战役已经不存在，请重新读取。',
    RUN_LOCKED: '这个未结束战役仍有其他进程使用，请先关闭对应进程。',
    STALE_EPOCH: '页面权限已经过期，本次操作没有提交。',
    STALE_VERSION: '战役已更新，本次操作没有提交。',
    STALE_REVISION: '战役已更新，本次操作没有提交。',
    STALE_CHARACTER: '角色已更新，本次操作没有提交。',
    RULE_NOT_SELECTED: '此战役没有选用所需规则。',
    RUN_BLOCKED: '当前战役需要恢复，请使用恢复战役继续。',
    SAVE_PENDING: '上次保存尚未完成，请恢复当前战役。',
    IDEMPOTENCY_CONFLICT: '本次操作与已接受的操作不一致，请刷新后重试。',
    INVALID_REQUEST: '请检查输入和操作字段，必要时刷新后重试。'
  };
  const message = text => { byId('storage-message').textContent = commandBlock || text; };
  function blockCommands(feedback, failure) {
    commandBlock = feedback;
    message(feedback);
    if (failure) console.error('工作台状态更新失败', failure.cause || failure);
    // Keep the log, its paging controls and the panel tabs available for verification.
    for (const button of document.querySelectorAll('#storage-idle button, #campaign-operations button, #domain-combat-controls button, #storage-domain button'))
      button.disabled = true;
    for (const receipt of document.querySelectorAll('.action-receipt')) receipt.remove();
    return {feedback};
  }
  function setBusy(value, text) {
    busy = value;
    byId('storage-workspace').disabled = value;
    byId('storage-workspace').setAttribute('aria-busy', String(value));
    byId('rule-library-controls').disabled = value || libraryBusy;
    byId('storage-message').classList.toggle('is-busy', value);
    if (text) message(text);
  }
  const progressMessage = action => ({create: '正在准备战役与首份完整保存…', open: '正在核验并打开战役…', recover: '正在核验并恢复未结束战役…',
    save: '正在保存完整战役文件…', end: '正在保存并结束战役…',
    import: '正在核验并导入完整战役…', delete: '正在删除所选保存文件…', discard: '正在放弃所选未结束运行…',
    domain: '正在提交行动并读取结果…', 'pack-load': '正在加载内置战役包…', 'pack-upload': '正在核验并加载战役包…'})[action] || '正在处理操作…';
  function options(select, items, label) {
    const selected = new Set(Array.from(select.selectedOptions, option => option.value));
    select.replaceChildren();
    if (!select.multiple && (select.hasAttribute('data-placeholder') || select.hasAttribute('data-optional'))) {
      const empty = document.createElement('option'); empty.value = ''; empty.textContent = select.dataset.placeholder ?? '未选择'; select.append(empty);
    }
    for (const [index, item] of items.entries()) {
      const option = document.createElement('option'); option.value = item;
      option.textContent = label(item, index); option.selected = selected.has(item); select.append(option);
    }
  }
  function openCampaignLog() {
    const overlay = byId('campaign-log-overlay');
    if (!view?.campaign || !overlay.hidden) return;
    closeCommandOutput();
    const center = byId('workspace-center-scroll');
    campaignLogScroll = {top: center.scrollTop, left: center.scrollLeft};
    center.inert = true;
    byId('campaign-operations').inert = true;
    byId('domain-combat-controls').inert = true;
    byId('domain-combat-map').inert = true;
    overlay.hidden = false;
    byId('campaign-log-toggle').setAttribute('aria-expanded', 'true');
    loadHistory();
    byId('campaign-log-close').focus({preventScroll: true});
  }
  function closeCampaignLog(restoreFocus = true) {
    const overlay = byId('campaign-log-overlay');
    if (overlay.hidden) return;
    const center = byId('workspace-center-scroll');
    overlay.hidden = true;
    clearHistory();
    byId('campaign-log-toggle').setAttribute('aria-expanded', 'false');
    center.inert = false;
    byId('campaign-operations').inert = false;
    byId('domain-combat-controls').inert = false;
    byId('domain-combat-map').inert = false;
    if (campaignLogScroll) {
      center.scrollTop = campaignLogScroll.top;
      center.scrollLeft = campaignLogScroll.left;
    }
    campaignLogScroll = null;
    if (restoreFocus) byId('campaign-log-toggle').focus({preventScroll: true});
  }
  function render(preferredFile = null) {
    const active = view.campaign !== null;
    const scope = active ? `${view.storage.runId}:${view.campaign.campaignId}` : null;
    let manualCheckDraft = null;
    if (scope !== workspaceScope) {
      resetMovementDraft();
      byId('domain-space-move').elements.path.value = '';
      for (const receipt of document.querySelectorAll('.action-receipt')) receipt.remove();
      byId('domain-note').reset();
      byId('domain-note-feedback').textContent = '';
      byId('domain-check').reset();
      manualCheckDraft = resetManualCheck(workspaceScope === undefined ? scope : null);
      const creation = byId('domain-create').elements;
      creation.skillKeys.selectedIndex = -1;
      creation.expertiseKeys.selectedIndex = -1;
      byId('domain-group-check').reset();
      byId('domain-contest-check').reset();
      workspaceScope = scope;
      characterBrowserKey = null;
      characterBrowserIndex = 0;
      closeCampaignLog(false);
      byId('domain-opening').close();
      showCampaignNotes(false);
    }
    refreshDisplayNames();
    document.dispatchEvent(new CustomEvent('dnd:storage-view', {detail: view}));
    byId('storage-idle').hidden = active;
    byId('storage-active').hidden = !active;
    byId('campaign-log-entry').hidden = !active;
    const recoverable = [...view.storage.residualRunIds];
    if (!active && view.storage.runId && !recoverable.includes(view.storage.runId)) recoverable.push(view.storage.runId);
    savedFiles.render(view, preferredFile);
    options(byId('storage-residuals'), recoverable, (_, i) => `未结束战役 ${i + 1}`);
    byId('storage-recover').querySelector('button').disabled = recoverable.length === 0;
    refreshCreateButton();
    byId('storage-import').querySelector('button').disabled = view.storage.state !== 'IDLE';
    byId('storage-discard').disabled = recoverable.length === 0;
    if (!active) {
      byId('domain-combat-controls').hidden = true;
      clearHistory();
      delete byId('storage-history').dataset.eventTail;
      renderCharacterBrowser();
      return;
    }
    const campaign = view.campaign;
    const title = byId('storage-campaign-name');
    title.textContent = title.title = campaign.name;
    renderDomain(campaign.domain);
    if (manualCheckDraft) restoreManualCheckDraft(manualCheckDraft);
  }
  const abilities = ['strength', 'dexterity', 'constitution', 'intelligence', 'wisdom', 'charisma'];
  const abilityNames = ['力量', '敏捷', '体质', '智力', '感知', '魅力'];
  const abilityName = key => abilityNames[abilities.indexOf(key.slice(8))];
  const battleStatus = value => ({ACTIVE: '战斗中', EXPLORATION: '探索', ENDED: '已关闭'})[value] || '场景';
  const locationName = value => ({CARRIED: '携带', WORN: '穿戴', MAIN_HAND: '主手', OFF_HAND: '副手', BOTH_HANDS: '双手', GROUND: '地面'})[value] || value;
  const ruleCategory = value => ({'character.class': '职业', 'character.class_progression': '职业成长', 'character.race': '种族', 'character.subrace': '亚种', 'character.subrace_hit_points': '亚种生命值', 'character.background': '背景',
    'character.subclass': '子职', 'character.feature': '职业特性', 'character.feat': '专长', 'character.resource': '资源', 'character.proficiency': '熟练',
    'character.language': '语言', 'character.tool': '工具', 'character.rest': '休息', 'equipment.item': '装备', 'adventure.check': '检定', 'adventure.health': '健康',
    'adventure.vital_effect': 'DM 生命效果', 'adventure.combat': '战斗', 'equipment.weapon_attack': '武器攻击', 'adventure.movement': '移动', 'adventure.spell': '法术',
    'character.spellcasting': '施法', 'character.wizard_spellcasting': '法师施法', 'character.class_cantrips': '职业戏法',
    'catalog.language_set': '语言选项', 'catalog.tool_set': '工具选项', 'catalog.proficiency_set': '熟练选项',
    'adventure.environment': '环境', 'adventure.monster': '怪物'})[value] || '规则资料';
  const domain = () => view?.campaign?.domain;
  const roster = () => domain()?.characters || [];
  const manualData = () => domain()?.manual;
  const manualCards = () => (manualData()?.characters || []).map(history => history.current);
  const allPeople = () => [...roster(), ...manualCards()];
  const selectedCharacter = form => roster().find(character => character.id === form.elements.characterId.value);
  const catalog = () => domain()?.rules?.catalog || [];
  const ruleValue = rule => `${rule.moduleKey}/${rule.type || rule.ruleType}/${rule.key || rule.ruleKey}`;
  const ruleFromValue = value => catalog().find(rule => ruleValue(rule) === value);
  function typedRule(value) {
    const rule = typeof value === 'string' ? ruleFromValue(value) : value;
    return rule ? {type: 'rule.RuleIdentity', moduleKey: rule.moduleKey, ruleType: rule.ruleType || rule.type, ruleKey: rule.ruleKey || rule.key} : null;
  }
  const typedEntry = entry => ({type: 'rule.EntryIdentity', rule: typedRule(entry.rule),
    moduleKey: entry.moduleKey, collectionKey: entry.collectionKey, entryKey: entry.entryKey});
  const entryValue = entry => JSON.stringify([ruleValue(entry.rule), entry.moduleKey, entry.collectionKey, entry.entryKey]);
  const monsterAttacks = identity => identity ? ruleFromValue(ruleValue(identity))?.monsterAttacks || [] : [];
  const monsterAttackName = action => monsterAttacks(action.rule)
    .find(choice => entryValue(choice.action) === entryValue(action))?.name || action.entryKey;
  const monsterAttackInput = action => ({type: 'scene.MonsterAttackInput', action: typedEntry(action)});
  function ruleName(identity) {
    if (!identity) return '无';
    const found = catalog().find(rule => rule.moduleKey === identity.moduleKey && (rule.type || rule.ruleType) === identity.ruleType && (rule.key || rule.ruleKey) === identity.ruleKey);
    return found?.name || identity.ruleKey;
  }
  function displayNames(entities, creationNumbers) {
    const counts = new Map();
    for (const {name} of entities) counts.set(name, (counts.get(name) || 0) + 1);
    return new Map(entities.map(({id, name}) => {
      const number = creationNumbers.get(id);
      return [id, counts.get(name) > 1 && number != null ? `${name} #${number}` : name];
    }));
  }
  function refreshDisplayNames() {
    const state = domain();
    const creationNumbers = new Map(Object.entries(state?.creationNumbers || {}));
    namedSubjects = displayNames([...allPeople(), ...(state?.space.monsters || [])], creationNumbers);
    namedSpaces = displayNames([...(state?.nodes || []), ...(state?.space.scenes || [])], creationNumbers);
  }
  const personName = id => namedSubjects.get(id) || '生物';
  function text(parent, tag, value, className) {
    const element = document.createElement(tag); element.textContent = value;
    if (className) element.className = className;
    parent.append(element); return element;
  }
  function table(parent, headings, rows) {
    const wrapper = document.createElement('div'); wrapper.className = 'table-scroll';
    const element = document.createElement('table'), head = document.createElement('thead'), heading = document.createElement('tr');
    headings.forEach(value => text(heading, 'th', value)); head.append(heading); element.append(head);
    const body = document.createElement('tbody');
    rows.forEach(values => { const row = document.createElement('tr'); values.forEach(value => text(row, 'td', String(value ?? '—'))); body.append(row); });
    element.append(body); wrapper.append(element); parent.append(wrapper);
  }
  function refreshRuleChoices() {
    for (const select of document.querySelectorAll('[data-rules]')) {
      if (select === byId('domain-check').elements.proficiency) continue;
      const types = select.dataset.rules.split(',');
      const entries = catalog().filter(rule => {
        if (!rule.enabled || !types.includes(rule.type)) return false;
        if (select.form.id === 'domain-create') return rule.creationChoice;
        if (select.form.id === 'domain-spellbook' && select.name !== 'castingRule') return rule.spellbookChoice;
        if (select.name === 'spell' && rule.cantripClasses?.length) return false;
        if (select.form.id === 'domain-resource') return rule.directResourceSpend;
        return rule.executable;
      });
      if (select.name === 'raceKey') entries.sort((a, b) => Number(b.key === 'race.human') - Number(a.key === 'race.human'));
      options(select, entries.map(ruleValue), value => ruleFromValue(value).name || ruleFromValue(value).key);
    }
    for (const select of document.querySelectorAll('.ability-choice')) options(select, abilities.map(key => 'ability.' + key), abilityName);
    for (const select of document.querySelectorAll('.domain-character')) {
      const form = select.form?.id;
      const people = form === 'domain-item' ? allPeople() : roster();
      const eligible = people.filter(character => form === 'domain-check' || form === 'domain-rest' || form === 'domain-resource' || form === 'domain-health'
        ? character.active && inFocus(character.id) : !placeFor(character.id) || inFocus(character.id));
      options(select, eligible.map(character => character.id), personName);
    }
    for (const select of document.querySelectorAll('.node-choice')) options(select, (domain().nodes || []).map(node => node.id), id => spaceName({kind: 'WORLD', id}));
    refreshCreationSubraces();
    refreshCreationClassChoices();
    refreshCheckAvailability();
    refreshCharacterChoices();
    refreshCheckAbility();
    refreshCheckAbility(byId('domain-group-check'));
    refreshContestCheckAbilities();
  }
  function refreshCreationSubraces() {
    const {raceKey, subraceKey} = byId('domain-create').elements;
    const choices = catalog().filter(rule => rule.type === 'character.subrace' && rule.creationChoice &&
      rule.parentRace && ruleValue(rule.parentRace) === raceKey.value);
    options(subraceKey, choices.map(ruleValue), value => ruleFromValue(value).name);
    subraceKey.disabled = choices.length === 0;
    subraceKey.parentElement.hidden = subraceKey.disabled;
  }
  function refreshCreationClassChoices() {
    const fields = byId('domain-create').elements;
    const owner = ruleFromValue(fields.classKey.value);
    const styles = catalog().filter(rule => rule.fightingStyleClass && ruleValue(rule.fightingStyleClass) === fields.classKey.value);
    const style = fields.fightingStyleKey;
    options(style, styles.map(ruleValue), value => ruleFromValue(value).name);
    style.disabled = styles.length === 0;
    style.parentElement.hidden = style.disabled;
    chooseCantrips(fields.cantripKeys, owner, owner?.cantripCounts?.[0] || 0, [], '已知戏法', 'create');
    refreshRogueChoices();
  }
  function refreshRogueChoices() {
    const {classKey, skillKeys, expertiseKeys} = byId('domain-create').elements;
    const rogue = domain()?.rules?.rogueCreation;
    const active = rogue && ruleValue(rogue.owner) === classKey.value;
    function update(select, values, count) {
      const scope = JSON.stringify([workspaceScope, values]);
      if (scope !== select.dataset.scope) {
        options(select, values, value => ruleFromValue(value).name);
        select.dataset.scope = scope;
      }
      select.disabled = !active;
      select.parentElement.hidden = !active;
      select.setCustomValidity(active && select.selectedOptions.length !== count ? `请选择 ${count} 项。` : '');
    }
    update(skillKeys, active ? rogue.skillOptions.map(ruleValue) : [], 4);
    const selected = Array.from(skillKeys.selectedOptions, option => option.value);
    update(expertiseKeys, active ? [...new Set([...selected, ...rogue.fixedSkills.map(ruleValue), ruleValue(rogue.thievesTools)])] : [], 2);
  }
  function refreshGrowthCantrips() {
    const form = byId('domain-growth'), character = selectedCharacter(form);
    const owner = ruleFromValue(form.elements.class.value);
    const level = character?.state.classes.find(entry => ruleValue(entry.characterClass) === form.elements.class.value)?.level || 0;
    const known = (character?.state.knownCantrips || []).filter(entry => ruleValue(entry.characterClass) === form.elements.class.value)
      .map(entry => ruleValue(entry.spell));
    const count = character ? Math.max(0, (owner?.cantripCounts?.[level] || 0) - known.length) : 0;
    chooseCantrips(form.elements.newCantrips, owner, count, known, '新学戏法', character?.id);
  }
  function chooseCantrips(select, owner, count, known, label, subject) {
    select.disabled = count === 0;
    select.parentElement.hidden = select.disabled;
    const scope = JSON.stringify([workspaceScope, subject, owner?.key, count, known]);
    if (select.dataset.scope === scope) return;
    select.dataset.scope = scope;
    select.dataset.count = String(count);
    select.replaceChildren();
    select.setCustomValidity('');
    if (!count) return;
    select.parentElement.querySelector('span').textContent = `${label}（选 ${count} 项）`;
    const pool = catalog().filter(rule => rule.enabled && rule.cantripClasses?.includes(owner.key) && !known.includes(ruleValue(rule)));
    const defaults = pool.filter(rule => rule.defaultCantripClasses.includes(owner.key));
    const chosen = new Set([...defaults, ...pool.filter(rule => !defaults.includes(rule))].slice(0, count).map(ruleValue));
    for (const rule of pool) {
      const option = new Option(rule.name + (rule.executable ? '（可施放）' : '（仅记录）'), ruleValue(rule));
      option.selected = chosen.has(option.value);
      select.add(option);
    }
    validateCantripCount(select);
  }
  function validateCantripCount(select) {
    const count = Number(select.dataset.count);
    select.setCustomValidity(!select.disabled && select.selectedOptions.length !== count ? `请选择 ${count} 项戏法。` : '');
  }
  function refreshCheckAbility(form = byId('domain-check'), fields = form.elements) {
    const individual = form.id === 'domain-check';
    const kind = fields.kind.value;
    const skill = kind === 'SKILL', tool = kind === 'TOOL';
    const entries = catalog().filter(rule => rule.enabled && rule.executable
      && (skill && rule.type === 'character.proficiency' && rule.category === 'SKILL' || tool && rule.type === 'character.tool'));
    const proficiency = fields.proficiency;
    options(proficiency, entries.map(ruleValue), value => ruleFromValue(value).name);
    proficiency.disabled = !skill && !tool;
    proficiency.required = skill || tool;
    if (!individual) proficiency.closest('label').hidden = !skill;
    const ability = fields.ability;
    const selectedSkill = skill ? ruleFromValue(proficiency.value) : null;
    const mayChoose = selectedSkill && ruleFromValue(form.elements.rule.value)?.allowAlternateSkillAbility === true;
    const selection = selectedSkill ? `${workspaceScope}/${proficiency.value}` : '';
    if (skill && (!mayChoose || selection !== ability.dataset.skillSelection)) ability.value = selectedSkill?.abilityKey || '';
    ability.dataset.skillSelection = selection;
    ability.disabled = skill && !mayChoose;
    const hint = ability.closest('label').querySelector('small');
    hint.hidden = !mayChoose;
    hint.textContent = mayChoose ? `该技能的默认属性为${abilityName(selectedSkill.abilityKey)}。` : '';
    if (individual) refreshCheckSubject();
  }
  function refreshContestCheckAbilities() {
    const form = byId('domain-contest-check');
    for (const side of form.querySelectorAll('[data-contest-side]')) refreshCheckAbility(form, side.elements);
  }
  function refreshCheckSubject() {
    const form = byId('domain-check');
    const history = form.elements.kind.value === 'SKILL'
      && form.elements.proficiency.value === 'srd51_runtime/character.proficiency/proficiency.skill.history'
      && form.elements.ability.value === 'ability.intelligence';
    const subject = form.elements.subject;
    subject.disabled = !history;
    subject.parentElement.hidden = !history;
    if (!history) subject.value = 'GENERAL';
  }
  function refreshCheckAvailability() {
    const {kind, resolution, withEffects} = byId('domain-check').elements;
    const battle = focusedBattle(), restricted = Boolean(battle);
    kind.querySelector('option[value="TOOL"]').disabled = restricted;
    resolution.querySelector('option[value="PASSIVE_CHECK_RESOLVED"]').disabled = restricted;
    withEffects.disabled = restricted;
    if (restricted && kind.value === 'TOOL') kind.value = 'ABILITY';
    if (restricted && resolution.value === 'PASSIVE_CHECK_RESOLVED') resolution.value = 'CHECK_RESOLVED';
    const blocked = checkBlock(battle);
    const note = byId('check-availability');
    note.textContent = blocked || (restricted ? '当前规则场景可掷属性或技能检定。' : '');
    note.hidden = !note.textContent;
    const submit = byId('check-submit');
    submit.disabled = Boolean(blocked);
    submit.textContent = resolution.value === 'PASSIVE_CHECK_RESOLVED' ? '结算被动检定' : '服务器掷骰检定';
  }
  function refreshCharacterChoices() {
    for (const form of document.querySelectorAll('#storage-domain form')) {
      const character = form.elements.characterId ? allPeople().find(character => character.id === form.elements.characterId.value) : roster().find(item => item.id === form.elements.actorId?.value);
      const equipment = character?.state?.equipment || [];
      for (const select of form.querySelectorAll('.equipment-choice')) options(select, equipment.map(item => item.itemId), id => {
        const item = equipment.find(item => item.itemId === id); return `${ruleName(item.item)} · ${locationName(item.location)}`;
      });
      const items = (domain()?.items || []).filter(item => item.characterId === character?.id);
      for (const select of form.querySelectorAll('.world-item-choice')) options(select, items.map(item => item.id), id => {
        const item = items.find(item => item.id === id); return `${item.name} × ${item.quantity}`;
      });
      if (form.id === 'domain-profile' && character) { form.elements.name.value = character.name; form.elements.kind.value = character.kind; form.elements.active.checked = character.active; }
      if (form.id === 'domain-monster') refreshMonsterForm(form);
    }
    refreshCheckBranches();
    refreshArcaneRecovery();
    refreshGrowthCantrips();
  }
  function monsterOperationBlock(battle, monster, history, kind, rest) {
    if (!monster) return '请先在当前场景中安置怪物。';
    if (pendingIn(battle.combatId)) return '请先完成等待中的反应或行动结算。';
    const name = personName(monster.monsterId);
    if (monster.hitPoints === 0) return `${name}当前无法行动。`;
    if (kind === 'BEGIN_MONSTER_REST' || kind === 'COMPLETE_MONSTER_REST') {
      if (battle.status !== 'EXPLORATION') return '怪物只能在探索时休息。';
      if (kind === 'BEGIN_MONSTER_REST' && (rest || monster.turned)) return '该怪物当前无法开始休息。';
      if (kind === 'COMPLETE_MONSTER_REST' && !rest) return '该怪物没有进行中的休息。';
      return '';
    }
    if (monster.disposition === 'CAPTURED') return `${name}正被看押，无法参战。`;
    if (battle.status !== 'ACTIVE') return '请先开始战斗。';
    const active = currentTurnActor(battle);
    if (!active) return '当前没有行动者。';
    if (active !== monster.monsterId) return `当前轮到${personName(active)}行动。请等待${name}的回合。`;
    if (monster.turned) return `${name}正受到驱散影响，无法攻击或吐息。`;
    const budget = history.turnBudgets?.[active];
    if (budget?.surprised) return `${name}受惊，首个回合无法使用普通动作。`;
    if (budget?.actionsRemaining === 0) return `${name}本回合没有剩余普通动作。`;
    return '';
  }
  function refreshMonsterForm(form) {
    const fields = form.elements, history = battleHistory(fields.combatId.value), battle = history?.current;
    const monster = battle?.monsters.find(entry => entry.monsterId === fields.actorId.value);
    const attacks = monsterAttacks(monster?.monster);
    const breathUses = monster?.actionUses || [];
    const attackOption = fields.kind.querySelector('option[value="MONSTER_ATTACK"]');
    const breathOption = fields.kind.querySelector('option[value="MONSTER_BREATH"]');
    attackOption.disabled = !attacks.length;
    breathOption.disabled = !breathUses.length;
    fields.kind.disabled = !monster;
    const preferredKind = [...fields.kind.options].find(option => option.value === form.dataset.preferredKind && !option.disabled);
    fields.kind.value = preferredKind?.value || (!monster || attacks.length ? 'MONSTER_ATTACK'
      : breathUses.length ? 'MONSTER_BREATH' : 'BEGIN_MONSTER_REST');

    const attackChoices = monster && monster.monsterId === currentTurnActor(battle) ? history.monsterAttackChoices || [] : [];
    const targetsByAction = new Map(attackChoices.map(choice => [entryValue(choice.action), choice.targets]));
    const attacksByAction = new Map(attacks.map(choice => [entryValue(choice.action), choice]));
    const previousAction = fields.attackAction.value;
    const attackTurn = attackChoices.length ? `${battle.combatId}/${battle.turnNumber}/${monster.monsterId}` : '';
    const newAttackTurn = attackTurn !== form.dataset.attackTurn;
    form.dataset.attackTurn = attackTurn;
    options(fields.attackAction, [...attacksByAction.keys()], key => {
      const choice = attacksByAction.get(key);
      return choice.normalRangeFeet ? `${choice.name} · 射程 ${choice.normalRangeFeet}/${choice.longRangeFeet} 尺` : choice.name;
    });
    if (!attacksByAction.has(previousAction) || (newAttackTurn && !targetsByAction.get(previousAction)?.length)) {
      const firstAvailable = attackChoices.find(choice => choice.targets.length > 0);
      if (firstAvailable) fields.attackAction.value = entryValue(firstAvailable.action);
    }
    const attackChoice = attacksByAction.get(fields.attackAction.value);
    const targets = (targetsByAction.get(fields.attackAction.value) || []).filter(id => !captured(battle, id));
    options(fields.targetId, targets, personName);
    options(fields.breathAction, breathUses.map((_, index) => String(index)), value => {
      const action = breathUses[Number(value)];
      return `${action.action.entryKey}${action.available ? ' · 可用' : ' · 已用'}`;
    });
    const breathUse = breathUses[Number(fields.breathAction.value)];
    const kind = fields.kind.value;
    const attack = kind === 'MONSTER_ATTACK', exhale = kind === 'MONSTER_BREATH';
    const beginRest = kind === 'BEGIN_MONSTER_REST';
    const visibleFields = {attackAction: attack, targetId: attack, breathAction: exhale, direction: exhale, restKind: beginRest};
    for (const [name, visible] of Object.entries(visibleFields)) {
      fields[name].closest('label').hidden = !visible;
      fields[name].disabled = !visible;
    }
    fields.attackAction.disabled ||= !attackChoice;
    fields.targetId.disabled ||= targets.length === 0;

    const rest = battle?.monsterRests?.find(entry => entry.monsterId === monster?.monsterId && entry.status === 'ACTIVE');
    const range = attackChoice?.reachFeet ? `触及 ${attackChoice.reachFeet} 尺。`
      : attackChoice ? `射程 ${attackChoice.normalRangeFeet}/${attackChoice.longRangeFeet} 尺。` : '';
    const blocked = monsterOperationBlock(battle, monster, history, kind, rest)
      || (attack && !targets.length ? `${range}当前没有可攻击的敌对目标。` : '')
      || (exhale && !breathUse?.available ? '所选吐息尚未充能。' : '');
    byId('domain-monster-note').textContent = blocked || (attack ? `${range}选择目标，消耗一次普通动作。` : '');
    const button = form.querySelector('button');
    button.textContent = attack ? '执行怪物攻击' : exhale ? '使用锥形吐息' : beginRest ? '开始怪物休息' : '完成怪物休息';
    button.disabled = Boolean(blocked) || (attack && !fields.targetId.value);
    return {battle, attackChoice, breathUse, rest, blocked};
  }
  function refreshArcaneRecovery() {
    const form = byId('domain-rest'), character = selectedCharacter(form), current = character?.state;
    const active = current?.rest?.active, fields = byId('arcane-recovery-fields');
    const enabled = form.elements.kind.value === 'REST_COMPLETED' && active?.kind === 'SHORT_REST' && active.phase === 'IN_PROGRESS';
    fields.hidden = !enabled; fields.disabled = !enabled;
    let recoverable = false;
    for (const input of fields.querySelectorAll('[data-recover-slot]')) {
      const resource = current?.resources?.find(resource => resource.identity.ruleKey === `resource.wizard.slot${input.dataset.recoverSlot}`);
      const missing = resource && !resource.unlimited ? Math.max(0, Number(resource.maximum) - Number(resource.current)) : 0;
      input.disabled = !enabled || missing === 0; input.closest('label').hidden = missing === 0;
      input.max = String(Math.min(4, missing));
      if (input.disabled) input.value = '0';
      if (missing > 0) recoverable = true;
    }
    const day = Math.floor((Number(current?.rest?.minute || 0) * 60 + Number(current?.rest?.second || 0)) / 86400);
    const used = current?.spellbook?.lastArcaneRecoveryDay;
    const wizardLevel = Number(current?.classes?.find(entry => entry.characterClass.ruleKey === 'class.wizard')?.level || 0);
    byId('arcane-recovery-status').textContent = !current?.spellbook ? '尚未建立法术书；可放弃本次收益并完成短休。'
      : `当前为战役第 ${day} 日；${used !== null && used !== undefined && Number(used) === day ? '本日已使用奥术回想，可放弃本次收益并完成短休。'
        : recoverable ? `本次恢复预算最多 ${Math.ceil(wizardLevel / 2)} 环级。` : '没有已消耗的法术位。'}`;
  }
  function arcaneRecoveryResult(event) {
    if (!Object.keys(event?.command?.restInput?.recoveredSpellSlots || {}).length) return '';
    const changes = (event.after.resources || []).flatMap(resource => {
      const before = event.before.resources.find(previous => ruleValue(previous.identity) === ruleValue(resource.identity));
      const recovered = Number(resource.current) - Number(before?.current);
      return recovered > 0 ? [`${ruleName(resource.identity)} ${before.current} → ${resource.current}（恢复 ${recovered}）`] : [];
    });
    return `奥术回想：${changes.join('；')}；使用日：第 ${event.after.spellbook.lastArcaneRecoveryDay} 日`;
  }
  function refreshCheckBranches() {
    if (!domain()) return;
    const form = byId('domain-check'), executor = selectedCharacter(form);
    const enabled = form.elements.withEffects.checked && !form.elements.withEffects.disabled;
    byId('check-branches-note').hidden = !enabled;
    const active = roster().filter(character => character.active && inFocus(character.id));
    for (const branch of form.querySelectorAll('[data-check-branch]')) {
      branch.hidden = !enabled; branch.disabled = !enabled;
      const select = branch.querySelector('.check-branch-character'), previous = select.value;
      options(select, active.map(character => character.id), personName);
      const coordinates = branch.querySelector('[data-check-position]');
      const hasPosition = Array.from(coordinates.querySelectorAll('input')).some(input => input.value !== '');
      if (!active.some(character => character.id === previous)) {
        if (hasPosition) select.value = '';
        else if (active.some(character => character.id === executor?.id)) select.value = executor.id;
      }
      const scene = placementScene();
      coordinates.hidden = !scene && !hasPosition;
      setGridLimits(coordinates, scene);
      for (const input of coordinates.querySelectorAll('input')) input.disabled = coordinates.hidden;
      const items = (domain().items || []).filter(item => item.characterId === select.value);
      options(branch.querySelector('.check-branch-item'), items.map(item => item.id), id => {
        const item = items.find(item => item.id === id); return `${item.name} · 当前 ${item.quantity}`;
      });
    }
  }
  const spaceKey = ref => ref ? ref.kind + ':' + ref.id : '';
  const sameSpace = (left, right) => spaceKey(left) === spaceKey(right);
  const focusToken = () => {
    const focus = domain().space.focus;
    return {space: focus.space, generation: String(focus.generation)};
  };
  const placeFor = id => domain().positions.find(position => position.characterId === id);
  const inFocus = id => Boolean(placeFor(id) && sameSpace(placeFor(id).space, domain().space.focus.space));
  const spaceName = ref => ref ? namedSpaces.get(ref.id) || '空间' : '尚未选择';
  window.DndHostLabels = Object.freeze({subject: personName, space: spaceName});
  function focusedBattle() {
    const ref = domain()?.space.focus.space;
    if (ref?.kind === 'SCENE') {
      const battle = battleFor(ref.id);
      if (battle?.status !== 'ENDED') return battle;
    }
    return null;
  }
  const currentTurnActor = battle => battle?.status === 'ACTIVE' ? battle.initiative[battle.activeOrdinal]?.characterId : null;
  const pendingIn = id => Boolean(battleFor(id)?.flows.some(flow => flow.status === 'ACTIVE'));
  const focusedCheckActors = () => roster().filter(actor => actor.active && inFocus(actor.id));
  function checkBlock(battle) {
    if (pendingIn(battle?.combatId)) return '请先完成等待中的反应或行动结算。';
    return battle?.status === 'ACTIVE' ? '请在规则场景恢复探索后再进行检定。' : '';
  }
  function placementScene() {
    const ref = domain()?.space.focus.space;
    if (ref?.kind !== 'SCENE' || pendingIn(ref.id)) return null;
    const scene = domain().space.scenes.find(scene => scene.id === ref.id);
    return scene?.resolution === 'DM' && scene.mode !== 'CLOSED' ? scene : null;
  }
  function setGridLimits(parent, scene) {
    const [x, y] = parent.querySelectorAll('input[type="number"]');
    x.max = String((scene?.width ?? 201) - 1);
    y.max = String((scene?.height ?? 201) - 1);
  }
  function scenePlacement(id, x, y) {
    const scene = placementScene(), placement = placeFor(id);
    if (!scene || placement?.space.id !== scene.id) throw new Error('请选择当前 DM 裁定场景内已入场的角色。');
    if (![x, y].every(coordinate => /^(0|[1-9][0-9]*)$/.test(coordinate))) throw new Error('请填写有效的目标 X 和 Y。');
    return {placementVersion: String(placement.version), x, y};
  }
  const sceneMode = mode => ({EXPLORATION: '探索', COMBAT: '战斗', CLOSED: '已关闭'})[mode];
  function spaceRefs(state) {
    return [...state.nodes.map(node => ({kind: 'WORLD', id: node.id})), ...state.space.scenes.map(scene => ({kind: 'SCENE', id: scene.id}))];
  }
  function browserRef() {
    return spaceRefs(domain()).find(ref => spaceKey(ref) === byId('domain-space-choice').value);
  }
  function renderSpaceBrowser() {
    const state = domain(), ref = browserRef(), focus = state.space.focus.space;
    const scene = ref?.kind === 'SCENE' ? state.space.scenes.find(scene => scene.id === ref.id) : null;
    const occupants = byId('domain-space-occupants'); occupants.replaceChildren();
    const button = byId('domain-focus-set');
    button.disabled = !ref || sameSpace(ref, focus) || scene?.mode === 'CLOSED';
    const label = byId('domain-space-description');
    if (!ref) { label.textContent = '先创建世界节点，再明确选择执行焦点。'; return; }
    const clock = state.space.clocks.find(clock => sameSpace(clock.space, ref));
    const mode = scene ? ` · ${sceneMode(scene.mode)} · ${scene.resolution === 'RULES' ? '规则' : 'DM 裁定'} · 锚点 ${spaceName({kind: 'WORLD', id: scene.nodeId})} · ${scene.width} × ${scene.height} 格` : '';
    label.textContent = `${sameSpace(ref, focus) ? '执行焦点' : '只读浏览'} · ${clock.second} 秒${mode}${pendingIn(ref.id) ? ' · 有待决行动' : ''}`;
    const captives = new Set(state.space.monsters.filter(monster => monster.disposition === 'CAPTURED').map(monster => monster.id));
    table(occupants, ['主体', '位置', '阵营'], state.positions.filter(p => sameSpace(p.space, ref))
      .map(p => [personName(p.characterId) + (captives.has(p.characterId) ? ' · 看押中' : ''),
        p.grid ? `${p.grid.x}, ${p.grid.y}` : '世界节点', p.grid ? p.side : '—']));
  }
  const battleAction = (label, kind, actorId) => ({target: 'domain-combat', label, fields: {kind, actorId}});
  const restAction = characterId => ({target: 'domain-rest', label: '休息与时间 → 结束休息',
    fields: {kind: 'REST_ENDED', characterId}});
  const environmentAction = (label, fields) => ({target: 'domain-environment', label, fields});
  function subjectTransferBlockers(id, battle) {
    const card = roster().find(row => row.id === id)?.state;
    const name = personName(id), blockers = [];
    if (card?.rest?.active) blockers.push({issue: `${name}已被勾选，目前仍在${card.rest.active.kind === 'SHORT_REST' ? '短休' : '长休'}`, ...restAction(id)});
    const actor = battle?.combatants.find(row => row.characterId === id);
    if (!actor || battle.status !== 'EXPLORATION') return blockers;
    if (card && !card.health.dead && actor.prone) {
      const stand = battleAction('战斗与探索行动 → 起身', 'STAND_UP', id);
      blockers.push(card.hitPoints > 0 ? {issue: `${name}仍然倒地`, ...stand}
        : {issue: `${name}倒地且昏迷，须先恢复意识再起身`,
          ...environmentAction('探索健康 → 治疗', {kind: 'EXPLORATION_HEALTH', targetId: id})});
    }
    for (const item of card?.equipment || []) {
      if (item.groundCombatId !== battle.combatId) continue;
      const dropped = `${name}的${ruleName(item.item)}仍掉在 ${cellLabel({x: item.groundX, y: item.groundY})}`;
      blockers.push(card.health.dead ? {
        issue: `${dropped}。${name}已死亡，无法取回装备。可取消勾选该角色，让其余队员离场`,
        target: `domain-scene-leave-subjects-${id}`, label: '返回该角色的勾选项'
      } : {
        issue: dropped, target: 'domain-dropped-items', label: '待取回装备'
      });
    }
    if (battle.monsterRests.some(rest => rest.monsterId === id && rest.status === 'ACTIVE'))
      blockers.push({issue: `${name}的怪物休息尚在进行`, target: 'domain-monster', label: '怪物动作与恢复 → 完成休息',
        fields: {actorId: id, kind: 'COMPLETE_MONSTER_REST'}});
    if (battle.concentrationHolders.some(row => row.actorId === id))
      blockers.push({issue: `${name}正在维持专注`, ...battleAction('战斗与探索行动 → 结束专注', 'END_CONCENTRATION', id)});
    return blockers;
  }
  function sceneTransferBlockers(scene, selected, entering) {
    if (!scene) return [];
    const battle = battleFor(scene.id);
    const ref = {kind: 'SCENE', id: scene.id}, name = spaceName(ref);
    const blockers = [];
    const pending = {target: 'domain-pending-section', label: '下一步与反应', ref};
    const flow = battle?.flows.find(row => row.status === 'ACTIVE');
    if (flow) {
      const responders = new Set(flow.windows.filter(window => window.status === 'OPEN').flatMap(window => window.opportunities
        .filter(opportunity => opportunity.status === 'PENDING').map(opportunity => personName(opportunity.actorId))));
      const waitingFor = responders.size ? `，尚待${[...responders].join('、')}决定反应` : '';
      blockers.push({issue: `${name}有待决行动${waitingFor}，须先结算才能${entering ? '入场' : '离场'}`, ...pending});
    }
    if (scene.mode === 'COMBAT') {
      const nextTurn = flow ? pending : {target: 'domain-combat-next', label: '下一行动者', ref};
      for (const grapple of liveGrapples(battle)) blockers.push({
        issue: `${personName(grapple.grapplerId)}仍在擒抱${personName(grapple.targetId)}，须先释放才能确认停战`,
        target: `grapple-status-${grapple.grappleKey}`, label: '释放擒抱（无需动作）', ref
      });
      for (const shield of battle?.shields || []) {
        if (shield.status !== 'ACTIVE') continue;
        blockers.push({issue: `${personName(shield.actorId)}的护盾术仍在生效，须等到其下一回合开始才能确认停战`, ...nextTurn});
      }
      for (const ready of battle?.readyPreparations || []) {
        const owner = personName(ready.actorId);
        if (ready.status === 'PREPARING') blockers.push({
          issue: `${owner}的预备动作尚在结算，须先处理待决行动才能确认停战`, ...pending
        });
        if (ready.status === 'ARMED') blockers.push({
          issue: `${owner}仍持有预备动作，须先结清，或等到其下一回合开始失效后再确认停战`, ...nextTurn
        });
      }
      if (!blockers.length) blockers.push({issue: `${name}仍在战斗中，须恢复探索才能${entering ? '入场' : '离场'}`,
        ...(scene.resolution === 'RULES' ? battleAction('战斗与探索行动 → 确认停战', 'CONFIRM_CEASEFIRE')
          : {target: 'domain-scene-mode', label: 'DM 裁定场景模式 → 结束战斗'}), ref});
      return blockers;
    }
    if (!battle || !selected.length) return blockers;
    const changingRoster = entering ? selected.some(id => roster().some(actor => actor.id === id)
      || domain().space.monsters.some(monster => monster.id === id))
      : battle.combatants.some(actor => selected.includes(actor.characterId));
    if (!changingRoster) return blockers;
    const advance = battleAction('战斗与探索行动 → 推进时间', 'EXPLORATION_ADVANCE_TIME');
    if (!entering) {
      for (const effect of battle.ongoingEffects.filter(row => row.status === 'ACTIVE')) {
        const affected = [effect.casterId, ...effect.targets].filter(id => selected.includes(id));
        if (affected.length) blockers.push({
          issue: `${[...new Set(affected)].map(personName).join('、')}的离场涉及${personName(effect.casterId)}维持的${ruleName(effect.spell)}`,
          ...(battle.concentrationHolders.some(holder => holder.actorId === effect.casterId)
            ? battleAction('战斗与探索行动 → 结束专注', 'END_CONCENTRATION', effect.casterId) : advance)
        });
      }
      for (const monster of battle.monsters.filter(row => row.turned)) {
        if (selected.includes(monster.monsterId) || selected.includes(monster.turned.casterId))
          blockers.push({issue: `${personName(monster.monsterId)}仍受${personName(monster.turned.casterId)}的驱散影响，当前所选将拆开这项持续效果`, ...advance});
      }
      if (battle.combatants.every(actor => selected.includes(actor.characterId))) {
        const canEndZone = battle.combatants.some(actor => roster().some(member => member.id === actor.characterId));
        for (const zone of battle.environmentZones.filter(zone => !zone.endedOperationId)) {
          blockers.push({issue: `当前勾选将移走最后一批规则主体，${ruleName(zone.rule)}仍在 ${cellLabel(zone.center)} 生效`,
            ...(canEndZone ? environmentAction('环境效果与探索健康 → 结束环境区域', {kind: 'END_ENVIRONMENT_ZONE', zoneKey: zone.zoneKey})
              : {target: 'domain-scene-enter', label: '从锚点让规则角色入场，再结束环境区域', ref: {kind: 'WORLD', id: scene.nodeId}})});
        }
      }
    }
    for (const shield of battle.shields.filter(row => row.status === 'ACTIVE')) blockers.push({
      issue: `${personName(shield.actorId)}的护盾术仍在生效，须先到期再变更场景名册`, ...advance,
      ref: {kind: 'SCENE', id: scene.id}
    });
    for (const ready of battle.readyPreparations.filter(row => ['ARMED', 'PREPARING'].includes(row.status))) blockers.push({
      issue: `${personName(ready.actorId)}的预备动作仍未结束，须先结清再变更场景名册`,
      target: 'domain-pending-section', label: '下一步与反应', ref: {kind: 'SCENE', id: scene.id}
    });
    return blockers;
  }
  function openTransferResolver({target, ref, fields}) {
    if (ref && !sameSpace(ref, focusToken().space)) {
      document.querySelector('[data-pane="world"]').click();
      byId('domain-space-choice').value = spaceKey(ref);
      renderSpaceBrowser();
      byId('domain-focus-set').focus();
      return;
    }
    const element = byId(target);
    if (!element) return;
    const panel = element.closest('[data-panel]');
    if (panel) document.querySelector(`[data-pane="${panel.dataset.panel}"]`).click();
    // Action changes can replace the actor choices. Select the actor after the action.
    for (const name of ['kind', 'actorId', 'characterId', 'targetId', 'zoneKey']) {
      const input = element.elements?.[name];
      if (input && fields?.[name] && Array.from(input.options).some(option => option.value === fields[name])) {
        input.value = fields[name];
        input.dispatchEvent(new Event('change'));
      }
    }
    if (fields?.targetId && target === 'domain-environment') {
      element.elements.healthRule.selectedIndex = 0;
      const healing = Array.from(element.elements.effect.options).find(option => option.value.endsWith('/vital_effect.dm_healing'));
      if (healing) element.elements.effect.value = healing.value;
    }
    const field = fields?.zoneKey ? element.elements.zoneKey : fields?.targetId ? element.elements.targetId : null;
    (field || element.querySelector('input:not(:disabled), select:not(:disabled), button:not(:disabled)') || element).focus({preventScroll: true});
    element.scrollIntoView({block: 'nearest'});
  }
  function showTransferBlockers(id, blockers) {
    const list = byId(id);
    list.replaceChildren();
    list.hidden = blockers.length === 0;
    for (const blocker of blockers) {
      const row = text(list, 'li', blocker.issue + '。');
      if (!blocker.target) continue;
      const background = blocker.ref && !sameSpace(blocker.ref, focusToken().space);
      const link = text(row, 'a', background ? `切换焦点后处理 · ${blocker.label}` : blocker.label);
      link.href = '#' + blocker.target;
      link.addEventListener('click', event => {
        event.preventDefault();
        openTransferResolver(blocker);
      });
    }
  }
  function updateTransferAdvice() {
    const focus = focusToken().space;
    if (!focus) return;
    if (focus.kind === 'WORLD') {
      const travel = byId('domain-travel'), selected = checkedTransfers('domain-travel-subjects').map(row => row.dataset.character);
      const blockers = selected.flatMap(id => subjectTransferBlockers(id));
      if (!travel.elements.targetNodeId.value) blockers.push({issue: '当前节点没有直达目的地',
        ...(domain().nodes.length > 1 ? {target: 'domain-link', label: '连接焦点节点'} : {target: 'domain-node', label: '先建立另一个世界节点'})});
      if (travel.elements.minutes.valueAsNumber > 0) {
        for (const character of roster().filter(row => inFocus(row.id) && !selected.includes(row.id)
          && row.state.rest?.active?.phase === 'SPENDING_HIT_DICE')) blockers.push({
          issue: `${personName(character.id)}留在出发节点，仍在花费生命骰。正耗时旅行会推进出发节点的时间，因此本次不能出发`,
          ...restAction(character.id)
        });
      }
      showTransferBlockers('domain-travel-blockers', blockers);
      travel.querySelector('button').disabled = !selected.length || blockers.length > 0;
    } else {
      const leave = byId('domain-scene-leave'), selected = checkedTransfers('domain-scene-leave-subjects').map(row => row.dataset.character);
      const scene = domain().space.scenes.find(row => row.id === focus.id), battle = focusedBattle();
      const blockers = [...sceneTransferBlockers(scene, selected, false), ...selected.flatMap(id => subjectTransferBlockers(id, battle))];
      showTransferBlockers('domain-leave-blockers', blockers);
      leave.querySelector('button').disabled = !selected.length || blockers.length > 0;
    }
  }
  function checkedTransfers(id) {
    return Array.from(byId(id).querySelectorAll('[data-character]')).filter(row => row.querySelector('[name="join"]').checked);
  }
  function renderParty(state, node, scene) {
    const locations = byId('domain-party-locations');
    locations.replaceChildren();
    const route = byId('domain-party-route');
    const worldName = id => spaceName({kind: 'WORLD', id});
    const here = scene ? state.nodes.find(n => n.id === scene.nodeId) : node;
    const adjacent = here?.adjacent.map(worldName).join('、') || '无';
    const scenes = state.space.scenes.filter(s => s.nodeId === here?.id && s.mode !== 'CLOSED')
      .map(s => spaceName({kind: 'SCENE', id: s.id}) + (pendingIn(s.id) ? '（待决行动）' : s.mode === 'COMBAT' ? '（战斗中）' : '')).join('、') || '无';
    route.textContent = here ? `${scene ? '从' + spaceName({kind: 'SCENE', id: scene.id}) + '离场回到' : '当前节点为'}${worldName(here.id)}。相邻地点 · ${adjacent}。本节点场景 · ${scenes}。浏览和切换焦点都不会移动队伍。`
      : '将已安置队员所在的地点设为执行焦点，才能带队行动。';
    table(locations, ['队员', '实际位置', '转场前处理'], allPeople().filter(c => c.active && c.kind === 'PC').map(c => {
      const p = placeFor(c.id);
      return [personName(c.id), p ? spaceName(p.space) + (p.grid ? ' ' + cellLabel(p.grid) : '') : '未安置',
        !p ? '首次安置' : inFocus(c.id) ? subjectTransferBlockers(c.id, focusedBattle()).map(row => row.label).join('、') || '—' : '切换到该位置'];
    }));
  }
  function sceneAdmissionIssues(scene, ids) {
    if (!ids.length) return [];
    const {ruleSubjects, ruleCharacters, transferSubjects} = domain().sceneAdmissionLimits;
    const issues = [];
    if (ids.length > transferSubjects) issues.push(`每次最多可安排 ${transferSubjects} 个主体入场，请减少勾选人数`);
    if (scene.resolution !== 'RULES') return issues;

    const history = battleHistory(scene.id);
    const current = history.current.combatants;
    const characterIds = new Set(roster().map(character => character.id));
    const arrivingCharacters = ids.filter(id => characterIds.has(id));
    const arrivingMonsters = domain().space.monsters.filter(monster => ids.includes(monster.id));
    if (current.length + arrivingCharacters.length + arrivingMonsters.length > ruleSubjects) {
      issues.push(`本场最多容纳 ${ruleSubjects} 个规则主体，请减少勾选的规则角色或怪物，或改选其他场景`);
    }
    const knownCharacters = new Set(history.members.map(member => member.characterId));
    for (const id of arrivingCharacters) knownCharacters.add(id);
    if (knownCharacters.size > ruleCharacters) {
      issues.push(`本场历史最多记录 ${ruleCharacters} 名规则角色，请取消勾选首次进入本场的规则角色，或改选其他场景`);
    }
    return issues;
  }
  function entryNumber(row, name) {
    const input = row.querySelector(`[name="${name}"]`);
    const value = input.valueAsNumber;
    return input.validity.valid && Number.isSafeInteger(value) ? value : null;
  }
  function suggestEntryCells(parent, scene) {
    const advice = byId('domain-entry-advice');
    const button = parent.closest('form').querySelector('button');
    if (!scene) {
      advice.textContent = '当前节点没有可入场的场景。';
      showTransferBlockers('domain-entry-blockers', [{issue: '请先在当前节点建立场景', target: 'domain-scene-create', label: '在焦点节点建立场景'}]);
      button.disabled = true;
      return;
    }
    const taken = new Map(domain().positions.filter(p => p.space.kind === 'SCENE' && p.space.id === scene.id)
      .map(p => [p.grid.y * scene.width + p.grid.x, p.characterId]));
    const free = scene.width * scene.height - taken.size;
    const selected = checkedTransfers(parent.id);
    const ids = selected.map(row => row.dataset.character);
    const blockers = [...sceneTransferBlockers(scene, ids, true), ...ids.flatMap(id => subjectTransferBlockers(id))];
    const issues = sceneAdmissionIssues(scene, ids);
    for (const row of selected) {
      if (entryNumber(row, 'side') === null) issues.push(`${personName(row.dataset.character)}的阵营编号须为 0 至 15 的整数`);
    }
    // Keep the DM's edits. Allocate the remaining selected rows around those cells and existing occupants.
    for (const row of selected.filter(r => r.dataset.edited)) {
      const x = entryNumber(row, 'x'), y = entryNumber(row, 'y');
      if (x === null || y === null) {
        issues.push(`${personName(row.dataset.character)}的坐标须为地图范围内的整数，请修改 X、Y`);
        continue;
      }
      const key = y * scene.width + x;
      if (taken.has(key)) issues.push(`${personName(row.dataset.character)}的落点已占用（${personName(taken.get(key))}），请换格`);
      else taken.set(key, row.dataset.character);
    }
    let next = 0;
    for (const row of selected.filter(r => !r.dataset.edited)) {
      while (taken.has(next)) next++;
      const found = next < scene.width * scene.height;
      row.querySelector('[name="x"]').value = found ? next % scene.width : '';
      row.querySelector('[name="y"]').value = found ? Math.floor(next / scene.width) : '';
      if (!found) issues.push(`${personName(row.dataset.character)}没有空格，请减少入场人数`);
      next++;
    }
    advice.textContent = `${spaceName({kind: 'SCENE', id: scene.id})}剩余 ${free} 格，已选 ${selected.length} 人。${issues.length ? issues.join('。') + '。' : ''}`;
    showTransferBlockers('domain-entry-blockers', blockers);
    button.disabled = !selected.length || blockers.length > 0 || issues.length > 0;
  }
  function renderTransferSubjects(id, placed, scene = null) {
    const parent = byId(id);
    const scope = JSON.stringify([workspaceScope, focusToken(), scene?.id]);
    if (parent.dataset.scope !== scope) parent.querySelectorAll('[data-character]').forEach(row => row.remove());
    parent.dataset.scope = scope;
    const previous = new Map(Array.from(parent.querySelectorAll('[data-character]'), row => [row.dataset.character, {
      checked: row.querySelector('[name="join"]').checked,
      edited: row.dataset.edited,
      x: row.querySelector('[name="x"]')?.value, y: row.querySelector('[name="y"]')?.value, side: row.querySelector('[name="side"]')?.value
    }]));
    parent.querySelectorAll('[data-character]').forEach(row => row.remove());
    for (const p of placed) {
      const row = document.createElement('div');
      row.className = scene ? 'deployment' : 'space-subject'; row.dataset.character = p.characterId;
      const old = previous.get(p.characterId);
      const join = control(row, personName(p.characterId), 'join', 'checkbox'); join.checked = old?.checked ?? false;
      join.id = `${id}-${p.characterId}`;
      const monster = domain().space.monsters.find(monster => monster.id === p.characterId);
      if (monster?.disposition === 'CAPTURED') text(join.parentElement, 'small', '· 看押中');
      if (scene) {
        if (old?.edited) row.dataset.edited = 'true';
        const fields = [
          ['side', '阵营', old?.side ?? p.side, 15],
          ['x', 'X', old?.x ?? '', scene.width - 1],
          ['y', 'Y', old?.y ?? '', scene.height - 1]
        ].map(([name, label, value, max]) => {
          const input = control(row, label, name, 'number', value);
          input.addEventListener('input', () => {
            if (name !== 'side') row.dataset.edited = 'true';
            suggestEntryCells(parent, scene);
          });
          input.min = '0'; input.max = String(max); input.required = true; return input;
        });
        const toggle = () => fields.forEach(input => input.disabled = !join.checked);
        join.addEventListener('change', () => {
          toggle();
          if (!join.checked) delete row.dataset.edited;
          suggestEntryCells(parent, scene);
        });
        toggle();
      } else join.addEventListener('change', updateTransferAdvice);
      parent.append(row);
    }
  }
  function renderSpaceEntrySubjects() {
    const state = domain(), form = byId('domain-scene-enter');
    const scene = state.space.scenes.find(scene => scene.id === form.elements.sceneId.value);
    renderTransferSubjects('domain-scene-enter-subjects', scene ? state.positions.filter(p => sameSpace(p.space, state.space.focus.space)) : [], scene);
    suggestEntryCells(byId('domain-scene-enter-subjects'), scene);
  }
  function renderDroppedItems(state, scene, placed, waiting) {
    let panel = byId('domain-dropped-items');
    const battle = scene?.mode === 'EXPLORATION' && scene.resolution === 'RULES' ? battleFor(scene.id) : null;
    const drops = battle ? state.characters.flatMap(owner => owner.state.equipment
      .filter(item => item.location === 'GROUND' && item.groundCombatId === scene.id).map(item => ({owner, item}))) : [];
    if (!drops.length) { panel?.remove(); return; }
    if (!panel) {
      panel = document.createElement('section');
      panel.id = 'domain-dropped-items';
      byId('domain-scene-leave').before(panel);
    }
    panel.replaceChildren();
    text(panel, 'h3', '待取回装备');
    const list = document.createElement('ul');
    panel.append(list);
    const expected = focusToken();
    for (const {owner, item} of drops) {
      const actor = battle.combatants.find(candidate => candidate.characterId === owner.id);
      const grid = placed.find(position => position.characterId === owner.id)?.grid;
      const [x, y] = [String(item.groundX), String(item.groundY)];
      const reason = waiting ? '请先结算待处理行动'
        : !actor || !owner.active || Number(owner.state.hitPoints) === 0 || owner.state.health.dead ? '角色当前无法行动'
        : owner.state.rest.active ? '请先结束当前休息'
        : actor.prone ? '请先起身'
        : !grid || String(grid.x) !== x || String(grid.y) !== y ? '请先移动到掉落格' : '';
      const name = personName(owner.id);
      const row = text(list, 'li', `${name} · ${ruleName(item.item)} · (${x}, ${y})${reason ? ` · ${reason}` : ''} `);
      const button = text(row, 'button', '取回');
      button.type = 'button';
      button.dataset.itemId = item.itemId;
      button.disabled = Boolean(reason);
      button.setAttribute('aria-label', `为${name}取回${ruleName(item.item)}，掉落格 ${x}, ${y}`);
      button.addEventListener('click', () => domainCommand('combat-command', {
        combatId: battle.combatId, combatVersion: String(battle.version), characterVersion: String(owner.state.version),
        command: {...baseCombat('RECOVER_DROPPED_ITEM', owner.id), itemId: item.itemId}
      }, expected));
    }
  }
  function renderSpaces(state) {
    const focus = state.space.focus.space, old = byId('domain-space-choice').value;
    const refs = spaceRefs(state);
    const node = focus?.kind === 'WORLD' ? state.nodes.find(node => node.id === focus.id) : null;
    const scene = focus?.kind === 'SCENE' ? state.space.scenes.find(scene => scene.id === focus.id) : null;
    const placed = state.positions.filter(p => sameSpace(p.space, focus)), waiting = pendingIn(scene?.id);
    const focusLabel = byId('domain-focus-current');
    focusLabel.textContent = focusLabel.title = `执行焦点：${spaceName(focus)}${focus ? ` · ${state.space.clocks.find(clock => sameSpace(clock.space, focus)).second} 秒` : ''}`;
    options(byId('domain-space-choice'), refs.map(spaceKey), key => {
      const ref = refs.find(ref => spaceKey(ref) === key);
      return `${ref.kind === 'WORLD' ? '世界' : '场景'} · ${spaceName(ref)}${sameSpace(ref, focus) ? '（执行焦点）' : ''}`;
    });
    if (!refs.some(ref => spaceKey(ref) === old) && focus) byId('domain-space-choice').value = spaceKey(focus);
    renderSpaceBrowser();
    renderParty(state, node, scene);
    for (const id of ['domain-link', 'domain-scene-create', 'domain-position', 'domain-travel', 'domain-scene-enter', 'domain-monster-create', 'domain-space-unplace'])
      byId(id).hidden = !node;
    const link = byId('domain-link');
    options(link.elements.from, node ? [node.id] : [], id => spaceName({kind: 'WORLD', id}));
    options(link.elements.to, node ? state.nodes.filter(other => other.id !== node.id && !node.adjacent.includes(other.id)).map(other => other.id) : [],
      id => spaceName({kind: 'WORLD', id}));
    link.querySelector('button').disabled = !link.elements.to.value;
    byId('domain-scene-leave').hidden = !scene || scene.mode === 'CLOSED';
    byId('domain-scene-close').hidden = !scene || placed.length > 0 || scene.mode !== 'EXPLORATION';
    byId('domain-scene-mode').hidden = scene?.resolution !== 'DM';
    byId('domain-space-time').hidden = !node && scene?.resolution !== 'DM';
    const movable = placed.filter(p => scene?.resolution === 'DM' || scene && manualCards().some(card => card.id === p.characterId));
    const move = byId('domain-space-move');
    move.hidden = !scene || movable.length === 0;
    options(move.elements.characterId, movable.map(p => p.characterId), personName);
    refreshLocalMoveOwner();
    move.querySelector('button').disabled = waiting;
    move.elements.minutes.readOnly = scene?.resolution === 'RULES';
    if (move.elements.minutes.readOnly) move.elements.minutes.value = '0';
    const directPlacement = byId('domain-scene-place'), placement = placementScene();
    const eligible = placement ? allPeople().filter(character => character.active && inFocus(character.id)) : [];
    directPlacement.hidden = eligible.length === 0;
    options(directPlacement.elements.characterId, eligible.map(character => character.id), personName);
    setGridLimits(directPlacement, placement);
    const position = byId('domain-position');
    const unplaced = allPeople().filter(c => c.active && !placeFor(c.id));
    options(position.elements.characterId, unplaced.map(c => c.id), personName);
    position.querySelector('button').disabled = unplaced.length === 0;
    const unplace = byId('domain-space-unplace');
    options(unplace.elements.characterId, placed.map(p => p.characterId), personName);
    unplace.querySelector('button').disabled = placed.length === 0;
    const travel = byId('domain-travel');
    options(travel.elements.targetNodeId, node?.adjacent || [], id => spaceName({kind: 'WORLD', id}));
    renderTransferSubjects('domain-travel-subjects', node ? placed : []);
    const enter = byId('domain-scene-enter');
    const destinations = state.space.scenes.filter(scene => scene.nodeId === node?.id && scene.mode !== 'CLOSED');
    options(enter.elements.sceneId, destinations.map(scene => scene.id), id => spaceName({kind: 'SCENE', id}));
    renderSpaceEntrySubjects();
    renderTransferSubjects('domain-scene-leave-subjects', scene ? placed : []);
    renderDroppedItems(state, scene, placed, waiting);
    updateTransferAdvice();
    byId('domain-scene-close').querySelector('button').disabled = waiting;
    if (scene?.resolution === 'DM') byId('domain-scene-mode').elements.mode.value = scene.mode === 'COMBAT' ? 'EXPLORATION' : 'COMBAT';
    byId('domain-roster-note').textContent = '建档后在世界节点首次安置，之后从真实位置进入场景。';
  }
  function selectedTransfers(id, includeGrid = false) {
    const rows = checkedTransfers(id);
    if (rows.length === 0) throw new Error('请先勾选要转移的主体。');
    return rows.map(row => {
      const place = placeFor(row.dataset.character);
      const entry = {id: place.characterId, version: String(place.version)};
      if (includeGrid) for (const field of ['x', 'y', 'side']) {
        const value = entryNumber(row, field);
        if (value === null) throw new Error('坐标须为地图范围内的整数，阵营编号须为 0 至 15 的整数。');
        entry[field] = String(value);
      }
      return entry;
    });
  }
  function readGridPath(value) {
    return value.trim().split(/\r?\n/).map(line => {
      const cell = line.match(/^\s*(0|[1-9]\d*)\s*,\s*(0|[1-9]\d*)\s*$/);
      if (!cell) throw new Error('请按每行 X,Y 输入非负整数格位。');
      return {x: cell[1], y: cell[2]};
    });
  }
  const browsableCharacters = () => [
    ...roster().map(character => ({source: 'RULE', character})),
    ...manualCards().map(character => ({source: 'MANUAL', character}))
  ];
  const characterKey = entry => `${entry.source}:${entry.character.id}`;
  function renderCharacterBrowser() {
    const entries = browsableCharacters(), cards = byId('storage-characters'), manual = byId('manual-cards');
    let index = entries.findIndex(entry => characterKey(entry) === characterBrowserKey);
    if (index < 0 && entries.length) index = Math.min(characterBrowserIndex, entries.length - 1);
    characterBrowserIndex = Math.max(0, index);
    characterBrowserKey = index < 0 ? null : characterKey(entries[index]);
    cards.replaceChildren(); manual.replaceChildren();
    cards.hidden = index < 0 || entries[index].source !== 'RULE';
    manual.hidden = index < 0 || entries[index].source !== 'MANUAL';
    byId('character-browser-previous').disabled = index <= 0;
    byId('character-browser-next').disabled = index < 0 || index >= entries.length - 1;
    byId('character-browser-position').textContent = `${index + 1} / ${entries.length}`;
    const empty = byId('character-browser-empty');
    empty.hidden = entries.length > 0;
    empty.textContent = view?.campaign ? '当前战役还没有角色。创建规则角色或自由卡后，可在这里翻阅。' : '开始战役后，可在这里翻阅规则角色与自由卡。';
    if (index < 0) return;
    const entry = entries[index], card = entry.source === 'RULE' ? renderRuleCharacter(entry.character) : renderManualCharacter(entry.character);
    card.dataset.characterSource = entry.source;
    card.dataset.characterId = entry.character.id;
    (entry.source === 'RULE' ? cards : manual).append(card);
  }
  function browseCharacter(direction) {
    const entries = browsableCharacters(), index = entries.findIndex(entry => characterKey(entry) === characterBrowserKey);
    const next = index + direction;
    if (index < 0 || next < 0 || next >= entries.length) return;
    characterBrowserKey = characterKey(entries[next]);
    renderCharacterBrowser();
    byId('character-browser-scroll').scrollTop = 0;
  }
  function checkName(input) {
    const ability = abilityName(input.abilityKey);
    return input.proficiency ? `${ability}（${ruleName(input.proficiency)}）` : ability;
  }
  function describeCheckResult(event) {
    const result = event.checkResult, input = event.command.checkInput;
    const subject = input.subject === 'STONEWORK_ORIGIN' ? '（辨认石工作品来历）' : '';
    const proficiency = result.stonecunningRule
      ? `石工知识 ${result.baseProficiencyBonus} × ${result.proficiencyBonus / result.baseProficiencyBonus}`
      : result.expertiseRule ? `专精 ${result.baseProficiencyBonus} × 2`
      : `熟练 ${result.proficiencyBonus}`;
    const passive = event.command.kind === 'PASSIVE_CHECK_RESOLVED';
    const dice = [result.firstD20, result.secondD20].filter(value => value != null).join(' / ');
    const mode = rollMode(result.effectiveAdvantage, result.effectiveDisadvantage);
    const base = passive ? `被动基础分 ${result.passiveBaseScore}` : `d20 ${dice}，${mode}，选用 ${result.selectedD20}`;
    const adjustment = passive ? `，优劣势调整 ${result.passiveAdjustment}` : '';
    return `${checkName(input)}${subject} · ${base}，属性修正 ${result.abilityModifier}，${proficiency}${adjustment}，共 ${result.total}（DC ${input.difficultyClass}，${result.success ? '成功' : '失败'}）`;
  }
  function eligibleWorldCheckCharacters() {
    if (focusToken().space?.kind !== 'WORLD') return [];
    return roster().filter(character => character.active && inFocus(character.id)
      && Number(character.hitPoints) > 0 && !character.state.rest?.active);
  }
  function renderGroupCheckForm(state) {
    const form = byId('domain-group-check'), parent = byId('group-check-participants');
    const focus = state.space.focus.space, world = focus?.kind === 'WORLD';
    const eligible = eligibleWorldCheckCharacters();
    const scope = `${workspaceScope}/${state.space.focus.generation}`;
    const previous = parent.dataset.scope === scope ? new Map(Array.from(parent.querySelectorAll('[data-character]'), row => [row.dataset.character, {
      joined: row.querySelector('input').checked, mode: row.querySelector('select').value
    }])) : new Map();
    parent.dataset.scope = scope;
    parent.replaceChildren();
    byId('group-check-location').textContent = world ? `世界节点 · ${spaceName(focus)}` : '请先将执行焦点设为世界节点。';
    if (world && eligible.length < 2) text(parent, 'p', '此节点至少需要两名可行动的规则角色。');
    const submit = form.querySelector('button');
    const updateSubmit = () => {
      const count = parent.querySelectorAll('input:checked').length;
      submit.disabled = count < 2 || count > 16;
    };
    for (const character of eligible) {
      const row = document.createElement('div');
      row.className = 'space-subject group-check-participant';
      row.dataset.character = character.id;
      const old = previous.get(character.id);
      const join = control(row, personName(character.id), 'join', 'checkbox');
      join.checked = old?.joined ?? false;
      const label = text(row, 'label', '裁定');
      const mode = document.createElement('select');
      mode.setAttribute('aria-label', `${personName(character.id)}的掷骰裁定`);
      options(mode, ['NORMAL', 'ADVANTAGE', 'DISADVANTAGE', 'BOTH'], value =>
        ({NORMAL: '正常', ADVANTAGE: '优势', DISADVANTAGE: '劣势', BOTH: '优势与劣势'})[value]);
      mode.value = old?.mode ?? 'NORMAL';
      mode.disabled = !join.checked;
      join.addEventListener('change', () => { mode.disabled = !join.checked; updateSubmit(); });
      label.append(mode);
      parent.append(row);
    }
    updateSubmit();
    const result = byId('group-check-result');
    result.replaceChildren();
    const latest = world && state.latestChecks['group-check'];
    if (latest) renderGroupCheckResult(result, latest);
  }
  function renderGroupCheckResult(parent, root, showSequence = false, state = domain()) {
    const audit = JSON.parse(root.after);
    const participants = audit.participants.map(participant => {
      const character = state.characters.find(character => character.id === participant.characterId);
      const event = character.history.events.find(event => event.operationId === participant.checkOperationId);
      return {character, event, result: event.checkResult};
    });
    const input = participants[0].event.command.checkInput;
    text(parent, 'p', `${showSequence ? root.sequence + '. ' : ''}团队属性检定 · ${checkName(input)}（DC ${input.difficultyClass}）· ${audit.success ? '成功' : '失败'}`);
    text(parent, 'p', `${audit.successCount} / ${participants.length} 人成功，至少需要 ${audit.requiredSuccessCount} 人（${audit.successNumerator}/${audit.successDenominator}）。`);
    if (audit.message) text(parent, 'p', audit.message);
    table(parent, ['角色', 'd20 原骰', '选用', '总值', '结果'], participants.map(({character, result}) => [
      personName(character.id), [result.firstD20, result.secondD20].filter(die => die != null).join(' / '), result.selectedD20,
      result.total, result.success ? '成功' : '失败'
    ]));
  }
  function updateContestCheckAvailability() {
    const form = byId('domain-contest-check'), focus = focusToken().space;
    const [initiator, responder] = Array.from(form.querySelectorAll('[data-contest-side]'), side => side.elements.characterId);
    const repeated = initiator.value && initiator.value === responder.value;
    form.querySelector('button').disabled = !initiator.value || !responder.value || Boolean(repeated);
    byId('contest-check-location').textContent = focus?.kind !== 'WORLD' ? '请先将执行焦点设为世界节点。'
      : initiator.options.length < 3 ? '此节点至少需要两名可行动的规则角色。'
      : repeated ? '发起方与应对方须为不同角色。' : `世界节点 · ${spaceName(focus)}`;
  }
  function renderContestCheckForm(state) {
    const form = byId('domain-contest-check'), focus = state.space.focus;
    const scope = `${workspaceScope}/${focus.generation}`;
    const eligible = eligibleWorldCheckCharacters().map(character => character.id);
    for (const side of form.querySelectorAll('[data-contest-side]')) {
      const select = side.elements.characterId;
      if (form.dataset.scope !== scope) select.value = '';
      options(select, eligible, personName);
      select.disabled = eligible.length < 2;
    }
    form.dataset.scope = scope;
    updateContestCheckAvailability();
    const result = byId('contest-check-result');
    result.replaceChildren();
    const latest = focus.space?.kind === 'WORLD' && state.latestChecks['contest-check'];
    if (latest) renderContestCheckResult(result, latest);
  }
  function renderContestCheckResult(parent, root, showSequence = false) {
    const audit = JSON.parse(root.after), request = JSON.parse(root.space.request);
    const outcome = {INITIATOR_WINS: '发起方获胜', RESPONDER_WINS: '应对方获胜', UNCHANGED: '局势不变'}[audit.outcome];
    text(parent, 'p', `${showSequence ? root.sequence + '. ' : ''}对抗检定 · ${outcome}`);
    text(parent, 'p', `获胜须至少领先 ${audit.minimumWinningMargin} 点。裁定说明：${request.adjudication}`);
    table(parent, ['一方', '角色', '检定', 'd20 原骰', '选用', '属性修正', '熟练', '总值'],
      [['发起方', audit.initiator, request.initiator], ['应对方', audit.responder, request.responder]].map(([side, result, input]) => [
        side, personName(result.characterId), checkName(input), [result.firstD20, result.secondD20].filter(die => die != null).join(' / '),
        result.selectedD20, result.abilityModifier, result.proficiencyBonus, result.total
      ]));
  }
  function renderRuleCharacter(character) {
    const card = document.createElement('article'); card.className = 'card character-card'; const current = character.state;
    text(card, 'strong', `${personName(character.id)} · ${character.kind === 'NPC' ? 'NPC' : '角色'}${character.active ? '' : ' · 离队'}`);
    const placement = placeFor(character.id);
    text(card, 'p', placement ? `${spaceName(placement.space)}${inFocus(character.id) ? ' · 执行焦点' : ' · 后台冻结'}` : '尚未安置');
    text(card, 'span', `${character.hitPoints} / ${character.maximumHitPoints}`, 'hp');
    text(card, 'p', `${character.level} 级 · 防护等级 ${character.armorClass ?? '待裁定'} · 熟练 +${current.proficiencyBonus} · ${current.health?.dead ? '已死亡' : current.health?.stable ? '稳定' : '存活'} · 临时生命值 ${current.health?.temporaryHitPoints || 0}`);
    table(card, abilityNames, [abilities.map(key => current.abilities?.['ability.' + key] ?? '—')]);
    text(card, 'p', `职业：${(current.classes || []).map(entry => `${ruleName(entry.characterClass)} ${entry.level}`).join('、')}`);
    text(card, 'p', `资源：${(current.resources || []).map(resource => `${ruleName(resource.identity)} ${resource.unlimited ? '不限' : `${resource.current}/${resource.maximum}`}`).join('；') || '无'}`);
    text(card, 'p', `生命骰：${(current.hitDicePools || []).map(pool => `${pool.current}/${pool.maximum} d${pool.sides}`).join('；') || '无'}`);
    text(card, 'p', `装备：${(current.equipment || []).map(item => `${ruleName(item.item)}（${locationName(item.location)}）`).join('；') || '无'}`);
    text(card, 'p', `特性：${(current.features || []).map(feature => ruleName(feature.feature)).join('；') || '无'}`);
    text(card, 'p', `熟练：${(current.proficiencies || []).map(proficiency => ruleName(proficiency.target)).join('；') || '无'}`);
    if (character.expertise?.length)
      text(card, 'p', '专精：' + character.expertise.map(entry => `${entry.name}（熟练贡献 +${entry.proficiencyContribution}）`).join('、'));
    if (current.rest?.active) text(card, 'p', `休息中：${current.rest.active.kind || current.rest.active.restKind} · ${current.rest.active.phase}`);
    if (current.knownCantrips.length) {
      const known = current.knownCantrips.map(entry => ruleName(entry.spell) + '（' + ruleName(entry.characterClass)
        + ' · ' + (ruleFromValue(ruleValue(entry.spell)).executable ? '可施放' : '仅记录') + '）');
      text(card, 'p', '已知戏法：' + known.join('、'));
    }
    if (current.spellbook) {
      text(card, 'p', `法术书：${current.spellbook.learned.map(entry => ruleName(entry.spell)).join('、') || '无'}`);
      text(card, 'p', `已准备法术：${current.spellbook.prepared.map(ruleName).join('、') || '无'}`);
      const day = current.spellbook.lastArcaneRecoveryDay;
      text(card, 'p', day === null || day === undefined ? '奥术回想：尚未使用' : `奥术回想使用日：第 ${day} 日`);
    }
    const recentRecovery = character.history?.events?.findLast(event => Object.keys(event.command?.restInput?.recoveredSpellSlots || {}).length);
    if (recentRecovery) text(card, 'p', `最近${arcaneRecoveryResult(recentRecovery)}`);
    const recentCheck = character.history?.events?.findLast(event => event.checkResult);
    if (recentCheck) text(card, 'p', `最近检定 · ${describeCheckResult(recentCheck)}`);
    const recentHealth = character.history?.events?.findLast(event => event.healthResult);
    if (recentHealth) { const result = recentHealth.healthResult; text(card, 'p', `最近健康操作：${recentHealth.before?.hitPoints ?? '—'} → ${recentHealth.after.hitPoints}；掷骰 ${[...(result.dice || []), result.deathD20, result.recoveryD4].filter(value => value !== null && value !== undefined).join('、') || '无'}`); }
    return card;
  }
  function clockHistory(root) {
    const audit = root.space;
    if (!audit) return [];
    return audit.after.clocks.flatMap(({space, second}) => {
      const old = audit.before.clocks.find(row => sameSpace(row.space, space));
      return !old || old.second === second ? [] : [`${spaceName(space)}时间 ${old.second} 秒 → ${second} 秒`];
    });
  }
  function spaceAudit(root) {
    const {before, after, beforePositions, afterPositions, request} = root.space;
    const input = JSON.parse(request);
    const from = before.focus.space, to = after.focus.space;
    const route = sameSpace(from, to) ? spaceName(from) : `${spaceName(from)} → ${spaceName(to)}`;
    const lines = [`${operationName(root.kind)} · ${route}`];
    if (input.subjects) {
      const places = root.kind === 'scene-leave' ? beforePositions : afterPositions;
      lines.push(input.subjects.map(({id: characterId}) => {
        const grid = places.find(row => row.characterId === characterId)?.grid;
        return personName(characterId) + (grid ? ' ' + cellLabel(grid) : '');
      }).join('、'));
    }
    if (input.minutes != null) lines.push(`${root.kind === 'travel' ? '出发地计时' : '推进'} ${input.minutes} 分钟`);
    lines.push(...clockHistory(root));
    if (input.adjudication) lines.push(`裁定理由 · ${input.adjudication}`);
    return lines.join(' · ');
  }
  function placementHistory(root) {
    const prior = new Map(root.space.beforePositions.map(placement => [placement.characterId, placement]));
    return root.space.afterPositions.flatMap(current => {
      const previous = prior.get(current.characterId);
      if (!previous?.grid || !current.grid || (previous.grid.x === current.grid.x && previous.grid.y === current.grid.y)) return [];
      return [`${personName(current.characterId)} 位置 (${previous.grid.x},${previous.grid.y}) → (${current.grid.x},${current.grid.y})`];
    });
  }
  function meleeContestResult(contest) {
    const participants = `${personName(contest.actorId)} → ${personName(contest.targetId)}`;
    const title = `${meleeLabels[contest.kind]} · ${participants}`;
    if (!contest.outcome) return `${title} · 等待选择防御检定`;
    const outcome = {INITIATOR_WINS: '发起方获胜', RESPONDER_WINS: '应对方获胜', UNCHANGED: '局势不变'}[contest.outcome];
    const attack = contest.attackOrdinal == null ? '' : ` · 已用第 ${contest.attackOrdinal + 1} 次攻击`;
    const skill = meleeSkills[contest.selectedSkill], athletics = meleeSkills.ATHLETICS;
    const escape = contest.kind === 'ESCAPE_GRAPPLE';
    const describe = (score, label) => `${label} d20=${[score.firstD20, score.secondD20].filter(die => die != null).join(' / ')}，选用 ${score.selectedD20}，属性修正 ${score.abilityModifier}，熟练 ${score.proficiencyBonus}，总值 ${score.total}`;
    const scores = contest.initiator && contest.responder
      ? `；分差（发起方减应对方） ${contest.initiator.total - contest.responder.total} 点；${describe(contest.initiator, escape ? skill : athletics)}；${describe(contest.responder, escape ? athletics : skill)}` : '';
    return `${title} · ${outcome}${attack} · 最小获胜分差 ${contest.minimumWinningMargin}${scores}`;
  }
  function dragResult(movement, canResume) {
    const status = {COMPLETED: '完成', STOPPED: '停止'}[movement.status] || '待继续';
    const stopReasons = {GRAPPLE_ENDED: '擒抱关系已结束', ACTOR_INACTIVE_OR_NO_MOVEMENT: '行动者无法继续移动',
      POSITION_CHANGED: '双方位置已变化', SUFFIX_UNAVAILABLE: '余下路径无法执行'};
    const reason = movement.stopReason ? `（${stopReasons[movement.stopReason] || movement.stopReason}）` : '';
    const budget = movement.status === 'PENDING'
      ? ` · 剩余移动力 ${canResume ? (movement.drag.allowanceHalfFeet - movement.spentHalfFeet) / 2 : 0} 尺` : '';
    return `拖带移动 · ${personName(movement.actorId)} → ${personName(movement.drag.targetId)} · ${status}${reason} · 已走 ${movement.cursor}/${movement.path.length} 格 · 已用移动力 ${movement.spentHalfFeet / 2} 尺${budget}`;
  }
  function onHitSaveResult(effect) {
    const save = effect.savingThrow;
    const label = `力量豁免 DC ${effect.difficultyClass}`;
    if (effect.outcome === 'TARGET_DEAD') return `${label} · 目标已死亡，跳过豁免`;
    const dice = [save.firstD20, save.secondD20].filter(die => die != null).join(' / ');
    const mode = save.advantage && save.disadvantage ? '（优势与劣势抵消）' : save.advantage ? '（优势）' : save.disadvantage ? '（劣势）' : '';
    const blessing = save.blessingD4 == null ? '' : `，祝福术 d4=${save.blessingD4}`;
    const roll = save.mode === 'AUTO_FAILURE' ? '自动失败'
      : `d20=${dice}${mode}，选用 ${effect.selectedD20}，属性修正 ${save.abilityModifier}，熟练 ${save.proficiencyBonus}${blessing}，总值 ${save.total}`;
    const result = save.success ? '豁免成功' : '豁免失败';
    const posture = {SAVE_SUCCEEDED: effect.alreadyProne ? '仍然倒地' : '保持站立',
      PRONE_APPLIED: '目标倒地', ALREADY_PRONE: '目标已倒地',
      CONDITION_IMMUNE: `免疫倒地（${ruleName(effect.immunitySource)}）`}[effect.outcome];
    return [label, roll, result, posture].filter(Boolean).join(' · ');
  }
  function rangedDetails(shot) {
    const band = shot.distanceFeet > shot.normalRangeFeet ? '长射程' : '正常射程';
    return `${shot.distanceFeet} 尺（${band}）${shot.closeEnemy ? ' · 近身敌人造成劣势' : ''}`;
  }
  const coverNames = {NONE: '无掩护', HALF: '半掩护（AC +2）', THREE_QUARTERS: '四分之三掩护（AC +5）', TOTAL: '全掩护'};
  const observationActions = {HIDE: '躲藏', SEARCH: '搜索', NIMBLE_HIDE: '灵巧逃脱（躲藏）', NIMBLE_DISENGAGE: '灵巧逃脱（撤离）',
    CUNNING_HIDE: '灵巧动作（躲藏）',
    START: '开场隐匿', REENTER_COMBAT: '开场隐匿'};
  function attackSight(attack) {
    const details = [];
    if (!attack.attackerSeesTarget) details.push('攻击者看不见目标');
    if (!attack.targetSeesAttacker) details.push('目标看不见攻击者');
    if (attack.targetCover !== 'NONE') details.push(coverNames[attack.targetCover]);
    if (!attack.targetAtAimedPosition) details.push('瞄准格已空');
    return details.length ? ' · ' + details.join(' · ') : '';
  }
  function observationResult(check) {
    const prefix = personName(check.actorId) + ' · ' + observationActions[check.kind];
    const roll = check.roll;
    if (!roll) return prefix;
    const dice = [roll.firstD20, roll.secondD20].filter(value => value != null).join(' / ');
    const results = check.contests.map(contest => personName(contest.counterpartId) + ' ' + contest.opposingScore
      + (contest.hiddenAfter ? '（仍未发现）' : '（已发现）'));
    const source = check.rollSource && check.rollSource !== check.actorId ? `共用 ${personName(check.rollSource)} 的原骰` : null;
    const modifiers = check.openingOperationId ? `，选用 ${roll.selectedD20}，属性修正 ${roll.abilityModifier}，技能加值 ${roll.skillBonus}` : '';
    return [prefix, source, `d20=${dice}${modifiers}，总值 ${roll.total}`, ...results].filter(Boolean).join(' · ');
  }
  function renderObservation(box, battle) {
    const {cells, pairs, checks} = battle.observation;
    if (cells.length) table(box, ['标记格位', '允许躲藏', '遮挡视线', '掩护'], cells.map(cell => [
      cell.position.x + ', ' + cell.position.y, cell.hideAllowed ? '是' : '否', cell.blocksSight ? '是' : '否', coverNames[cell.cover]
    ]));
    if (pairs.length) table(box, ['观察者', '当前不可见的生物', '最后已知格位'], pairs.map(pair => [
      personName(pair.observerId), personName(pair.subjectId),
      pair.lastKnownPosition ? pair.lastKnownPosition.x + ', ' + pair.lastKnownPosition.y : '未知'
    ]));
    if (checks.length) text(box, 'p', observationResult(checks.at(-1)), 'observation-result');
  }
  function rollMode(advantage, disadvantage) {
    return advantage && disadvantage ? '优势与劣势抵消' : advantage ? '优势' : disadvantage ? '劣势' : '无优劣势';
  }
  function attackRoll(event, attack) {
    const dice = [attack.firstD20, attack.secondD20].filter(die => die != null).join(' / ');
    const total = event.attackTotals[attack.frameKey];
    const modifier = attack.monsterAttack ? `命中修正 ${attack.monsterAttack.hitBonus}`
      : `属性修正 ${attack.abilityModifier}，熟练 ${attack.proficiencyBonus}`
        + (attack.blessingD4 != null ? `，祝福术 d4=${attack.blessingD4}` : '');
    const target = event.before?.combatants.find(actor => actor.characterId === attack.targetId);
    const dodge = target?.dodging ? '，目标当时处于闪避状态' : '';
    return `${rollMode(attack.advantage, attack.disadvantage)} · d20=${dice}，选用 ${attack.selectedD20}，${modifier}，总值 ${total}，护甲等级 ${attack.finalArmorClass}${dodge}`;
  }
  function characterShotResult(event, attack) {
    const shot = attack.rangedAttack;
    const outcome = attack.sneakAttack?.status === 'PENDING' ? '等待偷袭决定' : attack.status !== 'RESOLVED' ? '等待反应结算' : !attack.hit ? '未命中'
      : `${attack.critical ? '重击' : '命中'} · 伤害 ${attack.damageAmount}`;
    return `${personName(attack.actorId)} → ${personName(attack.targetId)} · 射击 · ${rangedDetails(shot)} · 已用 1 支箭 · ${attackRoll(event, attack)} · ${outcome}${attackSight(attack)}`;
  }
  function sneakAttackResult(event, attack) {
    const sneak = attack.sneakAttack;
    const total = event.attackTotals[attack.frameKey];
    const cause = sneak.nearbyEnemyId ? `目标身旁有 ${personName(sneak.nearbyEnemyId)}` : '本次攻击有优势';
    const hit = `${personName(attack.actorId)} → ${personName(attack.targetId)} · 第 ${sneak.turnNumber} 回合 · 攻击总值 ${total} · ${attack.critical ? '重击' : '命中'} · ${cause}`;
    if (sneak.status === 'PENDING') return `${hit} · 等待偷袭决定`;
    const outcome = sneak.status === 'USED' ? `已使用偷袭，额外 d6=${sneak.damageDice.join('、')}` : '已放弃偷袭';
    return `${hit} · ${outcome} · 伤害合计 ${attack.damageAmount}`;
  }
  function cantripAttackResult(event, attack, cast) {
    const damage = attack.spellAttack.damage;
    const outcome = attack.status !== 'RESOLVED' ? '等待反应' : !attack.hit ? '未命中'
      : attack.spellAttack.targetDeadBeforeDamage ? '命中，结算伤害前目标已死亡，未掷伤害骰'
      : `${attack.critical ? '重击' : '命中'}，伤害骰 ${damage.dice.join(' + ')}，实际伤害 ${damage.effectiveDamage}`;
    return `${personName(attack.actorId)} → ${personName(attack.targetId)} · ${ruleName(cast.spell)} · ${attackRoll(event, attack)} · ${outcome}`;
  }
  function cantripSaveResult(cast) {
    const {savingThrow: save, damage} = cast.sacredFlame;
    const d20 = [save.firstD20, save.secondD20].filter(die => die != null).join(' / ') || '自动失败';
    return `${personName(cast.actorId)} → ${personName(cast.targets[0])} · ${ruleName(cast.spell)} · 敏捷豁免 ${d20}，总值 ${save.total} 对 DC ${save.difficultyClass} · ${save.success ? '豁免成功' : '豁免失败'}`
      + (damage ? `，伤害骰 ${damage.dice.join(' + ')}，实际伤害 ${damage.effectiveDamage}` : '，实际伤害 0');
  }
  function resolvedCastResult(cast, attacks, rollEvent) {
    if (cast.slotLevel === 0 && cast.slotResource === null) {
      const attack = attacks.find(entry => entry.spellAttack?.castFrameKey === cast.frameKey);
      if (Boolean(cast.sacredFlame) === Boolean(attack))
        throw new Error('戏法结算记录缺少唯一的豁免或攻击结果');
      const result = cast.sacredFlame ? cantripSaveResult(cast) : cantripAttackResult(rollEvent(attack), attack, cast);
      return `${result} · 零环戏法，不消耗法术位`;
    }
    if (!Number.isInteger(cast.slotLevel) || cast.slotLevel < 1 || !cast.slotResource)
      throw new Error('施法记录中的环级与法术位资源不符');
    const caster = roster().find(character => character.id === cast.actorId);
    const slot = caster?.state.resources.find(resource => ruleValue(resource.identity) === ruleValue(cast.slotResource));
    const targets = cast.targets.map(id => roster().find(character => character.id === id)).filter(Boolean);
    const healing = cast.healingDice.length ? `原骰 d8=${cast.healingDice.join('、')}，加值 ${cast.healingModifier}，实际恢复 ${cast.appliedHealing}` : '';
    const balance = `${cast.slotLevel} 环法术位` + (slot ? `当前 ${slot.current}/${slot.maximum}` : '当前余量不可用');
    const details = [healing, ...targets.map(c => `${personName(c.id)} 当前 ${c.hitPoints}/${c.maximumHitPoints}`), balance];
    return `${personName(cast.actorId)} · ${ruleName(cast.spell)}：${details.filter(Boolean).join('；')}`;
  }
  function monsterAttackResult(event, attack) {
    const evidence = attack.monsterAttack;
    const name = monsterAttackName(evidence.action), actor = personName(attack.actorId), target = personName(attack.targetId);
    const kind = attack.rangedAttack ? `远程攻击 · ${rangedDetails(attack.rangedAttack)}` : attack.opportunityAttack ? '借机攻击' : '近战攻击';
    const roll = attackRoll(event, attack);
    const pack = evidence.packTacticsAllies.length ? ` · 集群战术（${evidence.packTacticsAllies.map(personName).join('、')}）` : '';
    const title = `${actor} → ${target} · ${kind} · ${name} · ${roll}${pack}${attackSight(attack)}`;
    if (attack.status !== 'RESOLVED') return `${title} · 等待结算`;
    if (!attack.hit) return `${title} · 未命中`;
    const damageTypes = {PIERCING: '穿刺', SLASHING: '挥砍', FIRE: '火焰'};
    const damage = evidence.damageComponents.map(component =>
      `${damageTypes[component.damageType] || component.damageType} d${component.diceSides}=${component.dice.join(' / ')}，修正 ${component.modifier}，原值 ${component.rawDamage}，有效 ${component.effectiveDamage}`);
    const result = `${title} · ${attack.critical ? '重击' : '命中'} · ${damage.join(' · ')} · 有效伤害合计 ${attack.damageAmount}`;
    return evidence.onHit ? `${result} · ${onHitSaveResult(evidence.onHit)}` : result;
  }
  const cellLabel = position => `(${position.x}, ${position.y})`;
  function knockoutResult(attack) {
    const {actorId, targetId, damageAmount, knockout} = attack;
    const target = personName(targetId);
    if (knockout.disposition === 'PENDING') return `${personName(actorId)} 对 ${target} 造成 ${damageAmount} 点近战伤害，等待决定结算方式`;
    return knockout.disposition === 'KNOCKED_OUT'
      ? `${personName(actorId)} 击昏 ${target} · 生命值 0 · 昏迷且稳定`
      : `${personName(actorId)} 对 ${target} 按通常规则结算 ${damageAmount} 点近战伤害`;
  }
  function handoffHealth(hp, maximum, condition) {
    if (hp == null) return '—';
    const {dead, stable, temporaryHitPoints} = condition;
    const status = dead ? '已死亡' : hp > 0 ? '存活' : stable ? '昏迷且稳定' : '昏迷 · 未稳定';
    const deadline = condition.stableRecoveryMinute != null
      ? ` · 恢复期限为个人经历第 ${condition.stableRecoveryMinute * 60 + condition.stableRecoverySecond} 秒`
      : condition.stableRecoverySecond != null ? ` · 恢复期限为所在空间第 ${condition.stableRecoverySecond} 秒` : '';
    return `${hp}${maximum == null ? '' : ' / ' + maximum} · ${status}${temporaryHitPoints ? ' · 临时生命值 ' + temporaryHitPoints : ''}${deadline}`;
  }
  function ceasefireRows(event) {
    const facts = event.ceasefire;
    const battle = event.resolution.after;
    const withdrawals = new Map(facts.withdrawals.map(entry => [entry.actorId, entry]));
    const participants = new Set([...battle.combatants.map(actor => actor.characterId), ...withdrawals.keys()]);
    return [...participants].map(id => {
      const withdrawal = withdrawals.get(id), placement = facts.positions[id];
      const monster = facts.monsters[id], health = facts.characters[id];
      const location = placement?.grid ? cellLabel(placement.grid) : placement ? spaceName(placement.space) : '未定位';
      const equipment = health?.equipment.map(item => {
        const ground = item.location === 'GROUND' ? ' ' + cellLabel({x: item.groundX, y: item.groundY}) : '';
        return `${ruleName(item.item)} · ${locationName(item.location)}${ground}`;
      }).join('、');
      return [personName(id), withdrawal ? `已撤出 · 最后场景格 ${cellLabel(withdrawal.position)}` : '留在场景',
        location, monster ? handoffHealth(monster.hitPoints, null, {...monster, stable: monster.stableRecoverySecond != null})
          : handoffHealth(health?.hitPoints, health?.maximumHitPoints, health?.health), equipment || '—'];
    });
  }
  function attackOutcome(attack) {
    const hit = attack.critical ? '命中（重击）' : '命中';
    if (attack.status === 'RESOLVED') return `${attack.hit ? hit : '未命中'} · 伤害 ${attack.damageAmount}`;
    if (attack.status === 'DAMAGE_PENDING_OUTCOME') return `${hit} · 伤害 ${attack.damageAmount} · 等待击昏决定，尚未扣血`;
    if (attack.sneakAttack?.status === 'PENDING') return `${hit} · 等待偷袭决定，伤害尚未结算`;
    return '初步命中 · 等待反应结算，最终命中与伤害待定';
  }
  function changedAttack(attack, prior) {
    return prior?.status !== attack.status || prior?.sneakAttack?.status !== attack.sneakAttack?.status;
  }
  function attackOutput(event, attack) {
    const result = `${personName(attack.actorId)} → ${personName(attack.targetId)} · ${attackOutcome(attack)}`;
    if (attack.status !== 'RESOLVED') return result + '。请处理“下一步与反应”。';
    const change = event.resolution.healthChanges.find(entry =>
      entry.frameKey === attack.frameKey && entry.characterId === attack.targetId);
    const monsterHp = battle => battle.monsters.find(entry => entry.monsterId === attack.targetId)?.hitPoints;
    const current = roster().find(entry => entry.id === attack.targetId)?.hitPoints;
    const before = change?.before.hitPoints ?? monsterHp(event.before) ?? current;
    const after = change?.after.hitPoints ?? monsterHp(event.resolution.after) ?? current;
    return `${result} · 目标生命值 ${before} → ${after}`;
  }
  function combatAudit(event, state = domain()) {
    const before = event.before, after = event.resolution.after;
    const previous = before?.meleeControl, current = after.meleeControl;
    const details = [];
    const opening = ['START', 'REENTER_COMBAT'].includes(event.command.kind);
    const {kind, actorId, targetId} = event.command;
    const actor = after.combatants.find(row => row.characterId === actorId);
    const name = actorId ? personName(actorId) : '';
    if (kind === 'END_TURN') {
      const next = currentTurnActor(after);
      details.push(`${name}结束回合` + (next ? ` → 第 ${after.round} 轮 · ${personName(next)}` : ''));
    } else if (kind === 'DODGE' && actor?.dodging) {
      details.push(`${name} · 闪避已生效 · 普通动作剩余 ${actor.actionsRemaining}`);
    } else if (['MOVE', 'EXPLORATION_MOVE', 'CONTINUE_MOVEMENT'].includes(kind)) {
      const pending = after.flows.some(flow => flow.status === 'ACTIVE');
      const label = kind === 'EXPLORATION_MOVE' ? '探索移动' : kind === 'CONTINUE_MOVEMENT' ? '继续移动' : '移动';
      details.push(`${name} · ${label}${pending ? '（待继续结算）' : ''}`);
    } else if (kind === 'CAST') {
      const input = event.command.castInput;
      details.push(`${name} · 施放${ruleName(input.spell)}` + (input.targets.length ? ' → ' + input.targets.map(personName).join('、') : ''));
    }
    if (event.command.kind === 'RECOVER_DROPPED_ITEM') {
      const {actorId, itemId} = event.command;
      const recovery = state.characters.find(character => character.id === actorId)?.history.events.find(child =>
        child.command.kind === 'SCENE_DROPPED_ITEM_RECOVERED' && child.command.combatInput?.combatOperationId === event.operationId);
      const item = recovery?.before.equipment.find(entry => entry.itemId === itemId);
      if (item) details.push(`${personName(actorId)} 从 ${spaceName({kind: 'SCENE', id: item.groundCombatId})} ${cellLabel({x: item.groundX, y: item.groundY})} 取回${ruleName(item.item)}`);
    }
    if (event.command.kind === 'EXPLORATION_CAPTURE_MONSTER') details.push(`${personName(event.command.actorId)} · 设为看押`);
    if (event.command.kind === 'EXPLORATION_RELEASE_MONSTER') details.push(`${personName(event.command.actorId)} · 解除看押`);
    if (event.command.kind === 'SET_SCENE_EXIT') details.push(`指定场景撤出格 ${cellLabel(after.handoff.exit)}`);
    if (event.command.kind === 'CONFIRM_CEASEFIRE') {
      details.push('确认停战，恢复探索');
      for (const row of ceasefireRows(event)) details.push(row.join(' · '));
    }
    for (const withdrawal of after.handoff?.withdrawals || []) {
      if (withdrawal.operationId === event.operationId)
        details.push(`${personName(withdrawal.actorId)} 从 ${cellLabel(withdrawal.position)} 撤出战斗`);
    }
    for (const check of after.observation.checks) {
      if (check.operationId === event.operationId || check.openingOperationId === event.operationId)
        details.push(observationResult(check));
    }
    if (opening) for (const [name, total, dice, source, surprised] of initiativeRows(after))
      details.push(`${name} · 先攻 ${total}（${dice}，${source}） · ${surprised}`);
    for (const contest of current?.contests || []) {
      const prior = previous?.contests.find(entry => entry.contestKey === contest.contestKey);
      if (!prior || prior.outcome !== contest.outcome) details.push(meleeContestResult(contest));
    }
    for (const grapple of current?.grapples || []) {
      const prior = previous?.grapples.find(entry => entry.grappleKey === grapple.grappleKey);
      if (grapple.endReason && !prior?.endReason) details.push(`${personName(grapple.grapplerId)} → ${personName(grapple.targetId)} · 擒抱结束（${grappleEndLabels[grapple.endReason]}）`);
      else if (!prior) details.push(`${personName(grapple.grapplerId)} → ${personName(grapple.targetId)} · 确立擒抱`);
    }
    for (const fact of event.resolution.facts) {
      if (fact.kind === 'SHOVED_PRONE') details.push(`${personName(fact.subjectId)} 倒地`);
    }
    for (const flow of after.flows) {
      const earlier = before?.flows.find(old => old.flowKey === flow.flowKey);
      for (const attack of flow.attacks) {
        const prior = earlier?.attacks.find(previous => previous.frameKey === attack.frameKey);
        if (attack.knockout && attack.knockout.disposition !== prior?.knockout?.disposition) details.push(knockoutResult(attack));
        if (!changedAttack(attack, prior)) continue;
        if (attack.sneakAttack) details.push(sneakAttackResult(event, attack));
        if (attack.spellAttack) details.push(cantripAttackResult(event, attack, flow.casts.find(c => c.frameKey === attack.spellAttack.castFrameKey)));
        else if (attack.monsterAttack) details.push(monsterAttackResult(event, attack));
        else if (attack.rangedAttack) details.push(characterShotResult(event, attack));
        else details.push(`${personName(attack.actorId)} → ${personName(attack.targetId)} · 近战攻击 · ${attackRoll(event, attack)} · ${attackOutcome(attack)}`);
      }
      for (const cast of flow.casts) {
        const prior = earlier?.casts.find(c => c.frameKey === cast.frameKey);
        if (cast.sacredFlame && !prior?.sacredFlame) details.push(cantripSaveResult(cast));
      }
      for (const movement of flow.movements.filter(move => move.drag)) {
        const prior = earlier?.movements.find(move => move.movementKey === movement.movementKey);
        if (!prior || movement.cursor !== prior.cursor || movement.status !== prior.status)
          details.push(dragResult(movement, liveGrapples(after).some(grapple => grapple.grappleKey === movement.drag.grappleKey)));
      }
    }
    if (!details.length) {
      const label = combatActions.get(kind) || ({
        MONSTER_ATTACK: '怪物攻击', BEGIN_ATTACK: '开始攻击动作', READY_ATTACK: '预备攻击', READY_MOVE: '预备移动',
        READY_SPELL: '预备施法', RELEASE_READY: '释放预备动作', PASS_REACTION: '放弃反应', CONTINUE_FLOW: '继续结算',
        ADVANCE_WINDOW: '推进反应窗口', DECLARE_SHIELD: '宣告护盾术', DECLARE_COUNTERSPELL: '宣告法术反制',
        SET_OBSERVATION_CELL: '设置观察格', CREATE_ENVIRONMENT_ZONE: '创建环境区域', END_ENVIRONMENT_ZONE: '结束环境区域',
        EXPLORATION_HEALTH: '探索健康效果', OPEN_SCENE: '开启场景', CLOSE_SCENE: '关闭场景'
      })[kind] || kind;
      details.push([name, label, targetId && personName(targetId)].filter(Boolean).join(' · '));
    }
    return details;
  }
  function showCampaignNotes(enabled) {
    const toggle = byId('campaign-notes-toggle');
    toggle.setAttribute('aria-pressed', String(enabled));
    toggle.textContent = enabled ? '最近记录' : '只看便笺';
    byId('storage-history').hidden = enabled;
    byId('storage-notes').hidden = !enabled;
    if (!byId('campaign-log-overlay').hidden) loadHistory();
  }
  function clearHistory() {
    logRequest?.abort();
    logRequest = null;
    logCursors = [0];
    byId('storage-history').replaceChildren();
    byId('storage-notes').replaceChildren();
    byId('campaign-log-overlay').setAttribute('aria-busy', 'false');
    byId('campaign-log-position').textContent = '';
    byId('campaign-capacity').hidden = true;
  }
  function renderCapacity(capacity) {
    if (!capacity) return;
    const panel = byId('campaign-capacity'), list = panel.querySelector('dl');
    const input = capacity.replayBytes, results = capacity.expandedBytes;
    const rows = [
      ['存档文件', capacity.fileBytes, true],
      ['战役记录', capacity.roots, false],
      ['大记录额外原文', input.extra, true],
      ['大记录额外事件', results.extra, true],
      ['本卷派生量', capacity.activeBytes, true],
      ['文件 JSON 节点', capacity.fileNodes, false]
    ];
    const mib = value => (value / 1048576).toFixed(2);
    const amount = ({used, limit}, bytes) => bytes
      ? `${mib(used)} / ${limit / 1048576} MiB`
      : `${used.toLocaleString('zh-CN')} / ${limit.toLocaleString('zh-CN')}`;
    panel.querySelector('summary').textContent =
      `存档 ${amount(capacity.fileBytes, true)} · 已归档 ${capacity.volumes} 卷 · 待归档 ${capacity.openRoots} 条`;
    panel.querySelector('p').textContent =
      `重演原文 ${mib(input.used)} MiB，累计派生量 ${mib(results.used)} MiB。每条记录的原文超过 ${input.perRoot / 1024} KiB、`
      + `事件合计超过 ${results.perRoot / 1024} KiB 的部分才计入额外用量。封卷后文件可能变小，离场和回访也需要余量。`;
    list.replaceChildren();
    for (const [name, meter, bytes] of rows) {
      const row = document.createElement('div');
      text(row, 'dt', name);
      const value = text(row, 'dd', amount(meter, bytes));
      if (bytes) {
        const remaining = meter.limit - meter.used;
        value.title = `剩余 ${remaining.toLocaleString('zh-CN')} 字节`;
        if (remaining < 1048576) text(row, 'small', value.title);
      }
      list.append(row);
    }
    panel.hidden = false;
  }
  async function loadHistory(cursors = [0]) {
    const current = view.campaign, overlay = byId('campaign-log-overlay');
    if (!current || overlay.hidden) return;
    clearHistory();
    const request = logRequest = new AbortController();
    const notes = !byId('storage-notes').hidden;
    const earlier = byId('campaign-log-older'), later = byId('campaign-log-newer');
    const position = byId('campaign-log-position');
    earlier.disabled = later.disabled = true;
    overlay.setAttribute('aria-busy', 'true');
    position.textContent = '正在读取记录…';
    const query = new URLSearchParams({runId: view.storage.runId, epoch: current.epoch,
      revision: current.revision, before: cursors.at(-1), filter: notes ? 'notes' : 'all'});
    try {
      const response = await fetch(endpoint + 'history?' + query,
        {credentials: 'same-origin', cache: 'no-store', signal: request.signal});
      const page = await response.json();
      if (logRequest !== request || view.campaign !== current || overlay.hidden) return;
      if (!response.ok || page.runId !== view.storage.runId || page.epoch !== current.epoch
          || page.revision !== current.revision || page.eventTail !== current.domain.eventTail)
        throw new Error('记录版本已变化');
      renderCapacity(page.capacity);
      if (notes) {
        for (const root of page.roots) text(byId('storage-notes'), 'li', `${root.sequence}. ${root.after}`);
        byId('storage-notes').scrollTop = 0;
      } else {
        renderHistory(restoreEventViews(page));
        const list = byId('storage-history');
        list.scrollTop = list.scrollHeight;
      }
      logCursors = cursors;
      logOlder = page.olderBefore;
      earlier.disabled = !logOlder;
      later.disabled = cursors.length === 1;
      position.textContent = page.roots.length
        ? `第 ${page.roots[0].sequence}–${page.roots.at(-1).sequence} 条 · 共 ${page.eventTail} 条战役记录`
        : notes ? '尚未提交战役便笺。' : '暂无战役记录。';
    } catch (error) {
      if (logRequest !== request || request.signal.aborted) return;
      byId('storage-history').replaceChildren();
      byId('storage-notes').replaceChildren();
      byId('campaign-capacity').hidden = true;
      position.textContent = '无法读取这一页，请刷新工作台后重试。';
    } finally {
      if (logRequest === request) overlay.setAttribute('aria-busy', 'false');
    }
  }
  function renderHistory(state) {
    const history = byId('storage-history');
    const combatEvents = new Map(state.combats.flatMap(battle =>
      battle.events.map(event => [event.operationId, event])));
    for (const root of state.roots) {
      if (['scene-enter', 'scene-leave', 'travel', 'space-time'].includes(root.kind)) {
        text(history, 'li', `${root.sequence}. ${spaceAudit(root)}`);
      } else if (root.kind === 'manual-check') {
        const audit = JSON.parse(root.after), result = audit.result, details = [`${root.sequence}. 自由卡检定 · ${personName(root.subjectId)} · ${result.success ? '成功' : '失败'}`];
        details.push(`d20 ${result.dice.join(' / ')}，选用 ${result.dice[Number(result.selectedIndex)]}；调整值 ${result.modifier}；总值 ${result.total}`);
        for (const change of audit.cards || []) {
          const before = change.before?.current, after = change.after?.current;
          if (before && after && before.fields['hp.current'] !== after.fields['hp.current']) details.push(`${personName(after.id)} 生命值 ${before.fields['hp.current']} → ${after.fields['hp.current']}`);
        }
        for (const change of audit.items || []) if (change.after) details.push(`${change.after.name} 数量 ${change.before?.quantity || 0} → ${change.after.quantity}`);
        const request = result.request, chosen = result.success ? request.success || request.successEffects : request.failure || request.failureEffects;
        if (chosen?.length) details.push(`应用顺序：${chosen.map(effect => {
          if (effect.placement) return `定位到 (${effect.placement.x},${effect.placement.y})`;
          if (effect.amount !== undefined) return `生命值 ${effect.amount}`;
          return effect.itemKey || effect.quantity ? '给予物品' : '记录消息';
        }).join(' → ')}`);
        details.push(...placementHistory(root));
        for (const effect of chosen || []) if (typeof effect.text === 'string' && effect.text) details.push(effect.text);
        text(history, 'li', details.join('；'));
      } else if (root.kind === 'group-check') {
        renderGroupCheckResult(text(history, 'li', ''), root, true, state);
      } else if (root.kind === 'contest-check') {
        renderContestCheckResult(text(history, 'li', ''), root, true, state);
      } else if (root.kind === 'check-effects') {
        const audit = JSON.parse(root.after);
        const executor = state.characters.find(character => character.id === root.subjectId);
        const check = executor.history.events.find(event => event.operationId === audit.checkOperationId);
        const details = [`${root.sequence}. 检定及后果 · ${personName(executor.id)} · ${describeCheckResult(check)}`];
        if (audit.healthOperationId) {
          for (const character of state.characters) {
            const event = character.history.events.find(event => event.operationId === audit.healthOperationId);
            if (event) details.push(`${personName(character.id)} 生命值 ${event.before.hitPoints} → ${event.after.hitPoints}`);
          }
        }
        if (audit.itemAfter) details.push(`${audit.itemAfter.name} 数量 ${audit.itemBefore.quantity} → ${audit.itemAfter.quantity}`);
        details.push(...placementHistory(root));
        if (audit.message) details.push(audit.message);
        text(history, 'li', details.join('；'));
      } else if (root.kind === 'scene-place') {
        text(history, 'li', [`${root.sequence}. DM 直接定位`, ...placementHistory(root)].join('；'));
      } else {
        const combatEvent = combatEvents.get(root.operationId);
        const audit = combatEvent ? combatAudit(combatEvent, state) : [];
        if (audit.length) {
          text(history, 'li', [`${root.sequence}. ${audit[0]}`, ...audit.slice(1), ...placementHistory(root), ...clockHistory(root)].join('；'));
          continue;
        }
        const event = state.characters.find(character => character.id === root.subjectId)?.history?.events?.find(event => event.operationId === root.operationId);
        const recovery = arcaneRecoveryResult(event);
        const check = event?.checkResult ? describeCheckResult(event) : '';
        text(history, 'li', `${root.sequence}. ${operationName(root.kind)}${allPeople().some(character => character.id === root.subjectId) ? ` · ${personName(root.subjectId)}` : ''}${root.kind === 'note' ? ` · ${root.after}` : ''}${check ? ` · ${check}` : ''}${recovery ? ` · ${recovery}` : ''}`);
      }
    }
  }
  function renderDomain(state) {
    refreshRuleChoices();
    renderSpaces(state);
    renderCharacterBrowser();
    renderGroupCheckForm(state);
    renderContestCheckForm(state);
    byId('storage-history').dataset.eventTail = String(state.eventTail);
    if (!byId('campaign-log-overlay').hidden) loadHistory();
    const world = byId('domain-world-summary'); world.replaceChildren();
    text(world, 'h3', '场景概览');
    table(world, ['地点', '相邻地点', '当前角色'], (state.nodes || []).map(node => [spaceName({kind: 'WORLD', id: node.id}),
      (node.adjacent || []).map(id => spaceName({kind: 'WORLD', id})).join('、'),
      (state.positions || []).filter(position => position.space.kind === 'WORLD' && position.space.id === node.id).map(position => personName(position.characterId)).join('、')]));
    table(world, ['物品记录', '持有人', '数量'], (state.items || []).map(item => [item.name, personName(item.characterId), item.quantity]));
    const rules = byId('domain-rule-catalog'); rules.replaceChildren();
    const members = state.rules?.binding?.members || [];
    text(rules, 'p', '本战役规则：' + members.map(member => `${member.moduleKey}@${member.releaseVersion}`).join(' → '));
    table(rules, ['规则', '类别', '当前用途', '字段覆盖来源'], catalog().map(rule => [rule.name, ruleCategory(rule.type),
      rule.executable ? '支持自动处理' : rule.description || '资料说明',
      (rule.overrides || []).map(source => `${source.field}：${source.moduleKey}@${source.releaseVersion}`).join('；') || '原始声明']));
    const limitations = state.rules?.limitations;
    byId('domain-limitations').textContent = Array.isArray(limitations) ? limitations.join('；') : limitations || '';
    renderCombat(state);
    renderManual();
  }
  function operationName(kind) {
    return ({'character-create': '创建角色', 'character-profile': '调整角色资料', 'character-command': '角色操作',
      'combat-command': '战斗行动', 'node-create': '建立地点', 'node-link': '连接地点', position: '调整位置', item: '物品记录', note: '便笺',
      'adjudicated-check': '裁定并执行检定', 'proposal-link-check': '关联检定结果',
      'member-add': '新增玩家成员', 'member-update': '更新玩家成员', 'control-set': '设置角色控制权',
      'share-set': '设置共享范围', 'exploration-set': '设置探索许可',
      'manual-create': '创建自由卡', 'manual-profile': '更新自由卡资料', 'manual-field': '更新自由卡数值', 'manual-class': '更新自由卡职业等级',
      'manual-proficiency': '更新自由卡熟练', 'manual-item': '更新自由卡物品', 'focus-set': '切换焦点', 'scene-create': '建立场景',
      'scene-enter': '进入场景', 'scene-leave': '离开场景', 'scene-mode': '转换场景模式', 'scene-close': '关闭场景',
      'space-time': '推进空间时间', 'space-move': '裁定局部移动', 'space-unplace': '撤除安置', 'travel': '沿世界路线转移',
      'monster-create': '创建并安置怪物',
      CHARACTER_CREATED: '创建角色', CHARACTER_PROFILE: '调整角色资料', CHARACTER_ADVANCED: '角色升级',
      CHECK_RESOLVED: '掷骰检定', PASSIVE_CHECK_RESOLVED: '被动检定', HEALTH_EFFECT_RESOLVED: '健康效果', ITEM_ACQUIRED: '取得装备', ITEM_EQUIPPED: '装备物品',
      NOTE: '便笺', NODE_CREATED: '建立地点', NODE_LINKED: '连接地点', POSITION: '调整位置', ITEM: '物品记录', COMBAT: '战斗行动'})[kind] || kind;
  }
  const battleHistory = id => domain()?.combats?.find(history => history.current.combatId === id);
  const battleFor = id => battleHistory(id)?.current;
  const captured = (battle, id) => battle?.monsters.some(monster => monster.monsterId === id && monster.disposition === 'CAPTURED');
  const fightParticipants = battle => battle?.combatants.filter(actor => !captured(battle, actor.characterId)) || [];
  function weaponTargets(combatId, actorId) {
    const history = battleHistory(combatId), battle = history?.current;
    return battle?.initiative[battle.activeOrdinal]?.characterId === actorId
      ? (history?.weaponTargets || []).filter(id => !captured(battle, id)) : [];
  }
  const meleeLabels = {GRAPPLE: '擒抱', SHOVE_PRONE: '推倒', SHOVE_PUSH: '推开 5 尺', ESCAPE_GRAPPLE: '挣脱擒抱'};
  const meleeSkills = {ATHLETICS: '力量（运动）', ACROBATICS: '敏捷（体操）'};
  const grappleEndLabels = {RELEASED: '主动释放', ESCAPED: '挣脱', GRAPPLER_INCAPACITATED: '擒抱者失能',
    TARGET_DIED: '受擒者死亡', OUT_OF_REACH: '超出触及范围', DEPARTED: '离开场景'};
  const replacementKinds = ['GRAPPLE', 'SHOVE_PRONE', 'SHOVE_PUSH'];
  const characterAttackKinds = ['FORFEIT_ATTACKS', ...replacementKinds];
  const liveGrapples = battle => (battle?.meleeControl?.grapples || []).filter(grapple => !grapple.endReason);
  const meleeInput = values => ({type: 'scene.MeleeInput', sequenceKey: null, attackOrdinal: null, grappleKey: null,
    hand: null, skill: null, destination: null, ...values});
  function baseCombat(kind, actorId = null) {
    return {type: 'scene.Command', kind, actorId, targetId: null, itemId: null, path: [], deployments: [], tieBreakOrder: [],
      flowKey: null, leafKey: null, windowKey: null, opportunityKey: null, castInput: null, readyInput: null, readyKey: null,
      zoneInput: null, zoneKey: null, healthInput: null, seconds: '0', monsterDeployments: [], breathInput: null,
      monsterRestInput: null, meleeInput: null, dragInput: null, monsterAttackInput: null, observationCell: null, opening: null,
      healingAllocations: []};
  }
  function attackFailure(reason) {
    const feedback = `攻击失败 · ${reason}`;
    message(feedback);
    appendCommandOutput(feedback, true);
  }
  function showReceipt(form, root, summary) {
    const row = form.querySelector('.action-receipt') || text(form, 'p', '', 'action-receipt');
    row.setAttribute('role', 'status');
    row.textContent = `上次执行 · 第 ${root.sequence} 条 · ${summary}`;
    form.querySelector('button:not([type="button"])')?.before(row);
  }
  function showDomainReceipt(id, receipt) {
    const root = domain()?.roots.findLast(entry => entry.operationId === receipt.requestId);
    if (!root) return;
    if (id === 'domain-check') {
      const actor = roster().find(entry => entry.id === root.subjectId);
      const key = root.kind === 'check-effects' ? JSON.parse(root.after).checkOperationId : root.operationId;
      const event = actor?.history.events.find(entry => entry.operationId === key);
      if (event?.checkResult) showReceipt(byId(id), root, `${personName(actor.id)} · ${describeCheckResult(event)}`);
    } else if (['travel', 'space-time', 'scene-enter', 'scene-leave'].includes(root.kind)) {
      const result = spaceAudit(root);
      showReceipt(byId(id), root, result);
      appendCommandOutput(result, false, false);
      message(`第 ${root.sequence} 条 · ${result}`);
    }
  }
  async function sendCombat(battle, command, expected = focusToken(), fromCommandLine = false) {
    const attack = ['ATTACK', 'MONSTER_ATTACK'].includes(command.kind);
    if (!battle || battle.combatId !== focusedBattle()?.combatId || expected.generation !== focusToken().generation) {
      (attack ? attackFailure : message)('执行焦点已变化，请重新读取当前行动。'); return;
    }
    const scope = workspaceScope;
    const result = await domainCommand('combat-command', {combatId: battle.combatId, combatVersion: String(battle.version), command}, expected);
    if (!result || workspaceScope !== scope) return result;
    if (!result.receipt) {
      if (attack && result.rejected) attackFailure(result.feedback);
      else if (attack) appendCommandOutput(result.feedback, true);
      return result;
    }
    try {
      showCombatReceipt(battle, command, result.receipt, fromCommandLine);
      return result;
    } catch (failure) {
      return displayFailure(result.receipt, failure);
    }
  }
  function showCombatReceipt(battle, command, receipt, fromCommandLine) {
    const attack = ['ATTACK', 'MONSTER_ATTACK'].includes(command.kind);
    const event = battleHistory(battle.combatId)?.events.findLast(entry => entry.operationId === receipt.requestId);
    const root = domain().roots.findLast(entry => entry.operationId === receipt.requestId);
    if (!event || !root || root.sequence !== receipt.sequence) throw new Error('战斗回执与战役记录不符');
    const budget = battleHistory(battle.combatId)?.turnBudgets?.[command.actorId];
    const details = [...combatAudit(event), ...placementHistory(root), ...clockHistory(root)];
    if (budget && ['MOVE', 'DODGE', 'ATTACK', 'MONSTER_ATTACK'].includes(command.kind)) {
      details.push(`剩余移动 ${budget.movementRemainingHalfFeet / 2} 尺`);
    }
    const feedback = details.join(' · ');
    if (!fromCommandLine) {
      const form = byId(command.kind === 'MONSTER_ATTACK' ? 'domain-monster'
        : command.kind !== 'CAST' ? 'domain-combat'
        : event.command.castInput.slotLevel === 0 ? 'domain-cantrip' : 'domain-cast');
      showReceipt(form, root, ['REENTER_COMBAT', 'CONFIRM_CEASEFIRE'].includes(command.kind)
        ? [combatActions.get(command.kind), ...clockHistory(root)].join(' · ') : feedback);
      if (form.id === 'domain-cantrip') refreshCantripCast();
    }
    // A new attack appends one flow. A reaction or decision updates the named flow in place.
    const flows = event?.resolution.after.flows;
    const flow = attack ? flows?.at(-1) : flows?.find(entry => entry.flowKey === command.flowKey);
    const previous = attack ? null : event?.before.flows.find(entry => entry.flowKey === command.flowKey);
    const lines = [], rolls = [];
    for (const attempt of flow?.attacks || []) {
      const prior = previous?.attacks.find(old => old.frameKey === attempt.frameKey);
      if (changedAttack(attempt, prior)) {
        lines.push(attackOutput(event, attempt));
        rolls.push(attackRoll(event, attempt));
      }
    }
    if (lines.length) appendCommandOutput(lines.join('\n'), false, true, rolls.join('\n'));
    else if (!fromCommandLine) appendCommandOutput(feedback, false, false);
  }
  function openingActor(battle) {
    return fightParticipants(battle).find(actor => roster().some(character => character.id === actor.characterId))?.characterId;
  }
  function combatPreparation() {
    const {nodes, space: {scenes, focus: {space: focus}}} = domain();
    const dmScene = placementScene();
    if (dmScene) return {label: '打开裁定模式', summary: `${spaceName({kind: 'SCENE', id: dmScene.id})} · DM 裁定${sceneMode(dmScene.mode)}`,
      field: '#domain-scene-mode [name="mode"]'};
    const readyScene = scenes.find(scene => {
      if (scene.mode === 'CLOSED' || scene.resolution !== 'RULES') return false;
      const battle = battleFor(scene.id);
      return battle?.status === 'ACTIVE' || (battle?.status === 'EXPLORATION' && fightParticipants(battle).length >= 2 && openingActor(battle));
    });
    if (readyScene) return {label: '选择规则场景', summary: '将已准备的规则场景设为执行焦点。',
      ref: {kind: 'SCENE', id: readyScene.id}, field: '#domain-focus-set'};
    const label = '准备战斗场景';
    if (focus?.kind === 'WORLD') {
      const scene = scenes.find(scene => scene.nodeId === focus.id && scene.resolution === 'RULES'
        && scene.mode === 'EXPLORATION' && !pendingIn(scene.id));
      if (scene) return {label, summary: '在锚点安置参战者，再勾选主体入场。', sceneId: scene.id,
        field: '#domain-scene-enter [name="sceneId"]'};
      return {label, summary: '建立规则场景并安排至少两名参战者入场。', field: '#domain-scene-create [name="name"]'};
    }
    if (nodes.length) return {label, summary: '先将世界地点设为执行焦点，再建立规则场景。',
      ref: {kind: 'WORLD', id: nodes[0].id}, field: '#domain-focus-set'};
    return {label, summary: '先建立世界地点，再创建规则场景并安排参战者。', field: '#domain-node [name="name"]'};
  }
  function showCombatPreparation() {
    const {ref, sceneId, field} = combatPreparation();
    document.querySelector('[data-pane="world"]').click();
    if (ref) {
      byId('domain-space-choice').value = spaceKey(ref);
      renderSpaceBrowser();
    } else if (sceneId) {
      byId('domain-scene-enter').elements.sceneId.value = sceneId;
      renderSpaceEntrySubjects();
    }
    document.querySelector(field).focus();
  }
  function renderCombatControls(battle) {
    byId('domain-combat-controls').hidden = false;
    const opening = battle?.status === 'EXPLORATION';
    const pending = pendingIn(battle?.combatId), actorId = currentTurnActor(battle);
    const ready = opening && fightParticipants(battle).length >= 2 && Boolean(openingActor(battle));
    const prepare = byId('domain-combat-prepare'), start = byId('domain-combat-start'), next = byId('domain-combat-next');
    prepare.hidden = Boolean(battle);
    start.hidden = !opening;
    start.disabled = !ready || pending;
    next.hidden = !actorId;
    next.disabled = pending;
    byId('domain-combat-opening-settings').hidden = !ready || pending;
    byId('domain-combat-show-pending').hidden = !pending;
    const turn = byId('domain-combat-turn');
    if (!battle) {
      const preparation = combatPreparation();
      prepare.textContent = preparation.label;
      turn.textContent = turn.title = preparation.summary;
      return;
    }
    const summary = [spaceName({kind: 'SCENE', id: battle.combatId})];
    if (actorId) summary.push(`第 ${battle.round} 轮`, `当前行动者 ${personName(actorId)}`);
    else summary.push(opening ? '探索' : '当前无行动者');
    if (pending) summary.push('等待反应或结算');
    else if (opening && !ready) summary.push('请安置至少两名参战者，其中至少一名为规则角色。看押中的怪物不计入参战人数');
    turn.textContent = turn.title = summary.join(' · ');
  }
  function pendingButton(parent, label, battle, command) {
    const expected = focusToken(), button = text(parent, 'button', label);
    button.type = 'button'; button.addEventListener('click', () => sendCombat(battle, command, expected));
  }
  function renderGrapples(box, battle, executing) {
    const flow = battle.flows.find(candidate => candidate.status === 'ACTIVE');
    for (const grapple of liveGrapples(battle)) {
      const row = document.createElement('div'); row.className = 'actions grapple-status';
      row.id = `grapple-status-${grapple.grappleKey}`;
      text(row, 'span', `${personName(grapple.grapplerId)} → ${personName(grapple.targetId)} · 擒抱中 · ${locationName(grapple.hand)}`);
      if (executing && battle.status === 'ACTIVE') pendingButton(row, '释放擒抱（无需动作）', battle,
        {...baseCombat('RELEASE_GRAPPLE', grapple.grapplerId), flowKey: flow?.flowKey || null, leafKey: flow?.leafFrameKey || null,
          meleeInput: meleeInput({grappleKey: grapple.grappleKey})});
      box.append(row);
    }
    const contest = battle.meleeControl?.contests.findLast(entry => entry.outcome);
    if (contest) text(box, 'p', meleeContestResult(contest), 'melee-contest-result');
    const drag = battle.flows.flatMap(flow => flow.movements).findLast(movement => movement.drag);
    if (drag) text(box, 'p', dragResult(drag, liveGrapples(battle).some(grapple => grapple.grappleKey === drag.drag.grappleKey)), 'drag-result');
  }
  function initiativeRows(battle) {
    const sizes = new Map();
    for (const entry of battle.initiative) sizes.set(entry.rollSource, (sizes.get(entry.rollSource) || 0) + 1);
    return battle.initiative.map(entry => [personName(entry.characterId), entry.total,
      `d20=${entry.d20}，敏捷修正 ${entry.dexterityModifier}`,
      sizes.get(entry.rollSource) > 1 ? `共用（${personName(entry.rollSource)}）` : '独立',
      entry.surprised ? '开场受惊' : '开场警觉']);
  }
  function renderCombat(state) {
    const combats = state.combats || [], summary = byId('domain-combat-summary'), pending = byId('domain-pending');
    const background = new Set([...summary.querySelectorAll('.background-scene[open]')].map(box => box.dataset.combatId));
    const expandedOrders = new Set([...summary.querySelectorAll('.opening-initiative[open]')].map(order => order.dataset.combatId));
    summary.replaceChildren(); pending.replaceChildren();
    const activeBattle = focusedBattle();
    renderCombatControls(activeBattle);
    for (const select of document.querySelectorAll('.combat-choice'))
      options(select, activeBattle ? [activeBattle.combatId] : [], id => spaceName({kind: 'SCENE', id}));
    refreshCombatActors();
    const priority = history => Number(history.current.combatId === activeBattle?.combatId);
    for (const history of [...combats].sort((a, b) => priority(b) - priority(a))) {
      const battle = history.current;
      const active = battle.initiative?.[battle.activeOrdinal]?.characterId;
      const executing = battle.combatId === activeBattle?.combatId;
      const box = document.createElement(executing ? 'article' : 'details');
      box.className = executing ? 'card' : 'card background-scene';
      box.dataset.combatId = battle.combatId;
      if (!executing) box.open = background.has(battle.combatId);
      const title = `${spaceName({kind: 'SCENE', id: battle.combatId})} · ${battleStatus(battle.status)} · ${executing ? '焦点' : '后台'}`;
      text(box, executing ? 'h3' : 'summary', title);
      if (active && executing && battle.status === 'ACTIVE') text(box, 'p', `第 ${battle.round} 轮 · 当前 ${personName(active)}`);
      if (battle.status !== 'ENDED' && battle.handoff?.exit) text(box, 'p', `场景撤出格 ${cellLabel(battle.handoff.exit)}`, 'combat-exit');
      if (battle.status === 'ACTIVE') for (const withdrawal of history.withdrawals)
        text(box, 'p', `${personName(withdrawal.actorId)} 从 ${cellLabel(withdrawal.position)} 撤出战斗`, 'creature-withdrawn');
      const ceasefire = history.events.findLast(event => event.command.kind === 'CONFIRM_CEASEFIRE');
      if (ceasefire && battle.status !== 'ACTIVE') {
        const handoff = text(box, 'section', '', 'combat-handoff');
        text(handoff, 'h4', '停战记录 · 恢复探索');
        table(handoff, ['参与者', '去向', '停战时的位置', '停战时的生命状态', '停战时的装备'], ceasefireRows(ceasefire));
        if (executing) {
          const clock = state.space.clocks.find(row => row.space.kind === 'SCENE' && row.space.id === battle.combatId);
          const deadlines = new Map(state.deadlines.filter(d => sameSpace(d.space, clock.space)).map(d => [d.subjectId, d.spaceDeadline]));
          for (const monster of state.space.monsters)
            if (monster.stableRecoverySecond != null && sameSpace(placeFor(monster.id)?.space, clock.space))
              deadlines.set(monster.id, monster.stableRecoverySecond);
          for (const actor of battle.combatants) {
            const id = actor.characterId, due = deadlines.get(id);
            const steps = subjectTransferBlockers(id, battle).map(row => row.label);
            if (due != null) steps.unshift(`稳定恢复还需 ${due - clock.second} 秒，可推进本场时间或先治疗`);
            if (steps.length) text(box, 'p', `${personName(id)} · 当前待处理 · ${steps.join('、')}`, 'handoff-next');
          }
        }
      }
      if (battle.status === 'ACTIVE') {
        const order = text(box, 'details', '', 'opening-initiative');
        order.dataset.combatId = battle.combatId;
        order.open = expandedOrders.has(battle.combatId);
        text(order, 'summary', '先攻顺序与开场状态');
        table(order, ['参与者', '先攻', '选用原骰与修正', '掷骰来源', '开场状态'], initiativeRows(battle));
      }
      const grabbed = new Set(liveGrapples(battle).map(grapple => grapple.targetId));
      const monsters = new Map(battle.monsters.map(monster => [monster.monsterId, monster]));
      text(box, 'h4', `${title} · 当前参与者与格位`);
      table(box, ['参与者', '格位', '阵营', '姿态', '剩余移动', '普通动作', '附赠动作', '反应', '攻击动作'], battle.combatants.map(actor => {
        const budget = history.turnBudgets?.[actor.characterId];
        const turned = monsters.get(actor.characterId)?.turned;
        return [personName(actor.characterId), `${actor.position.x}, ${actor.position.y}`, actor.side,
          (actor.prone ? '倒地' : '站立') + (captured(battle, actor.characterId) ? ' · 看押中' : '') + (grabbed.has(actor.characterId) ? ' · 受擒（速度 0）' : '')
            + (actor.dodging ? ' · 闪避中' : '') + (budget?.surprised ? ' · 受惊（至首回合结束）' : ''),
          budget ? `${budget.movementRemainingHalfFeet / 2} 尺` : '—', budget?.actionsRemaining ?? '—', budget?.bonusActionsRemaining ?? '—',
          budget ? (turned ? '受驱散时不可用' : budget.surprised ? '受惊时不可用' : budget.reactionAvailable ? '可用' : '已用') : '—',
          actor.sequence ? `已攻击 ${actor.sequence.performed}/${actor.sequence.limit} · 剩余 ${actor.sequence.limit - actor.sequence.performed - actor.sequence.forfeited}${actor.sequence.forfeited ? ` · 已放弃 ${actor.sequence.forfeited}` : ''}` : '未开始'];
      }));
      renderGrapples(box, battle, executing);
      if (!executing) text(box, 'h4', `${title} · 地形与观察`);
      renderObservation(box, battle);
      for (const effect of battle.ongoingEffects || []) text(box, 'p', `效果：${ruleName(effect.spell || effect.rule)} · ${effect.status === 'ACTIVE' ? '生效' : '已结束'}`);
      for (const zone of battle.environmentZones || []) if (!zone.endedOperationId) text(box, 'p', `环境区域：${ruleName(zone.rule)} · 中心 ${zone.center.x}, ${zone.center.y}`);
      for (const monster of battle.monsters) {
        const name = personName(monster.monsterId), type = ruleName(monster.monster);
        const health = monster.dead ? '已死亡' : monster.hitPoints === 0 ? '昏迷且稳定' : monster.turned ? '被驱散' : '';
        text(box, 'p', `${name === type ? name : `${name} · ${type}`} · 生命值 ${monster.hitPoints}${health ? ' · ' + health : ''}${monster.disposition === 'CAPTURED' ? ' · 看押中' : ''}`);
      }
      const attacks = battle.flows.flatMap(flow => flow.attacks);
      const knockout = attacks.findLast(attack => attack.knockout && attack.knockout.disposition !== 'PENDING');
      if (knockout) text(box, 'p', knockoutResult(knockout), 'knockout-result');
      const monsterAttack = attacks.findLast(attack => attack.monsterAttack);
      const rollEvent = attack => history.events.find(event => event.resolution.after.flows.some(flow =>
        flow.attacks.some(entry => entry.frameKey === attack.frameKey)));
      if (monsterAttack) text(box, 'p', monsterAttackResult(rollEvent(monsterAttack), monsterAttack), 'monster-attack-result');
      const shot = attacks.findLast(attack => attack.rangedAttack && !attack.monsterAttack && !attack.spellAttack);
      if (shot) text(box, 'p', characterShotResult(rollEvent(shot), shot), 'character-shot-result');
      const sneakAttack = attacks.findLast(attack => attack.sneakAttack && attack.status === 'RESOLVED');
      if (sneakAttack) text(box, 'p', sneakAttackResult(rollEvent(sneakAttack), sneakAttack), 'sneak-attack-result');
      const recentCast = battle.flows.flatMap(flow => flow.casts).findLast(cast => cast.status === 'RESOLVED');
      if (recentCast) text(box, 'p', resolvedCastResult(recentCast, attacks, rollEvent), 'cast-result');
      const areaSpell = battle.saveDamageBatches?.findLast(batch => batch.spellSource && batch.status !== 'ROLLED');
      if (areaSpell) {
        const source = areaSpell.spellSource;
        const targets = areaSpell.packets.map(packet => {
          const target = areaSpell.targetProof.targets[packet.targetOrdinal].creatureId;
          const save = areaSpell.checks[packet.saveCheckIndex];
          const outcome = source.sculptedTargets.includes(target) ? '法术塑形 · 自动豁免成功' : save.success ? '豁免成功' : '豁免失败';
          return `${personName(target)} · ${outcome} · ${packet.damageAmount} 点伤害`;
        });
        const shared = areaSpell.sharedRoll ? `共享伤害 d6=${areaSpell.sharedRoll.dice.join('、')}` : '范围内无目标';
        text(box, 'p', [ruleName(source.spell), shared, ...targets].join(' · '), 'burning-hands-result');
      }
      const secondWind = history.events?.findLast(event => event.command.kind === 'SECOND_WIND');
      if (secondWind) {
        const changes = secondWind.resolution.healthChanges;
        const healing = changes.find(change => change.healing), cost = changes.find(change => change.resource);
        if (healing && cost) {
          const result = healing.healthResult, die = result.dice[0];
          const before = cost.before.resources.find(resource => ruleValue(resource.identity) === ruleValue(cost.resource));
          const after = cost.after.resources.find(resource => ruleValue(resource.identity) === ruleValue(cost.resource));
          text(box, 'p', `${personName(secondWind.command.actorId)} · 最近回气（附赠动作）：d10=${die} + 战士等级 ${result.rolledAmount - die} = ${result.rolledAmount}；实际恢复 ${result.appliedAmount}，生命值 ${healing.before.hitPoints} → ${healing.after.hitPoints}；使用次数 ${before.current} → ${after.current}/${after.maximum}`, 'second-wind-result');
        }
      }
      const preserveLife = history.events?.findLast(event => event.command.kind === 'PRESERVE_LIFE');
      if (preserveLife) {
        const amounts = preserveLife.command.healingAllocations.map(target => `${personName(target.targetId)} 恢复 ${target.amount}`);
        text(box, 'p', `${personName(preserveLife.command.actorId)} · 维持生命 · ${amounts.join(' · ')}`, 'preserve-life-result');
      }
      const turnUndead = history.events?.findLast(event => event.command.kind === 'TURN_UNDEAD');
      if (turnUndead) {
        const saves = turnUndead.resolution.turnUndeadSaves.map(({targetId, check, sawCaster, heardCaster}) =>
          `${personName(targetId)} · ${[sawCaster ? '看见祈祷者' : '', heardCaster ? '听见祈祷' : ''].filter(Boolean).join('、')} · 感知豁免 d20=${check.firstD20}${check.blessingD4 != null ? ` + d4=${check.blessingD4}` : ''} · ${check.total} 对 DC ${check.difficultyClass} · ${check.success ? '豁免成功' : '被驱散'}`);
        text(box, 'p', `${personName(turnUndead.command.actorId)} · 驱散亡灵 · ${saves.length ? saves.join('；') : '范围内没有符合条件的亡灵'}`, 'turn-undead-result');
      }
      const latest = history.events?.at(-1);
      if (latest?.resolution?.rolls && latest.command.kind !== 'SECOND_WIND') text(box, 'p', `本次骰子：${latest.resolution.rolls.map(roll => `${roll.purpose} d${roll.sides}=${roll.value}`).join('；')}`);
      summary.append(box);
      for (const flow of (battle.flows || []).filter(flow => flow.status === 'ACTIVE')) {
        const panel = document.createElement('article'); panel.className = 'card';
        text(panel, 'h3', title);
        for (const move of flow.movements.filter(move => move.status === 'PENDING')) {
          const stop = move.cursor ? move.path[move.cursor - 1] : move.origin;
          const remaining = move.path.slice(move.cursor).map(cellLabel).join(' → ');
          text(panel, 'p', `${personName(move.actorId)} · 停在 ${cellLabel(stop)} · 本段已用 ${move.spentHalfFeet / 2} 尺`
            + (remaining ? ` · 剩余路径 ${remaining}` : ' · 已到达末格'), 'pending-movement');
        }
        const leaf = flow.frames.find(frame => frame.frameKey === flow.leafFrameKey);
        if (leaf?.stage === 'KNOCKOUT_CHOICE') {
          const attack = flow.attacks.find(attempt => attempt.frameKey === leaf.frameKey);
          text(panel, 'h4', `${personName(attack.actorId)} 的击昏决定`);
          text(panel, 'p', `本次 ${attack.damageAmount} 点近战伤害会使 ${personName(attack.targetId)} 降至 0 生命值。`);
          if (executing) {
            const row = text(panel, 'div', '', 'actions');
            const choice = {...baseCombat('KNOCK_OUT', attack.actorId), flowKey: flow.flowKey, leafKey: leaf.frameKey};
            pendingButton(row, '击昏并使目标稳定', battle, choice);
            pendingButton(row, '按通常伤害结算', battle, {...choice, kind: 'DECLINE_KNOCKOUT'});
          } else text(panel, 'p', '后台冻结。切换执行焦点后再继续。');
          pending.append(panel);
          continue;
        }
        if (leaf?.stage === 'SNEAK_ATTACK_CHOICE') {
          const attack = flow.attacks.find(attempt => attempt.frameKey === leaf.frameKey);
          text(panel, 'h4', `${personName(attack.actorId)} 的偷袭决定`);
          text(panel, 'p', sneakAttackResult(rollEvent(attack), attack));
          if (executing) {
            const row = document.createElement('div'); row.className = 'actions';
            const choice = {...baseCombat('USE_SNEAK_ATTACK', attack.actorId), flowKey: flow.flowKey, leafKey: leaf.frameKey};
            pendingButton(row, '使用偷袭', battle, choice);
            pendingButton(row, '放弃偷袭', battle, {...choice, kind: 'DECLINE_SNEAK_ATTACK'});
            panel.append(row);
          } else text(panel, 'p', '后台冻结。切换执行焦点后再继续。');
          pending.append(panel);
          continue;
        }
        if (leaf?.kind === 'DOMAIN_CHOICE') {
          const contest = battle.meleeControl?.contests.find(entry => entry.choiceKey === leaf.ownerKey);
          if (contest) {
            text(panel, 'h4', `${meleeLabels[contest.kind]} · ${personName(contest.targetId)} 选择防御检定`);
            text(panel, 'p', `结算后使用第 ${contest.attackOrdinal + 1} 次攻击。`);
            if (executing) {
              const row = document.createElement('div'); row.className = 'actions';
              for (const [skill, label] of Object.entries(meleeSkills)) pendingButton(row, label, battle,
                {...baseCombat('CHOOSE_MELEE_DEFENSE', contest.targetId), flowKey: flow.flowKey, leafKey: leaf.frameKey,
                  meleeInput: meleeInput({skill})});
              panel.append(row);
            } else text(panel, 'p', '后台冻结。切换执行焦点后再继续。');
            pending.append(panel);
            continue;
          }
        }
        const actorId = flow.attacks?.find(attack => attack.frameKey === leaf?.frameKey)?.actorId
          || flow.casts?.find(cast => cast.frameKey === leaf?.frameKey)?.actorId
          || flow.movements?.find(movement => movement.movementKey === leaf?.ownerKey)?.actorId
          || battle.saveDamageBatches?.find(batch => batch.frameKey === leaf?.frameKey)?.sourceId || active;
        const phases = {SAVE_DAMAGE_ROLLED: '范围伤害已掷骰，等待完成结算', SAVE_DAMAGE_COMPLETED: '范围伤害结算完成',
          MOVEMENT_LEAVE_REACH_BEFORE: '离开触及范围前，等待借机反应', MOVEMENT_CONTINUE: '等待继续移动', MOVEMENT_COMPLETED: '移动完成', MOVEMENT_STOPPED: '移动已停止',
          ATTACK_HIT_BEFORE_DAMAGE: '攻击已命中，伤害前等待反应', ATTACK_RESOLVED: '攻击结算完成', CAST_BEFORE_COMPLETION: '施法完成前，等待反应',
          CAST_RESOLVED: '施法结算完成', READY_TRIGGER_AFTER: '动作完成后，等待预备响应', READY_RELEASE_RESOLVED: '预备响应结算完成',
          SAVING_THROW_RESOLVED: '豁免结算完成', HEALTH_RESOLVED: '健康效果结算完成'};
        text(panel, 'h4', phases[leaf?.stage] || '行动等待继续结算');
        text(panel, 'p', '请先选择下方反应或继续结算，完成后再发起新的行动。');
        for (const window of flow.windows.filter(window => window.status === 'OPEN')) {
          for (const opportunity of window.opportunities.filter(opportunity => opportunity.status === 'PENDING' && opportunity.selectionFrameKey === leaf?.frameKey)) {
            const row = document.createElement('div'); row.className = 'actions'; text(row, 'span', `${personName(opportunity.actorId)} 的反应：`);
            const base = {...baseCombat('PASS_REACTION', opportunity.actorId), flowKey: flow.flowKey, leafKey: leaf.frameKey, windowKey: window.windowKey, opportunityKey: opportunity.opportunityKey};
            if (!executing) continue;
            pendingButton(row, '放弃反应', battle, base);
            for (const choice of opportunity.options || []) {
              if (choice.kind === 'OPPORTUNITY_ATTACK') {
                const reaction = {...base, kind: 'DECLARE_OPPORTUNITY_ATTACK'};
                if (choice.monsterAttack) {
                  pendingButton(row, `借机攻击 · ${monsterAttackName(choice.monsterAttack)}`, battle, {
                    ...reaction, monsterAttackInput: monsterAttackInput(choice.monsterAttack)
                  });
                } else {
                  const weapon = roster().find(character => character.id === opportunity.actorId)
                    ?.state.equipment.find(item => item.itemId === choice.itemId)?.item;
                  pendingButton(row, `借机攻击 · ${ruleName(weapon)}`, battle, {...reaction, itemId: choice.itemId});
                }
              }
              else if (choice.kind === 'READY_RELEASE') pendingButton(row, '释放预备动作', battle, {...base, kind: 'RELEASE_READY', readyKey: choice.readyKey});
              else if (['SHIELD', 'COUNTERSPELL'].includes(choice.kind)) pendingButton(row, ruleName(choice.spell), battle, {...base,
                kind: choice.kind === 'SHIELD' ? 'DECLARE_SHIELD' : 'DECLARE_COUNTERSPELL', castInput: {type: 'scene.CastInput', castingRule: typedRule(choice.castingRule), spell: typedRule(choice.spell),
                  targets: [choice.kind === 'SHIELD' ? opportunity.actorId : window.trigger.subjectId], materialItemId: null, slotLevel: String(choice.slotLevel),
                  targetCastFrameKey: choice.kind === 'COUNTERSPELL' ? window.trigger.sourceFrameKey : null, coneDirection: null, sculptedTargets: []}});
            }
            panel.append(row);
          }
        }
        const closedLeafWindow = leaf && flow.windows.some(window => window.windowKey === leaf.windowKey && window.ownerFrameKey === leaf.frameKey && window.status === 'CLOSED');
        if (executing && leaf && leaf.kind !== 'REACTION_SELECTION' && (closedLeafWindow || leaf.status !== 'WAITING_WINDOW')) pendingButton(panel, '继续结算行动', battle,
          {...baseCombat(leaf.kind === 'MOVEMENT' ? 'CONTINUE_MOVEMENT' : 'CONTINUE_FLOW', actorId), flowKey: flow.flowKey, leafKey: leaf.frameKey, windowKey: leaf.windowKey});
        if (!executing) text(panel, 'p', '后台冻结。切换执行焦点后再继续。');
        pending.append(panel);
      }
    }
    if (!pending.childElementCount) text(pending, 'p', '当前没有待处理行动。');
  }
  function refreshCombatActors() {
    for (const form of document.querySelectorAll('#storage-domain form')) {
      if (!form.elements.combatId) continue;
      const battle = battleFor(form.elements.combatId.value);
      form.querySelector('button:not([type="button"])').disabled = !battle || Boolean(battle.flows.some(flow => flow.status === 'ACTIVE'));
      const ids = fightParticipants(battle).map(actor => actor.characterId);
      const active = currentTurnActor(battle);
      for (const select of form.querySelectorAll('.combat-actor-choice')) {
        options(select, form.id === 'domain-environment' ? ids.filter(id => roster().some(row => row.id === id)) : ids, personName);
        if (select.name === 'actorId' && active) select.value = active;
      }
      for (const select of form.querySelectorAll('.monster-choice')) {
        const monsters = (battle?.monsters || []).filter(monster => battle.status === 'EXPLORATION' || monster.disposition !== 'CAPTURED')
          .map(monster => monster.monsterId);
        options(select, monsters, personName);
        if (monsters.includes(active)) select.value = active;
      }
      for (const select of form.querySelectorAll('.zone-choice')) options(select, (battle?.environmentZones || []).filter(zone => !zone.endedOperationId).map(zone => zone.zoneKey), id => {
        const zone = battle.environmentZones.find(zone => zone.zoneKey === id); return `${ruleName(zone.rule)} · ${zone.center.x}, ${zone.center.y}`;
      });
    }
    refreshCombatForm();
    refreshCaptiveForm();
    refreshCantripCast();
    refreshCastChoices();
    refreshReadySpell();
  }
  function refreshCaptiveForm() {
    const battle = focusedBattle(), form = byId('domain-captive');
    const monsters = (battle?.monsters || []).filter(monster => !monster.dead);
    form.hidden = battle?.status !== 'EXPLORATION' || monsters.length === 0;
    const releasing = form.elements.kind.value === 'EXPLORATION_RELEASE_MONSTER';
    const eligible = monsters.filter(monster => (monster.disposition === 'CAPTURED') === releasing);
    options(form.elements.actorId, eligible.map(monster => monster.monsterId), id => {
      const actor = battle.combatants.find(row => row.characterId === id);
      return `${personName(id)} · ${cellLabel(actor.position)}`;
    });
    const waiting = pendingIn(battle?.combatId);
    const button = form.querySelector('button');
    button.disabled = form.hidden || waiting || eligible.length === 0;
    button.textContent = releasing ? '解除看押' : '确认看押';
    byId('domain-captive-note').textContent = waiting ? '请先处理本场景的待决行动。'
      : !eligible.length ? (releasing ? '当前没有看押中的怪物。' : '当前没有可看押的怪物。')
      : releasing ? '解除后可安排怪物参加下一场战斗。' : '看押期间仍占用格位，可在离场和旅行表单中选为同行者。';
  }
  function refreshCantripCast() {
    const battle = focusedBattle(), form = byId('domain-cantrip');
    const choices = battleHistory(battle?.combatId)?.cantripChoices || [];
    form.hidden = !choices.length && !form.querySelector('.action-receipt');
    for (const control of form.querySelectorAll('label, button, #cantrip-caster')) control.hidden = !choices.length;
    form.querySelector('button').disabled = !choices.length;
    if (!choices.length) return;
    byId('cantrip-caster').textContent = personName(battle.initiative[battle.activeOrdinal].characterId) + ' · 普通动作';
    const spells = [...new Set(choices.map(choice => ruleValue(choice.spell)))];
    options(form.elements.spell, spells, value => ruleFromValue(value).name);
    const targets = choices.filter(choice => ruleValue(choice.spell) === form.elements.spell.value);
    options(form.elements.targetId, targets.map(choice => choice.target), personName);
  }
  const directions = new Map(Array.from(byId('domain-cast').elements.coneDirection.options, option => [option.value, option.textContent]));
  function castsFor(fields) {
    return (battleHistory(fields.combatId.value)?.castChoices || []).filter(row => row.actorId === fields.actorId.value);
  }
  function selectCastRules(fields, choices) {
    const ruleOptions = (field, key) => options(field, [...new Set(choices.map(row => ruleValue(row.input[key])))], value => ruleFromValue(value).name);
    ruleOptions(fields.castingRule, 'castingRule');
    choices = choices.filter(row => ruleValue(row.input.castingRule) === fields.castingRule.value);
    ruleOptions(fields.spell, 'spell');
    return choices.filter(row => ruleValue(row.input.spell) === fields.spell.value);
  }
  function refreshReadySpell() {
    const form = byId('domain-ready'), f = form.elements;
    const casting = f.responseKind.value === 'SPELL';
    const choices = selectCastRules(f, castsFor(f).filter(row => row.maxTargets && currentTurnActor(focusedBattle()) === row.actorId));
    for (const field of [f.castingRule, f.spell, f.slotLevel]) {
      field.closest('label').hidden = !casting;
      field.disabled = !casting || !choices.length;
    }
    f.responseKind.querySelector('[value="SPELL"]').disabled = !choices.length;
    if (casting) {
      f.slotLevel.value = choices[0]?.input.slotLevel ?? '';
      f.slotLevel.readOnly = true;
      f.itemId.value = choices[0]?.input.materialItemId || '';
    }
    form.querySelector('button').disabled = !focusedBattle() || pendingIn(f.combatId.value) || (casting && !choices.length);
  }
  function refreshCastChoices() {
    const form = byId('domain-cast'), f = form.elements;
    let choices = selectCastRules(f, castsFor(f));
    const unique = values => [...new Set(values)];
    options(f.slotLevel, unique(choices.map(row => String(row.input.slotLevel))), level => level + ' 环');
    choices = choices.filter(row => String(row.input.slotLevel) === f.slotLevel.value);
    const available = choices.length > 0;
    const materials = unique(choices.map(row => row.input.materialItemId).filter(Boolean));
    const equipment = roster().find(actor => actor.id === f.actorId.value)?.state.equipment || [];
    options(f.materialItemId, materials, id => {
      const item = equipment.find(item => item.itemId === id);
      return `${ruleName(item.item)} · ${locationName(item.location)}`;
    });
    if (materials.length && !f.materialItemId.value) f.materialItemId.value = materials[0];
    const cones = unique(choices.map(row => row.input.coneDirection).filter(value => value != null).map(String));
    options(f.coneDirection, cones.length ? cones : [''], value => directions.get(value));
    const targets = unique(choices.flatMap(row => row.input.targets));
    options(f.targets, targets, personName);
    const limit = choices[0]?.maxTargets || 0;
    const range = limit === 1 ? '1 个' : `1 至 ${limit} 个`;
    byId('domain-cast-target-label').textContent = limit ? `目标（${range}）` : '目标';
    for (const field of [f.castingRule, f.spell, f.slotLevel]) field.disabled = !available;
    for (const [field, shown] of [[f.targets, limit], [f.materialItemId, materials.length], [f.coneDirection, cones.length]]) {
      field.disabled = !shown;
      field.closest('label').hidden = !shown;
    }
    const count = f.targets.selectedOptions.length;
    form.querySelector('button').disabled = !available || (limit > 0 && (!count || count > limit));
    byId('domain-cast-status').textContent = !available
      ? pendingIn(f.combatId.value) ? '请先完成待决行动。' : '当前无可宣告的有环法术。请核对回合、施法能力、准备、法术位和手部条件。'
      : limit ? `已选 ${count} 个目标，请选 ${range}。` : '选择锥形方向，范围内的目标由服务器确定。';
    refreshSculptSpells();
  }
  function refreshSculptSpells() {
    const form = byId('domain-cast'), fields = form.elements, battle = battleFor(fields.combatId.value);
    const history = battleHistory(battle?.combatId);
    const active = battle?.initiative[battle.activeOrdinal]?.characterId;
    const choice = active === fields.actorId.value && fields.slotLevel.value === '1' && !fields.materialItemId.value
      && history?.sculptSpellChoices?.find(entry => ruleValue(entry.castingRule) === fields.castingRule.value
        && ruleValue(entry.spell) === fields.spell.value && String(entry.direction) === fields.coneDirection.value);
    const panel = byId('domain-sculpt-spells'), list = byId('domain-sculpt-targets');
    const key = choice ? JSON.stringify([battle.combatId, battle.version, choice]) : '';
    panel.hidden = panel.disabled = !choice;
    if (list.dataset.selection !== key) {
      list.dataset.selection = key;
      list.replaceChildren();
      for (const id of choice?.targets || []) {
        const label = text(list, 'label', personName(id));
        const checkbox = document.createElement('input');
        Object.assign(checkbox, {name: 'sculptedTargets', type: 'checkbox', value: id});
        label.prepend(checkbox);
      }
    }
    if (!choice) return;
    const boxes = [...list.querySelectorAll('input')], selected = boxes.filter(box => box.checked).length;
    byId('domain-sculpt-count').textContent = `已选 ${selected} / ${history.sculptSpellLimit} 名保护对象`;
    boxes.forEach(box => { box.disabled = !box.checked && selected >= history.sculptSpellLimit; });
  }
  const combatActions = new Map(Array.from(byId('domain-combat').elements.kind.options, option => [option.value, option.textContent]));
  function shoveDestination(actor, target) {
    if (!actor || !target || actor === target) return null;
    const start = actor.position, end = target.position;
    return {type: 'scene.Position', x: String(end.x + Math.sign(end.x - start.x)), y: String(end.y + Math.sign(end.y - start.y))};
  }
  function openingChoice(parent, id, label, className, values, labelFor) {
    const field = text(parent, 'td', '', 'opening-choice');
    const caption = text(field, 'label', label);
    const select = text(field, 'select', '', className);
    caption.htmlFor = select.id = `${className}-${id}`;
    options(select, values, labelFor);
    return select;
  }
  const openingList = byId('domain-opening-roster');
  const openingDialog = byId('domain-opening');
  const cohort = byId('opening-cohort');
  const batchStealth = byId('opening-batch-stealth'), batchInitiative = byId('opening-batch-initiative');
  function summarizeOpening() {
    const values = selector => [...openingList.querySelectorAll(selector)].map(field => field.value);
    const stealth = values('.opening-stealth'), initiative = values('.opening-initiative-group');
    const swapped = values('.opening-rank').some((rank, index) => Number(rank) !== index + 1);
    const summary = [`${openingList.rows.length} 人`, `独立隐匿 ${stealth.filter(v => v === 'solo').length} 人`,
      `共同隐匿 ${stealth.filter(v => v && v !== 'solo').length} 人`, `共同先攻 ${initiative.filter(Boolean).length} 人`,
      swapped ? '已调整同分顺位' : '默认同分顺位'].join(' · ');
    byId('domain-opening-summary').textContent = byId('opening-status').textContent = summary;
    byId('opening-error').textContent = '';
  }
  function cohortRows() {
    return [...openingList.rows].filter(row => row.dataset.cohort === cohort.value);
  }
  function refreshBatchChoices() {
    const rows = cohortRows();
    // Only offer choices already available to this cohort. Other rows keep their own draft.
    for (const [field, selector] of [[batchStealth, '.opening-stealth'], [batchInitiative, '.opening-initiative-group']]) {
      const eligible = rows.map(row => row.querySelector(selector)).filter(Boolean);
      field.replaceChildren(new Option('保持原设置', 'keep'));
      for (const option of eligible[0]?.options || []) {
        if (eligible.length >= 2 || !Number(option.value)) field.add(new Option(option.text, option.value));
      }
      field.value = eligible.length >= 2 ? '1' : 'keep';
      field.disabled = !eligible.length;
    }
  }
  cohort.addEventListener('change', refreshBatchChoices);
  openingList.addEventListener('change', summarizeOpening);
  byId('opening-apply').addEventListener('click', () => {
    for (const row of cohortRows()) {
      const stealth = row.querySelector('.opening-stealth');
      if (stealth && batchStealth.value !== 'keep') stealth.value = batchStealth.value;
      if (batchInitiative.value !== 'keep') row.querySelector('.opening-initiative-group').value = batchInitiative.value;
    }
    summarizeOpening();
  });
  function refreshOpeningForm(battle, kind) {
    const list = openingList;
    byId('domain-opening-tools').hidden = kind !== 'REENTER_COMBAT';
    if (battle?.status !== 'EXPLORATION') {
      openingDialog.close();
      list.replaceChildren();
      delete list.dataset.scope;
      return;
    }
    const participants = fightParticipants(battle).map(actor => {
      const id = actor.characterId, monster = battle.monsters.find(entry => entry.monsterId === id);
      const character = roster().find(entry => entry.id === id);
      return {id, name: personName(id), side: actor.side, position: actor.position,
        living: monster ? !monster.dead : character && character.hitPoints > 0 && !character.state.health.dead,
        monster: monster ? ruleValue(monster.monster) : null, monsterName: monster ? ruleName(monster.monster) : null};
    });
    const scope = JSON.stringify([workspaceScope, battle.combatId, participants]);
    if (list.dataset.scope === scope) return;
    openingDialog.close();
    list.dataset.scope = scope;
    list.replaceChildren();
    const cohorts = new Map();
    const ranks = participants.map((_, index) => String(index + 1));
    for (const [index, participant] of participants.entries()) {
      const {id, name, side, position, living, monster, monsterName} = participant;
      const row = text(list, 'tr', '', 'opening-participant');
      row.dataset.participantId = id;
      const subject = text(row, 'th', '');
      subject.scope = 'row';
      text(subject, 'strong', name);
      text(subject, 'small', [monsterName, `阵营 ${side}`, `格位 ${position.x}, ${position.y}`].filter(Boolean).join(' · '));
      const allies = participants.filter(other => other.side === side);
      if (living) {
        const stealthGroups = ranks.slice(0, Math.floor(allies.filter(other => other.living).length / 2));
        const stealth = openingChoice(row, id, '开场隐匿', 'opening-stealth', ['', 'solo', ...stealthGroups],
          value => !value ? '不尝试隐匿' : value === 'solo' ? '独立隐匿' : `共同隐匿 · 组 ${value}`);
        stealth.dataset.partition = String(side);
      } else text(row, 'td', '无法隐匿');
      const sameMonsters = monster ? allies.filter(other => other.monster === monster) : [];
      if (sameMonsters.length > 1) {
        const initiativeGroups = ranks.slice(0, Math.floor(sameMonsters.length / 2));
        const initiative = openingChoice(row, id, '先攻掷骰', 'opening-initiative-group', ['', ...initiativeGroups],
          value => value ? `共同先攻 · 组 ${value}` : '独立先攻');
        row.dataset.cohort = initiative.dataset.partition = `${side}/${monster}`;
        cohorts.set(row.dataset.cohort, `阵营 ${side} · ${monsterName} × ${sameMonsters.length}`);
      } else text(row, 'td', '独立先攻');
      const rank = openingChoice(row, id, '同分顺位', 'opening-rank', ranks, value => value);
      rank.dataset.rank = rank.value = ranks[index];
      rank.addEventListener('change', () => {
        const other = [...list.querySelectorAll('.opening-rank')].find(choice => choice.dataset.rank === rank.value);
        if (other && other !== rank) other.dataset.rank = other.value = rank.dataset.rank;
        rank.dataset.rank = rank.value;
      });
    }
    byId('opening-batch').hidden = !cohorts.size;
    options(cohort, [...cohorts.keys()], key => cohorts.get(key));
    refreshBatchChoices();
    summarizeOpening();
  }
  function readOpening(command) {
    const rows = [...byId('domain-opening-roster').children];
    command.tieBreakOrder = rows.map(row => ({id: row.dataset.participantId, rank: Number(row.querySelector('.opening-rank').value)}))
      .sort((left, right) => left.rank - right.rank).map(entry => entry.id);
    function groups(selector, description) {
      const grouped = new Map();
      for (const row of rows) {
        const choice = row.querySelector(selector), id = row.dataset.participantId;
        if (!choice?.value) continue;
        const key = choice.value === 'solo' ? id : `${choice.dataset.partition}/${choice.value}`;
        if (!grouped.has(key)) grouped.set(key, {type: 'scene.OpeningGroup', members: []});
        grouped.get(key).members.push(id);
      }
      for (const [key, group] of grouped) {
        if (group.members.length === 1 && key !== group.members[0])
          throw new Error(`${description}至少需要两名同组成员。请补充 ${personName(group.members[0])} 的组员或改为独立。`);
      }
      return [...grouped.values()];
    }
    const stealthGroups = groups('.opening-stealth', '共同隐匿'), initiativeGroups = groups('.opening-initiative-group', '共同先攻');
    if (stealthGroups.length || initiativeGroups.length)
      command.opening = {type: 'scene.OpeningInput', stealthGroups, initiativeGroups};
  }
  function refreshPreserveLife(battle, history, enabled) {
    const panel = byId('domain-preserve-life'), list = byId('domain-healing-targets');
    const targets = enabled ? Object.entries(history.preserveLifeTargets) : [];
    const key = enabled ? JSON.stringify([battle.combatId, battle.version, battle.activeOrdinal, targets]) : '';
    panel.hidden = panel.disabled = !enabled;
    if (list.dataset.selection === key) return;
    list.dataset.selection = key;
    list.replaceChildren();
    for (const [targetId, maximum] of targets) {
      const label = text(list, 'label', `${personName(targetId)}（最多 ${maximum}）`);
      const input = document.createElement('input');
      Object.assign(input, {type: 'number', min: '0', max: String(maximum), step: '1', value: '0', name: 'healingAmount'});
      input.dataset.targetId = targetId;
      label.append(input);
    }
  }
  function healingAllocations(limit) {
    const inputs = [...byId('domain-healing-targets').querySelectorAll('input')];
    const allocations = inputs.filter(input => input.valueAsNumber > 0)
      .map(input => ({type: 'scene.HealingAllocation', targetId: input.dataset.targetId, amount: String(input.valueAsNumber)}));
    const total = allocations.reduce((sum, target) => sum + Number(target.amount), 0);
    byId('domain-healing-total').textContent = `已分配 ${total} / ${limit} 点`;
    return total >= 1 && total <= limit && inputs.every(input => input.validity.valid) ? allocations : null;
  }
  const mapMoveFields = ['kind', 'x', 'y', 'path'];
  const mapMoveHint = '点选地图填写目的格或更新连续路径末格。手填目的格会清空连续路径。';
  function refreshLocalMoveOwner() {
    const fields = byId('domain-space-move').elements, id = fields.characterId.value;
    const owner = JSON.stringify([workspaceScope, focusToken(), id, placeFor(id)?.version]);
    if (owner !== localMoveOwner) fields.path.value = '';
    localMoveOwner = owner;
  }
  function refreshMovementOwner(battle, actorId) {
    // A move, including one paused for a reaction, advances the battle version.
    // A rejected submission leaves this same draft editable.
    const owner = battle && JSON.stringify([workspaceScope, focusToken().generation, battle.combatId,
      battle.status, battle.version, battle.round, currentTurnActor(battle), actorId]);
    if (owner !== movementOwner) resetMovementDraft();
    movementOwner = owner;
  }
  const mapMoveValues = fields => Object.fromEntries(mapMoveFields.map(name => [name, fields[name].value]));
  function beforeMapSelection(fields) {
    const current = mapMoveValues(fields);
    if (!combatMapDraft) return current;
    const {before, filled} = combatMapDraft;
    if (current.x === filled.x && current.y === filled.y) {
      current.x = before.x;
      current.y = before.y;
    }
    for (const name of ['kind', 'path']) {
      if (current[name] === filled[name]) current[name] = before[name];
    }
    return current;
  }
  function cancelMapSelection() {
    if (!combatMapDraft) return;
    const fields = byId('domain-combat').elements;
    const original = beforeMapSelection(fields);
    for (const name of mapMoveFields) fields[name].value = original[name];
    combatMapDraft = null;
  }
  function resetMovementDraft() {
    const fields = byId('domain-combat').elements;
    combatMapDraft = null;
    fields.path.value = fields.dragPath.value = fields.x.value = fields.y.value = '';
  }
  byId('cancel-map-move').addEventListener('click', () => {
    cancelMapSelection();
    refreshCombatForm();
  });
  function fillMapMovement({sceneId, x, y}) {
    if (busy) return;
    const battle = focusedBattle();
    const actor = currentTurnActor(battle);
    const fields = byId('domain-combat').elements;
    if (!actor || pendingIn(sceneId) || battle.combatId !== sceneId || fields.combatId.value !== sceneId
        || !fields.kind.querySelector('option[value="MOVE"]')) return;

    refreshMovementOwner(battle, actor);
    const before = beforeMapSelection(fields);
    const path = fields.path.value.trimEnd();
    fields.actorId.value = actor;
    fields.kind.value = 'MOVE';
    fields.x.value = String(x);
    fields.y.value = String(y);
    fields.path.value = path ? path.slice(0, path.lastIndexOf('\n') + 1) + `${x},${y}` : '';
    combatMapDraft = {before, filled: mapMoveValues(fields)};
    refreshCombatForm();
    const result = path ? '已更新连续路径末格' : '已填写移动目的格';
    byId('domain-combat-map-move-status').textContent = `${result} (${x}, ${y})。请在战斗行动表单确认后执行。`;
  }
  function refreshCombatForm() {
    const form = byId('domain-combat'), battle = battleFor(form.elements.combatId.value);
    const monster = battle?.monsters.find(m => m.monsterId === form.elements.actorId.value);
    const nimble = monster && ruleFromValue(ruleValue(monster.monster))?.nimbleEscape;
    const hasMonsterAttack = monsterAttacks(monster?.monster).length > 0;
    const history = battleHistory(form.elements.combatId.value);
    const activeActor = battle?.initiative[battle.activeOrdinal]?.characterId;
    const surprised = history?.turnBudgets?.[activeActor]?.surprised;
    const activeSelected = form.elements.actorId.value === activeActor;
    const dmCombatActions = ['SET_SCENE_EXIT', 'CONFIRM_CEASEFIRE'];
    const exploration = ['DROP_PRONE', 'STAND_UP', 'EXPLORATION_MOVE', 'EXPLORATION_ADVANCE_TIME', 'END_CONCENTRATION', 'REENTER_COMBAT', 'SET_SCENE_EXIT'];
    const actions = battle?.status === 'EXPLORATION' ? exploration : battle?.status === 'ACTIVE'
      ? [...combatActions.keys()].filter(kind => !kind.startsWith('EXPLORATION_') && kind !== 'REENTER_COMBAT'
        && (activeActor || dmCombatActions.includes(kind))
        && (!monster || (!characterAttackKinds.includes(kind) && (kind !== 'ATTACK' || hasMonsterAttack)))
        && (kind !== 'WITHDRAW' || activeSelected && history?.withdrawAvailable)
        && (kind !== 'ACTION_SURGE' || battleHistory(battle.combatId)?.actionSurgeAvailable)
        && (kind !== 'TURN_UNDEAD' || activeSelected && history?.turnUndeadAvailable)
        && (kind !== 'PRESERVE_LIFE' || activeSelected && Object.keys(history?.preserveLifeTargets || {}).length)
        && (!kind.startsWith('CUNNING_') || battleHistory(battle.combatId)?.cunningActions?.includes(kind))
        && (!kind.startsWith('NIMBLE_') || nimble) && (!surprised || ['END_TURN', 'END_CONCENTRATION', ...dmCombatActions].includes(kind))) : [];
    const moveAvailable = Boolean(currentTurnActor(battle) && !pendingIn(battle.combatId) && actions.includes('MOVE'));
    const moveStatus = byId('domain-combat-map-move-status');
    moveStatus.hidden = !moveAvailable;
    moveStatus.textContent = moveAvailable ? mapMoveHint : '';
    byId('domain-combat-map').toggleAttribute('data-move-available', moveAvailable);
    options(form.elements.kind, actions, kind => combatActions.get(kind));
    form.elements.kind.disabled = actions.length === 0;
    const kind = form.elements.kind.value;
    const monsterAttack = kind === 'ATTACK' && Boolean(monster);
    refreshPreserveLife(battle, history, kind === 'PRESERVE_LIFE');
    if (battle?.status === 'EXPLORATION') {
      const occupants = battle.combatants.filter(actor => roster().some(character => character.id === actor.characterId)
        || battle.monsters.some(monster => monster.monsterId === actor.characterId
          && (kind === 'EXPLORATION_ADVANCE_TIME' || kind === 'STAND_UP' && actor.prone && monster.hitPoints > 0)));
      options(form.elements.actorId, occupants.map(actor => actor.characterId), personName);
    }
    refreshMovementOwner(battle, form.elements.actorId.value);
    refreshOpeningForm(battle, kind);
    const pending = battle?.flows.some(flow => flow.status === 'ACTIVE');
    const actor = battle?.combatants.find(actor => actor.characterId === form.elements.actorId.value);
    const replacement = replacementKinds.includes(kind), shove = kind === 'SHOVE_PUSH', drag = kind === 'DRAG_GRAPPLE';
    const escape = kind === 'ESCAPE_GRAPPLE', sequence = actor?.sequence;
    const preparing = replacement && (!sequence || sequence.closed);
    const participants = fightParticipants(battle);
    const ready = participants.length >= 2 && Boolean(battle && openingActor(battle));
    options(form.elements.targetId, kind === 'ATTACK' && !monsterAttack ? weaponTargets(form.elements.combatId.value, actor?.characterId)
      : participants.map(actor => actor.characterId), personName);
    const target = battle?.combatants.find(actor => actor.characterId === form.elements.targetId.value);
    const destination = shove ? shoveDestination(actor, target) : null;
    const grapples = liveGrapples(battle).filter(grapple => (drag ? grapple.grapplerId : grapple.targetId) === actor?.characterId);
    options(form.elements.grappleKey, grapples.map(grapple => grapple.grappleKey), id => {
      const grapple = grapples.find(entry => entry.grappleKey === id);
      return `${personName(drag ? grapple.targetId : grapple.grapplerId)} · ${locationName(grapple.hand)}`;
    });
    const button = form.querySelector('button:not([type="button"])');
    button.textContent = monsterAttack ? '选择怪物攻击与目标' : preparing ? `准备${meleeLabels[kind]}` : '执行战斗行动';
    button.disabled = actions.length === 0 || pending || (kind === 'REENTER_COMBAT' && !ready)
      || ((drag || escape) && !grapples.length)
      || (kind === 'PRESERVE_LIFE' && !healingAllocations(history.preserveLifeLimit));
    byId('domain-combat-note').textContent = pending ? '请先在上方处理反应或继续结算，再进行下一次行动。'
      : !battle ? '请先安排参与者并开始战斗。' : battle.status === 'ENDED' ? '此场景已关闭，可以开始新的战斗。'
      : surprised && kind === 'END_TURN' ? '当前行动者受惊。结束其首个回合后，即可在本轮余下的时间使用反应。'
      : kind === 'REENTER_COMBAT' ? (!ready ? '请先安排至少两名参战者，其中至少一名为规则角色。看押中的怪物不计入参战人数。' : '为可参战主体判定受惊并掷先攻。')
      : kind === 'SET_SCENE_EXIT' ? '指定一格作为场景出口。生物须先用移动到达该格，再从出口撤出。'
      : kind === 'WITHDRAW' ? '当前行动者将从撤出格离开战斗，回到此场景所在的世界地点。'
      : kind === 'CONFIRM_CEASEFIRE' ? '确认交战已经停止，按各参与者此时的位置和生命状态恢复探索。'
      : monsterAttack ? '在“怪物动作与恢复”选择攻击动作和目标。'
      : kind === 'ATTACK' ? (sequence && !sequence.closed
        ? `选择目标和持用的武器。将使用本次攻击动作的第 ${sequence.performed + 1} 击，共 ${sequence.limit} 击。`
        : '选择目标和持用的武器。执行时自动消耗一次普通动作并进行首击。')
      : ['HIDE', 'NIMBLE_HIDE', 'CUNNING_HIDE'].includes(kind) ? '在允许躲藏的格位掷一次隐匿，分别与敌人的被动察觉比较。'
      : kind === 'SEARCH' ? '花一次普通动作进行感知（察觉）检定，更新此行动者对隐藏敌人的观察。'
      : ['NIMBLE_DISENGAGE', 'CUNNING_DISENGAGE'].includes(kind) ? '用一次附赠动作撤离，本回合移动可离开敌人的触及。'
      : kind === 'CUNNING_DASH' ? '用一次附赠动作疾走，本回合按当前速度增加移动力。'
      : preparing ? `点“准备${meleeLabels[kind]}”消耗一次普通动作，然后选择目标并执行。`
      : replacement ? `本次替代第 ${sequence.performed + 1} 次攻击。目标须选择防御检定。${destination ? `推开目的格为 (${destination.x},${destination.y})。` : ''}`
      : escape ? (grapples.length ? '选择要挣脱的擒抱关系及检定。尝试会消耗一次动作。' : '该行动者当前未被擒抱。')
      : drag ? (grapples.length ? '两条路径须逐格对应。被拖带者至少小两个体型级别时可按原速拖带，其余情况速度减半。' : '该行动者当前未擒抱其他生物。')
      : kind === 'ACTION_SURGE' ? '消耗一次动作如潮，本回合获得一个额外普通动作。完成短休或长休后恢复次数。'
      : kind === 'SECOND_WIND' ? '战士消耗本回合的一次附赠动作和一次回气，恢复 1d10＋战士等级的生命值。回气次数在短休或长休后恢复。'
      : kind === 'PRESERVE_LIFE' ? `使用一次动作和一次引导神力，在 30 尺内分配最多 ${history.preserveLifeLimit} 点治疗，每个目标最多恢复到生命值上限的一半。`
      : kind === 'TURN_UNDEAD' ? '使用一次动作和一次引导神力。30 尺内看得见你或听得到你的亡灵各做一次感知豁免。'
      : kind === 'DROP_PRONE' ? (battle.status === 'EXPLORATION' ? '角色可在探索中主动卧倒，不推进场景时钟。' : '角色可在本人回合主动卧倒，保留动作、反应与移动力。')
      : kind === 'STAND_UP' ? (battle.status === 'EXPLORATION' ? '倒地生物在探索中起身会推进场景时钟 6 秒。' : '倒地生物在本人回合起身时，消耗等于当前速度一半的移动力。')
      : kind === 'MOVE' ? (actor?.prone ? '倒地时每格匍匐消耗 10 尺移动力。' : '每格消耗 5 尺移动力。可一次填写连续路径，离开敌人触及时在跨格前处理借机反应。')
      : kind === 'EXPLORATION_MOVE' ? (actor?.prone ? '当前角色倒地，探索移动为匍匐，每格按 10 尺计入当前速度上限；每次推进场景时钟 6 秒。' : '探索移动每格按 5 尺计入当前速度上限；每次推进场景时钟 6 秒。')
      : battle.status === 'EXPLORATION' ? '当前为探索状态，可按角色状态卧倒、移动、起身、推进时间，或重新进入战斗。'
      : '按当前回合选择行动；移动时填写目的格，出现反应时先处理上方提示。';
    const movement = ['MOVE', 'EXPLORATION_MOVE'].includes(kind) || drag;
    byId('cancel-map-move').hidden = !combatMapDraft || kind !== 'MOVE';
    const next = form.querySelector('.next-action') || text(form, 'small', '', 'next-action');
    next.textContent = kind ? `下一次执行 · ${dmCombatActions.includes(kind) ? '' : personName(form.elements.actorId.value) + ' · '}${combatActions.get(kind)}` : '';
    button.before(next);
    const scene = domain()?.space.scenes.find(entry => entry.id === battle?.combatId);
    form.elements.x.max = String((scene?.width ?? 201) - 1);
    form.elements.y.max = String((scene?.height ?? 201) - 1);
    const characterAttack = kind === 'ATTACK' && !monsterAttack;
    for (const axis of ['x', 'y']) form.elements[axis].required = kind === 'SET_SCENE_EXIT' || (movement && !form.elements.path.value.trim());
    const visibleFields = {actorId: !dmCombatActions.includes(kind), targetId: characterAttack || (replacement && !preparing), itemId: characterAttack, hand: kind === 'GRAPPLE' && !preparing,
      grappleKey: drag || escape, escapeSkill: escape, x: movement || kind === 'SET_SCENE_EXIT', y: movement || kind === 'SET_SCENE_EXIT', path: movement, dragPath: drag,
      seconds: kind === 'EXPLORATION_ADVANCE_TIME'};
    for (const [name, visible] of Object.entries(visibleFields)) {
      const input = form.elements[name];
      input.closest('label').hidden = !visible;
      input.disabled = !visible;
    }
    refreshCharacterChoices();
  }
  const tierNames = {NONE: '无', HALF: '半熟练', FULL: '熟练', EXPERTISE: '专精'};
  const effectNames = {HP: '调整当前生命值', GRANT_MODULE_ITEM: '给予目录物品', GRANT_TEMPORARY_ITEM: '给予临时物品',
    MESSAGE: '记录结果消息', POSITION: '定位到指定格位'};
  const manualCatalog = () => manualData()?.catalog;
  const manualCheckForm = byId('manual-check');
  const manualCheckDraftKey = 'dnd.manual-check-draft.v1';
  const manualCheckFields = ['characterId', 'checkType', 'modifierSource', 'manualModifier', 'manualName', 'rollMode', 'difficultyClass'];
  const manualCheckBranches = ['success', 'failure'];
  const manualEffectList = branch => byId(`manual-${branch}-effects`);
  const manualEffectLimit = 64;

  function resetManualCheck(restoreScope) {
    let draft = null;
    try {
      const saved = restoreScope ? sessionStorage.getItem(manualCheckDraftKey) : null;
      sessionStorage.removeItem(manualCheckDraftKey);
      const candidate = saved ? JSON.parse(saved) : null;
      if (candidate?.scope === restoreScope) draft = candidate;
    } catch (_) { /* The form still works if session storage is unavailable. */ }
    for (const branch of manualCheckBranches) manualEffectList(branch).replaceChildren();
    manualCheckForm.reset();
    manualCheckForm.elements.characterId.replaceChildren();
    manualCheckForm.elements.modifierSource.replaceChildren();
    return draft;
  }
  function saveManualCheckDraft() {
    if (!workspaceScope) return;
    const fields = Object.fromEntries(manualCheckFields.map(name => [name, manualCheckForm.elements[name].value]));
    const effects = branch => Array.from(manualEffectList(branch).children, row => {
      const values = manualEffectValues(row);
      if (row.querySelector('.manual-effect-target[aria-invalid="true"]')) values.targetUnavailable = true;
      return values;
    });
    try {
      sessionStorage.setItem(manualCheckDraftKey, JSON.stringify({scope: workspaceScope, fields, success: effects('success'), failure: effects('failure')}));
    } catch (_) { /* The form still works if session storage is unavailable. */ }
  }
  function restoreManualCheckValue(input, value) {
    if (typeof value !== 'string') return;
    if (input instanceof HTMLSelectElement && !Array.from(input.options).some(option => option.value === value)) return;
    input.value = value;
  }
  function restoreManualCheckDraft(draft) {
    restoreManualCheckValue(manualCheckForm.elements.checkType, draft.fields?.checkType);
    refreshManualCheck();
    for (const name of manualCheckFields) restoreManualCheckValue(manualCheckForm.elements[name], draft.fields?.[name]);
    for (const branch of manualCheckBranches) {
      if (!Array.isArray(draft[branch])) continue;
      for (const effect of draft[branch].slice(0, manualEffectLimit)) {
        if (effect && typeof effect === 'object') addManualEffect(branch, effect);
      }
    }
  }
  const eligibleForManualCheck = card => card.active && inFocus(card.id);
  function manualEffectTargets(kind) {
    if (kind === 'POSITION' && !placementScene()) return [];
    const focus = domain().space.focus.space;
    const rulesScene = focus?.kind === 'SCENE' && domain().space.scenes.find(scene => scene.id === focus.id)?.resolution === 'RULES';
    return (kind === 'HP' || rulesScene ? manualCards() : allPeople()).filter(eligibleForManualCheck);
  }
  function manualPayload(card, extra = {}) {
    if (!card) throw new Error('请先创建或选择自由卡。');
    return {characterId: card.id, characterVersion: String(card.version), ...extra};
  }
  function control(parent, title, name, type, value = '') {
    const label = text(parent, 'label', title), input = document.createElement(type === 'select' ? 'select' : 'input');
    input.name = name;
    if (type !== 'select') { input.type = type; input.value = value; }
    label.append(input); return input;
  }
  function renderManual() {
    const data = manualData(), meta = manualCatalog();
    if (!data || !meta) return;
    refreshManualTemplates();
    for (const select of document.querySelectorAll('.manual-character-choice')) {
      const people = manualCards().filter(card => {
        if (select.form === manualCheckForm) return eligibleForManualCheck(card);
        return select.form?.id === 'manual-card-load' || !placeFor(card.id) || inFocus(card.id);
      });
      options(select, people.map(card => card.id), personName);
      if (select.form?.id === 'manual-card-load' && manualSelected && people.some(card => card.id === manualSelected)) select.value = manualSelected;
    }
    renderManualEditor(); refreshManualCheck(); refreshManualInventory(); refreshManualEffects();
  }
  function renderManualCharacter(card) {
    const box = document.createElement('article'); box.className = 'card character-card';
    const totalLevel = Object.values(card.classes).reduce((sum, value) => sum + Number(value), 0), proficiency = Math.max(2, 2 + Math.floor((totalLevel - 1) / 4));
    text(box, 'strong', `${personName(card.id)} · ${card.kind === 'PC' ? '自由角色' : '自由 NPC'}${card.active ? '' : ' · 离队'}`);
    text(box, 'span', `${card.fields['hp.current']} / ${card.fields['hp.maximum']}`, 'hp');
    table(box, abilityNames, [abilities.map(key => card.fields['ability.' + key])]);
    text(box, 'p', `防护等级 ${card.fields.armor_class} · 速度 ${card.fields['speed.ground']} 英尺 · 等级 ${totalLevel} · 熟练 +${proficiency}`);
    const items = domain().items.filter(item => item.characterId === card.id);
    text(box, 'p', `物品：${items.map(item => `${item.name} × ${item.quantity}${item.active === false ? '（归档）' : ''}`).join('；') || '无'}`);
    return box;
  }
  function renderManualEditor() {
    const parent = byId('manual-card-editor'); parent.replaceChildren();
    const card = manualCards().find(card => card.id === manualSelected), meta = manualCatalog();
    if (!card || !meta) return;
    if (placeFor(card.id) && !inFocus(card.id)) {
      text(parent, 'p', `${personName(card.id)} 当前位于后台空间。切换执行焦点后可编辑。`);
      return;
    }
    text(parent, 'h3', `编辑 ${personName(card.id)}`);
    const profile = document.createElement('form'); profile.className = 'manual-profile';
    control(profile, '名称', 'name', 'text', card.name).required = true;
    const kind = control(profile, '类型', 'kind', 'select'); options(kind, ['PC', 'NPC'], key => key === 'PC' ? '玩家角色' : 'NPC'); kind.value = card.kind;
    const active = control(profile, '加入当前队伍', 'active', 'checkbox'); active.checked = card.active;
    const submit = text(profile, 'button', '保存自由卡资料'); submit.type = 'submit';
    profile.addEventListener('submit', event => { event.preventDefault(); domainCommand('manual-profile', manualPayload(card, {name: profile.elements.name.value, kind: profile.elements.kind.value, active: active.checked})); });
    parent.append(profile);
    function editable(container, title, value, action, extra, minimum, maximum, choices) {
      const row = document.createElement('div'); row.className = 'manual-edit-row'; row.dataset.manualTarget = extra.fieldKey || extra.classKey || extra.targetKey;
      const input = control(row, title, 'value', choices ? 'select' : 'number', String(value));
      if (choices) { options(input, choices, key => tierNames[key] || key); input.value = value; }
      else { input.min = String(minimum); input.max = String(maximum); input.required = true; }
      const button = text(row, 'button', '保存'); button.type = 'button';
      button.addEventListener('click', () => {
        if (!input.reportValidity()) return;
        const valueKey = action === 'manual-field' ? 'value' : action === 'manual-class' ? 'level' : 'tier';
        domainCommand(action, manualPayload(card, {...extra, [valueKey]: input.value}));
      });
      container.append(row);
    }
    const fields = document.createElement('div'); fields.className = 'manual-field-grid';
    for (const field of meta.fields) editable(fields, field.name, card.fields[field.key], 'manual-field', {fieldKey: field.key}, field.minimum, field.maximum);
    parent.append(fields);
    for (const [title, definitions, values, action, category] of [['职业等级', meta.classes, card.classes, 'manual-class', null],
      ['技能熟练', meta.skills, card.skills, 'manual-proficiency', 'SKILL'], ['豁免熟练', meta.saves, card.saves, 'manual-proficiency', 'SAVE']]) {
      const details = document.createElement('details'); text(details, 'summary', title); const list = document.createElement('div'); list.className = 'manual-field-grid';
      for (const definition of definitions) editable(list, definition.name, values[definition.key] ?? (category ? 'NONE' : 0), action,
        category ? {category, targetKey: definition.key} : {classKey: definition.key}, 0, 20, category ? meta.tiers : null);
      details.append(list); parent.append(details);
    }
  }
  function refreshManualCheck() {
    const meta = manualCatalog(); if (!meta) return;
    const form = manualCheckForm, kind = form.elements.checkType.value;
    const entries = kind === 'ABILITY' ? meta.fields.filter(field => field.key.startsWith('ability.')) : kind === 'SKILL' ? meta.skills : kind === 'SAVING_THROW' ? meta.saves : [];
    options(byId('manual-check-source'), entries.map(entry => entry.key), key => entries.find(entry => entry.key === key).name);
    byId('manual-check-source').disabled = kind === 'MANUAL';
    form.elements.manualModifier.min = '-99'; form.elements.manualModifier.max = '99';
    form.elements.manualModifier.disabled = kind !== 'MANUAL'; form.elements.manualName.disabled = kind !== 'MANUAL';
  }
  function refreshManualTemplates() {
    const meta = manualCatalog(); if (!meta) return;
    const templates = meta.templates.filter(template => byId('manual-create').elements.kind.value === 'NPC' || template.key === 'blank');
    options(byId('manual-template'), templates.map(template => template.key), key => templates.find(template => template.key === key).name);
  }
  function refreshManualInventory() {
    const form = byId('manual-inventory'), meta = manualCatalog(); if (!meta) return;
    const items = domain().items.filter(item => item.characterId === form.elements.characterId.value);
    options(byId('manual-inventory-item'), items.map(item => item.id), id => {
      const item = items.find(item => item.id === id); return `${item.name} × ${item.quantity}${item.active === false ? ' · 归档' : ''}`;
    });
    options(byId('manual-item-source'), meta.items.map(item => item.key), key => meta.items.find(item => item.key === key).name);
  }
  function addManualEffect(branch, draft = null) {
    const meta = manualCatalog(); if (!meta || (draft && !meta.effectKinds.includes(draft.kind))) return;
    const parent = manualEffectList(branch);
    if (parent.children.length >= manualEffectLimit) { message('每个检定分支最多设置 64 项后果。'); return; }
    const row = document.createElement('fieldset'); row.className = 'manual-effect';
    const kind = control(row, '后果', 'kind', 'select'); options(kind, meta.effectKinds, key => effectNames[key] || key);
    if (draft) kind.value = draft.kind;
    const body = document.createElement('div'); body.className = 'manual-effect-fields'; row.append(body);
    const actions = document.createElement('div'); actions.className = 'actions';
    for (const [label, operation] of [['上移', () => { if (row.previousElementSibling) parent.insertBefore(row, row.previousElementSibling); }],
      ['下移', () => { if (row.nextElementSibling) parent.insertBefore(row.nextElementSibling, row); }], ['删除后果', () => row.remove()]]) {
      const button = text(actions, 'button', label); button.type = 'button'; button.addEventListener('click', operation);
    }
    row.append(actions); parent.append(row);
    const rebuild = saved => {
      body.replaceChildren();
      if (kind.value !== 'MESSAGE') {
        const target = control(body, '目标', 'targetId', 'select'); target.className = 'manual-effect-target'; target.required = true;
        target.dataset.placeholder = '请选择目标';
        target.addEventListener('change', () => { if (target.value) setManualEffectTargetStatus(target, false); });
        refreshManualEffectTarget(target, kind.value, typeof saved?.targetId === 'string' ? saved.targetId : '', saved?.targetUnavailable === true);
      }
      if (kind.value === 'HP') { const amount = control(body, '生命值变化（负数为伤害）', 'amount', 'number', '1'); amount.min = '-999'; amount.max = '999'; amount.required = true; }
      if (kind.value === 'POSITION') {
        for (const axis of ['x', 'y']) {
          const coordinate = control(body, `目标 ${axis.toUpperCase()}`, axis, 'number');
          coordinate.min = '0'; coordinate.required = true;
        }
        setGridLimits(body, placementScene());
      }
      if (kind.value === 'GRANT_MODULE_ITEM') { const item = control(body, '目录物品', 'itemKey', 'select'); options(item, meta.items.map(item => item.key), key => meta.items.find(item => item.key === key).name); }
      if (kind.value === 'GRANT_TEMPORARY_ITEM') { control(body, '物品名称', 'name', 'text').required = true; control(body, '物品描述', 'description', 'text'); }
      if (['GRANT_MODULE_ITEM', 'GRANT_TEMPORARY_ITEM'].includes(kind.value)) { const quantity = control(body, '数量', 'quantity', 'number', '1'); quantity.min = '1'; quantity.max = '999'; quantity.required = true; }
      if (kind.value === 'MESSAGE') control(body, '消息', 'text', 'text').required = true;
      if (saved) {
        for (const input of body.querySelectorAll('[name]:not(.manual-effect-target)')) restoreManualCheckValue(input, saved[input.name]);
      }
    };
    kind.addEventListener('change', () => rebuild(null));
    rebuild(draft);
  }
  function setManualEffectTargetStatus(target, unavailable) {
    target.options[0].textContent = unavailable ? '目标已失效，请重新选择' : target.dataset.placeholder;
    if (unavailable) target.setAttribute('aria-invalid', 'true');
    else target.removeAttribute('aria-invalid');
    target.setCustomValidity(unavailable ? '后果目标已失效，请重新选择。' : '');
  }
  function refreshManualEffectTarget(target, kind, selected = target.value, unavailable = target.getAttribute('aria-invalid') === 'true') {
    const people = manualEffectTargets(kind).map(card => card.id);
    const lostTarget = unavailable || (selected !== '' && !people.includes(selected));
    options(target, people, personName);
    target.value = lostTarget ? '' : selected;
    setManualEffectTargetStatus(target, lostTarget);
  }
  function refreshManualEffects() {
    for (const target of manualCheckForm.querySelectorAll('.manual-effect-target')) {
      const row = target.closest('.manual-effect'), kind = row.querySelector('[name="kind"]').value;
      refreshManualEffectTarget(target, kind);
      if (kind === 'POSITION') setGridLimits(row.querySelector('.manual-effect-fields'), placementScene());
    }
  }
  function manualEffectValues(row) {
    const value = name => row.querySelector(`[name="${name}"]`).value;
    const kind = value('kind');
    if (kind === 'HP') return {kind, targetId: value('targetId'), amount: value('amount')};
    if (kind === 'POSITION') return {kind, targetId: value('targetId'), x: value('x'), y: value('y')};
    if (kind === 'GRANT_MODULE_ITEM') return {kind, targetId: value('targetId'), itemKey: value('itemKey'), quantity: value('quantity')};
    if (kind === 'GRANT_TEMPORARY_ITEM') return {kind, targetId: value('targetId'), name: value('name'), description: value('description'), quantity: value('quantity')};
    if (kind === 'MESSAGE') return {kind, text: value('text')};
    throw new Error('请重新选择后果类型。');
  }
  function readManualEffects(branch, versions) {
    const effects = Array.from(manualEffectList(branch).children, manualEffectValues);
    const placementVersions = new Map();
    if (effects.filter(effect => effect.kind === 'MESSAGE').length > 1) throw new Error('每个分支最多设置一条结果消息。');
    for (const effect of effects) {
      if (effect.kind === 'MESSAGE') continue;
      const target = manualEffectTargets(effect.kind).find(card => card.id === effect.targetId);
      if (!target) throw new Error('后果目标已失效，请重新选择。');
      versions.set(target.id, String(target.version));
      if (effect.kind === 'POSITION') {
        const placement = scenePlacement(target.id, effect.x, effect.y);
        const expected = placementVersions.get(target.id) ?? BigInt(placement.placementVersion);
        effect.placementVersion = String(expected);
        placementVersions.set(target.id, expected + 1n);
      }
    }
    return effects;
  }
  // The first selected event after a gap supplies its exact predecessor. Local versions
  // stay absolute, so a page never depends on events fetched for a different revision.
  function restoreEventViews(state) {
    if (!state) return state;
    const versions = new Map();
    function expand(history, scene, id) {
      const known = new Map();
      for (const event of history.events) {
        const version = event.before;
        const previous = version === null ? null : known.get(version) || history.bases[version];
        if ((previous?.version ?? null) !== version) throw new Error('历史前置版本缺失');
        if (previous) known.set(version, previous);
        event.before = previous;
        const result = scene ? event.resolution : event;
        const after = result.after = {...previous, ...result.after};
        if (after.version !== (version ?? -1) + 1 || (!scene && after.characterId !== id))
          throw new Error('历史版本不连续');
        known.set(after.version, after);
        if (!scene) continue;
        event.attackTotals = history.attackTotals;
        if (result.explorationMovement) result.explorationMovement.path = event.command.path;
        // A changed roster is a complete array. Otherwise only changed actors travel by ID.
        if (!Array.isArray(after.combatants)) {
          const changes = new Map(Object.entries(after.combatants));
          after.combatants = previous.combatants.map(actor => {
            if (!changes.has(actor.characterId)) return actor;
            const changed = changes.get(actor.characterId);
            if (changed.characterId !== actor.characterId) throw new Error('历史成员身份不符');
            changes.delete(actor.characterId);
            return changed;
          });
          if (changes.size) throw new Error('历史成员不在场景名册中');
        }
        for (const change of [...result.healthChanges, ...result.ammunitionUses]) {
          for (const key of ['before', 'after']) {
            const ref = change[key];
            const target = versions.get(ref.characterId)?.get(Number(ref.version));
            if (!target || target.characterId !== change.characterId) throw new Error('角色历史引用无效');
            change[key] = target;
          }
        }
      }
      if (!scene) versions.set(id, known);
    }
    for (const card of state.characters) expand(card.history, false, card.id);
    for (const scene of state.combats) expand(scene, true);
    return state;
  }
  class DisplayError extends Error {}
  function displayState(body, preferredFile) {
    view = body;
    try {
      restoreEventViews(body.campaign?.domain);
      render(preferredFile);
    } catch (cause) {
      throw new DisplayError('工作台渲染失败', {cause});
    }
  }
  function displayFailure(receipt, failure) {
    const record = receipt ? `（第 ${receipt.sequence} 条）` : '';
    return blockCommands(`操作已提交${record}，但工作台渲染失败。请刷新页面并核对战役记录，不要重复提交。`, failure);
  }
  function loadFailure(failure) {
    const reason = failure instanceof DisplayError ? '已读到战役，但工作台渲染失败。'
      : messages[failure.message] || '无法读取当前战役。';
    blockCommands(reason + ' 请刷新页面核对进度。', failure);
  }
  async function load(preferredFile = null) {
    const response = await fetch(endpoint + 'state', {
      credentials: 'same-origin', cache: 'no-store', headers: {Prefer: 'active-saves'}
    });
    const body = await response.json();
    if (!response.ok || body?.status !== 'OK' || !body.storage) throw new Error(body?.code || 'STORAGE_UNAVAILABLE');
    displayState(body, preferredFile);
  }
  async function digest(action, epoch, revision, fields) {
    const bytes = [];
    const integer = value => { bytes.push((value >>> 24) & 255, (value >>> 16) & 255, (value >>> 8) & 255, value & 255); };
    const string = value => { const encoded = new TextEncoder().encode(value); integer(encoded.length); bytes.push(...encoded); };
    string('DND_STORAGE_HTTP_V1'); string(action); string(epoch); string(revision);
    const keys = Object.keys(fields).sort(); integer(keys.length);
    for (const key of keys) { string(key); integer(fields[key].length); for (const value of fields[key]) string(value); }
    const hash = await crypto.subtle.digest('SHA-256', new Uint8Array(bytes));
    return Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, '0')).join('');
  }
  async function signedPost(action, epoch, revision, fields, upload, requestId) {
    const payload = new URLSearchParams();
    for (const [key, values] of Object.entries(fields)) for (const value of values) payload.append(key, value);
    return {method: 'POST', credentials: 'same-origin', headers: {
      'Content-Type': upload ? 'application/octet-stream' : 'application/x-www-form-urlencoded;charset=UTF-8', 'X-CSRF-Token': view.csrf,
      'X-Host-State-Epoch': epoch, 'X-Object-Row-Version': revision,
      'X-Request-Id': requestId, 'X-Request-Digest': await digest(action, epoch, revision, fields)
    }, body: upload || payload.toString()};
  }
  function responseFailure(body) {
    const failure = new Error(body.code === 'DOMAIN_REJECTED' && Object.hasOwn(messages, body.reason)
      ? body.reason : body.code || 'STORAGE_UNAVAILABLE');
    failure.issues = Array.isArray(body.issues) ? body.issues : [];
    failure.operationId = body.operationId;
    failure.capacityExceeded = body.capacityExceeded;
    return failure;
  }
  function capacityFailureText(code, excess) {
    if (!excess || !['CAPACITY', 'SAVE_CAPACITY', 'REPLAY_CAPACITY', 'HANDOFF_CAPACITY'].includes(code)) return '';
    const metrics = {
      ROOTS: ['战役记录', '条'], FILE_BYTES: ['存档文件', '字节'], FILE_NODES: ['文件 JSON 节点', '个'],
      EXTRA_INPUT_BYTES: ['大记录额外原文', '字节'], EXTRA_EVENT_BYTES: ['大记录额外事件', '字节'],
      ACTIVE_BYTES: ['本卷派生量', '字节']
    };
    const {metric, required, limit} = excess;
    if (!Object.hasOwn(metrics, metric) || !Number.isSafeInteger(required) || !Number.isSafeInteger(limit)
        || limit < 0 || required <= limit) return '';
    const [label, unit] = metrics[metric];
    const scope = code === 'HANDOFF_CAPACITY' ? '计入停战、取物、离场或回访所需的余量后，' : '';
    return `${scope}${label}至少还差 ${(required - limit).toLocaleString('zh-CN')} ${unit}，`
      + `上限为 ${limit.toLocaleString('zh-CN')} ${unit}。本次操作未提交。`;
  }
  function failureText(failure) {
    const capacity = capacityFailureText(failure.message, failure.capacityExceeded);
    if (capacity) return capacity;
    const parts = failure.issues?.map(issue => [issue.stage, issue.moduleKey && `${issue.moduleKey}@${issue.releaseVersion || '?'}`,
      issue.expectedRawZipSha256, issue.expectedLogicalSha256, issue.path, issue.pointer].filter(Boolean).join(' · ')) || [];
    const description = messages[failure.message] || failure.message || '操作未完成，请检查输入及当前战役状态。';
    return [description, ...parts].join('；');
  }
  async function command(action, fields, upload = null) {
    if (commandBlock) return {feedback: commandBlock};
    if (busy || !view) return;
    setBusy(true, progressMessage(action));
    const epoch = view.storage.epoch, revision = String(view.campaign?.revision ?? 0);
    let submitted = false, accepted = false, rejected = false, receipt = null;
    try {
      const requestId = crypto.randomUUID();
      const request = await signedPost(action, epoch, revision, fields, upload, requestId);
      const refreshSession = ['recover', 'open', 'pack-load', 'pack-upload'].includes(action);
      request.headers.Prefer = refreshSession ? 'return=minimal' : 'active-saves';
      submitted = true;
      const response = await fetch(endpoint + action, request);
      if (refreshSession && response.status === 204) {
        accepted = true;
        await load();
        if (action === 'recover') message(view.storage.state === 'ACTIVE' ? '战役已恢复。' : '恢复处理已完成。');
        else if (action === 'open') message('已打开所选战役。');
        else message('战役包已加载，战役已就绪。');
        return;
      }
      const body = await response.json();
      if (!response.ok) {
        // The storage servlet also reports an uncertain commit as HTTP 409.
        rejected = response.status < 500 && body?.status === 'ERROR'
          && !['COMMIT_UNKNOWN', 'RULE_LIBRARY_COMMIT_UNKNOWN', 'SAVE_PENDING'].includes(body.code);
        throw responseFailure(body || {});
      }
      if (body?.status !== 'OK' || (action === 'domain' && body.commandResult?.requestId !== requestId))
        throw new Error('未收到与请求匹配的操作结果');
      accepted = true;
      receipt = body.commandResult;
      if (!body.storage) throw new Error('操作结果中缺少当前状态');
      const preferredFile = body.savedFile || body.importedFile || null;
      if (action === 'domain' && fields.action?.[0] === 'character-create') {
        const creation = byId('domain-create').elements;
        creation.fightingStyleKey.value = '';
        creation.skillKeys.selectedIndex = -1;
        creation.expertiseKeys.selectedIndex = -1;
      }
      if (action === 'domain' && fields.action?.[0] === 'manual-create' && body.commandResult?.subjectId) manualSelected = body.commandResult.subjectId;
      if (String(body.storage.epoch) !== String(epoch)) await load(preferredFile);
      else displayState(body, preferredFile);
      const feedback = body.commandResult?.replayed ? '已确认先前操作，战役记录没有重复。'
        : action === 'end' ? '战役已保存并结束，可以再次打开。' : action === 'save' ? '战役已保存。'
        : action === 'pack-load' || action === 'pack-upload' ? '战役包已加载，战役已就绪。'
        : action === 'import' ? '文件已核验并导入，请选择打开。' : action === 'delete' ? '所选文件已删除。'
        : action === 'discard' ? '所选运行已放弃，已存战役文件保留。'
        : action === 'domain' && Boolean(focusedBattle()?.flows.some(flow => flow.status === 'ACTIVE'))
          ? '行动已提交，请先处理“下一步与反应”。' : '战役已更新。';
      message(feedback);
      if (action === 'domain' && !byId('domain-pending-section').closest('[data-panel]').hidden
          && Boolean(focusedBattle()?.flows.some(flow => flow.status === 'ACTIVE'))) {
        byId('domain-pending-section').scrollIntoView({block: 'nearest'});
      }
      return {feedback, receipt};
    } catch (failure) {
      if (accepted) {
        if (failure instanceof DisplayError) return displayFailure(receipt, failure);
        return blockCommands('操作已提交，但未能读回当前状态。请刷新页面并核对战役记录，不要重复提交。', failure);
      }
      if (!submitted) {
        const feedback = '未发送操作，请检查输入后重试。';
        message(feedback);
        return {feedback, rejected: true};
      }
      const reason = rejected ? failureText(failure) : '本次操作的结果尚未确认。请核对战役记录，不要重复提交。';
      try { await load(); }
      catch (refreshFailure) {
        const problem = refreshFailure instanceof DisplayError ? '工作台渲染失败' : '当前状态读取失败';
        return blockCommands(`${reason} ${problem}，请刷新页面核对进度。`, refreshFailure);
      }
      if (!rejected) return blockCommands(reason + ' 已重新读取当前状态，请刷新页面后再操作。', failure);
      if (failure.message === 'RULE_LIBRARY_BLOCKED' && typeof failure.operationId === 'string') {
        blockedRuleOperationId = failure.operationId;
        renderRuleOperations();
      }
      const feedback = reason + ' 已重新读取当前战役。';
      message(feedback);
      return {feedback, rejected: true};
    } finally { setBusy(false); }
  }
  function form(id, action) {
    byId(id).addEventListener('submit', event => {
      event.preventDefault();
      const fields = {};
      for (const [key, value] of new FormData(event.currentTarget).entries()) (fields[key] ||= []).push(value);
      command(action, fields);
    });
  }

  const ruleOperationKey = 'dnd.local-rule-library.operation.v1';
  const ruleMutations = new Set(['rule-import', 'rule-import-bundled', 'rule-accept']);
  const ruleRejections = new Set(['STALE_EPOCH', 'IDEMPOTENCY_CONFLICT', 'RULE_LIBRARY_BLOCKED', 'RULE_PACKAGE_INVALID',
    'RULE_PACKAGE_IDENTITY_CONFLICT', 'RULE_OPERATION_INVALID', 'RULE_REVIEW_INVALID', 'BUNDLED_RULES_UNAVAILABLE']);
  let pendingRuleOperation = readPendingRuleOperation();
  let blockedRuleOperationId = null;
  let ruleRetryable = false;
  const ruleMessage = value => { byId('rule-library-message').textContent = value; };
  const ruleLabel = member => `${member.moduleKey}@${member.releaseVersion}`;
  const memberTuple = member => [member.moduleKey, member.releaseVersion, member.rawZipSha256, member.logicalSha256, member.role].join('@');
  const ruleIdentity = member => new URLSearchParams({moduleKey: member.moduleKey, releaseVersion: member.releaseVersion});
  const selectedMemberTuples = () => selectedRules.map(memberTuple);
  const selectionKey = () => selectedMemberTuples().join('\n');

  function readPendingRuleOperation() {
    try {
      const operation = JSON.parse(localStorage.getItem(ruleOperationKey));
      if (operation && ruleMutations.has(operation.action) && typeof operation.operationId === 'string' && operation.fields) return operation;
    } catch (_) { /* The operation store is checked again before submitting a write. */ }
    return null;
  }
  function retainRuleOperation(operation) {
    if (operation) localStorage.setItem(ruleOperationKey, JSON.stringify(operation));
    else localStorage.removeItem(ruleOperationKey);
    pendingRuleOperation = operation;
    ruleRetryable = false;
  }
  const createsWithCustomRules = () => byId('storage-create-rules').value === 'custom';
  const currentSelectionPreviewed = () => previewedRules !== null && previewedRules === selectionKey();
  function refreshCreateButton() {
    const form = byId('storage-create'), custom = createsWithCustomRules();
    byId('storage-create-custom').hidden = !custom;
    form.querySelector('button[type="submit"]').disabled = view?.storage.state !== 'IDLE' ||
      libraryBusy || !form.elements.name.value || (custom && !currentSelectionPreviewed());
  }
  async function ruleRequest(action, fields = null, upload = null, requestId = null) {
    const request = fields ? await signedPost(action, view.storage.epoch, '0', fields, upload, requestId || crypto.randomUUID())
      : {credentials: 'same-origin', cache: 'no-store'};
    const response = await fetch(endpoint + action, request);
    const body = await response.json().catch(() => ({}));
    if (!response.ok || body.status !== 'OK' || !Object.hasOwn(body, 'result')) {
      const failure = responseFailure(body);
      failure.confirmedRejected = response.status >= 400 && response.status < 409 || ruleRejections.has(body.code);
      throw failure;
    }
    return body.result;
  }
  async function libraryTask(work, target = ruleMessage) {
    if (libraryBusy || busy || !view) return;
    libraryBusy = true;
    byId('rule-library-controls').disabled = true;
    refreshCreateButton();
    try { await work(); }
    catch (failure) {
      if (failure.message === 'RULE_LIBRARY_BLOCKED' && typeof failure.operationId === 'string') blockedRuleOperationId = failure.operationId;
      target(failureText(failure));
    }
    finally {
      libraryBusy = false;
      byId('rule-library-controls').disabled = busy;
      renderRuleOperations();
      refreshCreateButton();
    }
  }
  function ruleRow(parent, member, label) {
    const row = text(parent, 'li', label);
    row.dataset.ruleModule = member.moduleKey;
    row.dataset.ruleRelease = member.releaseVersion;
    row.dataset.ruleTuple = memberTuple(member);
    return row;
  }
  function ruleButton(parent, label, action, onClick) {
    const button = text(parent, 'button', label);
    button.type = 'button';
    button.dataset.ruleAction = action;
    button.addEventListener('click', onClick);
    return button;
  }
  function renderRuleOperations() {
    const operation = pendingRuleOperation;
    const operationId = operation?.operationId || blockedRuleOperationId;
    byId('rule-operation').hidden = !operationId;
    byId('rule-operation-info').textContent = operationId ? [`原操作编号 ${operationId}`, operation?.fields.member?.[0],
      operation?.fields.fileSha256?.[0]].filter(Boolean).join(' · ') : '';
    byId('rule-operation-retry').disabled = !ruleRetryable;
    byId('rule-library-import').querySelector('button').disabled = Boolean(operationId);
    for (const button of byId('rule-bundled').querySelectorAll('button[data-rule-action="import"]'))
      button.disabled = Boolean(operationId) || button.dataset.imported === 'true';
    byId('rule-accept').disabled = Boolean(operationId) || !reviewedRule || Boolean(reviewedRule.acceptance);
  }
  async function refreshRuleLibrary() {
    library = await ruleRequest('rule-library');
    const inventory = byId('rule-inventory'), bundled = byId('rule-bundled');
    inventory.replaceChildren(); bundled.replaceChildren();
    if (library.inventory.length === 0) text(inventory, 'li', '尚无已导入规则。');
    for (const entry of library.inventory) {
      const member = entry.imported.member;
      const row = ruleRow(inventory, member, `${ruleLabel(member)} · ${member.role} · ${entry.acceptance ? '已接受' : '待审阅接受'}`);
      row.dataset.accepted = String(Boolean(entry.acceptance));
      ruleButton(row, '审阅', 'review', () => libraryTask(() => reviewRule(member)));
    }
    if (library.bundled.length === 0) text(bundled, 'li', messages.BUNDLED_RULES_UNAVAILABLE);
    for (const {member, name, available} of library.bundled) {
      const row = ruleRow(bundled, member, `${ruleLabel(member)} · ${name}${available ? '' : ' · 不可用'}`);
      if (!available) continue;
      const button = ruleButton(row, '导入此原包', 'import', () => libraryTask(() => startRuleMutation('rule-import-bundled', {member: [memberTuple(member)]})));
      button.dataset.imported = String(library.inventory.some(entry => memberTuple(entry.imported.member) === memberTuple(member)));
    }
    renderRuleSelection();
    renderRuleOperations();
  }
  async function reviewRule(member) {
    reviewedRule = null;
    byId('rule-review').hidden = true;
    const review = await ruleRequest('rule-review?' + ruleIdentity(member));
    if (memberTuple(review.imported.member) !== memberTuple(member)) throw new Error('规则版本与所选条目不同。');
    reviewedRule = review;
    byId('rule-review-title').textContent = ruleLabel(member);
    byId('rule-review-status').textContent = review.acceptance ? '此准确版本已在本机接受。' : '此准确版本尚待本机接受。';
    const query = ruleIdentity(member); query.set('rawZipSha256', member.rawZipSha256);
    byId('rule-download').href = endpoint + 'rule-download?' + query;
    byId('rule-review-declaration').textContent = JSON.stringify({member, authorProfile: review.imported.canonicalProfile,
      reviewProtocol: review.reviewProtocol, declaration: review.declaration}, null, 2);
    byId('rule-review').hidden = false;
  }
  async function fileSha256(file) {
    const hash = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
    return Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, '0')).join('');
  }
  function selectedRuleZip() {
    const file = byId('rule-library-import').elements.file.files[0];
    if (!file || !library || file.size < 1 || file.size > library.maxZipBytes)
      throw new Error('请选择大小符合规则库上限的原 ZIP。');
    return file;
  }
  async function startRuleMutation(action, fields, upload = null) {
    pendingRuleOperation ||= readPendingRuleOperation();
    if (pendingRuleOperation || blockedRuleOperationId) throw new Error('请先查证上一个规则库操作。');
    retainRuleOperation({operationId: crypto.randomUUID(), action, fields});
    await submitRuleOperation(upload);
  }
  async function submitRuleOperation(upload = null) {
    const {action, fields, operationId} = pendingRuleOperation;
    try { await ruleRequest(action, fields, upload, operationId); }
    catch (failure) {
      if (failure.confirmedRejected) retainRuleOperation(null);
      else ruleMessage(`请查证原操作 ${operationId} 的提交结果。`);
      throw failure;
    }
    retainRuleOperation(null);
    if (action === 'rule-accept' && reviewedRule) {
      byId('rule-review').hidden = true;
      reviewedRule = null;
    }
    await refreshRuleLibrary();
    ruleMessage(action === 'rule-accept' ? '已接受所审阅的准确版本。' : '已导入原包。请审阅后单独接受。');
  }
  async function checkRuleOperation(recover) {
    const operationId = pendingRuleOperation?.operationId || blockedRuleOperationId;
    if (!operationId) return;
    const result = recover ? await ruleRequest('rule-recover', {operationId: [operationId]})
      : await ruleRequest('rule-operation?' + new URLSearchParams({operationId}));
    if (result.state === 'COMMITTED') {
      retainRuleOperation(null);
      blockedRuleOperationId = null;
      await refreshRuleLibrary();
      ruleMessage(`已查证原操作 ${operationId} 提交。`);
      return;
    }
    if (recover && !pendingRuleOperation && result.state === 'RETRYABLE' && result.member) {
      await refreshRuleLibrary();
      if (result.kind === 'IMPORT') retainRuleOperation({operationId, action: 'rule-import', fields: {fileSha256: [result.member.rawZipSha256]}});
      else if (result.kind === 'ACCEPT') {
        await reviewRule(result.member);
        retainRuleOperation({operationId, action: 'rule-accept', fields: {
          member: [memberTuple(result.member)], reviewProtocol: [reviewedRule.reviewProtocol]
        }});
      }
      blockedRuleOperationId = null;
    } else if (recover && !pendingRuleOperation && result.state === 'NOT_FOUND') blockedRuleOperationId = null;
    ruleRetryable = Boolean(pendingRuleOperation) && recover && ['NOT_FOUND', 'RETRYABLE'].includes(result.state);
    ruleMessage(ruleRetryable ? `已查证原操作 ${operationId} 可按同一意图重提。`
      : `原操作 ${operationId} 的状态为 ${result.state}。可继续查证提交结果。`);
  }
  async function retryRuleOperation() {
    if (!ruleRetryable || !pendingRuleOperation) return;
    let file = null;
    if (pendingRuleOperation.action === 'rule-import') {
      file = selectedRuleZip();
      if (await fileSha256(file) !== pendingRuleOperation.fields.fileSha256[0]) throw new Error('所选 ZIP 的字节摘要与原操作不同。');
    }
    ruleRetryable = false;
    await submitRuleOperation(file);
  }
  function renderRuleSelection() {
    const list = byId('rule-members'), choices = byId('rule-member-choice');
    const accepted = (library?.inventory || []).filter(entry => entry.acceptance).map(entry => entry.imported.member);
    const available = accepted.filter(member => !selectedRules.some(selected => selected.moduleKey === member.moduleKey));
    options(choices, available.map(memberTuple), tuple => ruleLabel(available.find(member => memberTuple(member) === tuple)));
    choices.disabled = available.length === 0 || selectedRules.length >= library?.maxMembers;
    byId('rule-member-add').disabled = choices.disabled;
    list.replaceChildren();
    selectedRules.forEach((member, index) => {
      const row = ruleRow(list, member, `${ruleLabel(member)} · ${member.role}`);
      ruleButton(row, '上移', 'up', () => moveRuleMember(index, -1)).disabled = index === 0;
      ruleButton(row, '下移', 'down', () => moveRuleMember(index, 1)).disabled = index + 1 === selectedRules.length;
      ruleButton(row, '移除', 'remove', () => { selectedRules.splice(index, 1); changedRuleSelection(); });
    });
    byId('rule-preview').disabled = selectedRules.length === 0;
    refreshCreateButton();
  }
  function moveRuleMember(index, distance) {
    const next = index + distance;
    [selectedRules[index], selectedRules[next]] = [selectedRules[next], selectedRules[index]];
    changedRuleSelection();
  }
  function changedRuleSelection() {
    previewedRules = null;
    byId('rule-preview-result').hidden = true;
    renderRuleSelection();
  }
  async function previewRuleSelection() {
    const members = selectedMemberTuples();
    const preview = byId('rule-preview-result');
    previewedRules = null;
    preview.hidden = true;
    const result = await ruleRequest('rule-preview', {members});
    if (selectionKey() !== members.join('\n')) throw new Error('加载顺序已改变，请重新预览。');
    preview.textContent = JSON.stringify({interpretation: result.interpretation, binding: result.binding,
      rules: result.catalog.length, limitations: result.limitations}, null, 2);
    preview.hidden = false;
    previewedRules = selectionKey();
  }
  function domainCommand(action, payload, expected = focusToken()) {
    return command('domain', {action: [action], payload: [JSON.stringify({...payload, focus: expected})]});
  }
  function baseCharacter(kind) {
    return {type: 'character.Command', kind, resource: null, amount: '0', recoveryTrigger: null, hpChoice: null, targetClass: null,
      growthChoices: {type: 'character.GrowthChoices', subclass: null, abilityIncreases: [], feat: null, proficiencyChoices: [], cantrips: [], fightingStyle: null, expertise: []},
      restInput: null, checkInput: null, equipmentInput: null, healthInput: null, combatInput: null, spellbookInput: null};
  }
  function characterCheckPayload(character, values, abilityKey) {
    return {characterId: character.id, characterVersion: String(character.version), command: {...baseCharacter(values.resolution),
      checkInput: {type: 'character.CheckInput', rule: typedRule(values.rule), kind: values.kind, abilityKey,
        proficiency: values.kind === 'ABILITY' ? null : typedRule(values.proficiency), difficultyClass: values.difficultyClass,
        advantage: values.advantage === 'on', disadvantage: values.disadvantage === 'on', adjudication: values.adjudication,
        subject: values.subject || 'GENERAL'}}};
  }

  function commandActor(actors, selector) {
    const byId = actors.find(actor => actor.id === selector);
    if (byId) return byId;
    const byName = actors.filter(actor => actor.name === selector);
    if (byName.length === 0) throw new Error('找不到指定角色。使用 actors 核对名称和 UUID。');
    if (byName.length > 1) throw new Error('有同名角色。使用 actors 核对并指定 UUID。');
    return byName[0];
  }

  async function runDmCommand({name, args}) {
    if (busy || !view?.campaign) throw new Error('请等待当前操作结束，并确认战役已就绪。');
    if (name === 'map') {
      const map = byId('domain-combat-map');
      if (!map) throw new Error('地图暂不可用。');
      document.querySelector('[data-pane="combat"]').click();
      window.DndHostCombatMap.open();
      map.focus();
      return '已打开战斗地图。';
    }
    const battle = focusedBattle();
    const active = currentTurnActor(battle);
    if (name === 'actors') {
      if (active) return `当前行动者 ${personName(active)} · ${active}`;
      const blocked = checkBlock(battle);
      if (blocked) return blocked;
      const eligible = focusedCheckActors();
      return eligible.map(actor => `${personName(actor.id)} · ${actor.id}`).join('\n') || '当前焦点没有已安置的规则角色。';
    }
    if (name === 'move' || name === 'end-turn') {
      if (!active) throw new Error('当前焦点没有正在进行的战斗回合。');
      if (pendingIn(battle.combatId)) throw new Error('请先完成等待中的反应或行动结算。');
      const available = new Set(fightParticipants(battle).map(actor => actor.characterId));
      const actor = commandActor([...allPeople(), ...domain().space.monsters].filter(actor => available.has(actor.id)), args[0]);
      if (actor.id !== active) throw new Error(`当前行动者为 ${personName(active)}，请重新核对。`);
      const moving = name === 'move';
      const value = baseCombat(moving ? 'MOVE' : 'END_TURN', active);
      if (moving) value.path = readGridPath(args[1]).map(cell => ({type: 'scene.Position', ...cell}));
      const result = await sendCombat(battle, value, focusToken(), true);
      if (!result?.receipt) throw new Error(result?.feedback || '命令未提交，请核对当前战役。');
      if (!moving) return `${personName(actor.id)}的回合已结束。${result.feedback}`;
      if (pendingIn(battle.combatId)) return result.feedback;
      const actual = placeFor(active)?.grid;
      const [destination] = value.path;
      return actual && String(actual.x) === destination.x && String(actual.y) === destination.y
        ? `${personName(actor.id)}已移到 ${cellLabel(actual)}。`
        : `${personName(actor.id)}未到达 ${cellLabel(destination)}。${actual ? `当前位于 ${cellLabel(actual)}。` : ''}`;
    }
    if (name === 'check') {
      const blocked = checkBlock(battle);
      if (blocked) throw new Error(blocked);
      const [selector, ability, difficultyClass] = args;
      if (!abilities.includes(ability)) throw new Error('未知属性。使用 help 查看支持的属性。');
      const character = commandActor(battle ? focusedCheckActors() : roster(), selector);
      if (!character.active || !inFocus(character.id)) throw new Error('指定角色须已启用并安置于当前执行焦点。');
      const rules = catalog().filter(rule => rule.type === 'adventure.check' && rule.enabled && rule.executable);
      if (rules.length !== 1) throw new Error('当前规则组合没有唯一的检定规则。请在“装备与检定”中选择。');
      const values = {resolution: 'CHECK_RESOLVED', rule: rules[0], kind: 'ABILITY', difficultyClass, adjudication: 'DM 命令行属性检定'};
      const result = await domainCommand('character-command', characterCheckPayload(character, values, 'ability.' + ability));
      if (!result?.receipt) throw new Error(result?.feedback || '检定未提交，请核对当前战役。');
      const event = roster().find(actor => actor.id === character.id)?.history?.events
        ?.find(event => event.operationId === result?.receipt?.requestId);
      return event?.checkResult ? `${personName(character.id)} · ${describeCheckResult(event)}` : result?.feedback;
    }
    throw new Error('请输入 help 查看可用命令。');
  }
  function domainForm(id, action, build) {
    byId(id).addEventListener('submit', event => {
      event.preventDefault();
      try {
        const values = Object.fromEntries(new FormData(event.currentTarget));
        const scope = workspaceScope;
        domainCommand(typeof action === 'function' ? action(event.currentTarget, values) : action, build(event.currentTarget, values))
          .then(result => { if (scope === workspaceScope && result?.receipt) showDomainReceipt(id, result.receipt); });
      }
      catch (failure) { message(failure.message || '请检查操作输入。'); }
    });
  }
  function characterForm(id, build) {
    domainForm(id, 'character-command', (form, values) => {
      const character = selectedCharacter(form);
      if (!character) throw new Error('请先创建或选择角色。');
      return {characterId: character.id, characterVersion: String(character.version), command: build(form, values, character)};
    });
  }
  const multipleRules = select => Array.from(select.selectedOptions, option => typedRule(option.value));
  byId('domain-create').elements.raceKey.addEventListener('change', refreshCreationSubraces);
  byId('domain-create').elements.classKey.addEventListener('change', refreshCreationClassChoices);
  byId('domain-create').elements.skillKeys.addEventListener('change', refreshRogueChoices);
  byId('domain-create').elements.expertiseKeys.addEventListener('change', refreshRogueChoices);
  byId('domain-growth').elements.class.addEventListener('change', refreshGrowthCantrips);
  for (const field of [byId('domain-create').elements.cantripKeys, byId('domain-growth').elements.newCantrips])
    field.addEventListener('change', () => validateCantripCount(field));
  domainForm('domain-create', 'character-create', (form, values) => ({name: values.name, kind: values.kind,
    raceKey: ruleFromValue(values.raceKey).key, classKey: ruleFromValue(values.classKey).key,
    backgroundKey: ruleFromValue(values.backgroundKey).key,
    ...(values.fightingStyleKey ? {fightingStyleKey: ruleFromValue(values.fightingStyleKey).key} : {}),
    ...(!form.elements.skillKeys.disabled ? {
      skillKeys: Array.from(form.elements.skillKeys.selectedOptions, option => ruleFromValue(option.value).key),
      expertiseKeys: Array.from(form.elements.expertiseKeys.selectedOptions, option => ruleFromValue(option.value).key),
    } : {}),
    cantripKeys: Array.from(form.elements.cantripKeys.selectedOptions, option => ruleFromValue(option.value).key),
    ...(values.subraceKey ? {subraceKey: ruleFromValue(values.subraceKey).key} : {})}));
  domainForm('domain-profile', 'character-profile', (_, values) => ({characterId: values.characterId, name: values.name, kind: values.kind, active: values.active === 'on'}));
  characterForm('domain-growth', (form, values) => ({...baseCharacter('CHARACTER_ADVANCED'), hpChoice: values.hpChoice, targetClass: typedRule(values.class),
    growthChoices: {type: 'character.GrowthChoices', subclass: typedRule(values.subclass), feat: typedRule(values.feat), fightingStyle: null, expertise: [],
      abilityIncreases: values.ability ? [[values.ability, '2']] : [], proficiencyChoices: [], cantrips: multipleRules(form.elements.newCantrips)}}));
  characterForm('domain-resource', (_, values) => ({...baseCharacter(values.kind),
    resource: values.kind === 'RESOURCE_SPENT' ? typedRule(values.resource) : null,
    amount: values.kind === 'RESOURCE_SPENT' ? values.amount : '0', recoveryTrigger: values.kind === 'RESOURCES_RECOVERED' ? values.recoveryTrigger : null}));
  characterForm('domain-rest', (_, values) => ({...baseCharacter(values.kind), restInput: {type: 'character.RestInput',
    restKind: values.kind === 'REST_STARTED' ? values.restKind : null, activity: values.kind === 'TIME_ADVANCED' ? values.activity : null,
    minutes: values.kind === 'TIME_ADVANCED' ? values.minutes : '0', hitDieSides: values.kind === 'HIT_DIE_SPENT' ? values.hitDieSides : '0',
    recoveredHitDice: values.kind === 'REST_COMPLETED' && Number(values.recoverDice) > 0 ? [[values.hitDieSides, values.recoverDice]] : [],
    recoveredSpellSlots: values.kind === 'REST_COMPLETED' ? [1, 2, 3, 4, 5].filter(rank => Number(values[`recoverSlot${rank}`]) > 0)
      .map(rank => [String(rank), values[`recoverSlot${rank}`]]) : []}}));
  characterForm('domain-equipment', (_, values) => {
    const acquire = values.kind === 'ITEM_ACQUIRED';
    if (!acquire && !values.itemId) throw new Error('请选择角色已有的物品。');
    return {...baseCharacter(values.kind), equipmentInput: {type: 'character.EquipmentInput', itemId: acquire ? crypto.randomUUID() : values.itemId,
      item: acquire ? typedRule(values.item) : null, location: acquire ? 'CARRIED' : values.kind === 'ITEM_EQUIPPED' ? values.location : null, adjudication: values.adjudication}};
  });
  function conditionalBranch(prefix, values) {
    const itemId = values[prefix + 'Item'] || null, delta = values[prefix + 'Delta'];
    if (!/^(0|-?[1-9][0-9]*)$/.test(delta) || (itemId === null) !== (delta === '0')) throw new Error(`${prefix === 'success' ? '成功' : '失败'}分支：物品与非零数量变化需要同时选择；没有物品变化时请留空并设为 0。`);
    const branch = {targetId: values[prefix + 'Target'], healthEffect: typedRule(values[prefix + 'Effect']), itemId, itemDelta: delta,
      message: values[prefix + 'Message'] || ''};
    const x = values[prefix + 'X'] || '', y = values[prefix + 'Y'] || '';
    if (x !== '' || y !== '') branch.position = scenePlacement(branch.targetId, x, y);
    return branch;
  }
  domainForm('domain-check', (_, values) => values.withEffects === 'on' ? 'check-effects' : 'character-command', (form, values) => {
    const blocked = checkBlock(focusedBattle());
    if (blocked) throw new Error(blocked);
    const character = selectedCharacter(form);
    if (!character) throw new Error('请先创建或选择检定角色。');
    const input = characterCheckPayload(character, values, form.elements.ability.value);
    if (values.withEffects === 'on') { input.success = conditionalBranch('success', values); input.failure = conditionalBranch('failure', values); }
    return input;
  });
  domainForm('domain-group-check', 'group-check', (form, values) => {
    const participants = Array.from(byId('group-check-participants').querySelectorAll('[data-character]'))
      .filter(row => row.querySelector('input:checked')).map(row => {
        const character = roster().find(character => character.id === row.dataset.character);
        const mode = row.querySelector('select').value;
        return {characterId: character.id, characterVersion: String(character.version),
          advantage: mode === 'ADVANTAGE' || mode === 'BOTH', disadvantage: mode === 'DISADVANTAGE' || mode === 'BOTH'};
      });
    if (participants.length < 2 || participants.length > 16) throw new Error('请选择 2–16 名参与角色。');
    return {rule: typedRule(values.rule), kind: values.kind, abilityKey: form.elements.ability.value,
      proficiency: values.kind === 'SKILL' ? typedRule(values.proficiency) : null, difficultyClass: values.difficultyClass,
      adjudication: values.adjudication, participants, successMessage: values.successMessage, failureMessage: values.failureMessage};
  });
  domainForm('domain-contest-check', 'contest-check', (form, values) => {
    const adjudication = values.adjudication.normalize('NFC');
    if (!adjudication.trim() || [...adjudication].length > 500) throw new Error('裁定说明须填写 1–500 个字符。');
    const [initiator, responder] = Array.from(form.querySelectorAll('[data-contest-side]'), side => {
      const {characterId, kind, ability, proficiency, rollMode} = side.elements;
      const character = roster().find(character => character.id === characterId.value);
      if (!character) throw new Error('请选择对抗双方的角色。');
      const mode = rollMode.value;
      return {characterId: character.id, characterVersion: String(character.version), kind: kind.value,
        abilityKey: ability.value, proficiency: kind.value === 'SKILL' ? typedRule(proficiency.value) : null,
        advantage: mode === 'ADVANTAGE' || mode === 'BOTH', disadvantage: mode === 'DISADVANTAGE' || mode === 'BOTH'};
    });
    if (initiator.characterId === responder.characterId) throw new Error(messages.CONTEST_CHECK_DUPLICATE_PARTICIPANT);
    return {rule: typedRule(values.rule), adjudication, initiator, responder};
  });
  characterForm('domain-health', (_, values) => ({...baseCharacter(values.kind), healthInput: {type: 'character.HealthInput', rule: typedRule(values.rule),
    effect: values.kind === 'HEALTH_EFFECT_RESOLVED' ? typedRule(values.effect) : null, temporaryChoice: values.kind === 'HEALTH_EFFECT_RESOLVED' ? values.temporaryChoice || null : null, adjudication: values.adjudication}}));
  characterForm('domain-spellbook', (form, values, character) => ({...baseCharacter(values.kind), spellbookInput: {type: 'character.SpellbookInput', castingRule: typedRule(values.castingRule),
    learned: values.kind === 'SPELLBOOK_PREPARED' ? [] : multipleRules(form.elements.learned),
    prepared: values.kind === 'SPELLBOOK_ADVANCED' ? (character.state.spellbook?.prepared || []).map(typedRule) : multipleRules(form.elements.prepared)}}));
  domainForm('domain-node', 'node-create', (_, values) => ({name: values.name}));
  domainForm('domain-link', 'node-link', (_, values) => ({from: values.from, to: values.to}));
  domainForm('domain-position', 'position', (_, values) => ({characterId: values.characterId, nodeId: focusToken().space.id}));
  byId('domain-space-choice').addEventListener('change', renderSpaceBrowser);
  byId('domain-focus-set').addEventListener('click', () => {
    const target = browserRef();
    if (target) domainCommand('focus-set', {target});
  });
  domainForm('domain-scene-create', 'scene-create', (_, values) => ({...values, nodeId: focusToken().space.id}));
  domainForm('domain-travel', 'travel', (_, {targetNodeId, minutes, adjudication}) =>
    ({targetNodeId, minutes, adjudication, subjects: selectedTransfers('domain-travel-subjects')}));
  byId('domain-travel').elements.targetNodeId.addEventListener('change', updateTransferAdvice);
  byId('domain-travel').elements.minutes.addEventListener('input', updateTransferAdvice);
  domainForm('domain-scene-enter', 'scene-enter', (_, values) => ({sceneId: values.sceneId, subjects: selectedTransfers('domain-scene-enter-subjects', true)}));
  byId('domain-scene-enter').elements.sceneId.addEventListener('change', renderSpaceEntrySubjects);
  domainForm('domain-scene-leave', 'scene-leave', () => ({subjects: selectedTransfers('domain-scene-leave-subjects')}));
  domainForm('domain-scene-mode', 'scene-mode', (_, values) => ({mode: values.mode}));
  domainForm('domain-scene-close', 'scene-close', () => ({}));
  domainForm('domain-space-time', 'space-time', (_, values) => values);
  domainForm('domain-space-unplace', 'space-unplace', (_, values) => ({...values, version: String(placeFor(values.characterId).version)}));
  domainForm('domain-monster-create', 'monster-create', (_, values) => ({name: values.name, monster: typedRule(values.monster)}));
  domainForm('domain-space-move', 'space-move', (_, values) => {
    return {...values, path: readGridPath(values.path), version: String(placeFor(values.characterId).version)};
  });
  domainForm('domain-scene-place', 'scene-place', (_, {characterId, x, y}) =>
    ({characterId, ...scenePlacement(characterId, x, y)}));
  domainForm('domain-item', 'item', (_, values) => ({itemId: values.itemId || null, characterId: values.characterId, name: values.name, quantity: values.quantity}));
  const noteForm = byId('domain-note'), noteField = noteForm.elements.text;
  const noteStatus = byId('domain-note-feedback');
  function noteError(value) {
    const characters = [...value];
    const index = characters.findIndex(ch => /[\p{Cc}\p{Cs}]/u.test(ch));
    if (index >= 0) return `第 ${index + 1} 个字符${characters[index] === '\n' ? '是换行符，请改为空格' : '无法保存，请移除控制字符或无效字符'}。`;
    if (!value.trim()) return '请填写便笺内容。';
    return characters.length > 4096 ? '便笺最多 4096 个 Unicode 码点。' : '';
  }
  noteField.addEventListener('input', () => { noteStatus.textContent = noteField.value ? noteError(noteField.value) : ''; });
  noteForm.addEventListener('submit', async event => {
    event.preventDefault();
    if (busy) return;
    const value = noteField.value, scope = workspaceScope;
    const error = noteError(value);
    if (error) { noteStatus.textContent = error; noteField.focus(); return; }
    noteStatus.textContent = '正在记入战役历史…';
    const result = await domainCommand('note', {text: value});
    if (scope !== workspaceScope) return;
    const root = domain().roots.findLast(entry => entry.operationId === result?.receipt?.requestId);
    if (root?.kind !== 'note') {
      noteStatus.textContent = result?.feedback || '请先核对战役记录再提交。';
      return;
    }
    if (noteField.value === value) noteField.value = '';
    noteStatus.textContent = `便笺已记入第 ${root.sequence} 条战役记录。`;
    message(noteStatus.textContent);
  });
  domainForm('manual-create', 'manual-create', (_, values) => ({name: values.name, kind: values.kind, template: values.template}));
  byId('manual-card-load').addEventListener('submit', event => {
    event.preventDefault(); manualSelected = event.currentTarget.elements.characterId.value; renderManualEditor();
  });
  byId('manual-create').elements.kind.addEventListener('change', refreshManualTemplates);
  domainForm('manual-inventory', 'manual-item', (form, values) => manualPayload(manualCards().find(card => card.id === values.characterId), {
    itemId: values.itemId || null, sourceKey: form.elements.sourceKey.value || null, name: values.name, description: values.description || '', quantity: values.quantity, active: values.active === 'on'}));
  byId('manual-inventory').elements.characterId.addEventListener('change', () => {
    refreshManualInventory(); byId('manual-inventory-item').dispatchEvent(new Event('change'));
  });
  byId('manual-inventory-item').addEventListener('change', event => {
    const item = domain().items.find(item => item.id === event.currentTarget.value), form = event.currentTarget.form;
    if (item) { form.elements.name.value = item.name; form.elements.description.value = item.description || ''; form.elements.sourceKey.value = item.sourceKey || ''; form.elements.quantity.value = item.quantity; form.elements.active.checked = item.active !== false; }
    else { form.elements.name.value = ''; form.elements.description.value = ''; form.elements.quantity.value = '1'; form.elements.active.checked = true; form.elements.sourceKey.value = ''; }
    form.elements.name.readOnly = Boolean(item); form.elements.description.readOnly = Boolean(item); form.elements.sourceKey.disabled = Boolean(item);
  });
  byId('manual-item-source').addEventListener('change', event => {
    const item = manualCatalog()?.items.find(item => item.key === event.currentTarget.value), form = event.currentTarget.form;
    if (item) { form.elements.name.value = item.name; form.elements.description.value = item.description; }
    form.elements.name.readOnly = Boolean(item); form.elements.description.readOnly = Boolean(item);
  });
  manualCheckForm.elements.checkType.addEventListener('change', refreshManualCheck);
  for (const button of document.querySelectorAll('[data-add-manual-effect]')) button.addEventListener('click', () => addManualEffect(button.dataset.addManualEffect));
  domainForm('manual-check', 'manual-check', (_, values) => {
    const card = manualCards().find(card => card.id === values.characterId && eligibleForManualCheck(card));
    const versions = new Map();
    const success = readManualEffects('success', versions), failure = readManualEffects('failure', versions);
    const targets = [...versions.keys()].sort().map(characterId => ({characterId, version: versions.get(characterId)}));
    return {...manualPayload(card), checkKind: values.checkType, key: values.checkType === 'MANUAL' ? null : values.modifierSource,
      manualName: values.checkType === 'MANUAL' ? values.manualName : null, manualModifier: values.checkType === 'MANUAL' ? values.manualModifier : null,
      rollMode: values.rollMode, dc: values.difficultyClass, targets, success, failure};
  });
  function openCombatPanel() {
    document.querySelector('[data-pane="combat"]').click();
  }
  function showCombatOpening() {
    openCombatPanel();
    byId('domain-combat').elements.kind.value = 'REENTER_COMBAT';
    refreshCombatForm();
    openingDialog.showModal();
  }
  function showPendingCombat() {
    openCombatPanel();
    byId('domain-pending-section').focus();
  }
  function submitCombatOpening(battle, command) {
    try { readOpening(command); }
    catch (failure) {
      showCombatOpening();
      byId('opening-error').textContent = failure.message;
      openingDialog.querySelector('.opening-body').scrollTop = 0;
      message(failure.message);
      return;
    }
    return sendCombat(battle, command);
  }
  byId('domain-combat-prepare').addEventListener('click', showCombatPreparation);
  byId('domain-combat-opening-settings').addEventListener('click', showCombatOpening);
  byId('domain-opening-edit').addEventListener('click', showCombatOpening);
  byId('domain-opening-done').addEventListener('click', () => openingDialog.close());
  byId('domain-combat-show-pending').addEventListener('click', showPendingCombat);
  document.addEventListener('dnd:combat-map-cell', event => fillMapMovement(event.detail));
  byId('domain-combat-start').addEventListener('click', async () => {
    const battle = focusedBattle();
    const result = await submitCombatOpening(battle, baseCombat('REENTER_COMBAT', openingActor(battle)));
    if (!result?.receipt) return;
    if (pendingIn(battle.combatId)) showPendingCombat();
    else {
      openCombatPanel();
      byId('domain-combat-map').scrollIntoView({block: 'nearest'});
      byId('domain-combat-next').focus({preventScroll: true});
    }
  });
  byId('domain-combat-next').addEventListener('click', async () => {
    const battle = focusedBattle();
    const result = await sendCombat(battle, baseCombat('END_TURN', currentTurnActor(battle)));
    if (result?.receipt && pendingIn(battle.combatId)) showPendingCombat();
    else byId('domain-combat-next').focus({preventScroll: true});
  });
  byId('domain-combat').elements.targetId.addEventListener('invalid', event => {
    if (event.target.form.elements.kind.value !== 'ATTACK') return;
    event.preventDefault();
    attackFailure(event.target.options.length > 1 ? '请选择攻击目标。' : '当前没有可选的敌对目标，请核对行动者和场景。');
  });
  byId('domain-combat').addEventListener('submit', event => {
    event.preventDefault(); const values = Object.fromEntries(new FormData(event.currentTarget)), battle = battleFor(values.combatId);
    if (!battle) { message('请先开始战斗。'); return; }
    if (values.kind === 'ATTACK' && battle.monsters.some(monster => monster.monsterId === values.actorId)) {
      const form = byId('domain-monster'), fields = form.elements;
      fields.combatId.value = battle.combatId;
      fields.actorId.value = values.actorId;
      form.dataset.preferredKind = 'MONSTER_ATTACK';
      refreshMonsterForm(form);
      (fields.attackAction.disabled ? form.querySelector('h3') : fields.attackAction).focus();
      return;
    }
    const drag = values.kind === 'DRAG_GRAPPLE';
    const value = baseCombat(drag ? 'MOVE' : values.kind, values.actorId || null);
    if (values.kind === 'PRESERVE_LIFE') {
      const allocations = healingAllocations(battleHistory(values.combatId)?.preserveLifeLimit);
      if (!allocations) { message('请重新核对目标及治疗点数。'); return; }
      value.healingAllocations = allocations;
    }
    if (values.kind === 'ATTACK') {
      if (!values.targetId || !values.itemId) { attackFailure('请选择攻击目标和持用的武器。'); return; }
      value.targetId = values.targetId;
      value.itemId = values.itemId;
    }
    if (replacementKinds.includes(values.kind)) {
      const actor = battle.combatants.find(actor => actor.characterId === values.actorId);
      const target = battle.combatants.find(actor => actor.characterId === values.targetId);
      if (actor && (!actor.sequence || actor.sequence.closed)) {
        sendCombat(battle, baseCombat('BEGIN_ATTACK', actor.characterId));
        return;
      }
      if (!actor || !target || actor === target) {
        message('请选择当前攻击序列中的其他目标。'); return;
      }
      value.targetId = target.characterId;
      value.meleeInput = meleeInput({sequenceKey: actor.sequence.sequenceKey, attackOrdinal: String(actor.sequence.performed),
        hand: values.kind === 'GRAPPLE' ? values.hand : null, destination: values.kind === 'SHOVE_PUSH' ? shoveDestination(actor, target) : null});
    }
    if (values.kind === 'ESCAPE_GRAPPLE') value.meleeInput = meleeInput({grappleKey: values.grappleKey, skill: values.escapeSkill});
    if (values.kind === 'SET_SCENE_EXIT') value.path = [{type: 'scene.Position', x: values.x, y: values.y}];
    if (['MOVE', 'EXPLORATION_MOVE'].includes(value.kind)) {
      try {
        const cells = values.path.trim() ? readGridPath(values.path) : [{x: values.x, y: values.y}];
        value.path = cells.map(cell => ({type: 'scene.Position', ...cell}));
        if (drag) {
          const origin = battle.combatants.find(actor => actor.characterId === values.actorId).position;
          const paired = values.dragPath.trim() ? readGridPath(values.dragPath)
            : [{x: String(origin.x), y: String(origin.y)}, ...cells.slice(0, -1)];
          value.dragInput = {type: 'scene.DragInput', grappleKey: values.grappleKey, path: paired.map(cell => ({type: 'scene.Position', ...cell}))};
        }
      } catch (failure) { message(failure.message); return; }
    }
    if (values.kind === 'EXPLORATION_ADVANCE_TIME') value.seconds = values.seconds;
    if (values.kind === 'REENTER_COMBAT') submitCombatOpening(battle, value);
    else sendCombat(battle, value);
  });
  byId('domain-cantrip').elements.spell.addEventListener('change', refreshCantripCast);
  byId('domain-cantrip').addEventListener('submit', event => {
    event.preventDefault();
    const form = event.currentTarget, battle = focusedBattle();
    const choice = battleHistory(battle?.combatId)?.cantripChoices?.find(option =>
      ruleValue(option.spell) === form.elements.spell.value && option.target === form.elements.targetId.value);
    if (!choice) { message('请重新选择当前可用的戏法和目标。'); return; }
    const castInput = {type: 'scene.CastInput', castingRule: typedRule(choice.castingRule), spell: typedRule(choice.spell),
      targets: [choice.target], materialItemId: null, slotLevel: '0', targetCastFrameKey: null, coneDirection: null, sculptedTargets: []};
    sendCombat(battle, {...baseCombat('CAST', battle.initiative[battle.activeOrdinal].characterId), castInput});
  });
  byId('domain-cast').addEventListener('change', refreshCastChoices);
  byId('domain-ready').addEventListener('change', refreshReadySpell);
  byId('domain-cast').addEventListener('submit', event => {
    event.preventDefault();
    const form = event.currentTarget, data = new FormData(form), values = Object.fromEntries(data), battle = battleFor(values.combatId);
    if (!battle) { message('请先开始战斗。'); return; }
    const castInput = {type: 'scene.CastInput', castingRule: typedRule(values.castingRule), spell: typedRule(values.spell),
      targets: !values.coneDirection ? Array.from(form.elements.targets.selectedOptions, option => option.value) : [],
      materialItemId: values.materialItemId || null, slotLevel: values.slotLevel, targetCastFrameKey: null, coneDirection: values.coneDirection || null,
      sculptedTargets: data.getAll('sculptedTargets')};
    sendCombat(battle, {...baseCombat('CAST', values.actorId), castInput});
  });
  byId('domain-monster').addEventListener('submit', event => {
    event.preventDefault();
    const form = event.currentTarget;
    const {battle, attackChoice, breathUse, rest, blocked} = refreshMonsterForm(form);
    if (blocked) { message(blocked); return; }
    const values = Object.fromEntries(new FormData(form));
    const value = baseCombat(values.kind, values.actorId);
    if (values.kind === 'MONSTER_ATTACK') {
      if (!values.targetId) { message('请选择怪物攻击目标。'); return; }
      value.targetId = values.targetId;
      value.monsterAttackInput = monsterAttackInput(attackChoice.action);
    } else if (values.kind === 'MONSTER_BREATH') {
      value.breathInput = {type: 'scene.BreathInput', direction: values.direction, action: typedEntry(breathUse.action)};
    } else {
      value.monsterRestInput = {type: 'scene.MonsterRestInput', restKey: rest?.restKey || null, kind: rest?.kind || values.restKind};
    }
    sendCombat(battle, value);
  });
  const captiveForm = byId('domain-captive');
  captiveForm.elements.kind.addEventListener('change', refreshCaptiveForm);
  captiveForm.addEventListener('submit', event => {
    event.preventDefault();
    const {kind, actorId} = captiveForm.elements;
    const battle = focusedBattle();
    if (battle && actorId.value) sendCombat(battle, baseCombat(kind.value, actorId.value));
  });
  const observationForm = byId('domain-observation-cell');
  function readObservationCell() {
    const fields = observationForm.elements, battle = battleFor(fields.combatId.value);
    const cell = battle?.observation.cells.find(cell => cell.position.x === fields.x.valueAsNumber && cell.position.y === fields.y.valueAsNumber);
    fields.hideAllowed.checked = Boolean(cell?.hideAllowed);
    fields.blocksSight.checked = Boolean(cell?.blocksSight);
    fields.cover.value = cell?.cover || 'NONE';
  }
  for (const field of ['x', 'y']) observationForm.elements[field].addEventListener('input', readObservationCell);
  observationForm.elements.combatId.addEventListener('change', readObservationCell);
  observationForm.addEventListener('submit', event => {
    event.preventDefault();
    const fields = observationForm.elements, battle = battleFor(fields.combatId.value);
    if (!battle) return;
    const command = baseCombat('SET_OBSERVATION_CELL');
    command.observationCell = {type: 'scene.ObservationCellInput',
      position: {type: 'scene.Position', x: fields.x.value, y: fields.y.value},
      hideAllowed: fields.hideAllowed.checked, blocksSight: fields.blocksSight.checked, cover: fields.cover.value};
    sendCombat(battle, command);
  });
  byId('domain-environment').addEventListener('submit', event => {
    event.preventDefault(); const values = Object.fromEntries(new FormData(event.currentTarget)), battle = battleFor(values.combatId);
    if (!battle) { message('请先开始场景。'); return; }
    const value = baseCombat(values.kind, values.actorId);
    if (values.kind === 'CREATE_ENVIRONMENT_ZONE') value.zoneInput = {type: 'scene.ZoneInput', rule: typedRule(values.rule), center: {type: 'scene.Position', x: values.x, y: values.y}};
    if (values.kind === 'END_ENVIRONMENT_ZONE') value.zoneKey = values.zoneKey || null;
    if (values.kind === 'EXPLORATION_HEALTH') { value.targetId = values.targetId; value.healthInput = {type: 'character.HealthInput', rule: typedRule(values.healthRule),
      effect: typedRule(values.effect), temporaryChoice: values.temporaryChoice || null, adjudication: values.adjudication}; }
    sendCombat(battle, value);
  });
  byId('domain-ready').addEventListener('submit', event => {
    event.preventDefault(); const values = Object.fromEntries(new FormData(event.currentTarget)), battle = battleFor(values.combatId);
    if (!battle) { message('请先开始战斗。'); return; }
    const position = {type: 'scene.Position', x: values.x, y: values.y};
    const readyInput = {type: 'scene.ReadyInput', responseKind: values.responseKind,
      trigger: {type: 'scene.ReadyTrigger', kind: values.triggerKind, subjectId: values.subjectId, position: values.triggerKind === 'CREATURE_ENTER_CELL_AFTER' ? position : null},
      targetId: values.responseKind === 'ATTACK' ? values.targetId || null : null,
      itemId: values.responseKind === 'ATTACK' ? values.itemId || null : null, path: values.responseKind === 'MOVE' ? [position] : [],
      spell: values.responseKind === 'SPELL' ? {type: 'scene.CastInput', castingRule: typedRule(values.castingRule), spell: typedRule(values.spell), targets: [values.targetId],
        materialItemId: values.itemId || null, slotLevel: values.slotLevel, targetCastFrameKey: null, coneDirection: null, sculptedTargets: []} : null};
    sendCombat(battle, {...baseCombat('READY_' + values.responseKind, values.actorId), readyInput});
  });
  byId('character-browser-previous').addEventListener('click', () => browseCharacter(-1));
  byId('character-browser-next').addEventListener('click', () => browseCharacter(1));
  byId('campaign-log-toggle').addEventListener('click', () => {
    if (byId('campaign-log-overlay').hidden) openCampaignLog();
    else closeCampaignLog();
  });
  byId('campaign-log-older').addEventListener('click', () => loadHistory([...logCursors, logOlder]));
  byId('campaign-log-newer').addEventListener('click', () => loadHistory(logCursors.slice(0, -1)));
  byId('campaign-notes-toggle').addEventListener('click', () => showCampaignNotes(byId('storage-notes').hidden));
  byId('campaign-log-close').addEventListener('click', () => closeCampaignLog());
  document.addEventListener('keydown', event => {
    if (event.key === 'Escape' && !byId('campaign-log-overlay').hidden) {
      event.preventDefault(); closeCampaignLog();
    }
  });
  window.addEventListener('pagehide', () => {
    saveManualCheckDraft();
    closeCampaignLog(false);
    closeCommandOutput();
  });
  for (const button of document.querySelectorAll('[data-pane]')) button.addEventListener('click', () => {
    closeCampaignLog(false);
    closeCommandOutput();
    if (button.getAttribute('aria-pressed') !== 'true') byId('workspace-center-scroll').scrollTop = 0;
    for (const panel of document.querySelectorAll('[data-panel]')) panel.hidden = panel.dataset.panel !== button.dataset.pane;
    for (const tab of document.querySelectorAll('[data-pane]')) tab.setAttribute('aria-pressed', String(tab === button));
  });
  const combatActor = byId('domain-combat').elements.actorId;
  byId('check-submit').before(text(byId('domain-check'), 'small', '以上选择用于下一次检定。', 'next-action'));
  for (const select of document.querySelectorAll('.domain-character,.combat-actor-choice,.monster-choice'))
    select.addEventListener('change', select === combatActor ? refreshCombatForm : refreshCharacterChoices);
  byId('check-with-effects').addEventListener('change', refreshCheckBranches);
  byId('domain-check').elements.resolution.addEventListener('change', refreshCheckAvailability);
  byId('domain-rest').elements.kind.addEventListener('change', refreshArcaneRecovery);
  for (const id of ['domain-check', 'domain-group-check']) {
    const form = byId(id);
    for (const name of ['kind', 'proficiency', 'rule'])
      form.elements[name].addEventListener('change', () => refreshCheckAbility(form));
  }
  const contestCheckForm = byId('domain-contest-check');
  contestCheckForm.elements.rule.addEventListener('change', refreshContestCheckAbilities);
  for (const side of contestCheckForm.querySelectorAll('[data-contest-side]')) {
    side.elements.characterId.addEventListener('change', updateContestCheckAvailability);
    for (const name of ['kind', 'proficiency'])
      side.elements[name].addEventListener('change', () => refreshCheckAbility(contestCheckForm, side.elements));
  }
  byId('domain-check').elements.ability.addEventListener('change', refreshCheckSubject);
  for (const select of document.querySelectorAll('.check-branch-character')) select.addEventListener('change', refreshCheckBranches);
  for (const select of document.querySelectorAll('.world-item-choice')) select.addEventListener('change', event => {
    const item = domain().items.find(item => item.id === event.currentTarget.value), form = event.currentTarget.form;
    if (item) { form.elements.name.value = item.name; form.elements.quantity.value = item.quantity; }
  });
  for (const select of document.querySelectorAll('.combat-choice')) select.addEventListener('change', refreshCombatActors);
  byId('domain-space-move').elements.characterId.addEventListener('change', refreshLocalMoveOwner);
  byId('domain-combat').elements.kind.addEventListener('change', () => {
    cancelMapSelection();
    refreshCombatForm();
  });
  byId('domain-combat').addEventListener('input', event => {
    const fields = event.currentTarget.elements;
    if (!['MOVE', 'EXPLORATION_MOVE', 'DRAG_GRAPPLE'].includes(fields.kind.value)
        || !['x', 'y', 'path'].includes(event.target.name)) return;
    combatMapDraft = null;
    byId('cancel-map-move').hidden = true;
    byId('domain-combat-map-move-status').textContent = mapMoveHint;
    if (event.target === fields.path) fields.x.value = fields.y.value = '';
    else fields.path.value = fields.dragPath.value = '';
    fields.x.required = fields.y.required = !fields.path.value.trim();
  });
  byId('domain-healing-targets').addEventListener('input', refreshCombatForm);
  const monsterForm = byId('domain-monster');
  monsterForm.elements.kind.addEventListener('change', event => {
    monsterForm.dataset.preferredKind = event.currentTarget.value;
    refreshMonsterForm(monsterForm);
  });
  for (const field of ['attackAction', 'targetId', 'breathAction'])
    monsterForm.elements[field].addEventListener('change', () => refreshMonsterForm(monsterForm));
  byId('domain-combat').elements.targetId.addEventListener('change', refreshCombatForm);
  byId('storage-create-rules').addEventListener('change', refreshCreateButton);
  byId('storage-create').elements.name.addEventListener('input', refreshCreateButton);
  byId('storage-create').addEventListener('submit', event => {
    event.preventDefault();
    if (libraryBusy) return;
    const fields = {name: [event.currentTarget.elements.name.value]};
    if (createsWithCustomRules()) {
      if (!currentSelectionPreviewed()) { message('请先核验并预览当前有序组合。'); return; }
      fields.members = selectedMemberTuples();
    }
    command('create', fields);
  });
  form('storage-recover', 'recover');
  byId('rule-library').addEventListener('toggle', event => {
    if (event.currentTarget.open) libraryTask(refreshRuleLibrary);
  });
  byId('rule-members-load').addEventListener('click', () => {
    const details = byId('rule-library');
    if (details.open) libraryTask(refreshRuleLibrary);
    else details.open = true;
    const summary = details.querySelector('summary');
    summary.focus({preventScroll: true});
    summary.scrollIntoView({block: 'nearest'});
  });
  byId('rule-library-refresh').addEventListener('click', () => libraryTask(async () => {
    await refreshRuleLibrary(); ruleMessage('已刷新规则库。');
  }));
  byId('rule-library-import').addEventListener('submit', event => {
    event.preventDefault();
    libraryTask(async () => {
      const file = selectedRuleZip();
      await startRuleMutation('rule-import', {fileSha256: [await fileSha256(file)]}, file);
    });
  });
  byId('rule-accept').addEventListener('click', () => libraryTask(() => startRuleMutation('rule-accept', {
    member: [memberTuple(reviewedRule.imported.member)], reviewProtocol: [reviewedRule.reviewProtocol]
  })));
  byId('rule-operation-inspect').addEventListener('click', () => libraryTask(() => checkRuleOperation(false)));
  byId('rule-operation-recover').addEventListener('click', () => libraryTask(() => checkRuleOperation(true)));
  byId('rule-operation-retry').addEventListener('click', () => libraryTask(retryRuleOperation));
  byId('rule-member-add').addEventListener('click', () => {
    const tuple = byId('rule-member-choice').value;
    const entry = library?.inventory.find(candidate => candidate.acceptance && memberTuple(candidate.imported.member) === tuple);
    if (!entry) return;
    selectedRules.push(entry.imported.member);
    changedRuleSelection();
  });
  byId('rule-preview').addEventListener('click', () => libraryTask(async () => {
    await previewRuleSelection(); message('已核验本机接受和有序组合。');
  }, message));
  byId('storage-save').addEventListener('click', () => command('save', {}));
  byId('storage-end').addEventListener('click', () => command('end', {}));
  byId('storage-discard').addEventListener('click', () => {
    const selected = byId('storage-residuals').selectedOptions[0];
    if (selected && window.confirm(`永久放弃所选运行 ${selected.value} 的未保存进度？已存战役文件会保留。`)) command('discard', {runId: [selected.value]});
  });
  byId('storage-import').addEventListener('submit', async event => {
    event.preventDefault(); const file = event.currentTarget.elements.file.files[0];
    if (busy || !view) return;
    if (!file || file.size === 0 || file.size > 16 * 1024 * 1024) { message('请选择不超过 16 MiB 的完整战役 JSON 文件。'); return; }
    setBusy(true, '正在读取并核验导入文件…');
    try {
      const bytes = await file.arrayBuffer();
      const hash = await crypto.subtle.digest('SHA-256', bytes);
      const fileSha256 = Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, '0')).join('');
      setBusy(false);
      await command('import', {fileSha256: [fileSha256]}, bytes);
    } catch (_) { setBusy(false); message('无法读取所选文件，请重新选择完整战役 JSON 文件。'); }
  });
  const {closeOutput: closeCommandOutput, appendOutput: appendCommandOutput} =
    window.attachDmCommandLine(byId('dm-command-line'), runDmCommand, () => closeCampaignLog(false));
  window.attachHostCampaignPack(byId('campaign-package-controls'), command);
  setBusy(true, '正在读取战役…');
  document.addEventListener('dnd:storage-refresh', async () => {
    if (busy || commandBlock) return;
    setBusy(true);
    try { await load(); }
    catch (failure) { loadFailure(failure); }
    finally { setBusy(false); }
  });
  load().then(() => message(view.campaign ? '战役已就绪。' : '创建、打开或恢复一个战役。'))
    .catch(loadFailure).finally(() => setBusy(false));
})();
