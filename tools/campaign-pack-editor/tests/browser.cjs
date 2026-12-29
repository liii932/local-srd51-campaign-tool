'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {resolve,join} = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require('playwright');

const entry = pathToFileURL(resolve(__dirname,'../index.html')).href;
const output = process.env.EDITOR_SCREENSHOTS;

async function capture(page, name) {
  if (!output) return;
  await page.mouse.move(0,0);
  await page.evaluate(()=>document.fonts.ready);
  await page.screenshot({path:join(output,name+'.png')});
}
async function browserTest(t) {
  const browser=await chromium.launch();
  const errors=[];
  t.after(async ()=>{
    await browser.close();
    assert.deepEqual(errors,[]);
  });
  return async (width,height,scale=1)=>{
    const page=await browser.newPage({
      viewport:{width:Math.floor(width/scale),height:Math.floor(height/scale)},
      deviceScaleFactor:scale,offline:true
    });
    page.setDefaultTimeout(5000);
    page.on('pageerror',error=>errors.push(error.message));
    page.on('request',req=>{ if (/^https?:/.test(req.url())) errors.push(req.url()); });
    await page.goto(entry);
    await page.waitForSelector('#objectName',{state:'attached'});
    return page;
  };
}

async function checkLayout(page) {
  const problems=await page.evaluate(()=>{
    const errors=[];
    const rect=el=>el.getBoundingClientRect();
    const visible=el=>rect(el).width!==0 && rect(el).height!==0;
    for (const el of document.querySelectorAll('header, main, #properties, #tree, #modes, #tools, #legend, footer')) {
      if (visible(el) && el.scrollWidth>el.clientWidth+2)
        errors.push([el.id||el.tagName,'overflow',el.scrollWidth-el.clientWidth]);
    }
    const fields=[...document.querySelectorAll('#properties input, #properties select')].filter(visible);
    const panel=rect(document.querySelector('#properties'));
    for (const el of fields) {
      const a=rect(el);
      if (a.left<panel.left || a.right>panel.right) errors.push([el.name,'outside panel']);
      for (const other of fields) {
        if (el===other) continue;
        const b=rect(other);
        if (a.left<b.right && b.left<a.right && a.top<b.bottom && b.top<a.bottom)
          errors.push([el.name,other.name,'overlap']);
      }
    }
    const canvas=rect(document.querySelector('canvas'));
    if (canvas.width<180 || canvas.height<100) errors.push(['canvas',canvas.width,canvas.height]);
    return errors;
  });
  assert.deepEqual(problems,[]);
}

test('desktop, split windows, and effective CSS viewport plus DPR at 125% and 150%',async t=>{
  const create=await browserTest(t);
  for (const [w,h,d=1] of [[1366,768],[1920,1080],[2560,1440],[960,900],[768,768],[640,700],[1366,768,1.25],[1366,768,1.5],[1920,1080,1.5]]) {
    const p=await create(w,h,d);
    const name=`scene-${w}x${h}-${d*100}`;
    await capture(p,name);
    await t.test(name, async ()=>{
      await checkLayout(p);
      if (!await p.isVisible('#resources')) await p.click('.show-left');
      await p.click('#tree [data-go=characters]');
      await checkLayout(p);
      await p.fill('[name=name]','长名字测试'.repeat(16));
      await p.press('[name=name]','Enter');
      await checkLayout(p);
      assert.equal(await p.inputValue('[name=name]'),'长名字测试'.repeat(16));
      await p.click('#modes [data-action=local]');
      await p.fill('[name=name]','长场景名'.repeat(20));
      await p.press('[name=name]','Enter');
      await checkLayout(p);
      await p.click('#actions [data-action=check]');
      await checkLayout(p);
    });
    await p.close();
  }
});

const action=(p,key)=>p.click(`[data-action="${key}"]`);
const tool=(p,key)=>p.click(`[data-tool="${key}"]`);
const field=(p,key)=>p.inputValue(`#properties [name="${key}"]`);
async function drag(page,from,to,button='left') {
  await page.mouse.move(...from);
  await page.mouse.down({button});
  await page.mouse.move(...to,{steps:8});
  await page.mouse.up({button});
}
async function geometry(p,columns,rows) {
  const {x,y,width,height}=await p.locator('canvas').boundingBox();
  const cell=Math.min((width-88)/columns,(height-88)/rows,52*1.85);
  return (col,row)=>[x+width/2+(col+.5-columns/2)*cell,y+height/2+(row+.5-rows/2)*cell];
}
async function preview(p) {
  await action(p,'json');
  const data=JSON.parse(await p.textContent('#report pre'));
  await action(p,'close');
  return data;
}

