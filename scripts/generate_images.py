#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成本地演示图片 -> frontend/public/images/

覆盖（已存在的文件不会覆盖）：
  * p113.jpg ~ p155.jpg        新增商品主图（720x720）
  * shop/shop1.png ~ shop6.png 店铺 Logo（400x400）
  * license/{food,home,beauty,pending}.jpg  新增店铺营业执照样例（600x420）
  * banner1.jpg ~ banner3.jpg  首页轮播右侧商品卡片（480x480）

数据来源：直接复用 scripts/generate_seed_data.py 中的 PRODUCTS / SHOPS / CAT_NAMES，
保证图片上的商品名称、分类与种子 SQL 完全一致（单一数据源）。

依赖：Pillow（pip install pillow）；字体使用 Windows 自带微软雅黑/黑体。
用法：python scripts/generate_images.py
"""
import os
import sys

from PIL import Image, ImageDraw, ImageFilter, ImageFont

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from generate_seed_data import PRODUCTS, SHOPS, CAT_NAMES, CLUSTERS  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
IMG_DIR = os.path.join(ROOT, 'frontend', 'public', 'images')

FONT_CANDIDATES = [
    r'C:\Windows\Fonts\msyhbd.ttc',
    r'C:\Windows\Fonts\msyh.ttc',
    r'C:\Windows\Fonts\simhei.ttf',
    r'C:\Windows\Fonts\simsun.ttc',
    # macOS 中文字体
    r'/System/Library/Fonts/PingFang.ttc',
    r'/System/Library/Fonts/STHeiti Medium.ttc',
    r'/Library/Fonts/Arial Unicode.ttf',
    # Linux 中文字体（Noto Sans CJK / WenQuanYi）
    r'/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc',
    r'/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc',
    r'/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc',
    r'/usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc',
    r'/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc',
    r'/usr/share/fonts/truetype/wqy/wqy-microhei.ttc',
    r'/usr/share/fonts/wenquanyi/wqy-zenhei/wqy-zenhei.ttc',
]

# 兴趣簇配色（与首页分类 hover 渐变风格一致）
CLUSTER_COLORS = {
    'digital': ((79, 70, 229), (124, 58, 237)),
    'fashion': ((236, 72, 153), (244, 63, 94)),
    'food': ((245, 158, 11), (234, 88, 12)),
    'home': ((16, 185, 129), (13, 148, 136)),
    'beauty': ((168, 85, 247), (219, 39, 119)),
}
CLUSTER_OF_CAT = {}
for _cname, _cats in CLUSTERS.items():
    for _c in _cats:
        CLUSTER_OF_CAT[_c] = _cname

BANNERS = [
    ('banner1.jpg', 'digital', '数码好物', '手机 · 电脑 · 耳机'),
    ('banner2.jpg', 'fashion', '潮流穿搭', '服饰 · 鞋履 · 配件'),
    ('banner3.jpg', 'beauty', '美妆个护', '护肤 · 彩妆 · 香氛'),
]


def load_font(size):
    for path in FONT_CANDIDATES:
        if os.path.exists(path):
            try:
                return ImageFont.truetype(path, size)
            except Exception:
                continue
    return ImageFont.load_default()


def gradient(w, h, c1, c2):
    """竖向渐变背景"""
    img = Image.new('RGB', (w, h), c1)
    draw = ImageDraw.Draw(img)
    for y in range(h):
        t = y / max(h - 1, 1)
        color = tuple(int(c1[i] + (c2[i] - c1[i]) * t) for i in range(3))
        draw.line([(0, y), (w, y)], fill=color)
    return img


def wrap_text(draw, text, font, max_width):
    """按字符宽度折行（中文场景）"""
    lines, cur = [], ''
    for ch in text:
        test = cur + ch
        if draw.textlength(test, font=font) <= max_width:
            cur = test
        else:
            if cur:
                lines.append(cur)
            cur = ch
    if cur:
        lines.append(cur)
    return lines


def draw_glyph(draw, cluster, cx, cy, size, color):
    """按兴趣簇绘制简约矢量图标"""
    s = size
    if cluster == 'digital':
        # 手机 + 笔记本
        draw.rounded_rectangle([cx - s * 0.42, cy - s * 0.30, cx - s * 0.06, cy + s * 0.30],
                               radius=int(s * 0.06), fill=color)
        draw.rounded_rectangle([cx - s * 0.02, cy - s * 0.18, cx + s * 0.44, cy + s * 0.16],
                               radius=int(s * 0.04), fill=color)
        draw.rectangle([cx - s * 0.10, cy + s * 0.18, cx + s * 0.52, cy + s * 0.24], fill=color)
    elif cluster == 'fashion':
        # T 恤
        draw.polygon([(cx - s * 0.40, cy - s * 0.26), (cx - s * 0.14, cy - s * 0.36),
                      (cx + s * 0.14, cy - s * 0.36), (cx + s * 0.40, cy - s * 0.26),
                      (cx + s * 0.28, cy - s * 0.06), (cx + s * 0.18, cy - s * 0.12),
                      (cx + s * 0.18, cy + s * 0.34), (cx - s * 0.18, cy + s * 0.34),
                      (cx - s * 0.18, cy - s * 0.12), (cx - s * 0.28, cy - s * 0.06)], fill=color)
    elif cluster == 'food':
        # 餐盘 + 餐具
        draw.ellipse([cx - s * 0.34, cy - s * 0.34, cx + s * 0.34, cy + s * 0.34], fill=color)
        draw.ellipse([cx - s * 0.20, cy - s * 0.20, cx + s * 0.20, cy + s * 0.20],
                     fill=(255, 255, 255))
        draw.rectangle([cx - s * 0.48, cy - s * 0.30, cx - s * 0.44, cy + s * 0.30], fill=color)
        draw.rectangle([cx + s * 0.44, cy - s * 0.30, cx + s * 0.48, cy + s * 0.30], fill=color)
    elif cluster == 'home':
        # 房子
        draw.polygon([(cx, cy - s * 0.40), (cx + s * 0.42, cy - s * 0.06),
                      (cx - s * 0.42, cy - s * 0.06)], fill=color)
        draw.rectangle([cx - s * 0.30, cy - s * 0.06, cx + s * 0.30, cy + s * 0.36], fill=color)
        draw.rectangle([cx - s * 0.08, cy + s * 0.10, cx + s * 0.08, cy + s * 0.36],
                       fill=(255, 255, 255))
    else:
        # 护肤瓶
        draw.rounded_rectangle([cx - s * 0.20, cy - s * 0.14, cx + s * 0.20, cy + s * 0.38],
                               radius=int(s * 0.06), fill=color)
        draw.rectangle([cx - s * 0.10, cy - s * 0.30, cx + s * 0.10, cy - s * 0.14], fill=color)
        draw.rounded_rectangle([cx - s * 0.13, cy - s * 0.40, cx + s * 0.13, cy - s * 0.30],
                               radius=int(s * 0.03), fill=color)


def make_product_image(path, name, cat_id):
    cluster = CLUSTER_OF_CAT.get(cat_id, 'digital')
    c1, c2 = CLUSTER_COLORS[cluster]
    size = 720
    img = gradient(size, size, c1, c2)

    # 柔光圆
    overlay = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    od = ImageDraw.Draw(overlay)
    od.ellipse([160, 90, 560, 490], fill=(255, 255, 255, 46))
    od.ellipse([205, 135, 515, 445], fill=(255, 255, 255, 58))
    img = Image.alpha_composite(img.convert('RGBA'), overlay).convert('RGB')

    draw = ImageDraw.Draw(img)
    draw_glyph(draw, cluster, 360, 290, 260, (255, 255, 255))

    # 分类角标
    cat_name = CAT_NAMES.get(cat_id, '商品')
    chip_font = load_font(30)
    tw = draw.textlength(cat_name, font=chip_font)
    draw.rounded_rectangle([40, 40, 40 + tw + 44, 40 + 56], radius=28, fill=(255, 255, 255))
    draw.text((40 + 22, 40 + 8), cat_name, font=chip_font, fill=c1)

    # 商品标题
    title_font = load_font(46)
    lines = wrap_text(draw, name, title_font, size - 120)[:2]
    y = 540 - (len(lines) - 1) * 30
    for line in lines:
        lw = draw.textlength(line, font=title_font)
        x = (size - lw) / 2
        draw.text((x + 2, y + 3), line, font=title_font, fill=(0, 0, 0))
        draw.text((x, y), line, font=title_font, fill=(255, 255, 255))
        y += 62

    # 底部装饰条
    draw.rounded_rectangle([280, 660, 440, 672], radius=6, fill=(255, 255, 255))

    img.save(path, 'JPEG', quality=82, optimize=True)


def make_shop_logo(path, name, cluster):
    c1, c2 = CLUSTER_COLORS.get(cluster, CLUSTER_COLORS['digital'])
    size = 400
    img = Image.new('RGB', (size, size), (255, 255, 255))
    draw = ImageDraw.Draw(img)
    draw.rounded_rectangle([10, 10, size - 10, size - 10], radius=60, fill=c1)
    draw.ellipse([110, 70, 290, 250], fill=(255, 255, 255))
    char_font = load_font(110)
    ch = name[0]
    cw = draw.textlength(ch, font=char_font)
    draw.text(((size - cw) / 2, 78), ch, font=char_font, fill=c2)
    sub_font = load_font(30)
    label = name[:6]
    lw = draw.textlength(label, font=sub_font)
    draw.text(((size - lw) / 2, 290), label, font=sub_font, fill=(255, 255, 255))
    img.save(path, 'PNG', optimize=True)


def make_license(path, shop_name, license_no):
    w, h = 600, 420
    img = Image.new('RGB', (w, h), (247, 248, 250))
    draw = ImageDraw.Draw(img)
    draw.rounded_rectangle([20, 20, w - 20, h - 20], radius=16, fill=(255, 255, 255),
                           outline=(203, 213, 225), width=3)
    title_font = load_font(40)
    title = '营业执照（演示样例）'
    tw = draw.textlength(title, font=title_font)
    draw.text(((w - tw) / 2, 50), title, font=title_font, fill=(30, 41, 59))
    body_font = load_font(24)
    rows = [('企业名称', shop_name), ('统一社会信用代码', license_no),
            ('类型', '有限责任公司'), ('经营范围', '商品零售（演示数据）')]
    y = 130
    for k, v in rows:
        draw.text((60, y), '%s：' % k, font=body_font, fill=(100, 116, 139))
        draw.text((60 + draw.textlength('%s：' % k, font=body_font), y), v,
                  font=body_font, fill=(51, 65, 85))
        y += 48
    # 印章
    draw.ellipse([430, 250, 540, 360], outline=(220, 38, 38), width=5)
    seal_font = load_font(22)
    draw.text((452, 292), '演示专用', font=seal_font, fill=(220, 38, 38))
    img.save(path, 'JPEG', quality=85, optimize=True)


def make_banner(path, cluster, title, subtitle):
    c1, c2 = CLUSTER_COLORS[cluster]
    size = 480
    img = gradient(size, size, c1, c2)
    overlay = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    od = ImageDraw.Draw(overlay)
    od.ellipse([90, 60, 390, 360], fill=(255, 255, 255, 50))
    img = Image.alpha_composite(img.convert('RGBA'), overlay).convert('RGB')
    draw = ImageDraw.Draw(img)
    draw_glyph(draw, cluster, 240, 210, 180, (255, 255, 255))
    title_font = load_font(44)
    tw = draw.textlength(title, font=title_font)
    draw.text(((size - tw) / 2 + 2, 372 + 3), title, font=title_font, fill=(0, 0, 0))
    draw.text(((size - tw) / 2, 372), title, font=title_font, fill=(255, 255, 255))
    sub_font = load_font(24)
    sw = draw.textlength(subtitle, font=sub_font)
    draw.text(((size - sw) / 2, 428), subtitle, font=sub_font, fill=(255, 255, 255))
    img.save(path, 'JPEG', quality=84, optimize=True)


def main():
    created, skipped = [], []
    os.makedirs(os.path.join(IMG_DIR, 'shop'), exist_ok=True)
    os.makedirs(os.path.join(IMG_DIR, 'license'), exist_ok=True)

    # 1. 商品主图（只生成缺失的，保留原有 p100~p112）
    for p in PRODUCTS:
        path = os.path.join(IMG_DIR, 'p%d.jpg' % p[0])
        if os.path.exists(path):
            skipped.append(os.path.basename(path))
            continue
        make_product_image(path, p[3], p[2])
        created.append(os.path.basename(path))

    # 2. 店铺 Logo
    for s in SHOPS:
        path = os.path.join(IMG_DIR, 'shop', 'shop%d.png' % s[0])
        if os.path.exists(path):
            skipped.append('shop/shop%d.png' % s[0])
            continue
        cluster = {1: 'digital', 2: 'fashion', 3: 'food', 4: 'home', 5: 'beauty'}.get(s[0], 'digital')
        make_shop_logo(path, s[2], cluster)
        created.append('shop/shop%d.png' % s[0])

    # 3. 营业执照样例（digital/fashion 已存在）
    license_map = {3: 'food', 4: 'home', 5: 'beauty', 6: 'pending'}
    for shop_id, key in license_map.items():
        path = os.path.join(IMG_DIR, 'license', '%s.jpg' % key)
        if os.path.exists(path):
            skipped.append('license/%s.jpg' % key)
            continue
        shop = next(s for s in SHOPS if s[0] == shop_id)
        make_license(path, shop[2], shop[9])
        created.append('license/%s.jpg' % key)

    # 4. 首页 Banner 卡片
    for filename, cluster, title, subtitle in BANNERS:
        path = os.path.join(IMG_DIR, filename)
        if os.path.exists(path):
            skipped.append(filename)
            continue
        make_banner(path, cluster, title, subtitle)
        created.append(filename)

    print('== 图片生成完成 ==')
    print('新增 %d 张，跳过（已存在）%d 张' % (len(created), len(skipped)))
    sizes = []
    for name in created:
        full = os.path.join(IMG_DIR, name.replace('/', os.sep))
        if os.path.exists(full):
            sizes.append((os.path.getsize(full), name))
    if sizes:
        sizes.sort(reverse=True)
        print('最大文件: %s (%.1f KB)' % (sizes[0][1], sizes[0][0] / 1024.0))
        over = [s for s in sizes if s[0] > 150 * 1024]
        print('超过 150KB 的文件: %d 个 %s' % (len(over), [s[1] for s in over]))


if __name__ == '__main__':
    main()
