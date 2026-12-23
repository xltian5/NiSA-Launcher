// 36 帧看车页（launcher/app/src/main/assets/car360）的自动化检查：
// 现场画一套带「标准答案」的测试帧图 -> 起静态服务 -> 无头浏览器（页面加载前拆掉 Chromium 33 没有的 API）-> 驱动页面，
// 按《Android 车机首页汽车 360° 互动展示改造》的验收标准逐条断言网页这一层。
//
// 测试帧图是这里现场画的假车（蓝色车身、深色玻璃、黑轮胎、牌照位），只放在输出目录里，不进 assets；
// 车身遮罩、车牌四角坐标都按同一个几何公式生成，所以每个像素该是什么颜色都能算出来。
// 标了「依赖假车几何」的检查项在 --real 下跳过（真车的像素位置这里算不出来），其余的两种模式都跑。
//
// 这里验不了、要在车机 / 模拟器上验的：WebView 透明叠加、触摸事件从原生转给页面、SharedPreferences 落盘、原生按钮和编辑面板。
//
// 用法：
//   npm install --prefix tools --ignore-scripts puppeteer-core acorn
//   node tools/check_car360.js [页面目录] [输出目录] [--real]      --real = 用页面目录里真实的帧图、遮罩、车牌坐标
// 浏览器默认用 Windows 自带的 Edge；其它环境用环境变量 CAR360_BROWSER 指定 Chromium 系浏览器的可执行文件。
// 退出码：0 = 全部通过，1 = 有失败项，2 = 检查脚本自身出错。
const fs = require('fs');
const http = require('http');
const path = require('path');
const assert = require('assert');
const puppeteer = require('puppeteer-core');

const REAL = process.argv.includes('--real');
const argv = process.argv.slice(2).filter((a) => a !== '--real');
const ROOT = path.resolve(argv[0] || 'launcher/app/src/main/assets/car360');
const OUT = path.resolve(argv[1] || '_scratch/car360-check');
const BROWSER = process.env.CAR360_BROWSER || 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe';
const PAGE = 'http://127.0.0.1:8766/';
const FW = 480, FH = 240;                  // 测试帧图的尺寸
const VW = 400, VH = 200;                  // 车位的大小（极简导航卡上那块空档差不多就是这个比例）
const K = VW / FW;                         // 帧图 -> 画面：480×240 缩到 400×200
const PX_PER_FRAME = VW / 18;              // 灵敏度 18：拖过一个画面宽度转 18 帧
const FX = true;                           // check() 的第三个参数：这一项依赖假车的几何
const CARD_BG = ['#d2ddef', '#f4f6f8'];    // 导航卡昼间的底色（MinimNavCard 的渐变），总览图拼在这上面
// --real：默认起始帧、原车色来自素材目录里真实的 config/frames.json（假车固定是第 1 帧、#183d61）
const REAL_CFG = REAL ? JSON.parse(fs.readFileSync(path.join(ROOT, 'config/frames.json'), 'utf8')) : null;
const START = REAL ? ((REAL_CFG.start | 0) % 36 + 36) % 36 : 0;
const ORIG_HEX = REAL ? String(REAL_CFG.paint || '').replace('#', '').toLowerCase() : '183d61';

let passed = 0, failed = 0, skipped = 0, browser, PLATES = [];

