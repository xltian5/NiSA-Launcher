#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""36 帧看车（launcher/app/src/main/assets/car360）的素材工具，只用 Pillow（Anaconda 自带），不用 numpy。

    python -I -X utf8 tools/car360_assets.py import <放 36 张车图的目录> [--max-width 720] [--spin 1] [--start 0]
    python -I -X utf8 tools/car360_assets.py scan  [--spin 1|-1] [--start 帧号] [--paint rrggbb]
    python -I -X utf8 tools/car360_assets.py masks [--paint rrggbb] [--mask-scale 0.5] [--hue 20] [--sat 0.3] [--close 11]
    python -I -X utf8 tools/car360_assets.py check
    python -I -X utf8 tools/car360_assets.py selftest

  import  自然排序、查齐 36 张、等比缩到不超过 --max-width 宽，存成 images/frame_001.<ext> …，接着自动 scan
  scan    缺失 / 重复 / 损坏 / 尺寸不一致 / 方向连不连续；估原车色；写 config/frames.json（含车的包围盒 bounds：页面直接用，不再逐帧读像素现算）；出拼图 _scratch/car360-scan.png
  masks   按原车色自动分割车身漆面，出 images/masks/frame_001_mask.png …；出复查叠图 _scratch/car360-masks.png
  check   清点素材，缺什么列什么（有缺时退出码 1）
车图是外面来的文件：一律带 -I 跑（不从当前目录加载任何模块），目录当参数传。

