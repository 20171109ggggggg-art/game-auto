"""Screw Out 3D 螺絲偵測——跟 app 的 ScrewOut.kt（trayColors / findScrews）同一套演算法的 Python 版。
用法：python3 screwout_detect.py manifest.json 圖1.jpg [圖2.jpg ...]  → 印出結果並在 /tmp/so_mark/ 存標記圖
每日排程任務用它在截圖上驗證範本包的 solver 參數。"""
import sys, json, os, math
import numpy as np, cv2

def lab(rgb):
    r, g, b = rgb
    return cv2.cvtColor(np.uint8([[[b, g, r]]]), cv2.COLOR_BGR2LAB)[0, 0].astype(float)

def refs(cfg):
    sc = [(k, lab(c)) for k, v in cfg['screw_colors'].items() for c in v]
    fr = [(k, lab(v)) for k, v in cfg['frame_colors'].items()]
    return sc, fr

def nearest(l, lst, maxd):
    k, d = min(((k, np.linalg.norm(l - r)) for k, r in lst), key=lambda t: t[1])
    return k if d < maxd else None

def tray_colors(im, cfg):
    _, fr = refs(cfg); H, W = im.shape[:2]; out = []
    for cx in cfg['box_x']:
        px = []
        for dx0, dx1, y0, y1 in cfg['box_strips']:
            x0 = min(max(int((cx + dx0) * W), 0), W - 1); x1 = min(max(int((cx + dx1) * W), x0 + 1), W)
            yy0 = min(max(int(y0 * H), 0), H - 1); yy1 = min(max(int(y1 * H), yy0 + 1), H)
            px.append(im[yy0:yy1:2, x0:x1:2].reshape(-1, 3))
        p = np.vstack(px); b, g, r = [int(np.median(p[:, i])) for i in range(3)]
        mx, mn = max(r, g, b), min(r, g, b); sat = 0 if mx == 0 else 255 * (mx - mn) // mx
        if sat < 40 and 121 <= mx <= 199: out.append((None, 0)); continue
        filled = 0
        if cfg.get('box_holes') and cfg.get('hole_empty'):
            el = lab(cfg['hole_empty']); rad = max(2, int(8 * W / 1220))
            for ox, oy in cfg['box_holes']:
                hx, hy = int((cx + ox) * W), int((cfg.get('box_y', 0.1475) + oy) * H)
                pp = im[hy - rad:hy + rad, hx - rad:hx + rad].reshape(-1, 3)
                bb, gg, rr = [int(np.median(pp[:, i])) for i in range(3)]
                if np.linalg.norm(lab((rr, gg, bb)) - el) > cfg.get('hole_dist', 25): filled += 1
        out.append((nearest(lab((r, g, b)), fr, cfg.get('frame_dist', 20)), filled))
    return out

def white_textured(im, x, y, r, cfg):
    """白螺絲要有立體陰影／十字刻痕：圓心 0.7r 內灰階 p90-p10 ≥ 門檻、p10 ≥ 門檻。
    平平一片白（牛奶盒花紋、罐身條紋）明暗差太小；白字（MILK）會混到底色、p10 太暗。
    white_texture=[最小明暗差, 最小 p10]；設成 [] 就不檢查。（跟 ScrewOut.kt 一樣）"""
    wt = cfg.get('white_texture', [35, 160])
    if not wt or len(wt) < 2: return True
    H, W = im.shape[:2]; rad = 0.7 * r; v = []
    for yy in range(int(y - rad), int(y + rad) + 1):
        for xx in range(int(x - rad), int(x + rad) + 1):
            if (xx - x) ** 2 + (yy - y) ** 2 > rad * rad or xx < 0 or yy < 0 or xx >= W or yy >= H: continue
            b, g, rd = im[yy, xx]
            v.append(int(0.299 * rd + 0.587 * g + 0.114 * b))
    if len(v) < 5: return True
    v.sort(); p10 = v[int(len(v) * 0.1)]; p90 = v[int(len(v) * 0.9)]
    return p90 - p10 >= wt[0] and p10 >= wt[1]