/* name：检查项的名字。fn：跑检查，返回值是附在 ok 后面的详情。fixtureOnly：--real 下跳过。 */
async function check(name, fn, fixtureOnly) {
  if (fixtureOnly && REAL) { skipped++; console.log(`  skip ${name}  （依赖假车的几何，真实素材下不适用）`); return; }
  let detail = '';
  try {
    detail = await fn();
    passed++;
    console.log(`  ok   ${name}${detail ? '  -> ' + detail : ''}`);
  } catch (e) {
    failed++;
    console.log(`  FAIL ${name}  -> ${e.message}`);
  }
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const near = (a, b, eps = 0.01) => Math.abs(a - b) <= eps;

/* ---------- 语法 ---------- */

// Chromium 33（Android 4.4.3 的 WebView）还没有的运行时 API：页面自己的源码里用到就算失败。
const MISSING_API = [
  ['WeakMap / Map / Set / Symbol', /\b(WeakMap|WeakSet|Map|Set|Symbol|Proxy|Reflect)\b/],
  ['Object.assign 等', /\bObject\s*\.\s*(assign|values|entries|setPrototypeOf|getOwnPropertySymbols|is)\b/],
  ['Array.from / of', /\bArray\s*\.\s*(from|of)\b/],
  ['数组新方法', /\.(copyWithin|fill|find|findIndex|findLast|flat|includes|keys|values|entries)\s*\(/],
  ['字符串新方法', /\.(codePointAt|endsWith|includes|normalize|repeat|startsWith|padStart|padEnd|trimStart|trimEnd)\s*\(/],
  ['Math 新方法', /\bMath\s*\.\s*(clz32|cbrt|expm1|log1p|log2|log10|hypot|imul|sign|trunc)\b/],
  ['Number 新属性', /\bNumber\s*\.\s*(EPSILON|isInteger|isSafeInteger|isNaN|parseFloat|parseInt|MAX_SAFE_INTEGER)\b/],
  ['类型数组新方法', /\b(Int8|Uint8|Uint8Clamped|Int16|Uint16|Int32|Uint32|Float32|Float64)Array\s*\.\s*(from|of)\b/],
  ['fetch / TextDecoder', /\b(fetch|TextDecoder|TextEncoder)\b/], ['Promise.finally', /\.\s*finally\s*\(/],
  ['globalThis 等', /\b(globalThis|queueMicrotask|structuredClone)\b/],
  ['PointerEvent', /\bPointerEvent\b|\bonpointer(down|move|up)\b/], ['ResizeObserver', /\b(ResizeObserver|IntersectionObserver)\b/]
];

// 模拟 Android 4.4.3 WebView（Chromium 33）的运行环境：页面脚本执行前，把它还没有的 API 从页面里拆掉。
// 桌面版 Edge 是新内核 —— 不拆的话，发现不了「语法是 ES5、却用了老内核没有的 API」这类问题。
function emulateKitKat() {
  const drop = (obj, names) => names.forEach((k) => { try { delete obj[k]; } catch (e) { obj[k] = undefined; } });
  drop(window, ['WeakMap', 'WeakSet', 'Map', 'Set', 'Symbol', 'Proxy', 'Reflect', 'fetch', 'TextDecoder', 'TextEncoder', 'globalThis',
    'requestIdleCallback', 'PointerEvent', 'ResizeObserver', 'IntersectionObserver', 'URLSearchParams']);
  drop(Object, ['assign', 'values', 'entries', 'setPrototypeOf', 'getOwnPropertySymbols', 'is']);
  drop(Array, ['from', 'of']);
  drop(Array.prototype, ['copyWithin', 'fill', 'find', 'findIndex', 'findLast', 'flat', 'includes', 'keys', 'values', 'entries']);
  drop(String.prototype, ['codePointAt', 'endsWith', 'includes', 'normalize', 'repeat', 'startsWith', 'padStart', 'padEnd', 'trimStart', 'trimEnd']);
  drop(Number, ['EPSILON', 'isInteger', 'isSafeInteger', 'isNaN', 'parseFloat', 'parseInt', 'MAX_SAFE_INTEGER']);
  drop(Math, ['clz32', 'cbrt', 'expm1', 'log1p', 'log2', 'log10', 'hypot', 'imul', 'sign', 'trunc']);
  drop(Promise.prototype, ['finally']);
  // 类型数组：Chromium 33 只有 get / set / subarray，其余方法都是后来才加的（挂在各种类型共用的 %TypedArray% 上）
  const TypedArray = Object.getPrototypeOf(Uint8Array);
  drop(TypedArray, ['from', 'of']);
  drop(TypedArray.prototype, ['copyWithin', 'entries', 'every', 'fill', 'filter', 'find', 'findIndex', 'forEach', 'includes', 'indexOf', 'join',
    'keys', 'lastIndexOf', 'map', 'reduce', 'reduceRight', 'reverse', 'slice', 'some', 'sort', 'values']);
}

// 页面加载前：装一个假的 Java 桥，再数一数页面自己建了几个 Image、几块 canvas（「不重复建 Image」「不每帧建 canvas」）。
function instrument() {
  const Image0 = window.Image, create = document.createElement.bind(document);
  window.__ev = [];
  window.__made = { image: 0, canvas: 0 };
  window.AndroidCar = {       // 原生层的五个入口（就绪 / 失败 / 警告 / 视角 / 快照），来一次记一笔
    onReady() { window.__ev.push('ready'); },
    onFail(w) { window.__ev.push('fail:' + w); },
    onWarn(w) { window.__ev.push('warn:' + w); },
    onView(v) { window.__ev.push('view:' + v); },
    onShot(m, p) { window.__ev.push('shot:' + m); window.__shot = p; }     // 快照的图（data URL）单独放，不塞进 __ev
  };
  window.Image = function () { window.__made.image++; return new Image0(); };       // 页面里每 new 一个 Image 都记一笔
  window.Image.prototype = Image0.prototype;
  document.createElement = function (tag) { if (String(tag).toLowerCase() === 'canvas') window.__made.canvas++; return create(tag); };
  // 页面的 console.warn / error 和没接住的 JS 异常也记到 __ev 里。不用 puppeteer 的 console 事件：
  // 这个页面里的新 API 被拆掉了，puppeteer 解析 console 参数会失败，事件就丢了。
  for (const k of ['warn', 'error']) {
    const orig = console[k].bind(console);
    console[k] = function () { window.__ev.push('console:' + k + ' ' + Array.prototype.join.call(arguments, ' ')); orig.apply(null, arguments); };
  }
  window.addEventListener('error', (e) => { window.__ev.push('jserror:' + e.message); });
}

/* ---------- 测试帧图（假车，带标准答案） ---------- */

// 在一张白页里画 36 帧：一辆方盒子车按正交投影转一圈，第 1 帧车头正对人，每帧转 10°。
// 车身上的点 (x' 沿车长、z' 横向) 落在画面 x = 240 + x'·cos a + z'·sin a：车长 380、车宽 150，
// 所以车头 / 车尾正对人时车身半宽 75，正侧面时 190。座舱往车尾偏 30、两侧各有三条深色饰带、后牌比前牌装得低 ——
// 左右两侧、车头车尾看过去都不一样，不然这套假车会被页面自己的「重复帧」检查误报。
// 车身：竖向渐变的深蓝（y=40 处 rgb(60,110,160)，y=180 处 rgb(14,32,52)，上亮下暗，模拟高光和阴影）；
// 玻璃 rgb(24,36,48)；两个黑轮子 rgb(20,20,22)；车头 / 车尾的面上各一个浅灰的牌照位 rgb(225,225,225)，面背着人时看不到。
// 同时出：车身遮罩（只有车身和车顶，alpha = 255）、不透明白底的 JPG 版、每帧的车牌四角坐标（0..1）。
function drawFixtures() {
  const N = 36, FW = 480, FH = 240, out = { png: [], jpg: [], webp: [], masks: [], plates: [] };
  const c = document.createElement('canvas'); c.width = FW; c.height = FH; const g = c.getContext('2d');
  const m = document.createElement('canvas'); m.width = FW; m.height = FH; const mg = m.getContext('2d');
  for (let i = 0; i < N; i++) {
    const a = Math.PI / 2 - i / N * 2 * Math.PI, cs = Math.cos(a), sn = Math.sin(a);
    const hw = 190 * Math.abs(cs) + 75 * Math.abs(sn);                 // 车身轮廓的半宽
    const cab = 240 - 30 * cs;                                          // 座舱中心：往车尾偏 30
    const plate = (front) => {
      if (front ? sn <= 0.25 : sn >= -0.25) return null;                // 牌所在的面背着人（侧过来只剩一条线）：看不到
      const cx = 240 + (front ? 190 * cs : -190 * cs), half = (front ? 34 : 30) * Math.abs(sn), top = half * 0.92, y0 = front ? 128 : 156;
      return [[cx - top, y0], [cx + top, y0], [cx + half, y0 + 22], [cx - half, y0 + 22]];   // 有点透视：上沿短一点
    };
    const front = plate(true), rear = plate(false);
    const roof = (x) => { x.beginPath(); x.moveTo(cab - 0.62 * hw, 40); x.lineTo(cab + 0.62 * hw, 40); x.lineTo(cab + 0.8 * hw, 100); x.lineTo(cab - 0.8 * hw, 100); x.closePath(); };
    const grad = g.createLinearGradient(0, 40, 0, 180); grad.addColorStop(0, 'rgb(60,110,160)'); grad.addColorStop(1, 'rgb(14,32,52)');
    const body = (x, paint, detail) => {                                // 车身 + 车顶（遮罩只要这一步）；detail = 再画上饰带、牌照位、玻璃
      x.fillStyle = paint; roof(x); x.fill();
      x.fillRect(240 - hw, 100, 2 * hw, 80);
      if (!detail) return;
      x.save(); x.beginPath(); x.rect(240 - hw, 100, 2 * hw, 80); x.clip();        // 侧面饰带：车头 / 车尾正对人时是一条线，看不到
      x.fillStyle = 'rgba(0, 0, 0, 0.35)';
      for (const z of [-75, 75]) for (const xb of [-120, 0, 120]) { const w = 24 * Math.abs(cs); x.fillRect(240 + z * sn + xb * cs - w / 2, 100, w, 80); }
      x.restore();
      for (const q of [front, rear]) if (q) { x.fillStyle = 'rgb(225,225,225)'; x.fillRect(q[3][0], q[0][1], q[2][0] - q[3][0], q[3][1] - q[0][1]); }
      x.fillStyle = 'rgb(24,36,48)'; x.fillRect(cab - 0.55 * hw, 50, 1.1 * hw, 42);   // 玻璃
    };
    const wheels = (x, color) => { x.fillStyle = color; for (const s of [-1, 1]) { x.beginPath(); x.arc(240 + s * 0.64 * hw, 184, 24, 0, 7); x.fill(); } };
    g.clearRect(0, 0, FW, FH);
    body(g, grad, true); wheels(g, 'rgb(20,20,22)');
    out.png.push(c.toDataURL('image/png'));
    out.webp.push(c.toDataURL('image/webp', 0.92));
    g.fillStyle = '#fff'; g.fillRect(0, 0, FW, FH);                     // 白底、不透明的 JPG 版
    body(g, grad, true); wheels(g, 'rgb(20,20,22)');
    out.jpg.push(c.toDataURL('image/jpeg', 0.92));
    mg.clearRect(0, 0, FW, FH);                                         // 车身遮罩：车身和车顶（含饰带）是漆面，玻璃、牌照位不是
    body(mg, '#fff', false);
    mg.clearRect(cab - 0.55 * hw, 50, 1.1 * hw, 42);
    for (const q of [front, rear]) if (q) mg.clearRect(Math.floor(q[3][0]) - 1, q[0][1] - 1, Math.ceil(q[2][0] - q[3][0]) + 2, q[3][1] - q[0][1] + 2);
    out.masks.push(m.toDataURL('image/png'));
    const norm = (q) => q.map((p) => [p[0] / FW, p[1] / FH]);
    out.plates.push({ front: front ? norm(front) : null, rear: rear ? norm(rear) : null });
  }
  return out;
}

const names = Array.from({ length: 36 }, (v, i) => `frame_${String(i + 1).padStart(3, '0')}.png`);
const writeDataUrl = (file, url) => fs.writeFileSync(file, Buffer.from(url.split(',')[1], 'base64'));

// 写出完整的一套，再复制出各种残缺 / 变体的素材，查「缺了东西不装样子」和格式兼容。
function writeFixtures(fx) {
  const dir = path.join(OUT, 'fixtures');
  fs.rmSync(dir, { recursive: true, force: true });
  for (const sub of ['images', 'images/masks', 'config']) fs.mkdirSync(path.join(dir, sub), { recursive: true });
  names.forEach((f, i) => writeDataUrl(path.join(dir, 'images', f), fx.png[i]));
  names.forEach((f, i) => writeDataUrl(path.join(dir, 'images/masks', f.replace(/\.png$/, '_mask.png')), fx.masks[i]));
  const base = { count: 36, spin: 1, start: 0, paint: '183d61', sensitivity: 18 };
  const cfg = (d, files, extra) => fs.writeFileSync(path.join(d, 'config/frames.json'), JSON.stringify(Object.assign({}, base, { files }, extra)));
  const copy = (name) => { const d = path.join(OUT, 'fixtures-' + name); fs.rmSync(d, { recursive: true, force: true }); fs.cpSync(dir, d, { recursive: true }); return d; };
  cfg(dir, names);
  fs.writeFileSync(path.join(dir, 'config/plate-positions.json'), JSON.stringify({ order: ['tl', 'tr', 'br', 'bl'], plates: fx.plates }));

  let d = copy('few');                                   // 只有 35 张
  fs.unlinkSync(path.join(d, 'images/frame_036.png')); fs.unlinkSync(path.join(d, 'images/masks/frame_036_mask.png'));
  cfg(d, names.slice(0, 35));
  d = copy('corrupt'); fs.writeFileSync(path.join(d, 'images/frame_010.png'), Buffer.from('this is not a png'));
  d = copy('nomask'); fs.rmSync(path.join(d, 'images/masks'), { recursive: true });
  d = copy('mask35'); fs.unlinkSync(path.join(d, 'images/masks/frame_012_mask.png'));
  d = copy('noplate'); fs.unlinkSync(path.join(d, 'config/plate-positions.json'));
  d = copy('dup'); fs.copyFileSync(path.join(d, 'images/frame_004.png'), path.join(d, 'images/frame_005.png'));
  d = copy('spin'); cfg(d, names, { spin: -1, start: 9 });
  d = copy('sens'); cfg(d, names, { sensitivity: 36 });
  d = copy('bounds'); cfg(d, names, { bounds: FX_BOUNDS });                  // 清单里带了车的包围盒（素材工具 scan 写的）
  d = copy('boundsbad'); cfg(d, names, { bounds: [0.6, 0.6, 0.2, 0.2] });    // 带了，但是写坏的
  fs.rmSync(path.join(copy('noconfig'), 'config'), { recursive: true });
  for (const [name, ext, data] of [['jpg', '.jpg', fx.jpg], ['webp', '.webp', fx.webp]]) {    // JPG / WEBP 帧图；遮罩还是 PNG
    d = copy(name);
    names.forEach((f, i) => { fs.unlinkSync(path.join(d, 'images', f)); writeDataUrl(path.join(d, 'images', f.replace(/\.png$/, ext)), data[i]); });
    cfg(d, names.map((f) => f.replace(/\.png$/, ext)));
  }
  d = copy('names');                                     // 文件名里的数字不补零：清单是按字母序给的，页面要按数字排
  names.forEach((f, i) => {
    fs.renameSync(path.join(d, 'images', f), path.join(d, 'images', `car${i + 1}.png`));
    fs.renameSync(path.join(d, 'images/masks', f.replace(/\.png$/, '_mask.png')), path.join(d, 'images/masks', `car${i + 1}_mask.png`));
  });
  cfg(d, Array.from({ length: 36 }, (v, i) => `car${i + 1}.png`).sort());
}

/* ---------- 静态服务 ---------- */

const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.json': 'application/json; charset=utf-8',
  '.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.webp': 'image/webp' };
const START_MARK = 'window.__CAR360_START__=""';       // index.html 里启动参数的占位，和 Car3D.START_MARK 是同一串
const server = http.createServer((req, res) => {
  const rel = decodeURIComponent(req.url.split('#')[0].split('?')[0]);
  /* ?start=<启动参数>：模拟车机上的启动方式 —— 原生层把参数装进 index.html 的占位（Car3D.injectStart），地址上没有 hash */
  const start = new URL(req.url, 'http://x').searchParams.get('start');
  if (rel === '/favicon.ico') { res.writeHead(204); res.end(); return; }
  let file, sub = rel === '/' ? 'index.html' : rel.replace(/^\//, '');
  const m = /^fx\/([a-z0-9]+)\/(.*)$/.exec(sub);         // /fx/<变体>/index.html：页面文件取页面目录，帧图和配置取那个变体的目录
  const assets = /^(config|images)\//.test(m ? m[2] : sub);
  file = m ? (assets ? path.join(OUT, 'fixtures-' + m[1], m[2]) : path.join(ROOT, m[2] || 'index.html'))
    : assets && !REAL ? path.join(OUT, 'fixtures', sub) : path.join(ROOT, sub);
  const ok = (p) => (file + path.sep).startsWith(p + path.sep);
  if (!(ok(ROOT) || ok(OUT)) || !fs.existsSync(file) || !fs.statSync(file).isFile()) { res.writeHead(404); res.end('not found'); return; }
  res.writeHead(200, { 'Content-Type': MIME[path.extname(file)] || 'application/octet-stream' });
  if (start !== null && path.basename(file) === 'index.html') {
    /* 没有占位就原样返回：页面按出厂值起，第 8 节的断言会报出来 */
    const html = fs.readFileSync(file, 'utf8');
    res.end(html.includes(START_MARK) ? html.replace(START_MARK, 'window.__CAR360_START__=' + JSON.stringify(start)) : html);
    return;
  }
  res.end(fs.readFileSync(file));
});

/* ---------- 驱动 ---------- */

/* 送进页面执行的函数只能用 ES5 的 API：页面里的新 API 已经被 emulateKitKat 拆掉了。 */

const st = (page) => page.evaluate(() => JSON.parse(Car360.API.state()));
const made = (page) => page.evaluate(() => ({ image: window.__made.image, canvas: window.__made.canvas }));
const canvases = async (page) => (await made(page)).canvas - ((await st(page)).preset ? 0 : 1);   // 页面建的 canvas 数，不算现算包围盒那一块（清单里带了 bounds 就不建）
const evs = (page) => page.evaluate(() => window.__ev);
const views = async (page) => (await evs(page)).filter((e) => e.startsWith('view:')).map((e) => JSON.parse(e.slice(5)));
const warns = async (page) => (await evs(page)).filter((e) => e.startsWith('warn:')).map((e) => e.slice(5));
const logs = async (page) => (await evs(page)).filter((e) => /^(console:|jserror:)/.test(e));
const failedWith = async (page) => { for (const e of await evs(page)) if (e.startsWith('fail:')) return e.slice(5); return null; };
const shot = (page, file) => page.screenshot({ path: path.join(OUT, file) });

async function settle(page) {          // 等到页面彻底停下来（没有惯性、没有动画、rAF 循环停了；失败的页面等它把失败报出来）
  await page.bringToFront();           // 切到后台的页面会自己暂停（和车机上页面被盖住一样），先切回来
  let same = 0;
  for (let i = 0; i < 400 && same < 3; i++) {
    await sleep(80);
    const s = await st(page);
    same = s.ready && !s.moving && !s.raf ? same + 1 : 0;
    if (s.failed && (await evs(page)).some((e) => e.startsWith('fail:'))) return;
  }
}

async function newPage() {
  const page = await browser.newPage();
  page.req = [];
  page.on('request', (r) => page.req.push(new URL(r.url()).pathname));
  await page.evaluateOnNewDocument(emulateKitKat);
  await page.evaluateOnNewDocument(instrument);
  await page.setViewport({ width: VW, height: VH, deviceScaleFactor: 1, hasTouch: true });
  return page;
}

async function open(hash = '', variant = '') {
  const page = await newPage();
  await page.goto(PAGE + (variant ? 'fx/' + variant + '/' : '') + 'index.html' + hash, { waitUntil: 'domcontentloaded' });
  // 等页面报 ready 或 fail。用普通轮询，不用 page.waitForFunction —— 它会往页面里注入 puppeteer 自己的工具脚本，
  // 那份脚本要用的 API 正好被 emulateKitKat 拆掉了。
  for (let i = 0; i < 300; i++) { const e = await evs(page); if (e.some((x) => x === 'ready' || x.startsWith('fail:'))) break; await sleep(100); }
  await settle(page);
  return page;
}

/** 直接读画面（#stage 这块 canvas）上的像素：坐标是 CSS 像素。 */
function grab(page) {
  return {
    px: (x, y) => page.evaluate((x, y) => { const d = document.getElementById('stage').getContext('2d').getImageData(x, y, 1, 1).data; return [d[0], d[1], d[2], d[3]]; }, Math.round(x), Math.round(y)),
    /** 整张画面里（或某个矩形里）满足 test(r, g, b, a) 的像素数。test 是一个表达式字符串。 */
    count: (test, box) => page.evaluate((src, box) => {
      const c = document.getElementById('stage'), g = c.getContext('2d');
      const x0 = box ? Math.max(0, Math.floor(box[0])) : 0, y0 = box ? Math.max(0, Math.floor(box[1])) : 0;
      const x1 = box ? Math.min(c.width, Math.ceil(box[2])) : c.width, y1 = box ? Math.min(c.height, Math.ceil(box[3])) : c.height;
      const d = g.getImageData(x0, y0, x1 - x0, y1 - y0).data, f = new Function('r', 'g', 'b', 'a', 'return ' + src);
      let n = 0;
      for (let i = 0; i < d.length; i += 4) if (f(d[i], d[i + 1], d[i + 2], d[i + 3])) n++;
      return n;
    }, test, box || null),
    /** 不透明像素的包围盒 [x0, y0, x1, y1]（canvas 像素）。最下面一行提示文字不算（它可能压在车脚上） */
    bbox: () => page.evaluate(() => {
      const c = document.getElementById('stage'), d = c.getContext('2d').getImageData(0, 0, c.width, c.height).data, bottom = c.height - Math.round(26 * c.height / c.clientHeight);
      let x0 = c.width, y0 = c.height, x1 = -1, y1 = -1;
      for (let y = 0; y < bottom; y++) for (let x = 0; x < c.width; x++) {
        if (d[(y * c.width + x) * 4 + 3] > 16) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y; }
      }
      return [x0, y0, x1, y1];
    })
  };
}

async function drag(page, dx, hold = 150) {   // 鼠标当单指：横拖 dx 像素；抬手前停 hold 毫秒（停够了就没有惯性）
  await page.bringToFront();
  const x0 = dx < 0 ? 300 : 100;
  await page.mouse.move(x0, 60);
  await page.mouse.down();
  await page.mouse.move(x0 + dx, 60, { steps: 10 });
  if (hold) await sleep(hold);
  await page.mouse.up();
  await settle(page);
}
async function flick(page, dx) {              // 快甩：dx 像素分 3 步甩出去，立刻抬手
  await page.bringToFront();
  await page.mouse.move(100, 60);
  await page.mouse.down();
  await page.mouse.move(100 + dx, 60, { steps: 3 });
  await page.mouse.up();
}
async function pinch(page, from, to, shift = 0) {   // 两指间距从 from 变到 to（像素），中点横移 shift
  await page.bringToFront();
  const cdp = await page.createCDPSession();
  const pt = (d, s) => [{ x: 200 - d / 2 + s, y: 100, id: 0 }, { x: 200 + d / 2 + s, y: 100, id: 1 }];
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: pt(from, 0) });
  for (let k = 1; k <= 8; k++) await cdp.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: pt(from + (to - from) * k / 8, shift * k / 8) });
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
  await cdp.detach();
  await settle(page);
}
const api = (page, fn, arg) => page.evaluate(fn, arg);

