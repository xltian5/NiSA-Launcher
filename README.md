<div align="center">

# NiSA 桌面

**为老车机而生的车机桌面 —— 约 1.6 MB（含 36 帧看车车图与遮罩），无 Gradle、无 AndroidX、无第三方依赖**

适配 HSAE NTDA3 平台车机（Android 4.4.3 / API 19 / armeabi-v7a / 1920×1080）的社区版 Launcher。
一颗 `HomeActivity` 同时注册 `HOME` 与 `LAUNCHER`，整个应用就是一棵手写 View 树。

[![License](https://img.shields.io/badge/license-GPL--3.0-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%204.4.3%20(API%2019)-green.svg)](#)
[![Size](https://img.shields.io/badge/APK-1.6MB-orange.svg)](#)
[![Deps](https://img.shields.io/badge/dependencies-0-brightgreen.svg)](#)

</div>

---

## 三套主页，每套都放得下一整块屏幕的信息

**左滑右滑，三种完全不同的信息密度** —— 不是换壁纸换配色，是三套从零设计的布局。
下面每张图都是真实运行时的"满配"状态：导航、车道、红绿灯、电子眼、音乐、歌词、天气全部同时在场。

### 卡片式 —— 全家福一屏看完

| <img src="docs/screenshots/home-cards-full.jpg" width="88%" /> |
|---|
| 导航悬浮卡（红灯 36 秒倒计时 + 左转 180m + 剩余 8.6km + 电子眼 340m 限速 60）叠在 5 车道推荐（蓝底白箭头 = 推荐第 3 道）与彩色路况条上；底部三卡 = 天气（9° 晴 南风 4-5 级）· 音乐（《夜空中最亮的星》曲名/进度/播放控制）· 应用快捷；顶栏时钟/日期/城市/导航中/WiFi/热点/蓝牙全量常驻 |

### 信息页 —— 大时钟坐镇，导航要素环绕

| <img src="docs/screenshots/home-info-full.jpg" width="88%" /> |
|---|
| 左上大时钟 + 天气（温度/风向/更新时间）；沿用同一套导航悬浮卡与车道面板布局；底部音乐条：曲名/歌手《逃跑计划》+ 当前行歌词"能否听清" + 上一首/播放/下一首 + 回家/公司快捷，导航中顶栏挂绿色「导航中」徽标 |

### 极简模式 —— 车模与导航各得其所

| <img src="docs/screenshots/home-minim-full.jpg" width="88%" /> |
|---|
| 三张全高竖卡：左卡 = 导航（左转 180 米后 + 5 车道推荐 + 红灯 35 秒 + 限速 60/实速 45/电子眼 340m + 剩余 8.6km 与路况条）；车模住在**弹性空档**里——车道/红绿灯/限速面板弹出时空档自动收缩、车模让位，**布局结构上不可能重叠**；右卡 = 蓝牙/USB/FM 三音源音乐面板 |

车位上是 **360° 拖动看车**（v1.0.4）：36 帧车图序列跑在车位里的一块透明 WebView 上，按住左右拖转车、松手带惯性，双指捏合或滚轮缩放，车漆和车牌在设置页改（见下面第 7 节）。36 张车图（透明底 WebP）、36 张车身遮罩和 30 帧车牌四角坐标都已入库并打进 APK；点开看真实看车页在电脑上的渲染（原车深蓝 / 红 / 珍珠白 / 绿牌，无头浏览器跑的就是 APK 里那份页面和素材）：

| <img src="docs/screenshots/car360-view.jpg" width="88%" /> |
|---|
| 左上：原车深蓝 `#293860` + 默认蓝牌「京A12345」；右上：改亮红；左下：珍珠白（逐帧遮罩混色，注意原车是深蓝，暗部会偏银灰）；右下：8 位新能源绿牌「粤B·123456」 |

极简页下面那张整页截图仍是 v1.0.3 的静态车模；app 启动时车位先垫上次留下的快照（不再先出低模、几秒后才跳成真车），第一次装上还没有快照时只有一行加载进度；没放车图（或页面 20 秒没就绪）时车位才退回低模车。

**夜呢？** 极简页整页换暗色皮肤，车模跟着压暗并**点亮车灯**，跟车灯信号自动走：

| <img src="docs/screenshots/home-minim-night.jpg" width="88%" /> |
|---|
| 夜间极简导航中：暗色纸底 + 尾灯亮起的车模 + 同一套满配导航卡 |

## 壁纸页：昼夜两套预设 + 自己的图片

顶栏相框图标进入。**昼间/夜间各一份壁纸槽**，互不打架：

| 预设渐变（昼 3 款 / 夜 2 款） | 内置文件选择器 |
|---|---|
| <img src="docs/screenshots/wallpaper-presets.jpg" width="88%" /> | ![](docs/screenshots/wallpaper-picker.jpg) |
| 点缩略图设为昼间，长按设为夜间；右上角「恢复默认」一键回退 | 自动扫描 U 盘/车机，150 张图缩略图直出；相册/相机/下载/存储根目录四个入口；多选后「加入壁纸列表」批量导入 |
| **我的图片**：导入本地化（存车机内部存储，拔 U 盘不影响）+ 缩略图 LRU 缓存 + 右上角 × 删除 | |

## 它到底特别在哪

### 1. 纯手写，一颗 APK 打天下
- **0 依赖**：API 19 + Dalvik 装不上 AndroidX / Gradle，于是 aapt2 → javac → d8 → zipalign → apksigner 一条 Gradle-free 构建链全部手搓（见 `tools/build_apk.ps1`）
- **约 440 KB** 的手写桌面代码：三主页 + 导航卡 + 音乐三音源 + 天气 + 壁纸管理 + 应用管理 + 设置；看车页（html + 5 个脚本）压缩后约 22 KB；36 帧车图（720×480 透明底 WebP）约 1.0 MB，36 张遮罩 PNG 约 0.2 MB，APK 约 1.6 MB
- `ScalingRoot` 把 1280×720 设计空间等比缩放到实屏（1920×1080 恰好 1.5×），一套代码多种分辨率

### 2. 图标运行时绘制，84 种车道状态零位图
车道箭头 / 环岛 / 罗盘 / 天气 / 转向图标全部运行时绘制——
`LanePainter`（84 种车道状态参数化拼装）、`RoundaboutPainter`（三点定圆拟合）、`Vec`（path→位图）三个绘制器取代位图槽位，
颜色随昼夜主题实时变，整个应用只保留 115 张必要的 PNG。极简页车位的**低模**也是同一个路子：`Car3D` 用约 100 个面拼一辆低模 SUV，正交投影 + 画家算法画出来，`tools/Car3DCheck.java` 在电脑上就能跑它自检（只需 JDK）。v1.0.4 起车位上住的是 36 帧看车页（见下面第 7 节），低模只做它的后备：看车页起不来（素材缺失、页面 20 秒没就绪）时才顶上。

### 3. 音乐三音源仲裁
蓝牙 A2DP + USB 音乐 + FM 收音三路并存：歌名/歌手/进度/上一下一曲三槽同时持有，
按音源优先级仲裁显示，切源不串台——歌词逐行刷新（见上面信息页与卡片页截图）。

### 4. 导航数据全部来自真实协议
解析高德车机版**标准协议广播**（10001 引导 / 13012 车道 / 13011 路况与电子眼 / 60073 红绿灯），
与高德车机版的交互只依赖其公开协议；车机服务经平台公开 binder 服务名互操作。
**不包含、不分发任何厂商 SDK 或固件文件**（详见 [NOTICE](NOTICE)）。

`tools/demo_broadcast.py` 把这套协议做成了演示注入器——22 个场景（转向/环岛/车道/红灯/电子眼/路况/巡航/音乐）
adb 一条命令注入，**不连车机也能看到完整导航 UI**：

```bash
python tools/demo_broadcast.py 全要素    # 中文场景名直接可用
```

### 5. 设置也有面子

| 颜色自定义 |
|---|
| <img src="docs/screenshots/settings-colors.jpg" width="88%" /> |
| 10 槽位 × 27 色板，昼/夜两套独立配置；桌面开关（导航时压暗壁纸 / 卡片页·信息页显示导航信息）+ 车模 + 飞行日志 + 天气城市，全在这一页 |

「车模」点开是全屏编辑浮层，三栏：左边是同一套看车页的大预览（能拖、能缩放），中间车漆（深蓝（出厂原车色）/ 珍珠白 / 亮黑 / 银灰 / 红 / 棕金属漆六个预设 + HEX 键盘、RGB 滑杆自定义），右边应用内车牌键盘（先选省份，最多 8 位：7 位蓝牌，8 位新能源绿牌）和牌面的底色、文字色。改了立即保存并推给看车页。浮层里的大预览不另外加载：打开时把极简导航卡上那块已经加载好的看车页借过来显示（同一块页面搬个家，`Car3DHost.lend` / `adoptFrom`，关掉还回去），所以一打开就是真车、角度车漆车牌都和主页卡片上的一致；主页的页面还没就绪时才自己加载，这期间不拿低模垫着，只显示加载进度。

### 6. 功能细到你想不到
| | |
|---|---|
| **天气** | 高德官网免 key 接口：GPS/IP 定位 → 逆地理 → 实时天气 + 风力，30 分钟自动刷新 |
| **昼夜切换** | 车灯信号(ILL)优先 → 设置轮询 → 时间兜底，顶栏太阳/月亮一键翻转 |
| **应用页** | PackageManager 动态查询 + 安装/卸载/更新广播实时同步 + 长按卸载 + 搜索过滤 |
| **保活** | 前台服务防低内存车机 LMK 杀桌面；后台数据层照收，回前台全量刷新 |
| **飞行日志** | 可开关，写 /sdcard/nisalog/，14 天自动清理，U 盘可读 |
| **防误触** | 应用卡内滑动选应用不翻页；滑到尽头继续同向滑才翻页——两个动作不打架 |
| **看车** | 极简导航卡上的 36 帧 360° 看车：按住拖动转车、松手带惯性，滚轮 / 双指缩放，左下角「复位」「车色」两枚芯片；逐帧遮罩局部改色、逐帧透视车牌；当前帧、缩放、放大后拖到的位置、车色、车牌重启保留，启动时先垫上次的快照（不闪低模）；素材缺失或页面起不来时自动退回低模车 |

### 7. 36 帧看车：拖动转车、逐帧遮罩改色、逐帧车牌

| | |
|---|---|
| 页面 | `launcher/app/src/main/assets/car360/`：`index.html` + `css/viewer.css` + `js/viewer.js`（预加载、素材自检、切帧、惯性、缩放、复位、夜间、快照）/ `gesture.js`（鼠标、滚轮、单指、双指）/ `color.js`（逐帧遮罩混色）/ `plate.js`（车牌四边形仿射）/ `storage.js`（启动参数、无桥时本地存储）。按目标 WebView（Android 4.4.3 自带的 Chromium 33）写：ES5，不依赖 PointerEvent / touch-action；只在拖动、惯性、改参数时重绘，页面隐藏时停惯性。车的包围盒取自清单里的 `bounds`（`car360_assets.py scan` 离线算好），页面不再把 36 帧逐帧解码读像素 —— 那一遍在车机上要好几秒，是首屏慢的大头 |
| 素材 | `images/frame_001.webp … frame_036.webp`（720×480 透明底，文件名按 `config/frames.json` 的 `files` 映射，页面再自然排序一次；也可 jpg / png）、`images/masks/frame_001_mask.png … frame_036_mask.png`（360×240，相对车体覆盖 28%–40%）、`config/frames.json`（`count: 36, spin: 1, start: 27, paint: "#293860", sensitivity: 18, bounds: [0.074, 0.226, 0.924, 0.770], files: …`，`bounds` 是 36 帧合起来车的包围盒，占帧图宽高的比例）、`config/plate-positions.json`（`order: [tl,tr,br,bl]`，每帧 `front / rear` 四角归一化坐标或 `null`；前牌在帧 1–4、26–36，后牌在帧 8–22，共 30 帧有牌，6 帧看不到牌写 `null`）。全部已入库并打进 APK |
| 改色 | 不是 CSS filter：逐帧遮罩只有 alpha 有意义，只在遮罩盖住的像素上按原图亮度换色相——暗于原车色的按 `sqrt(亮度 / 原车色亮度)` 取目标色（开平方提亮暗部，否则深蓝原车的阴影漆面改白 / 银会发炭灰），亮于原车色的朝白挪；玻璃 / 轮胎 / 轮毂 / 灯 / 格栅 / 镀铬 / 车牌 / 背景由遮罩排除；缺任何一张遮罩就不改色并提示；和原车色只差几级的颜色不进改色流程 |
| 车牌 | 每帧按自己的四角坐标画，看不到的帧不画（牌面侧过来整块窄于约 4 个 CSS 像素才不画）；牌面竖切 16 条仿射拼成四边形，颜色、文字、底色随视角变化；文字、底色、文字色可改（默认蓝牌，8 位新能源默认绿牌），空文字不出牌。原图里车头 / 车尾自带一块黄色牌，默认车牌会盖在它上面 |
| 接入 | `ui/minim/Car360Web.java`（透明 WebView，只占车位那块空档；页面、脚本、图片、配置都由 `shouldInterceptRequest` 从 assets 里读，不出网；主文档 `index.html` 由 Java 读出来、把启动参数装进页面里的占位 `window.__CAR360_START__=""`，用 `loadDataWithBaseURL(虚拟地址)` 装载 —— KitKat 上主文档请求不保证走拦截，子资源一定会；Java → JS 用 `evaluateJavascript`，JS → Java 用 `addJavascriptInterface` 的 `AndroidCar`）、`Car3DHost.java`（三层：低模只在看车页起不来时出来；启动时垫上次的快照 `files/car360-shot.png` + `car360-shot.json`，和现在的车色 / 车牌 / 昼夜 / 视角逐项相等、像素数正好等于车位才垫，页面就绪 300 毫秒后撤掉；页面报就绪才放出两枚芯片，并把 Prefs 里的车漆 / 车牌 / 昼夜再推一遍；设置页大预览用的也是它，看车页在主页卡片和它之间借进借出）、`Car3D.java`（低模 + `startHash` 启动参数 + `injectStart`）、`Prefs.java`（保存） |
| 启动参数 | 格式 `#c=<车色 rrggbb>&p=<URL 编码车牌>[&pb=<底色>][&pf=<字色>][&n=1 夜间][&f=<帧号>&z=<缩放>&x=<横向偏移>&y=<纵向偏移>][&q=1]`；原生层按 `index.html` 里占位的**原文**找到位置、换成参数（`Car3D.injectStart`，不按标签名找：标签名在文件开头的注释里也会出现，v1.0.4 真机上就因此把参数插进了注释，保存的车牌 / 车色 / 视角没恢复）；桌面调试时写地址栏 hash 也行；`f`、`z` 成对出现才恢复上次视角；`q=1` = 车位上垫着快照，加载期间不画进度 |
| 快照 | 看车页冷启动要一两秒，这期间车位上垫上次留下的那一张。页面就绪 800 毫秒后、以及每次进后台之前（`Car360Web.pauseAll`），原生层调 `Car360.API.shot()`：页面交出一张 PNG（只有车，底部的提示不进快照）和当时的帧号 / 缩放 / 偏移 / 车漆 / 车牌 / 昼夜（`AndroidCar.onShot` → `Car3DHost.Shot`，先写临时文件再改名）。车正转着时先停在正显示的那一帧、按它报视角，所以快照和 Prefs 里的视角永远是同一回事。下次启动第一帧就垫上它，看车页静默加载，就绪后撤掉 —— 换上看不出来 |
| 保存 | 当前帧号、缩放、放大后拖到的位置（`carFrame` / `carZoom` / `carPanX` / `carPanY`）、车色、车牌文字 / 底色 / 字色、开关都在 `Prefs`（SharedPreferences），重新进主页恢复 |
| 操作 | 按住左右拖动转车（移过 1/18 屏宽换 1 帧，松手带惯性减速）；滚轮或双指缩放 1–3 倍（以指针 / 双指中点为中心）；左下角「复位」= 角度和缩放回默认，「车色」= 打开设置里的车模编辑浮层；车外的触摸照常给原生控件 |

**页面起不来时**：车位上退回低模车，并在车位左上角写一行「看车页不可用：<原因>（点这里重试）」—— 原因包括 WebView 建不起来、assets 缺文件、`config/frames.json` 读不到（带 HTTP 状态）、脚本出错（`window.onerror` 立即上报）、20 秒没报就绪等；完整原因同时写进 logcat（tag `Car360` / `Car3D`）。看车页搬家（借给设置页大预览、还回来、昼夜切换换卡片）之后 3 秒没回应的，不算素材问题：丢掉这块自动重新加载，不用人点。想直接只看低模：

```sh
adb shell am start -n io.github.ybshayu.ns/.HomeActivity --ez car3dOff true      # 再传 false 恢复
```

**这批素材的来历**（源图在 `D:\androidWork\Pic`，36 张 `*~1200x0.webp`，1200×800 透明底，同一辆深蓝色 SUV 绕车每 10° 一张）：

- 文件名是哈希、顺序是乱的：用 96×64 缩图两两算距离矩阵，最近邻 + 2-opt 求最短闭环，恢复出顺时针绕车一圈的 10° 步进顺序，再按顺序复制成 `frame_001 … frame_036` 并 `import`（缩到 720×480 转 WebP）；原文件 → 帧号的对应表在 `tools/car360_order_map.txt`
- `scan --start 27` 估出原车色 `#293860`、`spin = 1`（向右拖 = 下一帧，和拍摄顺序一致），默认停在第 28 帧（`start: 27`，前脸 + 左侧 3/4 视角）；`Car3D.DEFAULT_BODY / PAINTS[0]`、`viewer.js` 的 `DEFAULT_PAINT`、`Prefs` 的默认车牌 hash 都跟着改成 `#293860`
- 遮罩 `masks` 按原车色色相自动分割（只留和车身相连的大块，小连通块阈值 0.5%，否则保险杠阴影漆面会被漏掉）；每帧剩余未盖住的蓝色边缘碎点约 80–300 个
- 车牌四角从原图那块黄色「懂车帝」牌自动定位（黄色阈值 + 最大连通域 + 凸包上最大面积四边形，脚本 `tools/car360_plates.py`），写进 `config/plate-positions.json`；不正可再用标注工具微调

**换一批车图时的步骤**（把 36 张绕车图按顺序命名后放进一个目录，自然排序后就是绕车一圈的顺序；顺序不对先用上面的距离矩阵办法重排）：

```sh
# 1. 导入：自然排序、校验数量 / 损坏 / 比例，统一命名 frame_001…frame_036，写清单，查重、估原车色、出拼图
python -I -X utf8 tools/car360_assets.py import D:\androidWork\Pic
# 2. 按估出的原车色自动分割车身漆面遮罩（不准就加 --paint rrggbb）
python -I -X utf8 tools/car360_assets.py masks
# 3. 看 _scratch/car360-scan.png（拼图）和 _scratch/car360-masks.png（红色 = 会被改色）：
#    浏览器打开 tools/car360_annotator.html，点「打开素材目录」选 launcher/app/src/main/assets/car360，
#    车牌页逐帧拖前 / 后牌四角（看不到的帧留空），遮罩页用笔刷补 / 擦，保存直接写回目录
# 4. 复核并清点
python -I -X utf8 tools/car360_assets.py check
# 5. scan 提示清单里的原车色和 Car3D.DEFAULT_BODY 对不上时，把 Car3D.java 的 DEFAULT_BODY 和 PAINTS[0] 改成估出的原车色
```

`car360_assets.py` 的自动分割只适合有彩度的原车色（白、灰、黑车对不上色相，遮罩用 `car360_annotator.html` 手涂，或从上一帧「沿用」再改）；帧图建议用透明背景的 PNG / WebP，不透明底图的背景也会进候选，靠「只留和车漆同色相连的大块」剔掉，漏了就手擦。`python -I -X utf8 tools/car360_assets.py selftest` 用合成车图把这五步和输出格式走一遍。

**页面这一层的检查**（合成帧图 + 无头浏览器，页面加载前拆掉 Chromium 33 没有的 API）：

```sh
npm install --prefix tools --ignore-scripts puppeteer-core acorn
node tools/check_car360.js launcher/app/src/main/assets/car360 _scratch/car360-check            # 合成帧图，108 项断言（含「原生层装进占位」的启动方式、快照与重载后头一帧逐像素比对）
node tools/check_car360.js launcher/app/src/main/assets/car360 _scratch/car360-real-check --real # 入库的真实 36 帧，71 项通过（20 项只适用于合成帧图，跳过）
node tools/check_annotator.js                                                                    # 标注工具冒烟检查
javac -encoding UTF-8 -d _scratch/car3d launcher/app/src/main/java/io/github/ybshayu/ns/ui/minim/Car3D.java
java -Dfile.encoding=UTF-8 -cp _scratch/car3d tools/Car3DCheck.java                               # 低模光栅 + 启动参数 + 快照和视角的比对
```

**还没做的**：自动化检查只覆盖网页这一层。WebView 接入、透明叠加后卡片底色透不透得出来、触摸从原生转给页面、逐像素改色在 i.MX6 上的耗时、36 帧解码内存、SharedPreferences 落盘，都要在车机上验收，目前没有真机截图和实测数据。启动快照同理：快照换成看车页的那一下看不看得出、进后台时快照存没存上（`files/car360-shot.png` / `.json`）、`toDataURL` 在 i.MX6 上的耗时，都只有电脑上的检查。

动态壁纸使用和验证见 [动态壁纸说明](docs/dynamic-wallpaper.md)。本次基于 GitHub v1.0.2 / c3a98c1 整合。

## 构建

```cmd
build.cmd
```

- 需要 Android SDK（build-tools **30.0.3**、platforms/**android-19**）与 JDK 8+（JDK 17 可用），
  路径用 `-SDKPath` / `-JDKPath` 参数或 `ANDROID_SDK` / `JAVA_HOME` 环境变量传入
- 首次构建自动生成 debug 签名密钥（`launcher\keystore\`，**不入库**）；平台密钥用 `-KeyDir` 指定
- 产物：`launcher\build\out\NisaLauncher_v<版本>.apk`

## 目录

```
├── launcher/            工程本体(app/src/main/{java,res})
│   └── app/src/main/assets/car360/  36 帧看车页：页面、36 张车图（images/）、36 张遮罩（images/masks/）、config/（frames.json、plate-positions.json）
├── docs/screenshots/    README 截图
├── tools/               Gradle-free 构建链 + 演示数据注入器(demo_broadcast.py) + 低模自检(Car3DCheck.java)
│                        + 看车页素材工具(car360_assets.py、car360_annotator.html、car360_plates.py、car360_order_map.txt)
│                        + 看车页 / 标注工具的检查(check_car360.js、check_annotator.js)
├── build.cmd / build.ps1 / release.ps1   一键构建与发布
├── CHANGELOG.md         更新记录
├── LICENSE              GPL-3.0
└── NOTICE               声明文件
```

## 兼容性

| 项目 | 说明 |
|---|---|
| 目标平台 | HSAE NTDA3 车机（Android 4.4.3，API 19，armeabi-v7a，1920×1080） |
| 竖屏手机 | 可装可跑，UI 强制横屏 |
| 其它车机 | 理论上 Android 4.1+ 可跑，车机相关功能（车灯信号/车辆数据/空调）依赖对应平台服务 |
| 36 帧看车 | 有 WebView 的 Android 4.1+ 即可（不用 WebGL）；素材缺失或页面 20 秒没就绪时车位自动退回低模车，其它功能不受影响 |

## 免责声明

本项目仅供学习与个人研究使用，按"现状"提供，不含任何保修。请勿在驾驶中操作或调试；
因安装、使用本软件造成的任何车辆功能异常或损失由使用者自行承担。本项目为非官方社区
作品，与东风日产、HSAE、高德等公司无任何隶属或合作关系；NISSAN、QASHQAI、逍客及相关
商标归其权利人所有，项目中出现仅用于描述设备兼容性。

## 许可证

[GPL-3.0](LICENSE)
