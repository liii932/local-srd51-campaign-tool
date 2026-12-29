(() => {
  "use strict";

  const MAX_BYTES = 64 * 1024;
  const MAX_OCCUPANTS = 64;
  const MAX_DIMENSION = 201;
  const MAX_NAME_CODE_POINTS = 80;
  const MAX_OBSERVATION_CELLS_PER_SCENE = 32;
  const MAX_OBSERVATION_CELLS_PER_PACK = 128;
  const MAX_ROWS = Object.freeze({ nodes: 16, links: 32, scenes: 16, characters: 16, monsters: 16 });
  const covers = Object.freeze(["NONE", "HALF", "THREE_QUARTERS", "TOTAL"]);

  // CampaignRuleContext creation choices and the standard BundledCampaignRules projection.
  const classes = Object.freeze({ rogue: "游荡者", cleric: "牧师", wizard: "法师", fighter: "战士" });
  const backgrounds = Object.freeze({ acolyte: "侍僧", custom_artisan: "自定义背景（工匠训练）" });
  const races = Object.freeze({ human: "人类", dwarf: "矮人" });
  const subraces = Object.freeze({ dwarf: Object.freeze({ hill_dwarf: "丘陵矮人" }) });
  const monsters = Object.freeze({
    "monster.commoner": "平民",
    "monster.goblin": "地精",
    "monster.hell_hound": "地狱犬",
    "monster.mummy": "木乃伊",
    "monster.skeleton": "骷髅",
    "monster.wolf": "狼",
  });
  const encoder = new TextEncoder();
  const invalidSurrogate = /[\uD800-\uDFFF]/u;
  const control = /[\u0000-\u001F\u007F-\u009F]/u;
  // Character.isWhitespace spaces left after excluding the prohibited controls.
  const blankName = /^[ \u1680\u2000-\u2006\u2008-\u200A\u2028\u2029\u205F\u3000]*$/u;
  const packKey = /^[a-z][a-z0-9-]{0,39}$/u;
  const ruleKey = /^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)?$/u;

  function bytes(text) {
    return encoder.encode(text).length;
  }

  function parseDocument(input, maxBytes, protocol) {
    let source;
    if (typeof input === "string") {
      if (input.length > maxBytes || bytes(input) > maxBytes) throw new Error("JSON 超出文件大小上限。");
      if (invalidSurrogate.test(input)) throw new Error("输入包含未配对的 Unicode 代理字符。");
      source = input;
    } else if (input instanceof Uint8Array) {
      if (input.byteLength > maxBytes) throw new Error("JSON 超出文件大小上限。");
      try {
        source = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(input);
      } catch {
        throw new Error("文件包含无效的 UTF-8。");
      }
    } else {
      throw new Error("需要 UTF-8 字节或 JSON 文本。");
    }
    if (source.startsWith("\uFEFF")) throw new Error("UTF-8 JSON 文件不可带 BOM。");

    const space = /[ \r\n\t]*/y;
    const quoted = /"(?:[^"\\\u0000-\u001F]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*"/y;
    const number = /-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?/y;
    let offset = 0;
    let nodes = 0;

    function fail(message) {
      const lines = source.slice(0, offset).split(/\r\n|\r|\n/);
      throw new Error(`JSON 第 ${lines.length} 行第 ${lines.at(-1).length + 1} 列：${message}`);
    }

    function skipSpace() {
      space.lastIndex = offset;
      space.exec(source);
      offset = space.lastIndex;
    }

    function consume(token) {
      if (!source.startsWith(token, offset)) return false;
      offset += token.length;
      return true;
    }

    function readString() {
      quoted.lastIndex = offset;
      const match = quoted.exec(source);
      if (!match) fail("无效的字符串或转义。");
      const value = JSON.parse(match[0]);
      if (invalidSurrogate.test(value)) fail("字符串包含未配对的 Unicode 代理字符。");
      if (protocol && control.test(value)) fail("字符串不可包含 C0 或 C1 控制字符。");
      offset = quoted.lastIndex;
      return value;
    }

    function readObject(depth) {
      const result = {};
      skipSpace();
      if (consume("}")) return result;
      do {
        skipSpace();
        const key = readString();
        if (Object.hasOwn(result, key)) fail("对象中有重复字段。");
        skipSpace();
        if (!consume(":")) fail("字段后需要冒号。");
        const value = readValue(depth + 1);
        // Treat __proto__ as an own data field, as JSON.parse does.
        Object.defineProperty(result, key, { value, enumerable: true, writable: true, configurable: true });
        skipSpace();
        if (consume("}")) return result;
      } while (consume(","));
      fail("对象中需要逗号或右花括号。");
    }

    function readArray(depth) {
      const result = [];
      skipSpace();
      if (consume("]")) return result;
      do {
        result.push(readValue(depth + 1));
        skipSpace();
        if (consume("]")) return result;
      } while (consume(","));
      fail("数组中需要逗号或右方括号。");
    }

    function readValue(depth) {
      if (depth > 32 || ++nodes > 1_000_000) fail("超出 JSON 嵌套深度或元素数量上限。");
      skipSpace();
      if (consume("{")) return readObject(depth);
      if (consume("[")) return readArray(depth);
      if (source[offset] === '"') return readString();
      if (consume("true")) return true;
      if (consume("false")) return false;
      if (consume("null")) return null;
      number.lastIndex = offset;
      const match = number.exec(source);
      if (!match) fail("需要一个 JSON 值。");
      const token = match[0];
      const value = Number(token);
      if (protocol && (!/^(?:0|[1-9][0-9]*)$/u.test(token) || value > 2147483647)) {
        fail("战役包数值必须是 0 至 2147483647 的十进制整数，不可用负号、小数或指数。");
      }
      if (!Number.isFinite(value)) fail("数值超出可表示的范围。");
      offset = number.lastIndex;
      return value;
    }

    const value = readValue(0);
    skipSpace();
    if (offset !== source.length) fail("JSON 值之后有多余内容。");
    return value;
  }

  function parseJSON(input, maxBytes = MAX_BYTES) {
    return parseDocument(input, maxBytes, false);
  }

  const cellFields = { x: "integer", y: "integer" };
  const packFields = {
    format: "integer",
    name: "string",
    nodes: [{ key: "string", name: "string" }],
    links: [{ from: "string", to: "string" }],
    scenes: [{
      key: "string",
      node: "string",
      name: "string",
      width: "integer",
      height: "integer",
      "observationCells?": [{ ...cellFields, hideAllowed: "boolean", blocksSight: "boolean", cover: "string" }],
      "withdrawalCell?": cellFields,
    }],
    openingScene: "string",
    characters: [{
      name: "string", classKey: "string", backgroundKey: "string", "raceKey?": "string", "subraceKey?": "string",
      scene: "string", ...cellFields,
    }],
    monsters: [{ name: "string", ruleKey: "string", scene: "string", ...cellFields }],
  };

  function shapeIssues(pack) {
    const issues = [];
    function check(value, type, path) {
      if (typeof type === "string") {
        if (type === "integer") {
          if (value !== null && !Number.isSafeInteger(value)) issues.push({ path, message: "这里需要整数，可暂时留空。" });
        } else if (typeof value !== type) {
          issues.push({ path, message: type === "boolean" ? "这里需要布尔值。" : "这里需要文本。" });
        }
        return;
      }
      if (Array.isArray(type)) {
        if (Array.isArray(value)) {
          for (const [index, item] of value.entries()) check(item, type[0], `${path}[${index}]`);
        } else {
          issues.push({ path, message: "这里需要数组。" });
        }
        return;
      }
      if (!value || typeof value !== "object" || Array.isArray(value)) {
        issues.push({ path: path || "$", message: "这里需要对象。" });
        return;
      }
      const fieldPath = (key) => path ? `${path}.${key}` : key;
      for (const key of Object.keys(value)) {
        if (key.endsWith("?") || (!Object.hasOwn(type, key) && !Object.hasOwn(type, `${key}?`))) {
          issues.push({ path: fieldPath(key), message: "此字段不属于格式 2 战役包。" });
        }
      }
      for (const [field, fieldType] of Object.entries(type)) {
        const optional = field.endsWith("?");
        const key = optional ? field.slice(0, -1) : field;
        if (Object.hasOwn(value, key)) {
          check(value[key], fieldType, fieldPath(key));
        } else if (!optional) {
          issues.push({ path: fieldPath(key), message: "缺少必填字段。" });
        }
      }
    }
    check(pack, packFields, "");
    return issues;
  }

  function requireValid(issues) {
    if (issues.length) throw new Error(`${issues[0].path}：${issues[0].message}`);
  }

  function assertShape(pack) {
    requireValid(shapeIssues(pack));
  }

  function preview(pack) {
    return JSON.stringify(pack);
  }

  const inRange = (value, min, max) => Number.isInteger(value) && value >= min && value <= max;

  function validate(pack) {
    const issues = shapeIssues(pack);
    if (issues.length) return issues;
    const add = (path, message) => issues.push({ path, message });

    function checkName(name, path) {
      if (invalidSurrogate.test(name) || control.test(name)) {
        add(path, "名称不可包含控制字符或未配对的 Unicode 代理字符。");
      } else if (blankName.test(name) || Array.from(name).length > MAX_NAME_CODE_POINTS || name.normalize("NFC") !== name) {
        add(path, `名称必须为 NFC，含 1 至 ${MAX_NAME_CODE_POINTS} 个 Unicode 码点，且不能全是空白。`);
      }
    }

    function checkKey(key, path) {
      if (packKey.test(key)) return true;
      add(path, "键须以小写英文字母开头，只能含小写字母、数字和连字符，最多 40 个字符。");
      return false;
    }

    function reference(key, path, table, type) {
      if (!checkKey(key, path)) return false;
      if (table.has(key)) return true;
      add(path, `未找到引用的${type}。`);
      return false;
    }

    function dimension(value, path) {
      if (!inRange(value, 1, MAX_DIMENSION)) add(path, `地图尺寸必须为 1 至 ${MAX_DIMENSION} 格。`);
    }

    function cell(position, path, scene = {}) {
      const right = inRange(scene.width, 1, MAX_DIMENSION) ? scene.width - 1 : MAX_DIMENSION - 1;
      const bottom = inRange(scene.height, 1, MAX_DIMENSION) ? scene.height - 1 : MAX_DIMENSION - 1;
      const validX = inRange(position.x, 0, right);
      const validY = inRange(position.y, 0, bottom);
      if (!validX) add(`${path}.x`, `横坐标必须是 0 至 ${right} 之间的整数。`);
      if (!validY) add(`${path}.y`, `纵坐标必须是 0 至 ${bottom} 之间的整数。`);
      return validX && validY ? `${position.x},${position.y}` : null;
    }

    function choice(key, path, dictionary, prefix, type) {
      const short = prefix && key.startsWith(prefix) ? key.slice(prefix.length) : key;
      if (key.length <= 80 && ruleKey.test(key) && Object.hasOwn(dictionary, short)) return short;
      add(path, `标准战役包不支持此${type}规则键。`);
      return null;
    }

    if (pack.format !== 2) add("format", "目前仅支持数值格式 2。");
    checkName(pack.name, "name");
    for (const [key, max] of Object.entries(MAX_ROWS)) {
      const min = key === "links" || key === "monsters" ? 0 : 1;
      if (!inRange(pack[key].length, min, max)) add(key, `这里可包含 ${min} 至 ${max} 项。`);
    }

    const nodeKeys = new Set();
    for (const [index, node] of pack.nodes.entries()) {
      const path = `nodes[${index}]`;
      checkName(node.name, `${path}.name`);
      if (!checkKey(node.key, `${path}.key`)) continue;
      if (nodeKeys.has(node.key)) add(`${path}.key`, "节点键重复。");
      nodeKeys.add(node.key);
    }

    const links = new Set();
    for (const [index, link] of pack.links.entries()) {
      const path = `links[${index}]`;
      const from = reference(link.from, `${path}.from`, nodeKeys, "节点");
      const to = reference(link.to, `${path}.to`, nodeKeys, "节点");
      if (!from || !to) continue;
      if (link.from === link.to) {
        add(`${path}.to`, "路线两端必须是不同节点。");
        continue;
      }
      const pair = [link.from, link.to].sort().join("/");
      if (links.has(pair)) add(path, "这两个节点之间已有一条双向路线。");
      links.add(pair);
    }

    const scenes = new Map();
    let observationTotal = 0;
    for (const [index, scene] of pack.scenes.entries()) {
      const path = `scenes[${index}]`;
      checkName(scene.name, `${path}.name`);
      if (checkKey(scene.key, `${path}.key`)) {
        if (scenes.has(scene.key)) add(`${path}.key`, "场景键重复。");
        else scenes.set(scene.key, scene);
      }
      reference(scene.node, `${path}.node`, nodeKeys, "节点");
      dimension(scene.width, `${path}.width`);
      dimension(scene.height, `${path}.height`);

      const markers = scene.observationCells ?? [];
      const markerPath = `${path}.observationCells`;
      observationTotal += markers.length;
      if (markers.length > MAX_OBSERVATION_CELLS_PER_SCENE) {
        add(markerPath, `每场至多可设置 ${MAX_OBSERVATION_CELLS_PER_SCENE} 个观察格。`);
      }
      const seen = new Set();
      for (const [i, marker] of markers.entries()) {
        const entryPath = `${markerPath}[${i}]`;
        const point = cell(marker, entryPath, scene);
        if (point !== null) {
          if (seen.has(point)) add(entryPath, "同一格不可重复设置观察标记。");
          seen.add(point);
        }
        if (!covers.includes(marker.cover)) add(`${entryPath}.cover`, "请选择有效的掩护等级。");
        if (!marker.hideAllowed && !marker.blocksSight && marker.cover === "NONE") {
          add(entryPath, "没有观察效果的格子应省略。");
        }
      }
      if (scene.withdrawalCell) cell(scene.withdrawalCell, `${path}.withdrawalCell`, scene);
    }
    if (observationTotal > MAX_OBSERVATION_CELLS_PER_PACK) {
      add("scenes", `全包至多可设置 ${MAX_OBSERVATION_CELLS_PER_PACK} 个观察格。`);
    }
    reference(pack.openingScene, "openingScene", scenes, "场景");

    const occupied = new Map();
    function checkPlacement(subject, path) {
      const scenePath = `${path}.scene`;
      const found = reference(subject.scene, scenePath, scenes, "场景");
      const point = cell(subject, path, scenes.get(subject.scene));
      if (!found || point === null) return;
      if (!occupied.has(subject.scene)) occupied.set(subject.scene, new Set());
      const positions = occupied.get(subject.scene);
      if (positions.has(point)) add(path, "此场景的这格已有单位占用。");
      else if (positions.size >= MAX_OCCUPANTS) add(scenePath, `每场至多容纳 ${MAX_OCCUPANTS} 个单位。`);
      positions.add(point);
    }

    for (const [index, character] of pack.characters.entries()) {
      const path = `characters[${index}]`;
      checkName(character.name, `${path}.name`);
      choice(character.classKey, `${path}.classKey`, classes, "class.", "职业");
      choice(character.backgroundKey, `${path}.backgroundKey`, backgrounds, "background.", "背景");
      const race = choice(character.raceKey ?? "human", `${path}.raceKey`, races, "race.", "种族");
      if (Object.hasOwn(character, "subraceKey") && race !== null) {
        choice(character.subraceKey, `${path}.subraceKey`, subraces[race] ?? {}, "subrace.", "种族的亚种");
      }
      checkPlacement(character, path);
    }
    for (const [index, monster] of pack.monsters.entries()) {
      const path = `monsters[${index}]`;
      checkName(monster.name, `${path}.name`);
      choice(monster.ruleKey, `${path}.ruleKey`, monsters, "", "怪物");
      checkPlacement(monster, path);
    }
    if (bytes(preview(pack)) > MAX_BYTES) add("$", "战役包 JSON 超出 64 KiB。");
    return issues;
  }

  function parse(input) {
    const value = parseDocument(input, MAX_BYTES, true);
    requireValid(validate(value));
    return value;
  }

  function stringify(pack) {
    requireValid(validate(pack));
    return preview(pack);
  }

  const contract = Object.freeze({
    MAX_BYTES, MAX_OCCUPANTS, MAX_DIMENSION, MAX_NAME_CODE_POINTS, MAX_ROWS,
    MAX_OBSERVATION_CELLS_PER_SCENE, MAX_OBSERVATION_CELLS_PER_PACK,
    classes, backgrounds, races, subraces, monsters, covers,
    bytes, parseJSON, assertShape, preview, validate, parse, stringify,
  });
  globalThis.PackContract = contract;
  if (typeof module === "object" && module.exports) module.exports = contract;
})();
