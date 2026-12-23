// tools/car360_annotator.html 的冒烟检查：无头浏览器里载入一套测试帧图，用真鼠标事件标车牌四角、涂 / 擦遮罩、保存，
// 核对存出来的 config/plate-positions.json 和 images/masks/*_mask.png 符合 viewer 要的格式。
// 用法：node tools/check_annotator.js [帧图目录] [截图输出目录]
// 帧图目录默认 _scratch/car360-check/fixtures/images（先跑过 tools/check_car360.js 生成的 36 张假车图）。
const fs = require('fs');
const http = require('http');
const path = require('path');
const assert = require('assert');
const puppeteer = require('puppeteer-core');

const ROOT = process.cwd();
const FRAMES = path.resolve(process.argv[2] || '_scratch/car360-check/fixtures/images');
const OUT = path.resolve(process.argv[3] || '_scratch/annotator-check');
const BROWSER = process.env.CAR360_BROWSER || 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe';
const PORT = 8767;
const MIME = { '.html': 'text/html; charset=utf-8', '.png': 'image/png', '.jpg': 'image/jpeg', '.webp': 'image/webp', '.json': 'application/json' };

let passed = 0, failed = 0, browser;

async function check(name, fn) {
  try {
    const d = await fn();
    passed++;
    console.log(`  ok   ${name}${d ? '  -> ' + d : ''}`);
  } catch (e) {
    failed++;
    console.log(`  FAIL ${name}  -> ${String(e && e.message || e).split('\n')[0]}`);
  }
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  fs.mkdirSync(OUT, { recursive: true });
  const names = fs.readdirSync(FRAMES).filter((f) => /\.(jpe?g|png|webp)$/i.test(f)).sort();
  const server = http.createServer((req, res) => {
    const rel = decodeURIComponent(req.url.split('?')[0]);
    const file = path.join(ROOT, rel);
    if (!file.startsWith(ROOT) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) { res.writeHead(404); res.end(); return; }
    res.writeHead(200, { 'Content-Type': MIME[path.extname(file).toLowerCase()] || 'application/octet-stream' });
    fs.createReadStream(file).pipe(res);
  });
  await new Promise((r) => server.listen(PORT, '127.0.0.1', r));
  browser = await puppeteer.launch({ executablePath: BROWSER, headless: true, protocolTimeout: 30000, args: ['--hide-scrollbars'] });
  const page = await browser.newPage();
  await page.setViewport({ width: 1100, height: 760 });
  const errs = [];
  page.on('pageerror', (e) => errs.push(String(e)));
  await page.goto(`http://127.0.0.1:${PORT}/tools/car360_annotator.html`, { waitUntil: 'load' });

  // 和「打开文件（只读回退）」一样的入口：map = { 'images/frame_001.png': File, ... }
  const rel = path.relative(ROOT, FRAMES).replace(/\\/g, '/');
  const st0 = await page.evaluate(async (names, rel) => {
    const map = {};
    for (const n of names) {
      const b = await (await fetch('/' + rel + '/' + n)).blob();
      map['images/' + n] = new File([b], n, { type: b.type });
    }
    window.__capture = [];
    await Car360Annotator.openMap(map);
    return Car360Annotator.state();
  }, names, rel);

  const rect = await page.evaluate(() => { const r = document.getElementById('cv').getBoundingClientRect(); return { x: r.left, y: r.top, w: r.width, h: r.height }; });
  const at = (nx, ny) => [rect.x + nx * rect.w, rect.y + ny * rect.h];       // 帧图上的归一化坐标 -> 鼠标位置
  const state = () => page.evaluate(() => Car360Annotator.state());

  await check('载入 36 帧，停在第 1 帧，车牌 / 遮罩都还是空的', async () => {
    assert.strictEqual(st0.frames, 36);
    assert.strictEqual(await page.$eval('#label', (e) => e.textContent), '1 / 36  frame_001.png');
    assert.ok(st0.plates.every((p) => !p.front && !p.rear));
    assert.deepStrictEqual(errs, []);
    return await page.$eval('#label', (e) => e.textContent);
  });

  // ---- 车牌 ----
  await page.mouse.click(...at(0.5, 0.6));
  let s = await state();
  await check('前牌模式点空白处：放出一块默认大小的前牌（四角齐全、在点的位置）', async () => {
    const q = s.plates[0].front;
    assert.ok(q && q.length === 4);
    const cx = (q[0][0] + q[1][0] + q[2][0] + q[3][0]) / 4 * 480, cy = (q[0][1] + q[1][1] + q[2][1] + q[3][1]) / 4 * 240;
    assert.ok(Math.abs(cx - 0.5 * 480) < 1 && Math.abs(cy - 0.6 * 240) < 1, '中心 ' + cx + ',' + cy);
    assert.ok(q[0][0] < q[1][0] && q[0][1] < q[3][1]);
    assert.strictEqual(s.plates[0].rear, null);
    return `中心 (${cx.toFixed(0)}, ${cy.toFixed(0)})`;
  });

  // 把 1 号角（左上）拖到 (0.40, 0.50)，2 号角（右上）拖到 (0.62, 0.52)
  let q = s.plates[0].front;
  await page.mouse.move(...at(q[0][0], q[0][1])); await page.mouse.down(); await page.mouse.move(...at(0.40, 0.50), { steps: 6 }); await page.mouse.up();
  s = await state(); q = s.plates[0].front;
  await page.mouse.move(...at(q[1][0], q[1][1])); await page.mouse.down(); await page.mouse.move(...at(0.62, 0.52), { steps: 6 }); await page.mouse.up();
  s = await state();
  await check('拖角：1 号角到 (0.40, 0.50)、2 号角到 (0.62, 0.52)，别的角不动', async () => {
    const p = s.plates[0].front;
    assert.ok(Math.abs(p[0][0] - 0.40) < 0.004 && Math.abs(p[0][1] - 0.50) < 0.004, JSON.stringify(p[0]));
    assert.ok(Math.abs(p[1][0] - 0.62) < 0.004 && Math.abs(p[1][1] - 0.52) < 0.004, JSON.stringify(p[1]));
    assert.ok(p[0][1] < p[3][1]);
    return JSON.stringify(p.map((a) => a.map((v) => +v.toFixed(3))));
  });

  // 切到后牌、点一下；下一帧：沿用上一帧；再清掉后牌
  await page.click('input[name="ptype"][value="rear"]');
  await page.mouse.click(...at(0.5, 0.3));
  await page.click('#next');
  await page.click('input[name="ptype"][value="front"]');
  await page.click('#copyPrev');
  await page.click('input[name="ptype"][value="rear"]');
  await page.click('#copyPrev');
  s = await state();
  await check('换帧：第 2 帧「沿用上一帧」把前牌、后牌四角都抄过来', async () => {
    assert.strictEqual(s.i, 1);
    assert.deepStrictEqual(s.plates[1].front, s.plates[0].front);
    assert.deepStrictEqual(s.plates[1].rear, s.plates[0].rear);
    assert.ok(s.plates[1].rear && s.plates[0].rear);
    return '第 2 帧前后牌 = 第 1 帧';
  });
  await page.click('#clearPlate');
  await page.click('#savePlates');
  await sleep(300);
  const cap = await page.evaluate(async () => {
    const o = {};
    for (const c of window.__capture) o[c.rel] = await c.blob.text();
    return o;
  });
  await check('保存：config/plate-positions.json = { order:[tl,tr,br,bl], plates:[36 项] }，坐标是 0..1 的比例', async () => {
    const j = JSON.parse(cap['config/plate-positions.json']);
    assert.deepStrictEqual(j.order, ['tl', 'tr', 'br', 'bl']);
    assert.strictEqual(j.plates.length, 36);
    assert.ok(Math.abs(j.plates[0].front[0][0] - 0.40) < 0.004 && Math.abs(j.plates[0].front[1][1] - 0.52) < 0.004);
    assert.ok(j.plates[0].rear && j.plates[0].rear.length === 4);
    assert.deepStrictEqual(j.plates[1].front, j.plates[0].front);
    assert.strictEqual(j.plates[1].rear, null, '「看不到」存成 null');
    assert.ok(j.plates.slice(2).every((e) => e.front === null && e.rear === null));
    for (const e of j.plates) for (const qq of [e.front, e.rear]) if (qq) for (const p of qq) assert.ok(p.every((v) => v >= 0 && v <= 1 && +v.toFixed(4) === v), '精度 / 范围 ' + p);
    return '前牌 ' + j.plates[0].front[0].map((v) => v.toFixed(3)) + ' … 后牌 ' + j.plates[0].rear.map((p) => p.map((v) => v.toFixed(2)));
  });
  await page.screenshot({ path: path.join(OUT, 'plate.png') });

  // ---- 遮罩 ----
  await page.click('#modeMask');
  await page.click('#prev');
  await page.click('#clearMask');
  await page.mouse.move(...at(0.42, 0.5)); await page.mouse.down(); await page.mouse.move(...at(0.66, 0.5), { steps: 10 }); await page.mouse.up();
  await page.click('#eraseBtn');
  await page.mouse.click(...at(0.54, 0.5));
  await page.click('#paintBtn');
  await page.click('#next');
  await page.click('#copyMask');
  await page.click('#saveMasks');
  await sleep(1500);                                  // toBlob 是异步的，等它写完
  console.log('    status: ' + await page.$eval('#status', (e) => e.textContent));
  console.log('    rels: ' + await page.evaluate(() => window.__capture.map((c) => c.rel).join(', ')) + ' | status: ' + await page.$eval('#status', (e) => e.textContent));
  const pngs = await page.evaluate(async () => {
    const out = {};
    for (const c of window.__capture) {
      if (!c.rel.endsWith('_mask.png')) continue;
      const bm = await createImageBitmap(c.blob);
      const cv = document.createElement('canvas'); cv.width = bm.width; cv.height = bm.height;
      const g = cv.getContext('2d'); g.drawImage(bm, 0, 0);
      const px = (nx, ny) => Array.from(g.getImageData(Math.round(nx * bm.width), Math.round(ny * bm.height), 1, 1).data);
      out[c.rel] = { w: bm.width, h: bm.height, painted: px(0.44, 0.5), erased: px(0.54, 0.5), copy: px(0.44, 0.5), blank: px(0.5, 0.1), type: c.blob.type };
    }
    return out;
  });
  await check('遮罩：涂出的笔迹是白色不透明，橡皮擦掉的地方 alpha 回 0，存成 <帧名>_mask.png', async () => {
    const m = pngs['images/masks/frame_001_mask.png'];
    assert.ok(m, '没有 frame_001_mask.png：' + Object.keys(pngs));
    assert.strictEqual(m.type, 'image/png');
    assert.strictEqual(m.w, 240); assert.strictEqual(m.h, 120);
    assert.deepStrictEqual(m.painted, [255, 255, 255, 255]);
    assert.ok(m.erased[3] < 40, '擦掉的位置 alpha=' + m.erased[3]);
    assert.strictEqual(m.blank[3], 0);
    return `涂 ${m.painted} / 擦 ${m.erased} / 空 ${m.blank}`;
  });
  await check('遮罩：「沿用上一帧」把第 1 帧的遮罩抄到第 2 帧，同样存出来', async () => {
    const m = pngs['images/masks/frame_002_mask.png'];
    assert.ok(m, '没有 frame_002_mask.png');
    assert.deepStrictEqual(m.copy, [255, 255, 255, 255]);
    assert.strictEqual(m.blank[3], 0);
    return `第 2 帧 (0.44, 0.5) = ${m.copy}`;
  });
  await page.screenshot({ path: path.join(OUT, 'mask.png') });

  await check('全程页面没有 JS 异常', async () => { assert.deepStrictEqual(errs, []); return '0 个'; });

  await browser.close();
  server.close();
  console.log(failed === 0 ? `\nALL PASS（${passed} 项通过）` : `\n${failed} 项失败（共 ${passed + failed} 项）`);
  process.exit(failed === 0 ? 0 : 1);
})().catch((e) => { console.error('检查脚本自身出错:', e); process.exit(2); });