/* ---------- 假车的标准答案（只在不带 --real 时用） ---------- */

const PT = { bright: [240, 46], dark: [285, 140], glass: [240, 70], tyre: [192, 190], bg: [20, 20] };   // 第 1 帧上的取样点（帧图像素）
const at = (p) => [p[0] * K, p[1] * K];                 // -> 画面上的位置
const paintAt = (y) => [60, 110, 160].map((v, i) => v + ([14, 32, 52][i] - v) * (y - 40) / 140);   // 车身在 y 处的原色
const luma = (c) => (c[0] * 77 + c[1] * 150 + c[2] * 29) >> 8;
const BASE = luma([0x18, 0x3d, 0x61]);                  // 原图车色 #183d61 的亮度
const recolored = (orig, hex) => {                      // color.js 的规则：不比原图车色亮的乘 sqrt(亮度 / 原车色亮度)；更亮的朝白色挪
  const t = [1, 3, 5].map((i) => parseInt(hex.substr(i, 2), 16)), L = luma(orig.map(Math.round));
  return L <= BASE ? t.map((v) => v * Math.sqrt(Math.max(0, L) / BASE)) : t.map((v) => v + (255 - v) * (L - BASE) / (255 - BASE));
};
const close = (a, b, eps, what) => { for (let i = 0; i < 3; i++) assert(Math.abs(a[i] - b[i]) <= eps, `${what}：实际 ${a.slice(0, 3).join(',')}，应为 ${b.map((v) => v.toFixed(0)).join(',')}`); };
/** 第 frame 帧（0 起）which 牌上 (u, v) 处的点在画面上的位置（CSS 像素）。r 是当前帧图在画面上的位置（state.rect）。 */
const platePt = (r, frame, which, u, v) => {
  const q = PLATES[frame][which], mix = (a, b, t) => [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t];
  const p = mix(mix(q[0], q[1], u), mix(q[3], q[2], u), v);
  return [r[0] + p[0] * r[2], r[1] + p[1] * r[3]];
};
const plateBox = (r, frame, which) => {
  const xs = PLATES[frame][which].map((p) => r[0] + p[0] * r[2]), ys = PLATES[frame][which].map((p) => r[1] + p[1] * r[3]);
  return [Math.min(...xs) - 1, Math.min(...ys) - 1, Math.max(...xs) + 1, Math.max(...ys) + 1];
};
const YELLOW = 'r > 240 && g > 195 && g < 228 && b < 20', DARK = 'r < 60 && g < 60 && b < 60', WHITE = 'r > 235 && g > 235 && b > 235';
/** 假车在 36 帧里占过的范围（帧图比例）：车身最宽是斜着 21.5° 的时候，半宽 = √(190² + 75²)；上下 y∈[40,208]。 */
const CAR = [(240 - Math.hypot(190, 75)) / 480, 40 / 240, (240 + Math.hypot(190, 75)) / 480, 208 / 240];
// 清单里带的 bounds（tools/car360_assets.py 的 frame_bounds 给这套假车算出来的就是它）：车的并集再向外放两格
const FX_BOUNDS = [CAR[0] - 3.75 / 480, CAR[1] - 3.75 / 240, CAR[2] + 4.75 / 480, CAR[3] + 4.75 / 240].map((v) => +v.toFixed(5));
/** hit（占画面的比例）框得住画面上的 box（canvas 像素）。 */
const holds = (hit, box, w, h) => hit[0] <= box[0] / w + 0.003 && hit[1] <= box[1] / h + 0.003 && hit[2] >= (box[2] + 1) / w - 0.003 && hit[3] >= (box[3] + 1) / h - 0.003;

/** 拼一张总览图给人看：每 3 帧取一帧（共 12 张，一行四张），原图车色一组、改成红色一组，都摆在导航卡的底色上。输出 <输出目录>/09-sheet.png */
async function sheet(page) {
  const pngs = [];
  const take = async () => pngs.push(Buffer.from(await page.screenshot({ omitBackground: true })).toString('base64'));
  const orig = (await st(page)).original;
  await api(page, () => { Car360.API.resetView(); Car360.API.setPlate({ text: '京A12345', bg: '#ffd400', fg: '#17191d' }); });
  await api(page, (c) => Car360.API.setColor(c), orig);
  await settle(page);
  for (const color of [orig, '#a92327']) {
    await api(page, (c) => Car360.API.setColor(c), color);
    for (let i = 0; i < 12; i++) { await take(); if (i < 11) await drag(page, 3 * PX_PER_FRAME); }   // 往后 3 帧
  }
  const view = await browser.newPage();                // 拼图在一张普通页面里做（这张不拆 API）
  const url = await view.evaluate((srcs, bg) => {
    const c = document.createElement('canvas'); c.width = 400 * 4; c.height = 200 * 6;
    const g = c.getContext('2d'), grad = g.createLinearGradient(0, 0, 0, 200);
    grad.addColorStop(0, bg[0]); grad.addColorStop(1, bg[1]);
    g.fillStyle = grad; g.fillRect(0, 0, c.width, c.height);
    return Promise.all(srcs.map((src, i) => new Promise((ok) => { const im = new Image(); im.onload = () => { g.drawImage(im, (i % 4) * 400, Math.floor(i / 4) * 200); ok(); }; im.src = 'data:image/png;base64,' + src; })))
      .then(() => c.toDataURL('image/png'));
  }, pngs, CARD_BG);
  fs.writeFileSync(path.join(OUT, '09-sheet.png'), Buffer.from(url.split(',')[1], 'base64'));
  await view.close();
}

