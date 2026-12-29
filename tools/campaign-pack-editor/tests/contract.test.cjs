"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { resolve } = require("node:path");
const contract = require("../js/contract.js");

const root = resolve(__dirname, "../../..");
const examples = [
  "src/main/resources/campaign-packs/phandelver-kennel.json",
  "docs/examples/ambush.json",
  "docs/examples/journey.json",
];

function minimal() {
  return {
    format: 2,
    name: "山间战役",
    nodes: [{ key: "ridge", name: "山脊" }],
    links: [],
    scenes: [{ key: "pass", node: "ridge", name: "山口", width: 201, height: 201 }],
    openingScene: "pass",
    characters: [{ name: "斥候", classKey: "rogue", backgroundKey: "acolyte", scene: "pass", x: 200, y: 200 }],
    monsters: [],
  };
}

function marker(x) {
  return { x, y: 0, hideAllowed: true, blocksSight: false, cover: "NONE" };
}

function rejectsAt(pack, path) {
  assert.ok(contract.validate(pack).some((issue) => issue.path === path), path);
  assert.throws(() => contract.stringify(pack));
  assert.throws(() => contract.parse(contract.preview(pack)));
}

test("the global and CommonJS API accept all three public packs and preserve their fields", () => {
  assert.equal(globalThis.PackContract, contract);
  for (const path of examples) {
    const raw = readFileSync(resolve(root, path));
    const pack = contract.parse(raw);
    assert.deepEqual(pack, JSON.parse(raw.toString("utf8")), path);
    assert.deepEqual(contract.validate(pack), [], path);
    assert.equal(contract.preview(pack), contract.stringify(pack), path);
    assert.deepEqual(contract.parse(contract.stringify(pack)), pack, path);
  }
});

test("standard choices preserve aliases and the absence of optional fields", () => {
  const pack = minimal();
  const base = pack.characters[0];
  pack.characters = Object.keys(contract.classes).map((key, x) => ({
    ...base, x, classKey: "class." + key, backgroundKey: "background.custom_artisan",
  }));
  Object.assign(pack.characters[1], { raceKey: "race.dwarf" });
  Object.assign(pack.characters[2], { raceKey: "dwarf", subraceKey: "subrace.hill_dwarf" });
  Object.assign(pack.characters[3], { raceKey: "race.dwarf", subraceKey: "hill_dwarf" });
  pack.monsters = Object.keys(contract.monsters).map((ruleKey, x) => ({
    name: "怪物", scene: "pass", ruleKey, x, y: 0,
  }));
  Object.assign(pack.scenes[0], {
    observationCells: [{ x: 0, y: 0, hideAllowed: true, blocksSight: true, cover: "THREE_QUARTERS" }],
    withdrawalCell: { x: 0, y: 0 },
  });
  assert.deepEqual(contract.parse(contract.stringify(pack)), pack);
  for (const [key, value] of Object.entries({
    classKey: "class.ranger", backgroundKey: "sage", raceKey: "race.elf", subraceKey: "subrace.hill_dwarf",
  })) {
    const invalid = structuredClone(pack);
    invalid.characters[0][key] = value;
    rejectsAt(invalid, "characters[0]." + key);
  }
  pack.monsters[0].ruleKey = "commoner";
  rejectsAt(pack, "monsters[0].ruleKey");
});

