# -*- coding: utf-8 -*-
# 在 36 帧真车上找黄色牌照位（车图里的黄底「懂车帝」牌），求四角 -> config/plate-positions.json
# 用法: python -X utf8 tools/car360_plates.py [assets/car360 目录]   （需要 numpy / scipy / Pillow）
# 这是给 D:\androidWork\Pic 那批真图自动标定用的：只认黄色牌，前牌在帧 1–5、26–36，后牌在 8–22；
# 换别的车图请用 tools/car360_annotator.html 逐帧拖四角重标
import os, json, sys, itertools
import numpy as np
from PIL import Image, ImageDraw
from scipy import ndimage

A = sys.argv[1] if len(sys.argv) > 1 else r'launcher\app\src\main\assets\car360'
cfg = json.load(open(os.path.join(A, 'config', 'frames.json'), encoding='utf-8'))
files = cfg['files']

def hull(pts):
    pts = sorted(set(map(tuple, pts)))
    if len(pts) <= 2: return pts
    def cross(o, a, b): return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
    lo = []
    for p in pts:
        while len(lo) >= 2 and cross(lo[-2], lo[-1], p) <= 0: lo.pop()
        lo.append(p)
    up = []
    for p in reversed(pts):
        while len(up) >= 2 and cross(up[-2], up[-1], p) <= 0: up.pop()
        up.append(p)
    return lo[:-1] + up[:-1]

def area(q):
    s = 0
    for i in range(4):
        x1, y1 = q[i]; x2, y2 = q[(i + 1) % 4]
        s += x1 * y2 - x2 * y1
    return abs(s) / 2.0

def best_quad(H):
    if len(H) <= 4: return H
    best, ba = None, -1
    for c in itertools.combinations(range(len(H)), 4):
        q = [H[i] for i in c]
        a = area(q)
        if a > ba: ba, best = a, q
    return best

def order(q):
    cx = sum(p[0] for p in q) / 4.0; cy = sum(p[1] for p in q) / 4.0
    q = sorted(q, key=lambda p: np.arctan2(p[1] - cy, p[0] - cx))       # 屏幕坐标（y 向下）里顺时针
    k = min(range(4), key=lambda i: q[i][0] + q[i][1])                   # 最靠左上的是 tl
    q = q[k:] + q[:k]
    return q

out, info = [], []
for k, f in enumerate(files, 1):
    im = Image.open(os.path.join(A, 'images', f)).convert('RGBA')
    W, Ht = im.size
    a = np.asarray(im).astype(int)
    r, g, b, al = a[..., 0], a[..., 1], a[..., 2], a[..., 3]
    yel = (al > 128) & (r > 150) & (g > 100) & (b < 120) & (r - b > 70) & (g - b > 40) & (r - g < 90)
    lab, n = ndimage.label(yel, structure=np.ones((3, 3)))
    comps = []
    for i in range(1, n + 1):
        ys, xs = np.nonzero(lab == i)
        comps.append((len(xs), xs, ys))
    comps.sort(key=lambda c: -c[0])
    e = {'front': None, 'rear': None}
    if comps and comps[0][0] >= 15 and comps[0][1].max() - comps[0][1].min() >= 8:
        _, xs, ys = comps[0]
        pts = np.stack([xs, ys], 1)
        q = order(best_quad(hull(pts)))
        q = [[round(x / float(W), 4), round(y / float(Ht), 4)] for x, y in q]
        front = k <= 5 or k >= 26
        e['front' if front else 'rear'] = q
        info.append((k, 'front' if front else 'rear', comps[0][0], [int(v) for v in (xs.min(), ys.min(), xs.max(), ys.max())], q))
    else:
        info.append((k, '-', comps[0][0] if comps else 0, None, None))
    out.append(e)

path = os.path.join(A, 'config', 'plate-positions.json')
with open(path, 'w', encoding='utf-8') as fh:
    json.dump({'order': ['tl', 'tr', 'br', 'bl'], 'plates': out}, fh, ensure_ascii=False, indent=1)
for i in info:
    print(i[0], i[1], 'area', i[2], 'bbox', i[3], 'quad', i[4])