test('pointer operations preserve grid semantics after zoom, pan and tool changes',async t=>{
  const create=await browserTest(t);
  const p=await create(1366,768);
  const point=await geometry(p,14,10);
  await drag(p,point(2,4),point(4,4));
  assert.match(await p.textContent('#toast'),/已有/);
  await drag(p,point(2,4),point(5,3));
  assert.equal(await field(p,'x'),'5');
  assert.equal(await field(p,'y'),'3');
  await p.mouse.wheel(0,-240);
  await p.waitForFunction(()=>parseInt(document.querySelector('#zoom').textContent)>110);
  const [x,y]=point(5,3);
  const target=[x+80,y+42];
  await drag(p,[x,y],target,'middle');
  await p.mouse.click(...target);
  assert.equal(await p.textContent('#objectName'),'艾琳');
  assert.equal(await field(p,'x'),'5');
  assert.match(await p.textContent('#coords'),/选中 \(5, 3\)/);
  await action(p,'fit');
  await tool(p,'hide');
  await drag(p,point(0,1),point(5,1));
  await tool(p,'block');
  await p.mouse.click(...point(3,1));
  await p.selectOption('#cover','THREE_QUARTERS');
  await p.mouse.click(...point(3,1));
  await tool(p,'exit');
  await p.mouse.click(...point(3,1));
  await tool(p,'monster');
  await p.selectOption('#monster','monster.goblin');
  await p.mouse.click(...point(3,1));
  await p.mouse.click(...point(4,1));
  await p.keyboard.press('Escape');
  const result=await preview(p);
  assert.equal(result.monsters.length,6);
  assert.equal(result.monsters.at(-1).ruleKey,'monster.goblin');
  assert.equal(result.scenes[0].observationCells.length,14);
  assert.deepEqual(result.scenes[0].withdrawalCell,{x:3,y:1});
  assert.deepEqual(result.scenes[0].observationCells.find(c=>c.x===3 && c.y===1),
    {x:3,y:1,cover:'THREE_QUARTERS',hideAllowed:true,blocksSight:true});
  await tool(p,'erase');
  await drag(p,point(0,1),point(5,1));
  const cleared=await preview(p);
  assert.equal(cleared.scenes[0].observationCells.length,8);
  assert.equal(cleared.scenes[0].withdrawalCell,undefined);
  assert.deepEqual(cleared.monsters,result.monsters);
  await action(p,'undo');
  assert.deepEqual(await preview(p),result);
  await action(p,'local');
  await p.fill('[name=width]','201');
  await p.fill('[name=height]','201');
  await action(p,'apply');
  const large=await geometry(p,201,201);
  const center=large(100,100);
  await p.mouse.move(...center);
  await p.mouse.wheel(0,-950);
  await p.waitForFunction(()=>parseInt(document.querySelector('#zoom').textContent)>15);
  await p.mouse.click(...center);
  assert.equal(await p.textContent('#objectName'),'格位 (100, 100)');
  await action(p,'fit');
  await p.mouse.click(...large(200,200));
  assert.equal(await p.textContent('#objectName'),'格位 (200, 200)');
});

test('world graph edits, duplicate prevention, navigation, draft-only positions',async t=>{
  const create=await browserTest(t);
  const p=await create(1440,900);
  await action(p,'world');
  const {x,y,width,height}=await p.locator('canvas').boundingBox();
  const scale=Math.min((width-88)/632,(height-88)/226,1.25);
  const node=(col,row)=>[x+width/2+(230*col-230)*scale,y+height/2+(row*150+(col===1?24:0)-75)*scale];
  await p.mouse.click(...node(1,0));
  assert.equal(await p.textContent('#objectName'),'雾港');
  await capture(p,'world');
  await tool(p,'route');
  await p.mouse.click(...node(0,0));
  await p.mouse.click(...node(1,0));
  assert.match(await p.textContent('#toast'),/已有路线/);
  await p.keyboard.press('Escape');
  await tool(p,'route');
  await p.mouse.click(...node(0,1));
  await p.mouse.click(...node(1,0));
  assert.equal((await preview(p)).links.length,4);
  const [a,b]=node(0,1);
  await drag(p,[a,b],[a+75,b+37]);
  assert.equal(await p.textContent('#objectName'),'旧采石场');
  const [download]=await Promise.all([p.waitForEvent('download'),action(p,'save')]);
  const data=JSON.parse(await require('node:fs/promises').readFile(await download.path(),'utf8'));
  assert.ok(data.positions[3].x>0 && data.positions[3].y>150);
  assert.equal(data.pack.positions,undefined);
  await p.click('#properties [data-go=scenes]');
  assert.equal(await p.textContent('#objectName'),'石窟入口');
});

test('single-step creation, error navigation and recovery after shrinking a scene',async t=>{
  const create=await browserTest(t);
  const p=await create(1366,768);
  await p.dblclick('#tree .group [data-kind=monsters]');
  assert.equal((await preview(p)).monsters.length,5);
  await action(p,'local');
  await p.fill('[name=width]','8');
  await action(p,'apply');
  await action(p,'check');
  await p.locator('#report button').filter({hasText:'怪物实例 1'}).click();
  assert.equal(await p.textContent('#objectName'),'灰背狼');
  assert.equal(await p.evaluate(()=>document.activeElement.name),'x');
  await action(p,'close');
  await p.fill('[name=x]','6');
  await action(p,'apply');
  assert.equal(await field(p,'x'),'6');
  await action(p,'check');
  await p.locator('#report button').filter({hasText:'(12, 4)'}).click();
  await p.click('#properties [data-action=erase]');
  await action(p,'close');
  assert.equal((await preview(p)).scenes[0].withdrawalCell,undefined);
});