test("supports collection and observation budgets through their exact maxima", () => {
  const pack = minimal();
  pack.nodes = Array.from({ length: 16 }, (_, i) => ({ key: "node-" + i, name: "节点" }));
  pack.links = pack.nodes.slice(1).map(({ key }) => ({ from: "node-0", to: key }));
  pack.links.push(...pack.nodes.slice(2).map(({ key }) => ({ from: "node-1", to: key })));
  pack.links.push(...pack.nodes.slice(3, 6).map(({ key }) => ({ from: "node-2", to: key })));
  pack.scenes = Array.from({ length: 16 }, (_, i) => ({
    ...pack.scenes[0], key: "scene-" + i, node: "node-" + i,
    ...(i < 4 && { observationCells: Array.from({ length: 32 }, (_, x) => marker(x)) }),
  }));
  pack.openingScene = "scene-0";
  pack.characters = Array.from({ length: 16 }, (_, x) => ({ ...pack.characters[0], scene: "scene-0", x }));
  pack.monsters = Array.from({ length: 16 }, (_, x) => ({
    name: "狼", ruleKey: "monster.wolf", scene: "scene-0", x, y: 1,
  }));
  assert.deepEqual(contract.validate(pack), []);
  assert.deepEqual(contract.parse(contract.stringify(pack)), pack);
  for (const key of ["nodes", "links", "scenes", "characters", "monsters"]) {
    const invalid = structuredClone(pack);
    invalid[key].push(invalid[key][0]);
    rejectsAt(invalid, key);
  }
  for (const key of ["nodes", "scenes", "characters"]) {
    rejectsAt({ ...pack, [key]: [] }, key);
  }
  const overScene = structuredClone(pack);
  overScene.scenes[0].observationCells.push(marker(32));
  rejectsAt(overScene, "scenes[0].observationCells");
  const overPack = structuredClone(pack);
  overPack.scenes[4].observationCells = [marker(0)];
  rejectsAt(overPack, "scenes");
});

test("checks keys, references, undirected links and per-scene placement", () => {
  const cases = [
    ["nodes[0].key", (p) => { p.nodes[0].key = "Bad_Key"; }],
    ["nodes[0].key", (p) => { p.nodes[0].key = "b".repeat(41); }],
    ["nodes[1].key", (p) => { p.nodes.push({ ...p.nodes[0] }); }],
    ["links[0].from", (p) => { p.links.push({ from: "missing", to: "ridge" }); }],
    ["links[0].to", (p) => { p.links.push({ from: "ridge", to: "ridge" }); }],
    ["links[1]", (p) => {
      p.nodes.push({ key: "foot", name: "山脚" });
      p.links.push({ from: "ridge", to: "foot" }, { from: "foot", to: "ridge" });
    }],
    ["openingScene", (p) => { p.openingScene = "missing"; }],
    ["scenes[1].key", (p) => { p.scenes.push({ ...p.scenes[0] }); }],
    ["scenes[0].node", (p) => { p.scenes[0].node = "missing"; }],
    ["scenes[0].width", (p) => { p.scenes[0].width = 202; }],
    ["scenes[0].height", (p) => { p.scenes[0].height = 0; }],
    ["characters[0].scene", (p) => { p.characters[0].scene = "missing"; }],
    ["characters[0].y", (p) => { p.characters[0].y = 201; }],
    ["monsters[0]", (p) => {
      p.monsters.push({ name: "狼", ruleKey: "monster.wolf", scene: "pass", x: 200, y: 200 });
    }],
    ["scenes[0].observationCells[1]", (p) => { p.scenes[0].observationCells = [marker(0), marker(0)]; }],
    ["scenes[0].observationCells[0]", (p) => {
      p.scenes[0].observationCells = [{ ...marker(0), hideAllowed: false }];
    }],
    ["scenes[0].observationCells[0].x", (p) => { p.scenes[0].observationCells = [marker(201)]; }],
    ["scenes[0].observationCells[0].cover", (p) => {
      p.scenes[0].observationCells = [{ ...marker(0), cover: "LOW" }];
    }],
    ["scenes[0].withdrawalCell.y", (p) => { p.scenes[0].withdrawalCell = { x: 0, y: 201 }; }],
  ];
  for (const [path, update] of cases) {
    const pack = minimal();
    update(pack);
    rejectsAt(pack, path);
  }
  const pack = minimal();
  pack.nodes[0].key = "n" + "0".repeat(39);
  pack.scenes[0].node = pack.nodes[0].key;
  pack.scenes.push({ ...pack.scenes[0], key: "ledge" });
  pack.characters.push({ ...pack.characters[0], scene: "ledge" });
  assert.deepEqual(contract.validate(pack), []);
});