自动分割只认「有彩度的原车色」（蓝、红、绿……）：按色相圈出车漆，开运算去零星小点，闭运算补门缝和把手，
只留连成片的部分，再挖掉车牌位。原车色接近黑 / 白 / 灰的，或者分割结果不对的，用 tools/car360_annotator.html 手画。
masks 出来的叠图一定要看一遍：遮罩多盖了（玻璃、轮胎被改色）或少盖了（车身上留着原来的颜色）都要改。"""
import argparse
import contextlib
import io
import json
import math
import os
import re
import shutil
import sys
import tempfile

from PIL import Image, ImageChops, ImageDraw, ImageFilter

Image.MAX_IMAGE_PIXELS = 200 * 1000 * 1000        # 默认的解压炸弹上限会拦住大图；车图再大也到不了这个数
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, 'launcher', 'app', 'src', 'main', 'assets', 'car360')
SCRATCH = os.path.join(ROOT, '_scratch')
CAR3D_JAVA = os.path.join(ROOT, 'launcher', 'app', 'src', 'main', 'java', 'io', 'github', 'ybshayu', 'ns', 'ui', 'minim', 'Car3D.java')
N = 36
EXT = ('.jpg', '.jpeg', '.png', '.webp')
LANCZOS = getattr(Image, 'Resampling', Image).LANCZOS
BOX = getattr(Image, 'Resampling', Image).BOX
GREY = (150, 152, 156)                            # 帧图透明的地方，在拼图 / 叠图里垫这个色


# ---------------- 小工具 ----------------

def natural(name):
    """文件名的自然排序：frame_2 排在 frame_10 前面。"""
    return tuple(int(t) if t.isdigit() else t for t in re.split(r'(\d+)', name.lower()))


def die(msg):
    print('× ' + msg)
    sys.exit(1)


def rel(path):
    return os.path.relpath(path, ROOT).replace(os.sep, '/')


def load(path):
    """打开并完整解码一张图；坏图抛异常。"""
    im = Image.open(path)
    im.load()
    return im


def has_alpha(im):
    return im.mode in ('RGBA', 'LA') or (im.mode == 'P' and 'transparency' in im.info)


def flat(im):
    """RGB，透明的地方垫灰色（比较两帧时不让透明像素里藏着的颜色捣乱）。"""
    im = im.convert('RGBA')
    return Image.alpha_composite(Image.new('RGBA', im.size, GREY + (255,)), im).convert('RGB')


def thr(t):
    """point() 用的阈值表：>= t 的变 255，其余 0。"""
    return [255 if x >= t else 0 for x in range(256)]


def hexrgb(s):
    """'rrggbb' / '#rrggbb' -> (r, g, b)；不是六位十六进制返回 None。"""
    s = str(s or '').lstrip('#')
    if not re.fullmatch(r'[0-9a-fA-F]{6}', s):
        return None
    return tuple(int(s[i:i + 2], 16) for i in (0, 2, 4))


def tohex(rgb):
    return '#%02x%02x%02x' % tuple(rgb)


def brief(names):
    return '、'.join(names[:6]) + (' 等 %d 个' % len(names) if len(names) > 6 else '')


def stem(file):
    return re.sub(r'\.[^.]+$', '', file)


def images_dir(assets):
    return os.path.join(assets, 'images')


def config_path(assets, name='frames.json'):
    return os.path.join(assets, 'config', name)


def read_json(path):
    if not os.path.exists(path):
        return None
    with open(path, encoding='utf-8') as f:
        return json.load(f)


def read_config(assets):
    try:
        cfg = read_json(config_path(assets)) or {}
    except ValueError:
        print('！config/frames.json 不是合法的 JSON，按没有清单处理')
        cfg = {}
    return cfg if isinstance(cfg, dict) else {}


def frame_files(assets, cfg):
    """帧图文件名：有清单按清单，没清单按自然排序数 images/ 里的图。"""
    files = cfg.get('files')
    if not isinstance(files, list) or not files:
        d = images_dir(assets)
        files = [f for f in sorted(os.listdir(d), key=natural) if f.lower().endswith(EXT)] if os.path.isdir(d) else []
    return [str(f) for f in files]


def write_config(assets, files, spin, start, paint, sensitivity=18, bounds=None):
    os.makedirs(os.path.dirname(config_path(assets)), exist_ok=True)
    cfg = {'count': N, 'spin': spin, 'start': start, 'paint': paint or '', 'sensitivity': sensitivity}
    if bounds:
        cfg['bounds'] = bounds
    cfg['files'] = files
    with open(config_path(assets), 'w', encoding='utf-8') as f:
        json.dump(cfg, f, ensure_ascii=False, indent=1)
    return cfg


def frame_bounds(frames):
    """车的包围盒 [x0, y0, x1, y1]（占帧图宽高的比例）：36 帧里不透明像素（alpha > 16）的并集，再向外放两格 ——
    「两格」是 256 宽缩图上两格折算回原图的像素。以前由页面自己算（analyze()：36 帧逐帧解码读像素），
    车机上要好几秒才放开手势；写进清单后页面直接用，不再算。
    有不透明的帧（白底 JPG）时整张图都算车；一张不透明像素都没有也返回整张。"""
    x0 = y0 = 1 << 30
    x1 = y1 = -1
    for im in frames:
        b = im.convert('RGBA').getchannel('A').point(thr(17)).getbbox()     # 不含右 / 下边
        if b:
            x0, y0, x1, y1 = min(x0, b[0]), min(y0, b[1]), max(x1, b[2] - 1), max(y1, b[3] - 1)
    w, h = frames[0].size
    if x1 < 0:
        return [0, 0, 1, 1]
    aw = min(w, 256)
    ah = max(1, int(round(h * aw / float(w))))
    px, py = 2.0 * w / aw, 2.0 * h / ah
    return [round(max(0.0, x0 - px) / w, 5), round(max(0.0, y0 - py) / h, 5),
            round(min(float(w), x1 + 1 + px) / w, 5), round(min(float(h), y1 + 1 + py) / h, 5)]


def mask_files(assets, files):
    return [os.path.join(images_dir(assets), 'masks', stem(f) + '_mask.png') for f in files]


def load_frames(assets, files):
    """按清单读 36 张；缺失、损坏、数量不对都直接报错退出。"""
    missing = [f for f in files if not os.path.exists(os.path.join(images_dir(assets), f))]
    if missing:
        die('帧图缺 %d 张：%s' % (len(missing), brief(missing)))
    frames, bad = [], []
    for f in files:
        try:
            frames.append(load(os.path.join(images_dir(assets), f)))
        except Exception as e:                    # Pillow 对坏图抛的异常五花八门
            bad.append('%s（%s）' % (f, str(e)[:40]))
    if bad:
        die('帧图损坏、打不开 %d 张：%s' % (len(bad), brief(bad)))
    if len(frames) != N:
        die('帧图 %d 张，不是 %d 张' % (len(frames), N))
    return frames


def thumb(im, width=64):
    """64 像素宽的缩略图，返回像素表（比较两帧用）。"""
    t = flat(im).resize((width, max(1, round(width * im.size[1] / im.size[0]))), BOX)
    return list(t.getdata())


def mad(a, b):
    """两张缩略图的平均差（0..255，每个通道）。"""
    return sum(abs(x[0] - y[0]) + abs(x[1] - y[1]) + abs(x[2] - y[2]) for x, y in zip(a, b)) / (3.0 * len(a))


def tile(im, index, width=240):
    """拼图里的一格：垫灰底、缩到 width 宽、左上角写帧号（从 1 数）。"""
    t = flat(im)
    t = t.resize((width, max(1, round(width * t.size[1] / t.size[0]))), LANCZOS)
    ImageDraw.Draw(t).text((6, 4), str(index + 1), fill=(255, 255, 255))
    return t


def sheet(tiles, path, cols=6):
    tw, th = tiles[0].size
    out = Image.new('RGB', (cols * tw, -(-len(tiles) // cols) * th), (38, 42, 50))
    for i, t in enumerate(tiles):
        out.paste(t, ((i % cols) * tw, (i // cols) * th))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    out.save(path)
    return path


def java_paint():
    """Car3D.java 里现在的出厂车色，报给人看（要和清单里的原车色对得上）。"""
    try:
        with open(CAR3D_JAVA, encoding='utf-8') as f:
            m = re.search(r'DEFAULT_BODY = 0xFF([0-9A-Fa-f]{6})', f.read())
    except OSError:
        return None
    return '#' + m.group(1).lower() if m else None


# ---------------- 素材检查 ----------------

def frame_problems(frames):
    """尺寸不一致、重复、方向不连续（相邻两帧的变化忽然比别处大很多，含最后一帧接第一帧）。

    重复只认真重复：相邻两帧几乎一样；不相邻的两帧要完全一样才算 —— 从左右对称的方向拍过去，车本来就几乎一样，
    隔着几帧相比会满屏误报（正侧面附近尤其如此）。"""
    out = []
    odd = ['第 %d 帧 %dx%d' % (i + 1, im.size[0], im.size[1]) for i, im in enumerate(frames) if im.size != frames[0].size]
    if odd:
        out.append('尺寸和第 1 帧（%dx%d）不一样，页面上会被拉伸：%s' % (frames[0].size[0], frames[0].size[1], brief(odd)))
    t = [thumb(im) for im in frames]
    d = [mad(t[i], t[(i + 1) % N]) for i in range(N)]       # d[i]：第 i 帧到下一帧的差
    med = sorted(d)[N // 2]
    if med < 1.0:
        out.append('36 帧几乎没有变化（相邻两帧平均差 %.2f）：像是同一张图用了 36 次' % med)
    for i in range(N):
        if d[i] < 1.0:
            out.append('第 %d 帧和第 %d 帧几乎是同一张图（平均差 %.2f）' % (i + 1, (i + 1) % N + 1, d[i]))
    for i in range(N):
        for j in range(i + 2, N):
            if mad(t[i], t[j]) < 0.05:               # 同一张图拷了两份
                out.append('第 %d 帧和第 %d 帧是同一张图' % (i + 1, j + 1))
    for i in range(N):
        if d[i] > 8 and d[i] > med * 3:
            out.append('第 %d 帧到第 %d 帧的变化太大（差 %.1f，别处一般 %.1f）：车辆方向可能不连续，或者顺序排错了'
                       % (i + 1, (i + 1) % N + 1, d[i], med))
    return out


def guess_paint(frames):
    """没有遮罩时估原车色：每 3 帧取一帧，找「有彩度、不太暗」的像素里最常见的色相，取这些像素的平均色。估不出返回 None。"""
    hues = [[] for _ in range(16)]
    for im in frames[::3]:
        t = flat(im)
        rgb = t.resize((96, max(1, round(96 * im.size[1] / im.size[0]))), BOX)
        for (h, s, v), c in zip(rgb.convert('HSV').getdata(), rgb.getdata()):
            if s >= 70 and v >= 50:
                hues[h * 16 // 256].append(c)
    best = max(range(16), key=lambda k: len(hues[k]))
    picked = hues[best] + hues[(best + 1) % 16] + hues[(best - 1) % 16]
    if len(picked) < 500:
        return None
    return tuple(sum(c[i] for c in picked) // len(picked) for i in range(3))


def paint_from_masks(frames, masks):
    """遮罩齐全时：遮罩盖住的像素的平均色就是原车色（比 guess_paint 准）。"""
    rs = gs = bs = total = 0
    for im, path in zip(frames, masks):
        rgb = flat(im).resize((96, max(1, round(96 * im.size[1] / im.size[0]))), BOX)
        for c, m in zip(rgb.getdata(), load(path).getchannel('A').resize(rgb.size, BOX).getdata()):
            if m > 200:
                rs += c[0]
                gs += c[1]
                bs += c[2]
                total += 1
    return (rs // total, gs // total, bs // total) if total else None


# ---------------- import ----------------

def cmd_import(a):
    if not os.path.isdir(a.src):
        die('不是目录：' + a.src)
    files = [f for f in sorted(os.listdir(a.src), key=natural)
             if f.lower().endswith(EXT) and os.path.isfile(os.path.join(a.src, f))]
    if len(files) != N:
        die('%s 里有 %d 张图（jpg / jpeg / png / webp），不是 %d 张：%s' % (a.src, len(files), N, brief(files)))
    imgs, bad = [], []
    for f in files:
        try:
            imgs.append((f, load(os.path.join(a.src, f))))
        except Exception as e:
            bad.append('%s（%s）' % (f, str(e)[:40]))
    if bad:
        die('打不开（损坏或不是图片）%d 张：%s' % (len(bad), brief(bad)))
    w0, h0 = imgs[0][1].size
    ratio = w0 / float(h0)
    odd = ['第 %d 帧 %dx%d' % (i + 1, im.size[0], im.size[1]) for i, (f, im) in enumerate(imgs)
           if abs(im.size[0] / float(im.size[1]) - ratio) > ratio * 0.015]
    if odd:
        die('长宽比和第 1 帧（%dx%d）差得太多，放进同一个画面会变形：%s' % (w0, h0, brief(odd)))
    k = min(1.0, a.max_width / float(w0))
    size = (max(1, round(w0 * k)), max(1, round(h0 * k)))
    out = images_dir(a.dir)
    os.makedirs(out, exist_ok=True)
    old = [f for f in os.listdir(out) if re.fullmatch(r'frame_\d+\.\w+', f)]      # 上一次导入的帧图；遮罩在 images/masks/，不动
    names, to_jpg, total = [], 0, 0
    for i, (f, im) in enumerate(imgs, 1):
        if im.format == 'WEBP':
            im, name = im.convert('RGBA'), 'frame_%03d.webp' % i
        elif has_alpha(im) and im.convert('RGBA').getchannel('A').getextrema()[0] < 255:
            im, name = im.convert('RGBA'), 'frame_%03d.png' % i                # 抠好透明背景的：透明要留着，只能还是 PNG
        else:
            im, name = im.convert('RGB'), 'frame_%03d.jpg' % i                 # 不透明的一律存 JPG（不透明的 PNG 一张好几 MB）
            to_jpg += f.lower().endswith('.png')
        if im.size != size:
            im = im.resize(size, LANCZOS)
        path = os.path.join(out, name)
        if name.endswith('.jpg'):
            im.save(path, 'JPEG', quality=90, optimize=True)
        elif name.endswith('.webp'):
            im.save(path, 'WEBP', quality=90, method=6)
        else:
            im.save(path, 'PNG', optimize=True)
        names.append(name)
        total += os.path.getsize(path)
    cfg = read_config(a.dir)
    write_config(a.dir, names, a.spin if a.spin is not None else cfg.get('spin', 1),
                 a.start if a.start is not None else cfg.get('start', 0), cfg.get('paint'))
    print('√ 36 张 -> %s：每张 %dx%d，共 %.1f MB%s'
          % (rel(out), size[0], size[1], total / 1048576.0, ('；其中 %d 张不透明的 PNG 存成了 JPG' % to_jpg) if to_jpg else ''))
    if old:
        print('  清掉了上一次导入的 %d 张帧图（images/masks/ 没动）' % len(old))
    a.paint = None
    cmd_scan(a)


# ---------------- scan ----------------

def cmd_scan(a):
    old = read_config(a.dir)
    files = frame_files(a.dir, old)
    if a.start is not None and not 0 <= a.start < N:
        die('--start 是 0 起的帧号，要在 0..%d 之间' % (N - 1))
    frames = load_frames(a.dir, files)
    problems = frame_problems(frames)
    for p in problems:
        print('！' + p)
    if not problems:
        print('√ 36 张齐全、能打开、尺寸一致、没有重复、相邻两帧的变化均匀')
    masks = mask_files(a.dir, files)
    have_masks = all(os.path.exists(p) for p in masks)
    paint = a.paint or old.get('paint')
    if not paint:
        guess = paint_from_masks(frames, masks) if have_masks else guess_paint(frames)
        if guess:
            paint = tohex(guess)
            print('原车色估为 %s（按%s；估得不准用 --paint rrggbb 改）' % (paint, '车身遮罩盖住的像素' if have_masks else '帧图里有彩度的像素'))
    cfg = write_config(a.dir, files, a.spin if a.spin is not None else old.get('spin', 1),
                       a.start if a.start is not None else old.get('start', 0), paint, bounds=frame_bounds(frames))
    if paint:
        j = java_paint()
        if j and j.lower() != paint.lower():
            print('！清单里的原车色 %s 和 Car3D.DEFAULT_BODY（%s）对不上：选「深蓝」预设也会进改色流程。把 Car3D.java 里的 DEFAULT_BODY 和 PAINTS[0] 改成 %s。' % (paint, j, paint))
    p = sheet([tile(im, i) for i, im in enumerate(frames)], os.path.join(a.scratch, 'car360-scan.png'))
    print('  清单：%s（spin=%s  start=%s  paint=%s  bounds=%s）' % (rel(config_path(a.dir)), cfg['spin'], cfg['start'],
                                                             cfg['paint'] or '未定', cfg['bounds']))
    print('  拼图：%s —— 看一遍：是不是按顺序转了一圈；哪一帧当默认角度最好（--start 帧号）' % rel(p))
    if problems:
        sys.exit(1)


# ---------------- masks ----------------

def keep_big(m):
    """只留连得成片的部分：缩到 1/4 找连通块，不到最大块 0.5% 的丢掉（镀铬上的蓝色反光、玻璃边上的零碎）。
    别调高：车漆在阴影里的那一小块（保险杠侧面之类）只有大块的 2% 左右，3% 会把它漏掉。"""
    w, h = m.size
    sw, sh = max(1, w // 4), max(1, h // 4)
    px = m.resize((sw, sh), BOX).load()
    seen = [[False] * sw for _ in range(sh)]
    comps = []
    for y in range(sh):
        for x in range(sw):
            if seen[y][x]:
                continue
            seen[y][x] = True
            if px[x, y] < 100:
                continue
            cells, stack = [], [(x, y)]
            while stack:
                cx, cy = stack.pop()
                cells.append((cx, cy))
                for nx in (cx - 1, cx, cx + 1):
                    for ny in (cy - 1, cy, cy + 1):
                        if 0 <= nx < sw and 0 <= ny < sh and not seen[ny][nx]:
                            seen[ny][nx] = True
                            if px[nx, ny] >= 100:
                                stack.append((nx, ny))
            comps.append(cells)
    keep = Image.new('L', (sw, sh), 0)
    kp = keep.load()
    if comps:
        least = max(len(c) for c in comps) * 0.005
        for c in comps:
            if len(c) >= least:
                for cx, cy in c:
                    kp[cx, cy] = 255
    return keep.resize((w, h), LANCZOS).point(thr(128))


def body_mask(im, rgb, hue_deg, sat, close):
    """车身漆面（全分辨率、黑白）：色相离原车色不远、有彩度、不是全黑、不透明的像素；
    开运算去零星小点（镀铬上的蓝色反光之类），闭运算补门缝、把手、小高光这些小洞，只留连成片的。"""
    h, s, v = im.convert('HSV').split()
    h0 = Image.new('RGB', (1, 1), rgb).convert('HSV').getpixel((0, 0))[0]
    dh = ImageChops.difference(h, Image.new('L', im.size, h0)).point([min(x, 256 - x) for x in range(256)])   # 色相环上的距离
    hue = int(hue_deg * 256 / 360)
    m = ImageChops.darker(ImageChops.darker(dh.point([255 if x <= hue else 0 for x in range(256)]), s.point(thr(int(sat * 255)))), v.point(thr(25)))
    alpha = im.getchannel('A')
    if alpha.getextrema()[0] < 255:
        m = ImageChops.darker(m, alpha.point(thr(128)))
    m = m.filter(ImageFilter.MinFilter(3)).filter(ImageFilter.MaxFilter(3))
    if close >= 3:
        m = m.filter(ImageFilter.MaxFilter(close)).filter(ImageFilter.MinFilter(close))
    return ImageChops.darker(m, keep_big(m))


def cmd_masks(a):
    old = read_config(a.dir)
    files = frame_files(a.dir, old)
    frames = load_frames(a.dir, files)
    rgb = hexrgb(a.paint or old.get('paint'))
    if not rgb:
        die('不知道原车色：先 scan（会估一个写进清单），或者 --paint rrggbb 指定')
    plates = read_json(config_path(a.dir, 'plate-positions.json'))
    plates = plates.get('plates') if isinstance(plates, dict) and isinstance(plates.get('plates'), list) else []
    out = os.path.join(images_dir(a.dir), 'masks')
    os.makedirs(out, exist_ok=True)
    tiles, covers = [], []
    for i, (f, im) in enumerate(zip(files, frames)):
        im = im.convert('RGBA')
        w, h = im.size
        m = body_mask(im, rgb, a.hue, a.sat, a.close)
        entry = plates[i] if i < len(plates) and isinstance(plates[i], dict) else {}
        for key in ('front', 'rear'):
            q = entry.get(key)
            if isinstance(q, list) and len(q) == 4 and all(isinstance(p, list) and len(p) == 2 for p in q):
                ImageDraw.Draw(m).polygon([(p[0] * w, p[1] * h) for p in q], fill=0)      # 车牌位不是漆面
        if a.mask_scale != 1:
            m = m.resize((max(1, round(w * a.mask_scale)), max(1, round(h * a.mask_scale))), LANCZOS)
        alpha = m.filter(ImageFilter.GaussianBlur(0.8))
        white = Image.new('L', alpha.size, 255)
        Image.merge('RGBA', (white, white, white, alpha)).save(os.path.join(out, stem(f) + '_mask.png'), 'PNG', optimize=True)
        covers.append(sum(alpha.histogram()[128:]) / float(alpha.size[0] * alpha.size[1]))      # 这张图里漆面占多少
        tint = Image.new('RGBA', im.size, (255, 40, 40, 255))
        tint.putalpha(alpha.resize(im.size, LANCZOS).point([x * 2 // 5 for x in range(256)]))   # 红色盖 40%
        tiles.append(tile(Image.alpha_composite(im, tint), i))
    p = sheet(tiles, os.path.join(a.scratch, 'car360-masks.png'))
    low = [i + 1 for i, c in enumerate(covers) if c < 0.02]
    print('√ 36 张遮罩 -> %s（原车色 %s，每张 %dx%d；每帧漆面占 %.0f%% ~ %.0f%%）'
          % (rel(out), tohex(rgb), alpha.size[0], alpha.size[1], min(covers) * 100, max(covers) * 100))
    if low:
        print('！第 %s 帧几乎没圈到车漆：换个 --paint / --hue 再试，或者用 tools/car360_annotator.html 手画' % '、'.join(map(str, low)))
    print('  复查叠图：%s —— 红色 = 会被改色的地方。' % rel(p))
    print('  玻璃、轮胎、灯、格栅、车牌、背景不能红；车身上不能留没红的块。有不对的：tools/car360_annotator.html 打开 %s 用笔刷补 / 擦。' % rel(a.dir))


# ---------------- check ----------------

def cmd_check(a):
    old = read_config(a.dir)
    files = frame_files(a.dir, old)
    listed = isinstance(old.get('files'), list) and len(old['files']) == N
    good, broken, absent = 0, [], []
    for f in files:
        path = os.path.join(images_dir(a.dir), f)
        if not os.path.exists(path):
            absent.append(f)
            continue
        try:
            load(path)
            good += 1
        except Exception:
            broken.append(f)
    masks = sum(1 for p in mask_files(a.dir, files) if os.path.exists(p))
    plates = read_json(config_path(a.dir, 'plate-positions.json'))
    seen = sum(1 for e in (plates.get('plates') or []) if isinstance(e, dict) and (e.get('front') or e.get('rear'))) \
        if isinstance(plates, dict) else 0

    def line(ok, name, detail, fix):
        print(('√ ' if ok else '× ') + name + '：' + detail + ('' if ok else '   ← ' + fix))
        return not ok

    bounds = old.get('bounds')
    has_bounds = isinstance(bounds, list) and len(bounds) == 4
    detail = '有，%d 项，原车色 %s' % (len(files), old.get('paint') or '未定')
    if listed and not has_bounds:
        detail += '，缺车的包围盒 bounds'
    bad = line(listed and has_bounds, '清单 config/frames.json', detail if listed else '缺',
               'python -I -X utf8 tools/car360_assets.py scan' + ('' if has_bounds else '（清单里没有 bounds：页面每次加载都要把 36 帧逐帧读像素现算，车机上要好几秒）'))
    detail = '%d / 36' % good
    if absent:
        detail += '，缺：%s' % brief(absent)
    if broken:
        detail += '，损坏：%s' % brief(broken)
    bad += line(good == N and len(files) == N, '帧图 images/', detail, 'python -I -X utf8 tools/car360_assets.py import <放 36 张车图的目录>')
    bad += line(masks == N, '车身遮罩 images/masks/', '%d / 36' % masks, 'python -I -X utf8 tools/car360_assets.py masks')
    bad += line(seen > 0, '车牌坐标 config/plate-positions.json', '有，%d 帧看得到牌' % seen if seen else '缺，或者一帧都没有牌',
                'tools/car360_annotator.html 在每一帧上拖出牌的四个角')
    print('结论：' + ('素材齐了。' if not bad else '缺 %d 项 —— 改色%s，车牌%s。'
                   % (bad, '不可用（缺车身遮罩）' if masks < N else '可用', '不画（缺坐标）' if not seen else '可画')))
    return 1 if bad else 0


# ---------------- selftest ----------------

def draw_car(i, w=480, h=240):
    """合成一张假车图和它的车牌位：蓝车身、中性色深玻璃、黑轮子、车头 / 车尾蓝牌位，车绕竖轴转一圈。返回 (RGBA 图, 牌的矩形 | None)。"""
    # 和 check_car360.js 里的假车同一套几何（正交投影，车头朝 +z）：轮廓、车厢、车门线都随角度变，
    # 车头和车尾的车牌位高度不同 —— 不然正侧面附近相邻两帧几乎一样、前后对称的两帧完全一样，查重会误报。
    ang = math.pi / 2 - i * 2 * math.pi / N
    cs, sn = math.cos(ang), math.sin(ang)
    hw = 190 * abs(cs) + 75 * abs(sn)                 # 车身轮廓的半宽（正交投影）
    cab = 240 - 30 * cs                               # 车厢中线：车头转过来时偏一点，前后不对称
    im = Image.new('RGBA', (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rectangle([240 - hw, 100, 240 + hw, 180], fill=(40, 80, 140, 255))
    bw = 24 * abs(cs)                                 # 车门缝 / 腰线：随角度在车身上平移
    for z in (-75, 75):
        for xb in (-120, 0, 120):
            x = 240 + z * sn + xb * cs
            if bw >= 2:
                d.rectangle([x - bw / 2, 104, x + bw / 2, 176], fill=(30, 60, 105, 255))
    for x in (240 - 0.64 * hw, 240 + 0.64 * hw):
        d.ellipse([x - 24, 184 - 24, x + 24, 184 + 24], fill=(20, 20, 22, 255))
    d.polygon([(cab - 0.62 * hw, 40), (cab + 0.62 * hw, 40), (cab + 0.8 * hw, 100), (cab - 0.8 * hw, 100)], fill=(50, 92, 155, 255))
    d.rectangle([cab - 0.55 * hw, 50, cab + 0.55 * hw, 92], fill=(22, 26, 30, 255))
    plate = None
    if abs(sn) > 0.25:                                # 牌所在的面背着人时看不到
        y0 = 128 if sn > 0 else 156
        pw, ph = 60 * abs(sn), 22 * (0.4 + 0.6 * abs(sn))
        cx = 240 + (190 if sn > 0 else -190) * cs
        plate = [cx - pw / 2, y0, cx + pw / 2, y0 + ph]
        d.rectangle(plate, fill=(40, 84, 192, 255))    # 蓝牌：和车身一个色相，不挖掉的话会被当成漆面
    return im, plate


def cmd_selftest(a):
    os.makedirs(a.scratch, exist_ok=True)
    tmp = tempfile.mkdtemp(prefix='car360-selftest-', dir=a.scratch)
    src, assets = os.path.join(tmp, 'src'), os.path.join(tmp, 'assets')
    os.makedirs(src)
    plates = []
    for i in range(N):
        im, q = draw_car(i)
        if i % 3 == 2:
            im.convert('RGB').save(os.path.join(src, 'car%d.jpg' % (i + 1)), 'JPEG')   # JPG 没有透明通道：黑底
        else:
            im.save(os.path.join(src, 'car%d.png' % (i + 1)), 'PNG')
        quad = [[p[0] / 480.0, p[1] / 240.0] for p in ((q[0], q[1]), (q[2], q[1]), (q[2], q[3]), (q[0], q[3]))] if q else None
        plates.append({'front': quad if q and (i < 9 or i > 27) else None, 'rear': quad if q and 9 < i < 27 else None})
    fails = []

    def expect(cond, what):
        print(('  ok    ' if cond else '  FAIL  ') + what)
        if not cond:
            fails.append(what)

    def call(*args):
        """跑一条命令，返回 (退出码, 输出)。"""
        buf = io.StringIO()
        code = 0
        with contextlib.redirect_stdout(buf):
            try:
                run(list(args))
            except SystemExit as e:
                code = e.code if isinstance(e.code, int) else 1
        return code, buf.getvalue()

    code, text = call('import', src, '--dir', assets, '--scratch', tmp)
    cfg = read_config(assets)
    expect(code == 0 and cfg.get('files', [])[:2] == ['frame_001.png', 'frame_002.png'] and len(cfg.get('files', [])) == N,
           'import：36 张按自然排序（car2 排在 car10 前面），清单 36 项')
    expect(os.path.exists(os.path.join(assets, 'images', 'frame_003.jpg')) and not os.path.exists(os.path.join(assets, 'images', 'frame_003.png')),
           'import：不透明的 JPG 还是 JPG，文件名统一成 frame_NNN')
    paint = hexrgb(cfg.get('paint'))
    expect('36 张齐全' in text, 'scan：这套假车图没有问题')
    expect(paint and paint[2] > paint[0] + 40, 'scan：估出原车色，而且是蓝的  %s' % tohex(paint or (0, 0, 0)))
    expect(os.path.exists(os.path.join(tmp, 'car360-scan.png')), 'scan：出了拼图')
    expect(cfg.get('bounds') == [0, 0, 1, 1], 'scan：把车的包围盒写进清单（有白底不透明的 JPG 帧 -> 整张图都算车）  %s' % cfg.get('bounds'))
    tb = frame_bounds([draw_car(i)[0] for i in range(N)])
    expect(tb[0] < 0.1 and 0.9 < tb[2] < 0.97 and tb[1] < 0.2 and 0.85 < tb[3] < 0.95,
           'frame_bounds：透明底的帧图取 36 帧不透明像素的并集、向外放两格  %s' % tb)
    write_config(assets, cfg['files'], cfg['spin'], cfg['start'], cfg.get('paint'))     # 旧版工具写的清单：没有 bounds
    code, text = call('check', '--dir', assets, '--scratch', tmp)
    expect(code == 1 and '缺车的包围盒 bounds' in text, 'check：清单里没有车的包围盒 bounds 要报出来')
    call('scan', '--dir', assets, '--scratch', tmp)
    expect(read_config(assets).get('bounds') == [0, 0, 1, 1], 'check 之后照提示跑 scan：bounds 补回清单')

    # 数量不对、坏图
    code, text = call('import', os.path.join(tmp, 'nowhere'), '--dir', assets, '--scratch', tmp)
    expect(code == 1 and '不是目录' in text, 'import：目录不存在要报错')
    shutil.copytree(src, os.path.join(tmp, 'few'))
    os.remove(os.path.join(tmp, 'few', 'car36.jpg'))
    code, text = call('import', os.path.join(tmp, 'few'), '--dir', assets, '--scratch', tmp)
    expect(code == 1 and '不是 36 张' in text, 'import：35 张要报错')

    # 重复、坏图、缺失
    shutil.copy(os.path.join(assets, 'images', 'frame_011.png'), os.path.join(assets, 'images', 'frame_012.jpg'))
    code, text = call('scan', '--dir', assets, '--scratch', tmp)
    expect(code == 1 and '第 11 帧和第 12 帧几乎是同一张图' in text, 'scan：两帧一样要报出来，退出码 1')
    open(os.path.join(assets, 'images', 'frame_020.png'), 'wb').write(b'not an image')
    code, text = call('scan', '--dir', assets, '--scratch', tmp)
    expect(code == 1 and 'frame_020.png（' in text, 'scan：坏图要报出来')
    code, text = call('check', '--dir', assets, '--scratch', tmp)
    expect(code == 1 and '帧图 images/：35 / 36' in text and '损坏：frame_020.png' in text and '车身遮罩 images/masks/：0 / 36' in text
           and '改色不可用' in text and '车牌不画' in text, 'check：坏图、没遮罩、没车牌坐标都列出来，说清哪项功能用不了')
    os.remove(os.path.join(assets, 'images', 'frame_020.png'))
    code, text = call('scan', '--dir', assets, '--scratch', tmp)
    expect(code == 1 and '缺 1 张' in text, 'scan：缺图要报出来')
    draw_car(10)[0].save(os.path.join(assets, 'images', 'frame_011.png'))
    draw_car(11)[0].convert('RGB').save(os.path.join(assets, 'images', 'frame_012.jpg'), 'JPEG')
    draw_car(19)[0].save(os.path.join(assets, 'images', 'frame_020.png'))

    # 遮罩
    code, text = call('masks', '--dir', assets, '--scratch', tmp)
    expect(code == 0 and all(os.path.exists(p) for p in mask_files(assets, cfg['files'])), 'masks：36 张遮罩')
    m0 = load(mask_files(assets, cfg['files'])[0]).convert('RGBA')
    expect(m0.getpixel((0, 0))[:3] == (255, 255, 255) and m0.size == (240, 120), 'masks：遮罩是白色 RGBA、只有 alpha 有意义，默认存一半大（240×120）')
    a0 = m0.getchannel('A')
    expect(a0.getpixel((120, 55)) == 255 and a0.getpixel((100, 55)) == 255, 'masks：车头正对人那一帧，车身是漆面')
    expect(a0.getpixel((120, 35)) == 0, 'masks：玻璃不是漆面')
    expect(a0.getpixel((96, 92)) == 0 and a0.getpixel((20, 15)) == 0, 'masks：轮胎、背景不是漆面')
    side = load(mask_files(assets, cfg['files'])[9]).convert('RGBA').getchannel('A')
    expect(side.getpixel((120, 60)) == 255 and side.getpixel((60, 60)) == 255 and side.getpixel((120, 35)) == 0, 'masks：正侧面那一帧，整个侧面是漆面、车顶玻璃不是')
    expect(a0.getpixel((120, 69)) == 255, 'masks：没有车牌坐标时，蓝色的牌照位被当成了漆面（所以车牌坐标是改色的前提）')

    # 车牌位挖掉 + 清点
    os.makedirs(os.path.dirname(config_path(assets)), exist_ok=True)
    with open(config_path(assets, 'plate-positions.json'), 'w', encoding='utf-8') as f:
        json.dump({'order': ['tl', 'tr', 'br', 'bl'], 'plates': plates}, f)
    code, text = call('masks', '--dir', assets, '--scratch', tmp)
    a0 = load(mask_files(assets, cfg['files'])[0]).convert('RGBA').getchannel('A')
    expect(a0.getpixel((120, 69)) == 0 and a0.getpixel((120, 55)) == 255, 'masks：有车牌坐标时，牌照位从遮罩里挖掉，周围的车身还在')
    expect(os.path.exists(os.path.join(tmp, 'car360-masks.png')), 'masks：出了复查叠图')
    code, text = call('scan', '--dir', assets, '--scratch', tmp)
    p2 = hexrgb(read_config(assets).get('paint'))
    expect(code == 0 and p2 and p2[2] > p2[0] + 40, 'scan：遮罩齐全后按遮罩重估原车色  %s' % tohex(p2 or (0, 0, 0)))
    code, text = call('check', '--dir', assets, '--scratch', tmp)
    expect(code == 0 and '素材齐了' in text, 'check：素材齐了，退出码 0')
    shutil.rmtree(tmp, ignore_errors=True)
    print('SELFTEST ' + ('PASS' if not fails else 'FAIL（%d 项）' % len(fails)))
    sys.exit(1 if fails else 0)


# ---------------- 入口 ----------------

def build_parser():
    p = argparse.ArgumentParser(description='36 帧看车的素材工具', formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest='cmd', required=True)
    for name, text in (('import', '把 36 张车图存进 images/，写清单'), ('scan', '查素材、估原车色、写清单、出拼图'),
                       ('masks', '自动分割车身漆面，出 images/masks/'), ('check', '清点素材，缺什么列什么'),
                       ('selftest', '用合成车图把上面几步走一遍')):
        s = sub.add_parser(name, help=text, description=text)
        s.add_argument('--dir', default=ASSETS, help='资源目录（默认 assets/car360）')
        s.add_argument('--scratch', default=SCRATCH, help='拼图、叠图放哪儿（默认 _scratch/）')
        if name == 'import':
            s.add_argument('src', help='放 36 张车图的目录（不递归）')
            s.add_argument('--max-width', type=int, default=720, help='帧图最宽多少像素（默认 720；车位不到 400 宽，放大 3 倍也够）')
        if name in ('import', 'scan'):
            s.add_argument('--spin', type=int, choices=[1, -1], help='拍摄顺序：1 = 清单里的顺序就是往一个方向转；-1 = 反过来')
            s.add_argument('--start', type=int, help='默认停在第几帧（0 起）')
        if name in ('scan', 'masks'):
            s.add_argument('--paint', help='原车色 rrggbb（不给就估）')
        if name == 'masks':
            s.add_argument('--mask-scale', type=float, default=0.5, help='遮罩存成帧图的几分之一大（默认 0.5）')
            s.add_argument('--hue', type=float, default=20, help='色相离原车色多少度以内算车漆（默认 20）')
            s.add_argument('--sat', type=float, default=0.3, help='彩度下限（默认 0.3；白、灰、黑原车色用不了的）')
            s.add_argument('--close', type=int, default=11, help='闭运算核大小，奇数像素（默认 11：补比它窄的缝和小洞）')
    return p


def run(argv=None):
    a = build_parser().parse_args(argv)
    code = {'import': cmd_import, 'scan': cmd_scan, 'masks': cmd_masks, 'check': cmd_check, 'selftest': cmd_selftest}[a.cmd](a)
    if code:
        sys.exit(code)


if __name__ == '__main__':
    run()