async function main() {
  let s, im, m, p;

  console.log('== 0. 语法与结构：目标 WebView 是 Chromium 33，只认 ES5 ==');
  {
    const acorn = require('acorn');
    const sources = fs.readdirSync(path.join(ROOT, 'js')).filter((f) => f.endsWith('.js')).map((f) => [f, fs.readFileSync(path.join(ROOT, 'js', f), 'utf8')]);
    const html = fs.readFileSync(path.join(ROOT, 'index.html'), 'utf8');
    let mm, n = 0;
    const inline = /<script>([\s\S]*?)<\/script>/g;
    while ((mm = inline.exec(html))) sources.push([`index.html 第 ${++n} 段内联脚本`, mm[1]]);
    await check('js/ 里就是任务书那几个文件，外加 index.html 三段内联脚本（启动参数占位 + window.onerror + 启动）', () => assert.deepStrictEqual(sources.map((x) => x[0]).sort(), ['color.js', 'gesture.js', 'plate.js', 'storage.js', 'viewer.js', 'index.html 第 1 段内联脚本', 'index.html 第 2 段内联脚本', 'index.html 第 3 段内联脚本'].sort()));
    for (const [name, code] of sources) {
      await check(`${name}：ES5 语法，没用 Chromium 33 没有的 API`, () => {
        const opts = { ecmaVersion: 5, allowReserved: true };
        acorn.parse(code, opts);                        // 语法不是 ES5 会在这里抛异常
        let text = '';                                   // 只留代码：注释和字符串的内容不参与扫描
        for (const tok of acorn.tokenizer(code, opts)) text += (tok.type.label === 'string' ? '""' : tok.type.label === 'regexp' ? '/re/' : tok.value) + ' ';
        const hits = MISSING_API.filter(([, re]) => re.test(text)).map(([k]) => k);
        assert.deepStrictEqual(hits, [], '用到了 ' + hits.join('、'));
        return `${(code.length / 1024).toFixed(1)} KB`;
      });
    }
    await check('页面文件齐全，里面不再有 Three.js / GLB / GLTF', () => {
      for (const f of ['index.html', 'css/viewer.css', 'js/viewer.js', 'js/gesture.js', 'js/color.js', 'js/plate.js', 'js/storage.js']) assert(fs.existsSync(path.join(ROOT, f)), `缺 ${f}`);
      assert(!/three|gltf|glb/i.test(html), 'index.html 里还有 Three.js / GLB');
      return 'index.html、css/viewer.css、js/{viewer,gesture,color,plate,storage}.js';
    });
  }
  console.log(`  （帧图、遮罩、车牌坐标：${REAL ? '取自 ' + ROOT : '现场画的假车，在 ' + path.join(OUT, 'fixtures')}）`);
  console.log('  （运行环境：每个页面加载前都拆掉了 Chromium 33 没有的 API，下面各项都是在这个环境里跑的）');

  console.log('== 1. 加载：36 张、预加载、进度、加载完才启用旋转 ==');
  const page = await open('#c=' + ORIG_HEX + '&p=' + encodeURIComponent('京A12345'));   // 模拟原生层带进来的启动参数
  s = await st(page); im = grab(page); m = await made(page);
  const first = (await views(page))[0];
  await check('36 张全部加载完才报就绪（onReady）', async () => {
    assert((await evs(page)).includes('ready'), (await evs(page)).join(' | '));
    assert.strictEqual(s.frames, 36); assert.strictEqual(s.loaded, 36);
    return `帧图 ${s.frames}，遮罩 ${s.masks}，有牌的帧 ${s.plates}`;
  });
  await check('每张帧图、每张遮罩只建一个 Image：36 + 36', () => assert.strictEqual(m.image, 72));
  await check('就绪后立即报一次视角：帧号、缩放、车的包围盒（Java 靠它判断按没按到车）', () => {
    assert(first, '没有 onView');
    assert.strictEqual(first.frame, START); assert.strictEqual(first.zoom, 1);
    assert(first.hit.every((x) => x >= 0 && x <= 1) && first.hit[2] > first.hit[0] && first.hit[3] > first.hit[1], JSON.stringify(first.hit));
    return JSON.stringify(first);
  });
  await check('包围盒 = 36 帧里车的并集（斜着看时最宽），不是第 1 帧一辆窄车；向外留了余量，又不虚太多', () => {
    first.hit.forEach((x, i) => {
      assert(i < 2 ? x <= CAR[i] : x >= CAR[i], `hit[${i}]=${x} 没框住车`);
      assert(Math.abs(x - CAR[i]) <= 2 / 64, `hit[${i}]=${x} 离车身太远`);
    });
    return JSON.stringify(first.hit);
  }, FX);
  await check('默认就是原图车色：不进改色流程', () => { assert.strictEqual(s.painting, false); assert.strictEqual(s.repaints, 0); return `原图车色 ${s.original}`; });
  await check('启动参数里的车牌生效', () => assert.deepStrictEqual(s.plate, { text: '京A12345', bg: '', fg: '' }));
  await check('画面背景透明（透出卡片底色）', async () => assert.strictEqual((await im.px(...at(PT.bg)))[3], 0), FX);
  await check('车画出来了', async () => {
    const n = await im.count('a > 16');
    assert(n > VW * VH * 0.05 && n < VW * VH * 0.95, `${n} 个不透明像素`);
    return `${(n / (VW * VH) * 100).toFixed(0)}% 的画面被车占着`;
  });
  await check('车身、玻璃、轮胎各有各的颜色', async () => {
    close(await im.px(...at(PT.bright)), paintAt(PT.bright[1]).map(Math.round), 3, '车身');
    close(await im.px(...at(PT.glass)), [24, 36, 48], 2, '玻璃');
    close(await im.px(...at(PT.tyre)), [20, 20, 22], 2, '轮胎');
    return `车身 ${JSON.stringify((await im.px(...at(PT.bright))).slice(0, 3))}`;
  }, FX);
  await check('contain：等比缩放、不裁切、占满车位、居中', () => {
    assert(near(s.rect[2] / s.rect[3], s.image[0] / s.image[1], 0.01), `比例变了：帧图 ${s.image.join('×')}，画面上 ${s.rect[2].toFixed(1)}×${s.rect[3].toFixed(1)}`);
    assert(s.rect[0] >= -0.5 && s.rect[1] >= -0.5 && s.rect[0] + s.rect[2] <= VW + 0.5 && s.rect[1] + s.rect[3] <= VH + 0.5, JSON.stringify(s.rect));
    assert(near(s.rect[0] + s.rect[2] / 2, VW / 2) && near(s.rect[1] + s.rect[3] / 2, VH / 2), '没居中');
    return `帧图 ${s.image.join('×')} -> ${s.rect.join(' × ')}（车位 ${VW}×${VH}）`;
  });
  await check('canvas 像素 = 车位大小 × 像素比', () => assert.deepStrictEqual(s.size, [VW, VH, VW, VH]));
  await shot(page, '01-default.png');

  console.log('== 2. 拖动旋转 ==');
  const f0 = s.frame;
  await drag(page, 7);
  await check('不是每移动一个像素就切一帧：挪 7 像素（不到一帧的距离）帧号不变', async () => assert.strictEqual((await st(page)).frame, f0));
  await drag(page, 70);
  s = await st(page);
  await check(`鼠标左键向右拖 70 像素 = 前进 3 帧（${PX_PER_FRAME.toFixed(1)} 像素一帧）`, async () => {
    assert.strictEqual(s.frame, f0 + 3);
    assert.strictEqual((await views(page)).pop().frame, f0 + 3, '停下来后回报的帧号不对');
    return `第 ${s.frame + 1} 帧`;
  });
  await drag(page, -70);
  await check('向左拖：反方向转回来', async () => assert.strictEqual((await st(page)).frame, f0));
  await check('包围盒框住了画面上的车（提示文字收掉之后量）', async () => assert(holds(s.hit, await grab(page).bbox(), VW, VH), `hit=${s.hit} 车=${await grab(page).bbox()}`));
  await drag(page, 140);
  await shot(page, '02-after-drag.png');
  for (const dx of [160, 160, 180, 180, 180]) await drag(page, dx);
  await check('一直往右拖：转满一圈以上（帧号 = ((frameIndex % 36) + 36) % 36）', async () => assert.strictEqual((await st(page)).frame, (f0 + 8) % 36, `现在在第 ${(await st(page)).frame + 1} 帧`));
  await drag(page, -200);                              // 往回 9 帧：越过第 1 帧接到第 36 帧
  await check('倒着拖过第 1 帧：接第 36 帧', async () => assert.strictEqual((await st(page)).frame, (f0 + 35) % 36, `现在在第 ${(await st(page)).frame + 1} 帧`));
  m = await made(page);
  await check('转了一圈多：没有重复加载，没有再建 Image / canvas（页面自己一共 1 块牌面；清单里没带 bounds 时再多一块取景取样）', async () => {
    assert.strictEqual(m.image, 72); assert.strictEqual(await canvases(page), 1, `建了 ${m.canvas} 块 canvas`);
    assert.strictEqual(page.req.filter((r) => /\.(png|jpe?g|webp)$/i.test(r)).length, 72, '帧图或遮罩被重复请求');
    return `Image ${m.image}，canvas ${m.canvas}`;
  });

  console.log('== 3. 惯性 ==');
  await api(page, () => Car360.API.resetAngle());
  await settle(page);
  await flick(page, 90);                               // 快甩 90 像素 ≈ 4 帧
  const flying = await st(page);
  await settle(page);
  s = await st(page);
  await check('快速甩动松手：顺着方向继续转（惯性跑在 requestAnimationFrame 里），转一小段就停', () => {
    assert.strictEqual(flying.moving, true); assert.strictEqual(flying.raf, true);
    const rel = (f) => (f - f0 + 36) % 36;            // 相对默认帧转了几帧（默认帧不一定是第 1 帧）
    assert(rel(flying.frame) === 4 || rel(flying.frame) === 5, `松手时在第 ${flying.frame + 1} 帧（离默认帧 ${rel(flying.frame)} 帧）`);
    assert(rel(s.frame) > 6 && rel(s.frame) <= 14, `最后停在第 ${s.frame + 1} 帧（离默认帧 ${rel(s.frame)} 帧）`);
    return `松手后在第 ${flying.frame + 1} 帧，惯性又转到第 ${s.frame + 1} 帧停下`;
  });
  await shot(page, '03-after-fling.png');
  await check('惯性停下后对齐到整数帧，并回报一次最终帧号', async () => {
    assert.strictEqual(s.pos, s.frame);
    assert.strictEqual((await views(page)).pop().frame, s.frame);
  });
  await drag(page, 45);
  await check('慢拖 45 像素（2 帧）、抬手前停一下：没有惯性，就停在 +2 帧', async () => assert.strictEqual((await st(page)).frame, s.frame + 2));

  console.log('== 4. 复位 ==');
  await api(page, () => Car360.API.resetView());
  await settle(page);
  s = await st(page);
  await check('一键复位：回到默认帧、缩放 1、居中', async () => {
    assert.strictEqual(s.frame, s.start); assert.strictEqual(s.zoom, 1); assert.strictEqual(s.ox, 0); assert.strictEqual(s.oy, 0);
    assert.strictEqual((await views(page)).pop().frame, s.start, '复位后没有回报');
    return `第 ${s.frame + 1} 帧`;
  });
  await drag(page, 90);
  await api(page, () => Car360.API.resetAngle());
  await settle(page);
  await check('只复位角度', async () => assert.strictEqual((await st(page)).frame, s.start));
  await pinch(page, 60, 100);
  await api(page, () => Car360.API.resetZoom());
  await settle(page);
  await check('只复位缩放', async () => { const z = await st(page); assert.strictEqual(z.zoom, 1); assert.strictEqual(z.ox + z.oy, 0); });

  console.log('== 5. 缩放 ==');
  await pinch(page, 60, 140);
  s = await st(page);
  await check('双指张开 = 放大（间距 60 -> 140，放大到 2.33 倍）', () => assert(near(s.zoom, 140 / 60, 0.03), `zoom=${s.zoom}`));
  await check('放大后车仍然居中；帧图盖满车位（车不会被挪到展示区域外面）；比例不变', () => {
    assert.strictEqual(s.ox + s.oy, 0);
    assert(s.rect[0] <= 0 && s.rect[1] <= 0 && s.rect[0] + s.rect[2] >= VW && s.rect[1] + s.rect[3] >= VH, JSON.stringify(s.rect));
    assert(near(s.rect[2] / s.rect[3], s.image[0] / s.image[1], 0.01), '比例变了');
    assert.deepStrictEqual(s.hit, [0, 0, 1, 1]);
    return `帧图 ${s.rect.map((v) => v.toFixed(0)).join(' × ')}，车位 ${VW}×${VH}`;
  });
  await shot(page, '04-zoom-in.png');
  await check('缩放结束回报缩放和新的包围盒', async () => { const v = (await views(page)).pop(); assert(near(v.zoom, s.zoom, 0.001)); assert.deepStrictEqual(v.hit, [0, 0, 1, 1]); });
  await pinch(page, 140, 30);
  await check('双指捏合 = 缩小，缩到 1 倍（刚好放进车位）就停', async () => assert.strictEqual((await st(page)).zoom, 1));
  await pinch(page, 40, 300);
  await check('放大到 3 倍就停', async () => assert(near((await st(page)).zoom, 3, 0.02), `zoom=${(await st(page)).zoom}`));
  await shot(page, '04-zoom-max.png');
  await api(page, () => Car360.API.resetView());
  await settle(page);
  await pinch(page, 60, 120, 100);
  s = await st(page);
  await check('缩放中心跟着两指中点走：间距翻倍、中点右移 100 像素 -> 画面内容跟着右移 100 像素', () => {
    assert(near(s.zoom, 2, 0.03), `zoom=${s.zoom}`);
    assert(near(s.ox, 100, 1.5), `ox=${s.ox}`);
    return `zoom=${s.zoom.toFixed(2)}，画面右移 ${s.ox.toFixed(0)} 像素`;
  });
  await shot(page, '04-zoom-pan.png');
  const before = (await st(page)).rect;
  await page.mouse.move(120, 80);
  await page.mouse.wheel({ deltaY: -150 });
  await sleep(400);                                    // 滚轮停手 250 毫秒才算这次缩放结束
  await settle(page);
  s = await st(page);
  await check('滚轮向上 = 放大，围着鼠标所在的位置缩放（鼠标底下那一点不动）', async () => {
    assert(near(s.zoom, 2 * Math.exp(150 * 0.0015), 0.03), `zoom=${s.zoom}`);
    const u0 = (120 - before[0]) / before[2], u1 = (120 - s.rect[0]) / s.rect[2];
    assert(near(u0, u1, 0.004), `鼠标底下那一点从 ${u0.toFixed(3)} 挪到了 ${u1.toFixed(3)}`);
    assert.strictEqual((await views(page)).pop().zoom, s.zoom, '滚轮缩放结束没有回报');
    return `zoom=${s.zoom.toFixed(3)}`;
  });
  await page.mouse.wheel({ deltaY: 9000 });
  await sleep(400);
  await settle(page);
  await check('滚轮缩小到 1 倍就停，并回到居中', async () => { const z = await st(page); assert.strictEqual(z.zoom, 1); assert.strictEqual(z.ox + z.oy, 0); });
  await check('拖动、捏合、滚轮都没有让页面滚动', async () => assert.deepStrictEqual(await page.evaluate(() => [window.pageXOffset, window.pageYOffset, document.documentElement.scrollLeft, document.documentElement.scrollTop]), [0, 0, 0, 0]));
  await api(page, () => Car360.API.resetView());
  await settle(page);

  console.log('== 6. 车身颜色：逐帧遮罩，只动漆面 ==');
  await drag(page, 70); await drag(page, -70);          // 拖一下：把「左右拖动」提示收掉
  im = grab(page);
  const o = { bright: await im.px(...at(PT.bright)), dark: await im.px(...at(PT.dark)), glass: await im.px(...at(PT.glass)), tyre: await im.px(...at(PT.tyre)) };
  const PRESETS = ['#' + ORIG_HEX, '#e9e7e0', '#17191d', '#aeb7c0', '#a92327', '#704930'];   // 深蓝（原图）、珍珠白、亮黑、银灰、红、棕金属漆
  let shotN = 0;
  for (const hex of PRESETS) {
    const ok = await api(page, (h) => Car360.API.setColor(h), hex);
    await settle(page);
    s = await st(page); im = grab(page);
    if (hex !== PRESETS[0]) await shot(page, `05-paint-${++shotN}-${hex.slice(1)}.png`);
    await check(`预设 ${hex}${hex === PRESETS[0] ? '（原图车色：不改，直接画原图）' : ''}：Car360.API.setColor 返回 true，${hex === PRESETS[0] ? '不进改色流程' : '进改色流程'}`, () => {
      assert.strictEqual(ok, true);
      assert.strictEqual(s.painting, hex !== PRESETS[0]);
    });
    await check(`预设 ${hex}：车身换成这个颜色，明暗沿用原图`, async () => {
      if (hex === PRESETS[0]) close(await im.px(...at(PT.bright)), o.bright, 1, '车身');
      else {
        close(await im.px(...at(PT.bright)), recolored(paintAt(PT.bright[1]), hex), 4, '车身亮部');
        close(await im.px(...at(PT.dark)), recolored(paintAt(PT.dark[1]), hex), 4, '车身暗部');
      }
      // 遮罩没盖住的（玻璃、轮胎）一个像素都不变，背景还是透明的 —— 不是给整张图套滤镜
      close(await im.px(...at(PT.glass)), o.glass, 1, '玻璃');
      close(await im.px(...at(PT.tyre)), o.tyre, 1, '轮胎');
      assert.strictEqual((await im.px(...at(PT.bg)))[3], 0);
      return `亮部 ${(await im.px(...at(PT.bright))).slice(0, 3).join(',')}，暗部 ${(await im.px(...at(PT.dark))).slice(0, 3).join(',')}`;
    }, FX);
  }
  await api(page, () => Car360.API.setColor('#a92327'));
  await settle(page);
  im = grab(page);
  await check('保留原图的明暗：亮部 / 暗部的亮度之比仍按原图的高光阴影关系（亮部更亮、暗部更暗，只是换了色相）', async () => {
    const b = await im.px(...at(PT.bright)), d = await im.px(...at(PT.dark));
    const want = luma(recolored(paintAt(PT.bright[1]), '#a92327')) / luma(recolored(paintAt(PT.dark[1]), '#a92327'));
    assert(near(luma(b) / luma(d), want, 0.15), `亮度比应为 ${want.toFixed(2)}，实际 ${(luma(b) / luma(d)).toFixed(2)}`);
    assert(luma(b) > luma(d), `亮部 ${luma(b)} 不比暗部 ${luma(d)} 亮`);
    assert(b[0] > b[2] + 40 && b[0] > b[1] + 40, `不像红色：${b.slice(0, 3)}`);
    return `亮度比 ${(luma(b) / luma(d)).toFixed(2)}`;
  }, FX);
  await check('改色后转车：每一帧都按自己的遮罩重画；全程只用一块离屏 canvas，不再建 Image', async () => {
    assert.strictEqual(s.painting, true);
    const r0 = s.repaints;
    for (const dx of [90, 90, 90, -90, -90, -90]) await drag(page, dx, 0);
    const x = await st(page), mm = await made(page);
    assert(x.repaints - r0 >= 6, `只改色 ${x.repaints - r0} 次`);
    assert.strictEqual(await canvases(page), 2, `建了 ${mm.canvas} 块 canvas`);   // 牌面 + 改色的离屏
    assert.strictEqual(mm.image, 72);
    return `改色 ${x.repaints - r0} 次，canvas ${mm.canvas} 块`;
  });
  await check('非法颜色被拒绝，车色保持原样', async () => {
    assert.strictEqual(await api(page, () => Car360.API.setColor('not-a-color')), false);
    assert.strictEqual(await api(page, () => Car360.API.setColor('#12345')), false);
    assert.strictEqual((await st(page)).color, '#a92327');
  });
  await check('自定义颜色：HEX 大小写、不带 # 也认', async () => {
    assert.strictEqual(await api(page, () => Car360.API.setColor('ABCDEF')), true);
    assert.strictEqual((await st(page)).color, '#abcdef');
  });
  const NEAR_COLOR = '#' + [0, 2, 4].map((i) => Math.min(255, parseInt(ORIG_HEX.substr(i, 2), 16) + 4).toString(16).padStart(2, '0')).join('');
  await check('和原车色只差一两级的颜色（估出来的原车色和「深蓝」预设对不齐时）= 原车色，不进改色流程', async () => {
    assert.strictEqual(await api(page, (c) => Car360.API.setColor(c), NEAR_COLOR), true);   // 原车色每个通道 +4
    assert.strictEqual((await st(page)).painting, false);
    await settle(page);
    close(await grab(page).px(...at(PT.bright)), paintAt(PT.bright[1]).map(Math.round), 1, '车身');
  }, FX);

  console.log('== 7. 车牌：按每帧的四角坐标贴，跟着视角变 ==');
  await api(page, (c) => { Car360.API.resetView(); Car360.API.setColor(c); Car360.API.setPlate({ text: '京A12345', bg: '#ffd400', fg: '#17191d' }); }, '#' + ORIG_HEX);
  await settle(page);
  s = await st(page);
  im = grab(page);
  await check('车牌文字、底色、文字色都生效', () => assert.deepStrictEqual(s.plate, { text: '京A12345', bg: '#ffd400', fg: '#17191d' }));
  await check('车头正对人（第 1 帧）：牌贴在前牌照位上，牌里有字（黄底黑字）', async () => {
    close(await im.px(...platePt(s.rect, 0, 'front', 0.035, 0.5)), [255, 212, 0], 3, '牌面');
    const box = plateBox(s.rect, 0, 'front'), yellow = await im.count(YELLOW, box), dark = await im.count(DARK, box);
    assert(yellow > 300 && dark > 40, `牌面 ${yellow} 像素，字 ${dark} 像素`);
    return `牌面 ${yellow} 像素，字 ${dark} 像素`;
  }, FX);
  await check('牌只画在牌照位里，牌照位以外没有被牌面颜色污染', async () => assert.strictEqual(await im.count(YELLOW) - await im.count(YELLOW, plateBox(s.rect, 0, 'front')), 0), FX);
  await shot(page, '06-plate-front.png');
  await drag(page, 140);                               // 转到第 7 帧（车头转过去 60°）
  s = await st(page);
  im = grab(page);
  await check('转到斜角（第 7 帧）：牌跟着透视变窄、挪到车头那一侧', async () => {
    assert.strictEqual(s.frame, 6);
    const box = plateBox(s.rect, 6, 'front');
    assert(box[0] > VW * 0.5, `牌还在 ${box[0].toFixed(0)}`);
    assert(box[2] - box[0] < 40, `牌宽 ${(box[2] - box[0]).toFixed(0)}`);
    close(await im.px(...platePt(s.rect, 6, 'front', 0.035, 0.5)), [255, 212, 0], 3, '牌面');
    await shot(page, '06-plate-angle.png');
    return `牌在 x=${box.map((v) => v.toFixed(0)).join('..')}，宽 ${(box[2] - box[0]).toFixed(0)} 像素`;
  }, FX);
  await check('正侧面（第 10 帧）看不到牌：整张画面里没有一块牌（不拿固定位置硬盖）', async () => {
    const q = await open('#p=' + encodeURIComponent('京A12345') + '&pb=ffd400&pf=17191d&f=9&z=1');
    try {
      assert.strictEqual((await st(q)).frame, 9);
      assert.strictEqual(await grab(q).count(YELLOW), 0);
      await shot(q, '06-plate-side.png');
    } finally { await q.close(); }
  }, FX);
  await check('车尾正对人（第 19 帧）：后牌贴在后牌照位上', async () => {
    const q = await open('#p=' + encodeURIComponent('京A12345') + '&pb=ffd400&pf=17191d&f=18&z=1');
    try {
      const x = await st(q), g = grab(q);
      assert.strictEqual(x.frame, 18);
      const rb = plateBox(x.rect, 18, 'rear'), ry = await g.count(YELLOW, rb), rd = await g.count(DARK, rb), area = (rb[2] - rb[0]) * (rb[3] - rb[1]);
      assert(ry > area * 0.35 && rd > 30, `后牌：牌面 ${ry} 像素，字 ${rd} 像素，共 ${area}`);
      return `牌面 ${ry} 像素，字 ${rd} 像素`;
      assert.strictEqual(await g.count(YELLOW) - await g.count(YELLOW, plateBox(x.rect, 18, 'rear')), 0);
      await shot(q, '06-plate-rear.png');
    } finally { await q.close(); }
  }, FX);
  await check('空车牌 = 不画牌', async () => {
    await api(page, () => Car360.API.setPlate({ text: '' }));
    await settle(page);
    assert.strictEqual((await st(page)).plate.text, '');
    assert.strictEqual(await grab(page).count(YELLOW), 0);
  }, FX);
  await check('出厂牌面：蓝底白字；满 8 位的新能源牌默认绿底', async () => {
    await api(page, () => Car360.API.setPlate({ text: '京A12345' }));
    await settle(page);
    s = await st(page); im = grab(page);
    close(await im.px(...platePt(s.rect, s.frame, 'front', 0.035, 0.5)), [0x2a, 0x5f, 0xc0], 3, '蓝牌');
    assert(await im.count(WHITE, plateBox(s.rect, s.frame, 'front')) > 40, '没有白字');
    await api(page, () => Car360.API.setPlate({ text: '京A123456' }));
    await settle(page);
    im = grab(page);
    close(await im.px(...platePt(s.rect, s.frame, 'front', 0.035, 0.5)), [0x2f, 0xa8, 0x5a], 3, '绿牌');
    await shot(page, '06-plate-green.png');
  }, FX);
  await check('放大时牌跟着车一起大，位置不跑', async () => {
    await api(page, () => Car360.API.resetAngle());                    // 回到第 1 帧：牌在正中，放大也不会出画面
    await settle(page);
    await api(page, () => Car360.API.setPlate({ text: '京A12345', bg: '#ffd400', fg: '#17191d' }));
    await settle(page);
    s = await st(page);
    const a = platePt(s.rect, 0, 'front', 0.5, 0.5), n0 = await grab(page).count(YELLOW);
    await pinch(page, 60, 90);                         // 1.5 倍
    s = await st(page);
    const b = platePt(s.rect, 0, 'front', 0.5, 0.5), n1 = await grab(page).count(YELLOW);
    assert(near(s.zoom, 1.5, 0.02), `zoom=${s.zoom}`);
    assert(near(n1 / n0, 2.25, 0.35), `牌的面积 ${n0} -> ${n1}`);
    assert(near(b[0], 200, 1) && near(b[1], 100 + (a[1] - 100) * 1.5, 1), `牌的中心从 ${a.map((v) => v.toFixed(0))} 挪到 ${b.map((v) => v.toFixed(0))}`);   // 围着画面中心放大：牌离中心的距离也 ×1.5
    await shot(page, '06-plate-zoom.png');
    await api(page, () => Car360.API.resetView());
    await settle(page);
  }, FX);

  console.log('== 8. 视角保存 / 恢复 / 回报 ==');
  await api(page, () => Car360.API.resetAngle());
  await settle(page);
  await drag(page, -46);                               // 左拖 2 帧
  await api(page, () => Car360.API.setColor('#a92327'));
  await api(page, () => Car360.API.setPlate({ text: '粤B123456', bg: '#ffd400', fg: '#17191d' }));
  await pinch(page, 60, 96, 40);                          // 1.6 倍，两指中点往右挪 40 像素：放大之后拖到了一边
  await settle(page);
  s = await st(page);
  const saved = (await views(page)).pop();
  /* 下面这条和 Java 侧 Car3D.startHash 的输出是同一个格式 —— tools/Car3DCheck.java 断言 Java 那一半，
   * 这里断言页面这一半，两头合起来就是「原生层拼启动参数 -> 页面拆开」这条约定的全部字段。 */
  const javaHash = `#c=a92327&p=${encodeURIComponent('粤B123456')}&pb=ffd400&pf=17191d&n=1&f=${saved.frame}&z=${saved.zoom}&x=${saved.ox}&y=${saved.oy}`;
  const p2 = await open(javaHash);
  const r = await st(p2);
  await check('带着上次保存的帧号、缩放、位置启动：重开首页恢复到同一角度，放大后拖到的地方也还在；车色、车牌、昼夜也都对', () => {
    assert(near(saved.ox, 40, 0.01), '停下来回报的偏移不对');            // 画面内容跟着两指中点右移了多少
    assert.strictEqual(r.frame, saved.frame); assert(near(r.zoom, saved.zoom, 0.002), `zoom=${r.zoom}`);
    assert(near(r.ox, 40, 0.01) && near(r.oy, 0, 0.01), `偏移恢复成了 (${r.ox}, ${r.oy})`);
    assert.strictEqual(r.color, '#a92327'); assert.strictEqual(r.painting, true);
    assert.deepStrictEqual(r.plate, { text: '粤B123456', bg: '#ffd400', fg: '#17191d' });
    assert.strictEqual(r.night, true);
    return javaHash;
  });
  /* 车机上没有地址栏 hash：原生层把启动参数装进 index.html 的占位（Car3D.injectStart；Java 那一半对着真实的 index.html
   * 由 tools/Car3DCheck.java 验），这里静态服务做同样的替换，验页面这一半读得到。
   * v1.0.4 真机上出过一次：参数被插进了文件开头的注释里，保存的车牌 / 车色 / 视角全没恢复。 */
  const p3 = await open('?start=' + encodeURIComponent(javaHash));
  const r3 = await st(p3);
  await check('车机上的启动方式（原生层把启动参数装进页面占位，地址上没有 hash）：帧号、缩放、位置、车色、车牌、昼夜同样都恢复', async () => {
    assert.strictEqual(r3.frame, saved.frame); assert(near(r3.zoom, saved.zoom, 0.002), `zoom=${r3.zoom}`);
    assert(near(r3.ox, 40, 0.01) && near(r3.oy, 0, 0.01), `偏移恢复成了 (${r3.ox}, ${r3.oy})`);
    assert.strictEqual(r3.color, '#a92327'); assert.strictEqual(r3.painting, true);
    assert.deepStrictEqual(r3.plate, { text: '粤B123456', bg: '#ffd400', fg: '#17191d' });
    assert.strictEqual(r3.night, true);
    return '地址 ' + p3.url().split('/').pop();
  });
  await p3.close();
  await check('ping：原生层叫页面再报一次（WebView 搬了家之后靠它确认页面还活着）', async () => {
    const v = await views(p2), n = v.length;
    await p2.evaluate(() => Car360.API.ping());
    const w = await views(p2);
    assert.strictEqual(w.length, n + 1); assert.strictEqual(w[n].frame, saved.frame); assert(Array.isArray(w[n].hit));
  });
  await p2.close();
  for (const [bad, frame, zoom, ox, oy] of [['f=abc&z=xyz', START, 1], ['f=100&z=99', 28, 3], ['f=-5&z=0', 31, 1], ['f=36&z=-2', 0, 1],
                                            ['f=5&z=1.6&x=abc&y=9999', 5, 1.6, 0, 60]]) {
    p = await open('#' + bad);
    const b = await st(p), v0 = (await views(p))[0];
    await p.close();
    await check(`保存的值坏了（#${bad}）：帧号绕回 0..35、缩放夹到 1..3${ox === undefined ? '' : '、偏移写坏的当 0、拖出画面的夹回来'}`, () => {
      assert.strictEqual(b.frame, frame); assert(near(b.zoom, zoom, 0.001), `zoom=${b.zoom}`);
      assert.strictEqual(v0.frame, frame, '回报的帧号不对');
      if (ox !== undefined) assert(near(b.ox, ox, 0.01) && near(b.oy, oy, 0.01), `偏移 (${b.ox}, ${b.oy})`);
    });
  }

  /* 快照（v1.0.4 真机第四处：app 一启动车位上先出低模 +「车图加载中 0/36」，几秒后才跳成真车）。
   * 现在看车页就绪之后、每次进后台之前，原生层调 Car360.API.shot()：页面把画面和当时的状态交给原生层存着，
   * 下次启动先垫在车位上（启动参数 q=1：这期间不画加载进度）；页面加载完画出来的头一帧必须和快照一模一样 ——
   * 不然换上的那一刻车会跳一下。两头都是页面这边的事，这里照原生层的做法整条走一遍。 */
  const pngInfo = (page, url) => page.evaluate(function (url) {      // 把一张快照画到临时 canvas 上，和这一页的画面逐像素比
    const c = document.getElementById('stage'), g = c.getContext('2d');
    return new Promise(function (done) {
      const img = new Image();
      img.onload = function () {
        const w = c.width, h = c.height, bottom = h - Math.round(26 * h / c.clientHeight);      // 底部那一行是提示文字的地方
        const t = document.createElement('canvas'); t.width = w; t.height = h;
        const tg = t.getContext('2d'); tg.drawImage(img, 0, 0);
        const s = tg.getImageData(0, 0, w, h).data, a = s, b = g.getImageData(0, 0, w, bottom).data, T = 12 * 255;
        let bad = 0, solid = 0, strip = 0, i;
        for (i = 0; i < bottom * w * 4; i += 4) {
          if (a[i + 3] > 16) solid++;
          /* 比「预乘 alpha」之后的颜色（0..255）：半透明像素自己的颜色没意义（PNG 存一趟，alpha = 1 的深蓝和纯黑分不开）。
             留 12 级容差：GPU 画布和软件画布插值出来的边缘能差几个色阶，肉眼看不出来；换了一帧、挪了一个像素都远不止 */
          if (Math.abs(a[i] * a[i + 3] - b[i] * b[i + 3]) > T || Math.abs(a[i + 1] * a[i + 3] - b[i + 1] * b[i + 3]) > T ||
              Math.abs(a[i + 2] * a[i + 3] - b[i + 2] * b[i + 3]) > T || Math.abs(a[i + 3] - b[i + 3]) > 12) bad++;
        }
        for (i = 3 + bottom * w * 4; i < s.length; i += 4) if (s[i]) strip++;
        done({ size: [img.width, img.height], canvas: [w, h], bad, solid, total: w * bottom, strip });
      };
      img.onerror = function () { done(null); };
      img.src = url;
    });
  }, url);
  p = await open('#c=' + ORIG_HEX + '&p=' + encodeURIComponent('京A12345'));
  const stripBox = [0, VH - 26, VW, VH], hintBefore = await grab(p).count('a > 0', stripBox);
  const took0 = await api(p, () => Car360.API.shot());
  const hintAfter = await grab(p).count('a > 0', stripBox), firstShot = await pngInfo(p, await p.evaluate(() => window.__shot));
  await check('shot 只交车：底部那行提示不进快照（不然垫上去时这行字先冒出来再消失）；交完画面原样补回去，提示还在', async () => {
    assert.strictEqual(took0, true);
    assert(hintBefore > 0, '还没拖过车，画面底部本该有「左右拖动」提示');
    assert(firstShot, '快照的 PNG 解不开');
    assert.strictEqual(firstShot.strip, 0, `快照底部那一行有 ${firstShot.strip} 个像素：提示文字进了快照`);
    assert.strictEqual(hintAfter, hintBefore, `交之前底部那行 ${hintBefore} 个像素，交之后 ${hintAfter} 个`);
    return `底部那行：画面上 ${hintBefore} 像素，快照里 0；车占 ${(firstShot.solid / firstShot.total * 100).toFixed(0)}% 的画面`;
  });
  await drag(p, 70);                                      // 换个角度，顺手把「左右拖动」提示收掉
  await pinch(p, 60, 96, 40);
  await api(p, () => Car360.API.setColor('#a92327'));
  await api(p, () => Car360.API.setNight(true));
  await settle(p);
  const took = await api(p, () => Car360.API.shot());
  const s1 = await st(p), shots = (await evs(p)).filter((e) => e.startsWith('shot:')), meta = shots.length ? JSON.parse(shots[shots.length - 1].slice(5)) : null;
  await check('Car360.API.shot：交来一张 PNG，和当时的视角、车漆、车牌、昼夜', async () => {
    assert.strictEqual(took, true);
    assert(meta, '没有调 AndroidCar.onShot');
    assert.strictEqual(meta.frame, s1.frame); assert(near(meta.zoom, s1.zoom, 0.001), `zoom=${meta.zoom}`);
    assert(near(meta.ox, s1.ox, 0.01) && near(meta.oy, s1.oy, 0.01), `偏移 (${meta.ox}, ${meta.oy})`);
    assert.deepStrictEqual(meta.hit, s1.hit);
    assert.strictEqual(meta.color, '#a92327'); assert.deepStrictEqual(meta.plate, s1.plate); assert.strictEqual(meta.night, true);
    assert.strictEqual(shots.length, 2, '叫一次只交一次');
    const url = await p.evaluate(() => window.__shot);
    assert(/^data:image\/png;base64,/.test(url), String(url).slice(0, 40));
    return `PNG ${Math.round(url.length * 3 / 4 / 1024)} KB，车位 ${s1.size[0]}×${s1.size[1]}`;
  });
  /* 下次启动：原生层照 Prefs 拼启动参数（Prefs 里存的就是上一次停下来报的那份），车位上垫着快照所以再带 q=1 */
  const again = await open(meta ? `#c=${meta.color.slice(1)}&p=${encodeURIComponent(meta.plate.text)}&n=1&f=${s1.frame}&z=${s1.zoom}&x=${s1.ox}&y=${s1.oy}&q=1` : '#q=1');
  await check('快照和页面重新加载后画的头一帧看不出差别（垫着快照等页面就绪，换上车不跳）；底部那一行除外（重载后提示又从头显示）', async () => {
    const x = await pngInfo(again, await p.evaluate(() => window.__shot));
    assert(x, '快照的 PNG 解不开');
    assert.deepStrictEqual(x.size, x.canvas, `快照 ${x.size.join('×')}，画面 ${x.canvas.join('×')}`);
    assert(x.solid > x.total * 0.05, `快照里只有 ${x.solid} 个不透明像素，车没进去`);
    assert(x.bad <= x.solid * 0.002, `${x.bad} 个像素和页面画的头一帧对不上（车占 ${x.solid} 个像素）`);
    return `车占 ${(x.solid / x.total * 100).toFixed(0)}% 的画面，对不上的像素 ${x.bad} 个`;
  });
  await check('车正转着的时候留快照（甩了一下就切到别的 app）：停在正显示的那一帧上，报出去的视角就是这一帧 —— 快照和 Prefs 里的视角对得上', async () => {
    const v0 = (await views(p)).length;
    await flick(p, 90);                                    // 快甩，不等它停
    const took2 = await api(p, () => Car360.API.shot()), s2 = await st(p);
    await settle(p);
    const v = (await views(p)).slice(v0), last = v[v.length - 1];
    const m2 = JSON.parse((await evs(p)).filter((e) => e.startsWith('shot:')).pop().slice(5));
    assert.strictEqual(took2, true);
    assert.strictEqual(s2.moving, false, '留快照的时候车该已经停下');
    assert(v.length > 0, '没报视角');
    assert.deepStrictEqual([m2.frame, m2.zoom, m2.ox, m2.oy], [last.frame, last.zoom, last.ox, last.oy], '快照记的视角和这次报出去的不一样');
    assert.deepStrictEqual([last.frame, last.zoom, last.ox, last.oy], [s2.frame, s2.zoom, s2.ox, s2.oy], '报出去的不是画面上正显示的这一帧');
    return `停在第 ${s2.frame + 1} 帧`;
  });
  await again.close();
  await p.close();

  console.log('== 9. 昼夜 / 按需渲染 / 暂停 / 恢复 / 适配 ==');
  await api(page, () => Car360.API.resetView());
  await settle(page);
  await check('夜间整辆车压暗一点（透出深色卡片底），白天还原', async () => {
    await api(page, () => Car360.API.setNight(true)); await settle(page);
    const n = await grab(page).px(...at(PT.tyre));
    await api(page, () => Car360.API.setNight(false)); await settle(page);
    const d = await grab(page).px(...at(PT.tyre));
    assert(n[3] > 180 && n[3] < 235 && d[3] === 255, `夜间 alpha=${n[3]}，白天 alpha=${d[3]}`);
    return `不透明度 255 -> ${n[3]}`;
  }, FX);
  await settle(page);
  let d0 = (await st(page)).draws;
  await sleep(800);
  await check('画面静止时不渲染（空闲不占 CPU）', async () => assert.strictEqual((await st(page)).draws, d0));
  await flick(page, 90);
  await api(page, () => Car360.API.pause());            // 惯性跑到一半藏起来
  s = await st(page);
  await check('页面不可见（pause）：惯性、动画、渲染循环全停，之后也不再画', async () => {
    assert.strictEqual(s.paused, true); assert.strictEqual(s.moving, false); assert.strictEqual(s.raf, false);
    d0 = s.draws;
    await sleep(500);
    assert.strictEqual((await st(page)).draws, d0);
  });
  await api(page, () => Car360.API.setColor('#aeb7c0'));
  await check('pause 期间改了车色也不画', async () => assert.strictEqual((await st(page)).draws, d0));
  await api(page, () => Car360.API.resume());
  await settle(page);
  await check('恢复可见（resume）后接着画，期间的改动不丢', async () => {
    const x = await st(page);
    assert.strictEqual(x.paused, false); assert(x.draws > d0); assert.strictEqual(x.color, '#aeb7c0');
  });
  await check('cancelTouch：长按被判给卡片后，页面停掉这次拖动', async () => {
    await api(page, () => Car360.API.resetAngle());
    await settle(page);
    const want = (START + 2) % 36;
    await page.mouse.move(200, 60); await page.mouse.down(); await page.mouse.move(250, 60, { steps: 5 });   // 50 像素 = 2 帧
    assert.strictEqual((await st(page)).frame, want);
    await api(page, () => Car360.API.cancelTouch());
    await page.mouse.move(320, 60, { steps: 5 }); await page.mouse.up();
    await settle(page);
    assert.strictEqual((await st(page)).frame, want, '取消之后还在跟着手指转');
  });
  s = await st(page);
  await api(page, () => Car360.API.resetAngle());
  await settle(page);
  const r0 = s.rect;                                  // hit 是「占车位的比例」：先按当前车位换算回帧图上的比例
  const hit0 = s.hit.map((x, i) => (x * (i % 2 ? VH : VW) - r0[i % 2 ? 1 : 0]) / r0[i % 2 ? 3 : 2]);
  await page.setViewport({ width: 520, height: 560, deviceScaleFactor: 2, hasTouch: true });   // 设置页的大预览 + 高分屏
  await sleep(200);
  await settle(page);
  s = await st(page);
  im = grab(page);
  await check('换了大一点的车位、2 倍像素比：重新取景居中、像素比封顶 1.5、包围盒（比例）不变', async () => {
    assert.deepStrictEqual(s.size, [520, 560, 780, 840]);
    assert(near(s.rect[0] + s.rect[2] / 2, 260) && near(s.rect[1] + s.rect[3] / 2, 280), JSON.stringify(s.rect));
    // 车位的高宽比变了，帧图上下会留白：hit 是「占车位的比例」会跟着变，换算回帧图上的比例应当一点没变
    const inFrame = s.hit.map((x, i) => (x * (i % 2 ? 560 : 520) - s.rect[i % 2 ? 1 : 0]) / s.rect[i % 2 ? 3 : 2]);
    inFrame.forEach((x, i) => assert(near(x, hit0[i], 0.004), `换算回帧图后 hit[${i}]=${x.toFixed(4)}，换车位之前是 ${hit0[i]}`));
    assert(holds(s.hit, await im.bbox(), 780, 840), `hit=${s.hit} 车=${await im.bbox()}`);
    // 原生层只认页面报上来的包围盒：看车页借给设置页的大预览时车位就这么换大小，不补报的话车顶车底就按不到
    const v = (await views(page)).pop();
    assert(v && near(v.zoom, s.zoom, 0.001) && v.hit.every((x, i) => near(x, s.hit[i], 0.0006)), `换车位之后报上来的包围盒 ${JSON.stringify(v && v.hit)}，画面上实际是 ${s.hit}`);
    return `帧图 ${s.rect.map((v) => v.toFixed(0)).join(' × ')}，canvas ${s.size[2]}×${s.size[3]}`;
  });
  await shot(page, '07-preview-large.png');
  await page.setViewport({ width: VW, height: VH, deviceScaleFactor: 1, hasTouch: true });
  await sleep(200);
  await settle(page);
  await sheet(page);                                    // 总览图：09-sheet.png

  console.log('== 10. 缺东西的时候说实话（不拿假功能凑数） ==');
  if (!REAL) {
    { // 加载进度：把每张图的响应拖慢，趁还没加载完看一眼画面
      const slow = async (hash) => {
        const q = await newPage();
        await q.setRequestInterception(true);
        q.on('request', (rq) => setTimeout(() => rq.continue(), /\.(png|jpe?g|webp)$/i.test(rq.url()) ? 150 + Math.random() * 450 : 0));
        await q.goto(PAGE + 'index.html' + hash, { waitUntil: 'domcontentloaded' });
        await sleep(350);
        return q;
      };
      const q = await slow('');
      const mid = await st(q), g = grab(q);
      const bar = await g.count('a > 100', [VW * 0.2, VH - 5, VW * 0.8, VH - 3]), text = await g.count('a > 100', [0, VH - 14, VW, VH - 6]);
      await shot(q, '01-loading.png');
      await check('加载中显示进度：底部一条进度线 +「车图加载中 n/36」', () => {
        assert(mid.loaded > 0 && mid.loaded < 36, `取样时已加载 ${mid.loaded} 张`);
        assert.strictEqual(mid.ready, false);
        assert(bar > 0 && text > 0, `进度线 ${bar} 像素，文字 ${text} 像素`);
        return `取样时 ${mid.loaded}/36`;
      });
      await check('还没就绪的时候 shot 交不出东西（这时候存下来的只能是一张空图）', async () => {
        assert.strictEqual(await q.evaluate(() => Car360.API.shot()), false);
        assert.deepStrictEqual((await evs(q)).filter((e) => e.startsWith('shot:')), []);
      });
      await settle(q);
      await check('加载完成之前还不能转；加载完之后可以', async () => {
        assert.strictEqual((await st(q)).ready, true);
        await drag(q, 70);
        assert.strictEqual((await st(q)).frame, 3);
      });
      await q.close();
      { // 原生层在车位上垫着上次的快照（启动参数 q=1）：加载期间页面上什么都不画，不然进度线和字会压在快照上
        const w = await slow('#q=1');
        const m = await st(w), ink = await grab(w).count('a > 0');
        await check('垫着快照加载（q=1）：加载期间页面上一个像素都不画，就绪之后车照常画出来', async () => {
          assert(m.loaded > 0 && m.loaded < 36 && m.ready === false, `取样时已加载 ${m.loaded} 张`);
          assert.strictEqual(m.quiet, true);
          assert.strictEqual(ink, 0, `画面上有 ${ink} 个像素`);
          await settle(w);
          assert((await st(w)).ready && (await grab(w).count('a > 16')) > VW * VH * 0.05, '就绪之后车没画出来');
          return `取样时 ${m.loaded}/36，画面全透明`;
        });
        await w.close();
      }
    }
    p = await open('', 'nomask');
    await check('36 张车身遮罩一张都没有 -> 照样能看车，但明确警告「改色不可用」；设了车色也不进改色流程', async () => {
      assert((await evs(p)).includes('ready'));
      const w = (await warns(p)).join(' | ');
      assert(w.includes('车身遮罩缺 36 张') && w.includes('改色不可用'), w);
      await p.evaluate(() => Car360.API.setColor('#a92327'));
      await settle(p);
      const x = await st(p);
      assert.strictEqual(x.masks, 0); assert.strictEqual(x.painting, false); assert.strictEqual(x.repaints, 0);
      assert(x.notice.includes('车身遮罩不全') && x.notice.includes('改色暂不可用'), `画面上的说明：${x.notice}`);   // 点了颜色没变化时要说为什么
      close(await grab(p).px(...at(PT.bright)), paintAt(PT.bright[1]).map(Math.round), 3, '车身');   // 车还是原来的蓝色
      await p.close();
      return w;
    });
    p = await open('', 'mask35');
    await check('遮罩只缺 1 张 -> 同样不改色，警告里说清缺几张', async () => {
      const w = (await warns(p)).join(' | ');
      assert(w.includes('车身遮罩缺 1 张'), w);
      await p.evaluate(() => Car360.API.setColor('#a92327'));
      assert.strictEqual((await st(p)).painting, false);
      await p.close();
      return w;
    });
    p = await open('', 'noplate');
    await check('没有车牌坐标 -> 警告，不画车牌（不在整块区域上盖一个固定的牌）', async () => {
      assert((await evs(p)).includes('ready'));
      const w = (await warns(p)).join(' | ');
      assert(w.includes('车牌坐标') && w.includes('不画车牌'), w);
      assert.strictEqual((await st(p)).plates, 0);
      await p.close();
      return w;
    });
    p = await open('', 'few');
    await check('只有 35 张车图 -> onFail 说明差多少，不报就绪', async () => {
      const why = await failedWith(p);
      assert(why && why.includes('车图数量不对') && why.includes('35 张'), String(why));
      assert(!(await evs(p)).includes('ready'));
      await shot(p, '08-fail-few.png');
      await p.close();
      return why;
    });
    p = await open('', 'corrupt');
    await check('有一张图损坏 -> onFail 指出是哪张', async () => {
      const why = await failedWith(p);
      assert(why && why.includes('缺失或损坏') && why.includes('frame_010.png'), String(why));
      await p.close();
      return why;
    });
    p = await open('', 'noconfig');
    await check('没有帧图清单 -> onFail', async () => { const why = await failedWith(p); assert(why && why.includes('frames.json'), String(why)); await p.close(); return why; });
    p = await open('', 'dup');
    await check('第 5 帧和第 4 帧是同一张图 -> 照常可用，但警告「几乎是同一张图」', async () => {
      assert((await evs(p)).includes('ready'));
      const w = (await warns(p)).join(' | ');
      assert(w.includes('第 4 帧和第 5 帧几乎是同一张图'), w);
      await p.close();
      return w;
    });
    p = await open('', 'spin');
    await drag(p, 70);
    await check('帧图拍摄顺序相反时（frames.json 里 spin = -1）：右拖 = 上一帧；默认帧取 start', async () => {
      const x = await st(p);
      assert.strictEqual(x.frame, 6, `第 ${x.frame + 1} 帧`); assert.strictEqual(x.start, 9);
      await p.close();
    });
    p = await open('', 'sens');
    await drag(p, 70);
    await check('灵敏度可配置（sensitivity = 36）：同样的 70 像素转 6 帧', async () => {
      const x = await st(p);
      assert.strictEqual(x.sens, 36); assert.strictEqual(x.frame, 6, `第 ${x.frame + 1} 帧`);
      await p.close();
    });
    p = await open('', 'bounds');
    await settle(p);
    await check('清单里带了 bounds（素材工具 scan 写的车的包围盒）：直接用，不再把 36 帧逐帧解码读像素（车机上这一遍要好几秒）', async () => {
      const x = await st(p), hb = (await views(p))[0].hit;
      assert.strictEqual(x.preset, true); assert.deepStrictEqual(x.bounds, FX_BOUNDS);
      assert.strictEqual((await made(p)).canvas, 0, '还在现算包围盒（多建了一块取景取样的 canvas）');     // 没设车牌，牌面那块也还没建
      // 和页面自己现算出来的差不多，照样框住车
      first.hit.forEach((v, i) => assert(near(hb[i], v, 0.006), `hit[${i}] 清单里的是 ${hb[i]}，页面自己算的是 ${v}`));
      assert(holds(hb, await grab(p).bbox(), VW, VH), `hit=${hb} 车=${await grab(p).bbox()}`);
      await p.close();
      return `hit ${JSON.stringify(hb)}，页面一块 canvas 都没建`;
    }, FX);
    p = await open('', 'boundsbad');
    await settle(p);
    await check('清单里的 bounds 写坏了（四个数围不成一个框）：当没带，照旧现算', async () => {
      assert.strictEqual((await st(p)).preset, false);
      assert.strictEqual((await made(p)).canvas, 1, '现算包围盒的那块 canvas 没建');
      assert.deepStrictEqual((await views(p))[0].hit, first.hit);
      await p.close();
    }, FX);
    p = await open('', 'names');
    await check('文件名里的数字不补零（car1、car2 … car36）、清单是按字母序给的：页面按数字自然排序', async () => {
      const x = await st(p);
      assert.strictEqual(x.files[0], 'car1.png'); assert.strictEqual(x.files[1], 'car2.png'); assert.strictEqual(x.files[35], 'car36.png');
      assert.strictEqual(x.masks, 36, '遮罩没跟着帧图名走');
      assert.deepStrictEqual(await warns(p), []);
      await p.close();
    });
    for (const [ext, type, opaque] of [['jpg', 'JPG', true], ['webp', 'WEBP', false]]) {
      p = await open('', ext);
      await check(`${type} 帧图：能加载（遮罩还是 PNG）${opaque ? '；不透明的帧图整张都算「车」' : '；透明通道保留'}`, async () => {
        const x = await st(p), corner = await grab(p).px(3, 3);
        assert(x.ready && x.files[0] === 'frame_001.' + ext && x.masks === 36);
        if (opaque) { assert.deepStrictEqual(corner.slice(0, 3), [255, 255, 255]); assert.deepStrictEqual(x.hit, [0, 0, 1, 1]); }
        else assert.strictEqual(corner[3], 0);
        await p.close();
      }, FX);
    }
  } else {
    console.log('== 10. 真实素材清点 ==');
    p = await open('');
    const x = await st(p), w = await warns(p), mc = await made(p);
    for (const t of w) console.log('  页面警告：' + t);
    await p.close();
    await check('36 张帧图、36 张车身遮罩、车牌坐标都在，清单里带着车的包围盒（不用逐帧读像素），页面没有警告', () => {
      assert.strictEqual(x.frames, 36); assert.strictEqual(x.masks, 36, '车身遮罩不全'); assert(x.plates > 0, '没有任何一帧有车牌坐标');
      assert.strictEqual(x.preset, true, 'config/frames.json 里没有 bounds：跑一遍 python -I -X utf8 tools/car360_assets.py scan');
      assert.strictEqual(mc.canvas, 0, `页面建了 ${mc.canvas} 块 canvas（包围盒取自清单，这一页又没设车牌：一块都不用建）`);
      assert.deepStrictEqual(w, []);
      return `帧图 ${x.frames}，遮罩 ${x.masks}，有牌的帧 ${x.plates}，bounds ${JSON.stringify(x.bounds)}`;
    });
  }

  console.log('== 11. 控制台 ==');
  const bad = await logs(page);
  await check('正常加载的这一页从头到尾没有 JS 报错、没有警告', async () => assert.deepStrictEqual(bad, [], bad.slice(0, 3).join(' | ')));

  console.log('== 12. 释放 ==');
  const f2 = (await st(page)).draws;
  await page.evaluate(() => Car360.API.dispose());
  await check('dispose：canvas 从页面上摘掉，帧图、遮罩都丢掉，之后调什么都不再渲染、也交不出快照', async () => {
    assert.strictEqual(await page.evaluate(() => document.querySelectorAll('canvas').length), 0);
    const x = await st(page);
    assert.strictEqual(x.frames, 0); assert.strictEqual(x.masks, 0); assert.strictEqual(x.size[2], 0);
    await page.evaluate(() => { Car360.API.setColor('#FFFFFF'); Car360.API.resume(); Car360.API.resetView(); Car360.API.dispose(); window.__lateShot = Car360.API.shot(); });
    await sleep(400);
    assert.strictEqual((await st(page)).draws, f2);
    assert.strictEqual(await page.evaluate(() => window.__lateShot), false, '页面都不用了还交快照');
  });
  await page.close();
}

(async () => {
  fs.mkdirSync(OUT, { recursive: true });
  await new Promise((r) => server.listen(8766, '127.0.0.1', r));
  browser = await puppeteer.launch({ executablePath: BROWSER, headless: true, protocolTimeout: 30000, args: ['--hide-scrollbars'] });
  try {
    if (!REAL) {                                       // 先在一张白页里把测试帧图画出来（这张页面不拆 API）
      const tmp = await browser.newPage();
      const fx = await tmp.evaluate(drawFixtures);
      await tmp.close();
      PLATES = fx.plates;                              // 每帧 { front, rear }：四角坐标或 null
      writeFixtures(fx);
    }
    await main();
  } finally {
    await browser.close();
    server.close();
  }
  console.log(failed === 0 ? `\nALL PASS（${passed} 项通过${skipped ? `，${skipped} 项跳过` : ''}）` : `\n${failed} 项失败（共 ${passed + failed} 项）`);
  process.exit(failed === 0 ? 0 : 1);
})().catch((e) => { console.error('检查脚本自身出错:', e); process.exit(2); });