test("uses code points and NFC and rejects controls and unpaired surrogate values", () => {
  const pack = minimal();
  pack.name = "🗺".repeat(80);
  assert.deepEqual(contract.parse(contract.stringify(pack)), pack);
  for (const name of ["", "\u3000  ", "e\u0301", "🗺".repeat(81), "\t分隔", "\u0085", "\uD800"]) {
    pack.name = name;
    rejectsAt(pack, "name");
  }
  pack.name = "\u00A0";
  assert.deepEqual(contract.validate(pack), []);
});

test("raw UTF-8 byte budget and strict JSON lexical rules apply on import", () => {
  const json = contract.stringify(minimal());
  const raw = json + " ".repeat(65536 - contract.bytes(json));
  assert.equal(contract.bytes(raw), 65536);
  assert.deepEqual(contract.parse(raw), minimal());
  assert.deepEqual(contract.parse(Buffer.from(raw)), minimal());
  assert.throws(() => contract.parse(raw + " "), /大小/);
  assert.throws(() => contract.parse(Buffer.from(raw + " ")), /大小/);
  assert.throws(() => contract.parse(new Uint8Array([0xc0, 0xaf])), /UTF-8/);
  assert.throws(() => contract.parse(Buffer.from("\uFEFF" + json)), /BOM/);
  for (const field of ["2.0", "2e0", "-0", "02", "2147483648", "\"2\"", "null"]) {
    assert.throws(() => contract.parse(json.replace('"format":2', '"format":' + field)), field);
  }
  assert.throws(() => contract.parse(json.replace('"format":2', '"format":1')), /格式 2/);
  assert.throws(() => contract.parse('{"\\q":1}'), /转义/);
  assert.throws(() => contract.parse('{"format":2,"\\u0066ormat":2}'), /重复/);
  assert.throws(() => contract.parse(json.replace('"width":201', '"width":201,"\\u0077idth":201')), /重复/);
  assert.throws(() => contract.parse(json + " null"), /多余/);
});

test("draft parsing supports layout decimals and incomplete fields without relaxing the export", () => {
  const draft = { ...minimal(), name: "", openingScene: "", characters: [] };
  draft.scenes[0].width = null;
  draft.scenes[0].height = -1;
  assert.doesNotThrow(() => contract.assertShape(draft));
  const envelope = { pack: draft, layout: { ridge: { x: -12.5, y: 200 } } };
  assert.deepEqual(contract.parseJSON(JSON.stringify(envelope), 65536), envelope);
  assert.throws(() => contract.parseJSON('{"x":1,"\\u0078":2}', 65536), /重复/);
  assert.throws(() => contract.parseJSON("{\"x\":1e999}"), /范围/);
  assert.throws(() => contract.parseJSON("[1,]"));
  assert.throws(() => contract.parseJSON("[".repeat(33) + "0" + "]".repeat(33)), /嵌套/);
  assert.equal(Object.hasOwn(contract.parseJSON('{"__proto__":{"x":1}}'), "__proto__"), true);
  for (const path of ["name", "openingScene", "characters", "scenes[0].width", "scenes[0].height"]) rejectsAt(draft, path);
  const { openingScene, ...incomplete } = draft;
  assert.throws(() => contract.assertShape(incomplete), /openingScene/);
  assert.throws(() => contract.assertShape({ ...draft, layout: {} }), /layout/);
  assert.throws(() => contract.assertShape({ ...minimal(), characters: [{ ...minimal().characters[0], "raceKey?": "human" }] }), /raceKey/);
  assert.throws(() => contract.assertShape({ ...minimal(), monsters: [null] }), /monsters\[0\]/);
  assert.throws(() => contract.assertShape({ ...minimal(), format: "2" }), /format/);
});