def find_screws(im, cfg):
    sc, _ = refs(cfg); H, W = im.shape[:2]; k = 2
    a = cfg.get('area', [0, 0.25, 1, 0.82])
    ax0, ay0, ax1, ay1 = int(a[0] * W), int(a[1] * H), int(a[2] * W), int(a[3] * H)
    sub = im[ay0:ay1:k, ax0:ax1:k]
    gh, gw = (ay1 - ay0) // k, (ax1 - ax0) // k
    sub = sub[:gh, :gw]
    hsv = cv2.cvtColor(sub, cv2.COLOR_BGR2HSV_FULL).astype(int)
    hue = (hsv[..., 0] * 360 // 256) // 2; sat = hsv[..., 1]; v = hsv[..., 2]
    s = W / 1220.0
    rmin, rmax = cfg.get('r_min', 13) * s / k, cfg.get('r_max', 45) * s / k
    maxside = cfg.get('max_side', 105) * s / k
    satmin, sator = cfg.get('sat_min', 115), cfg.get('sat_min_orange', 175)
    found = []
    cr = int(cfg.get('close_px', 0))
    ker = np.ones((2 * cr + 1, 2 * cr + 1), np.uint8) if cr > 0 else None
    def scan(mask):
        mask = mask.astype(np.uint8)
        if ker is not None: mask = cv2.erode(cv2.dilate(mask, ker), ker)   # 補起十字刻痕造成的缺口
        n, lab_, st, cen = cv2.connectedComponentsWithStats(mask, connectivity=4)
        for i in range(1, n):
            x, y, w, h, area = st[i]
            r = math.sqrt(area / math.pi)
            if r < rmin or r > rmax or max(w, h) > maxside: continue
            ys, xs = np.nonzero(lab_[y:y + h, x:x + w] == i)
            xs = xs + x; ys = ys + y
            mx, my = xs.mean(), ys.mean()
            cxx, cyy, cxy = (xs * xs).mean() - mx * mx, (ys * ys).mean() - my * my, (xs * ys).mean() - mx * my
            tr, det = cxx + cyy, cxx * cyy - cxy * cxy
            disc = math.sqrt(max(0, tr * tr / 4 - det)); l1, l2 = tr / 2 + disc, max(1e-6, tr / 2 - disc)
            if math.sqrt(l2 / l1) < cfg.get('min_axis', 0.4): continue
            fill = area / (4 * math.pi * math.sqrt(l1 * l2))
            if fill < 0.8 or fill > 1.25: continue
            found.append((ax0 + int(mx * k) + k // 2, ay0 + int(my * k) + k // 2, int(r * k)))
    orange = (hue >= 5) & (hue <= 25)
    sat_hi = cfg.get('sat_high', 0)
    for h0 in range(0, 180, 10):
        dh = (hue - h0) % 180
        scan((dh < 12) & (v >= 110) & (sat >= np.where(orange, sator, satmin)))
        # 高飽和再掃一次：鮮豔螺絲裝在同色系淡色零件上（例：黃螺絲在淡黃板子上）時，兩者會黏成一大塊
        if sat_hi: scan((dh < 12) & (v >= 110) & (sat >= max(sat_hi, 0)) & (sat >= np.where(orange, sator, 0)))
    scan((sat < 40) & (v >= 175))
    if cfg.get('khaki_mask'):
        h0, h1, s0, s1, v0, v1 = cfg['khaki_mask']
        scan((hue >= h0) & (hue <= h1) & (sat >= s0) & (sat <= s1) & (v >= v0) & (v <= v1))
    found.sort(key=lambda p: -p[2]); keep = []
    for p in found:
        if all((p[0] - q[0]) ** 2 + (p[1] - q[1]) ** 2 > max(p[2], q[2]) ** 2 for q in keep): keep.append(p)
    out = []
    for x, y, r in keep:
        fx, fy = x / W, y / H
        if any(e[0] <= fx <= e[2] and e[1] <= fy <= e[3] for e in cfg.get('exclude', [])): continue
        rr = max(3, int(r * 0.4)); p = im[max(0, y - rr):y + rr, max(0, x - rr):x + rr].reshape(-1, 3)
        b, g, rd = [int(np.median(p[:, i])) for i in range(3)]
        name = nearest(lab((rd, g, b)), sc, cfg.get('screw_dist', 30))
        if name == 'white' and not white_textured(im, x, y, r, cfg): continue
        if name: out.append((x, y, r, name))
    return out

if __name__ == '__main__':
    cfg = json.load(open(sys.argv[1]))['games']['screwout']['solver']
    os.makedirs('/tmp/so_mark', exist_ok=True)
    for f in sys.argv[2:]:
        im = cv2.imread(f); ti = tray_colors(im, cfg); sc = find_screws(im, cfg); vis = im.copy()
        nh = len(cfg.get('box_holes', [0, 0, 0]))
        tc = [n if n and k < nh else None for n, k in ti]
        for x, y, r, n in sc:
            col = (0, 0, 255) if n in tc else (0, 0, 0)
            cv2.circle(vis, (x, y), r + 12, col, 6); cv2.putText(vis, n[:3], (x + r + 12, y + 10), 0, 1.2, col, 3)
        for i, (n, k) in enumerate(ti): cv2.putText(vis, f'{n}{k}' , (int(cfg['box_x'][i] * im.shape[1]) - 60, int(im.shape[0] * 0.236)), 0, 1.2, (0, 0, 0), 3)
        print(os.path.basename(os.path.dirname(f))[-6:], os.path.basename(f)[:4], ti, len(sc), sum(1 for p in sc if p[3] in tc))
        cv2.imwrite('/tmp/so_mark/' + os.path.basename(os.path.dirname(f))[-6:] + '_' + os.path.basename(f)[:4] + '.jpg', cv2.resize(vis, None, fx=0.4, fy=0.4))
