#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
推荐算法离线评估脚本（零第三方依赖，仅使用 Python 标准库）

数据来源：直接解析 backend/scripts/seed-test-data.sql 中的 `product` / `user_behavior` /
`user` / `category` 四张表，无需 MySQL、无需后端启动，一键可复现。

算法口径：严格复现 backend/.../recommend/service/RecommendCalculateService.java
  * 行为权重：浏览=1.0、收藏=3.0、购买=5.0、评价=4.0（WEIGHT_MAP）
  * 时间衰减：decay(t) = exp(-λ × Δdays)，默认 λ = 0.05
  * 评分矩阵：同一用户-商品对多条行为累加，再按"每用户最大值"归一化（normalize）
  * UserCF：倒排索引 + 余弦相似度，取 Top-K 近邻（默认 K=20）
  * ItemCF：倒排索引 + 余弦相似度，取 Top-M 相似商品（默认 M=10）
  * 混合：UserCF/ItemCF 分数各自按最大值归一化（score / max，与线上一致）后按动态 α 加权
          （行为商品数 ≥ T_HIGH=20 → α=0.6，否则 α=0.4）
  * 冷启动：行为商品数 < T_LOW=5 → ItemCF + 热门补位
  * 热门：hot = 0.7 × 归一化销量 + 0.3 × 归一化交互用户数
  * 改进版：UserCF-IIF（1/ln(1+|N(i)|)）、ItemCF-IUF（1/ln(1+|N(u)|)）+ 类目打散重排

评估策略：按时间留后 20%（按商品去重）作为测试集
  * 对每个用户，把其交互过的商品按"最近一次交互时间"排序，取最近的 20% 商品作为测试集；
  * 其余商品的全部行为作为训练集（训练/测试商品不重叠，避免信息泄漏）；
  * 训练集构建全局评分矩阵与相似度，为每个用户生成 Top-N 推荐，与测试集比对。
  * 评估时统一剔除该用户训练集已交互商品（各方法口径一致）。

用法：
  python scripts/evaluate_recommend.py
  python scripts/evaluate_recommend.py --sql backend/scripts/seed-test-data.sql --top-n 10
  python scripts/evaluate_recommend.py --md-out docs/eval-output.md
"""
import argparse
import math
import os
import re
import sys
from collections import defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_SQL = os.path.join(ROOT, 'backend', 'scripts', 'seed-test-data.sql')
SCHEMA_SQL = os.path.join(ROOT, 'backend', 'src', 'main', 'resources', 'sql', 'V1__init_schema.sql')

# ------------------------------------------------------------------ 算法常量（与后端保持一致）
WEIGHT_MAP = {1: 1.0, 2: 3.0, 3: 5.0, 4: 4.0}
DEFAULT_WEIGHT = 1.0
USERCF_K = 20
ITEMCF_M = 10
T_HIGH = 20
T_LOW = 5
ALPHA_HIGH = 0.6
ALPHA_MID = 0.4
DECAY_LAMBDA = 0.05
HOT_W1 = 0.7
HOT_W2 = 0.3
MAX_CONSECUTIVE_SAME_CATEGORY = 2
MAX_CATEGORY_SHARE = 0.4
PAGE_SIZE = 10          # 推荐位每页条数（多样性约束以"页"为单位生效）
POOL_NUM = 20           # 生产生成池（recommend_result / Redis 存 Top-20）

TEST_RATIO = 0.2
LONGTAIL_TOP_RATIO = 0.2  # 交互用户数前 20% 视为"热门"，其余为长尾商品


# ================================================================== SQL 解析
def _split_top_level(text):
    """按顶层逗号切分（忽略引号内逗号与括号内逗号）。"""
    out, cur, depth, in_str = [], [], 0, False
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if in_str:
            if c == '\\' and i + 1 < n:
                cur.append(text[i:i + 2])
                i += 2
                continue
            if c == "'":
                if i + 1 < n and text[i + 1] == "'":
                    cur.append("''")
                    i += 2
                    continue
                in_str = False
            cur.append(c)
            i += 1
            continue
        if c == "'":
            in_str = True
            cur.append(c)
            i += 1
            continue
        if c == '(':
            depth += 1
        elif c == ')':
            depth -= 1
        if c == ',' and depth == 0:
            out.append(''.join(cur).strip())
            cur = []
            i += 1
            continue
        cur.append(c)
        i += 1
    if cur:
        out.append(''.join(cur).strip())
    return out


def _unquote(token):
    """把 SQL 字面量还原为 Python 值。"""
    t = token.strip()
    if not t or t.upper() == 'NULL':
        return None
    if t.startswith("'") and t.endswith("'") and len(t) >= 2:
        body = t[1:-1]
        return body.replace("''", "'").replace("\\'", "'").replace('\\\\', '\\')
    try:
        return int(t)
    except ValueError:
        pass
    try:
        return float(t)
    except ValueError:
        return t


def parse_inserts(sql_text, table):
    """解析指定表的所有 INSERT 语句，返回 [{列名: 值}]。"""
    pattern = re.compile(
        r"INSERT\s+(?:IGNORE\s+)?INTO\s+`?" + re.escape(table) + r"`?\s*\(([^)]*)\)\s*VALUES",
        re.IGNORECASE)
    rows = []
    for m in pattern.finditer(sql_text):
        cols = [c.strip().strip('`') for c in m.group(1).split(',')]
        i = m.end()
        n = len(sql_text)
        while i < n:
            # 跳过空白、逗号、注释行
            while i < n and sql_text[i] in ' \t\r\n,':
                i += 1
            if i < n and sql_text.startswith('--', i):
                j = sql_text.find('\n', i)
                i = n if j < 0 else j + 1
                continue
            if i >= n or sql_text[i] == ';':
                break
            if sql_text[i] != '(':
                break
            # 读取一个元组
            depth, in_str, j = 0, False, i
            while j < n:
                c = sql_text[j]
                if in_str:
                    if c == '\\':
                        j += 2
                        continue
                    if c == "'":
                        if j + 1 < n and sql_text[j + 1] == "'":
                            j += 2
                            continue
                        in_str = False
                    j += 1
                    continue
                if c == "'":
                    in_str = True
                    j += 1
                    continue
                if c == '(':
                    depth += 1
                elif c == ')':
                    depth -= 1
                    if depth == 0:
                        j += 1
                        break
                j += 1
            inner = sql_text[i + 1:j - 1]
            values = [_unquote(tok) for tok in _split_top_level(inner)]
            if len(values) == len(cols):
                rows.append(dict(zip(cols, values)))
            i = j
    return rows


TIME_RE = re.compile(
    r"DATE_(SUB|ADD)\s*\(\s*NOW\s*\(\s*\)\s*,\s*INTERVAL\s+(\d+(?:\.\d+)?)\s*"
    r"(DAY|HOUR|MINUTE|SECOND)\s*\)", re.IGNORECASE)
UNIT_DAYS = {'DAY': 1.0, 'HOUR': 1.0 / 24, 'MINUTE': 1.0 / 1440, 'SECOND': 1.0 / 86400}


def parse_days_ago(expr):
    """把相对时间表达式换算成"距今天数"（DATE_ADD 为负数）。"""
    if expr is None:
        return 0.0
    if isinstance(expr, (int, float)):
        return float(expr)
    text = str(expr).strip()
    if text.upper().replace(' ', '') == 'NOW()':
        return 0.0
    m = TIME_RE.search(text)
    if not m:
        return 0.0
    sign = 1.0 if m.group(1).upper() == 'SUB' else -1.0
    return sign * float(m.group(2)) * UNIT_DAYS[m.group(3).upper()]


def load_dataset(sql_path):
    """加载评估所需数据。"""
    with open(sql_path, 'r', encoding='utf-8') as f:
        sql_text = f.read()

    products = {}
    for r in parse_inserts(sql_text, 'product'):
        products[int(r['id'])] = {
            'id': int(r['id']),
            'category_id': int(r['category_id']) if r.get('category_id') is not None else -1,
            'name': r.get('name') or '',
            'sales': int(r['sales']) if r.get('sales') is not None else 0,
            'status': int(r['status']) if r.get('status') is not None else 0,
        }

    behaviors = []
    for r in parse_inserts(sql_text, 'user_behavior'):
        if r.get('user_id') is None or r.get('product_id') is None or r.get('behavior_type') is None:
            continue
        behaviors.append((int(r['user_id']), int(r['product_id']),
                          int(r['behavior_type']), parse_days_ago(r.get('create_time'))))

    users = {}
    for r in parse_inserts(sql_text, 'user'):
        if r.get('id') is not None and r.get('username'):
            users[int(r['id'])] = str(r['username'])

    # 分类名称：V1（无显式 id，按插入顺序自增）+ 种子脚本（显式 id）
    categories = {}
    if os.path.exists(SCHEMA_SQL):
        with open(SCHEMA_SQL, 'r', encoding='utf-8') as f:
            schema_text = f.read()
        seq = 0
        for r in parse_inserts(schema_text, 'category'):
            seq += 1
            categories[seq] = str(r.get('name') or '')
    for r in parse_inserts(sql_text, 'category'):
        if r.get('id') is not None:
            categories[int(r['id'])] = str(r.get('name') or '')

    return products, behaviors, users, categories


# ================================================================== 数据集划分
def split_by_time(behaviors, ratio=TEST_RATIO):
    """按时间留后 ratio（按商品去重）划分训练/测试集。

    返回 (train_rows, test_items)：
      train_rows  : [(user_id, product_id, behavior_type, days_ago)]
      test_items  : {user_id: set(product_id)}
    """
    per_user = defaultdict(lambda: defaultdict(list))
    for uid, pid, btype, days in behaviors:
        per_user[uid][pid].append((btype, days))

    train_rows, test_items = [], {}
    for uid, items in per_user.items():
        # 商品按"最近一次交互时间"排序（days 越小越近）
        order = sorted(items.keys(), key=lambda pid: (min(d for _, d in items[pid]), pid))
        n_test = max(1, int(round(ratio * len(order))))
        if n_test >= len(order):
            n_test = len(order) - 1  # 至少保留 1 个训练商品
        test_pids = set(order[:n_test]) if n_test > 0 else set()
        test_items[uid] = test_pids
        for pid, rows in items.items():
            if pid in test_pids:
                continue
            for btype, days in rows:
                train_rows.append((uid, pid, btype, days))
    return train_rows, test_items


# ================================================================== 算法复现
def build_rating_matrix(rows, lam=DECAY_LAMBDA):
    """评分 = 权重 × exp(-λ·Δdays)，同一用户-商品累加，再按每用户最大值归一化。"""
    matrix = defaultdict(dict)
    for uid, pid, btype, days in rows:
        w = WEIGHT_MAP.get(btype, DEFAULT_WEIGHT)
        score = w * math.exp(-lam * days)
        matrix[uid][pid] = matrix[uid].get(pid, 0.0) + score
    for ratings in matrix.values():
        mx = max(ratings.values()) if ratings else 0.0
        if mx > 0:
            for pid in list(ratings.keys()):
                ratings[pid] /= mx
    return matrix


def compute_user_similarity(matrix, use_iif=False):
    """UserCF 用户相似度（倒排索引 + 余弦）；use_iif=True 时启用热门惩罚 1/ln(1+|N(i)|)。"""
    item_users = defaultdict(list)
    for uid, ratings in matrix.items():
        for pid in ratings:
            item_users[pid].append(uid)

    user_norm = {}
    for uid, ratings in matrix.items():
        norm = math.sqrt(sum(v * v for v in ratings.values()))
        user_norm[uid] = norm if norm > 0 else 1.0

    co = defaultdict(lambda: defaultdict(float))
    for pid, users in item_users.items():
        iif = 1.0 / math.log(1 + len(users)) if use_iif else 1.0
        for i in range(len(users)):
            ri = matrix[users[i]].get(pid, 0.0)
            for j in range(i + 1, len(users)):
                rj = matrix[users[j]].get(pid, 0.0)
                s = ri * rj * iif
                if s > 0:
                    u, v = users[i], users[j]
                    co[u][v] += s
                    co[v][u] += s

    sim = {}
    for u, nbrs in co.items():
        sim[u] = {v: s / (user_norm[u] * user_norm[v]) for v, s in nbrs.items()}
    return sim


def compute_item_similarity(matrix, use_iuf=False):
    """ItemCF 商品相似度（倒排索引 + 余弦）；use_iuf=True 时启用活跃用户惩罚 1/ln(1+|N(u)|)。"""
    item_norm_sq = defaultdict(float)
    for ratings in matrix.values():
        for pid, v in ratings.items():
            item_norm_sq[pid] += v * v
    item_norm = {pid: math.sqrt(v) for pid, v in item_norm_sq.items()}

    co = defaultdict(lambda: defaultdict(float))
    for uid, ratings in matrix.items():
        items = list(ratings.keys())
        if len(items) < 2:
            continue
        iuf = 1.0 / math.log(1 + len(items)) if use_iuf else 1.0
        for i in range(len(items)):
            for j in range(i + 1, len(items)):
                pi, pj = items[i], items[j]
                s = ratings[pi] * ratings[pj] * iuf
                if s > 0:
                    co[pi][pj] += s
                    co[pj][pi] += s

    sim = {}
    for pi, nbrs in co.items():
        sim[pi] = {pj: s / (item_norm[pi] * item_norm[pj])
                   for pj, s in nbrs.items() if item_norm.get(pj, 0) > 0}
    return sim


def usercf_scores(uid, matrix, user_sim, k=USERCF_K):
    """UserCF 推荐分：Top-K 近邻的已交互商品按 相似度 × 评分 累加（跳过已交互）。"""
    scores = defaultdict(float)
    nbrs = user_sim.get(uid, {})
    top = sorted([(v, s) for v, s in nbrs.items() if s > 0], key=lambda x: (-x[1], x[0]))[:k]
    interacted = set(matrix.get(uid, {}).keys())
    for v, sim in top:
        for pid, r in matrix.get(v, {}).items():
            if pid in interacted:
                continue
            scores[pid] += sim * r
    return scores


def itemcf_scores(uid, matrix, item_sim, m=ITEMCF_M):
    """ItemCF 推荐分：每个已交互商品的 Top-M 相似商品按 相似度 × 评分 累加（跳过已交互）。"""
    scores = defaultdict(float)
    ratings = matrix.get(uid, {})
    for pid, r in ratings.items():
        sims = item_sim.get(pid, {})
        top = sorted([(q, s) for q, s in sims.items() if s > 0], key=lambda x: (-x[1], x[0]))[:m]
        for q, s in top:
            if q in ratings:
                continue
            scores[q] += s * r
    return scores


def normalize_scores(scores):
    """按最大值归一化到 (0,1]：score / max，与线上 RecommendCalculateService.normalizeScores 一致。
    全部值 ≤ 0 或非有限数时返回 0.5，避免除零或 NaN 扩散。"""
    if not scores:
        return {}
    finite = [v for v in scores.values() if v is not None and math.isfinite(v)]
    mx = max(finite, default=0.0)
    if mx <= 0 or not math.isfinite(mx):
        return {pid: 0.5 for pid in scores}
    return {
        pid: max(v if v is not None and math.isfinite(v) else 0.0, 0.0) / mx
        for pid, v in scores.items()
    }


def hybrid_scores(uid, matrix, user_sim, item_sim, k=USERCF_K, m=ITEMCF_M):
    """动态 α 混合：alpha×UserCF + (1-alpha)×ItemCF（各自按最大值归一化后）。"""
    ur = matrix.get(uid, {})
    ucf = normalize_scores(usercf_scores(uid, matrix, user_sim, k))
    icf = normalize_scores(itemcf_scores(uid, matrix, item_sim, m))
    alpha = ALPHA_HIGH if len(ur) >= T_HIGH else ALPHA_MID
    out = {}
    for pid in set(ucf) | set(icf):
        s = alpha * ucf.get(pid, 0.0) + (1 - alpha) * icf.get(pid, 0.0)
        if s > 0:
            out[pid] = s
    return out


def hot_rank(products, matrix):
    """热门排序：0.7 × 归一化销量 + 0.3 × 归一化交互用户数（仅上架商品）。"""
    inter = defaultdict(int)
    for ratings in matrix.values():
        for pid in ratings:
            inter[pid] += 1
    online = [p for p in products.values() if p['status'] == 1]
    max_sales = max([p['sales'] for p in online], default=0)
    max_sales = max(max_sales, 1.0)
    max_inter = max(inter.values(), default=0)
    max_inter = max(max_inter, 1.0)
    ranked = [(p['id'], HOT_W1 * (p['sales'] / max_sales) + HOT_W2 * (inter.get(p['id'], 0) / max_inter))
              for p in online]
    ranked.sort(key=lambda x: (-x[1], x[0]))
    return ranked


# ================================================================== 多样性重排
def _cat_of(pid, products):
    p = products.get(pid)
    return p['category_id'] if p else -1


def diversify_by_category(sorted_cands, products, limit):
    """类目打散重排：按页（PAGE_SIZE 条）生效，同二级分类连续 ≤2、单页占比 ≤40%。

    与后端 RecommendCalculateService.diversifyByCategory 保持一致：
    每一页独立满足约束，约束无法满足时按分数顺延补位。
    """
    selected = []
    if not sorted_cands or limit <= 0:
        return selected
    remaining = list(sorted_cands)
    while len(selected) < limit and remaining:
        page_limit = min(PAGE_SIZE, limit - len(selected))
        selected.extend(_diversify_one_page(remaining, products, page_limit))
    return selected


def _diversify_one_page(remaining, products, page_limit):
    """从 remaining 中贪心取出一页（会就地移除已选商品）。"""
    page = []
    max_per_cat = max(MAX_CONSECUTIVE_SAME_CATEGORY, int(math.ceil(MAX_CATEGORY_SHARE * page_limit)))
    cat_count = defaultdict(int)
    while len(page) < page_limit and remaining:
        pick = -1
        for i, (pid, _) in enumerate(remaining):
            cid = _cat_of(pid, products)
            if cat_count[cid] >= max_per_cat:
                continue
            if len(page) >= MAX_CONSECUTIVE_SAME_CATEGORY:
                tail = page[-MAX_CONSECUTIVE_SAME_CATEGORY:]
                if all(_cat_of(p, products) == cid for p, _ in tail):
                    continue
            pick = i
            break
        if pick < 0:
            pick = 0  # 当前页无法满足约束 → 按分数顺延补位
        chosen = remaining.pop(pick)
        cat_count[_cat_of(chosen[0], products)] += 1
        page.append(chosen)
    return page


def build_results(scores, products, limit, diversify=False):
    """过滤下架商品 + 分数降序（可选类目打散）+ 截断到 limit。"""
    cands = [(pid, s) for pid, s in scores.items()
             if s is not None and s > 0 and pid in products and products[pid]['status'] == 1]
    cands.sort(key=lambda x: (-x[1], x[0]))
    if diversify:
        cands = diversify_by_category(cands, products, limit)
    return cands[:limit]


# ================================================================== 推荐生成（5 组基线）
def recommend(method, uid, ctx, top_n):
    """返回该用户的推荐商品 id 列表（已剔除训练集已交互商品）。"""
    matrix = ctx['matrix']
    products = ctx['products']
    hot = ctx['hot']
    ur = matrix.get(uid, {})
    interacted = set(ur.keys())

    if method == 'popularity':
        return [pid for pid, _ in hot if pid not in interacted][:top_n]

    if method == 'usercf':
        sc = usercf_scores(uid, matrix, ctx['user_sim_base'], ctx['k'])
        return [pid for pid, _ in build_results(sc, products, top_n) if pid not in interacted]

    if method == 'itemcf':
        sc = itemcf_scores(uid, matrix, ctx['item_sim_base'], ctx['m'])
        return [pid for pid, _ in build_results(sc, products, top_n) if pid not in interacted]

    if method == 'usercf_iif':
        sc = usercf_scores(uid, matrix, ctx['user_sim_imp'], ctx['k'])
        return [pid for pid, _ in build_results(sc, products, top_n) if pid not in interacted]

    if method == 'itemcf_iuf':
        sc = itemcf_scores(uid, matrix, ctx['item_sim_imp'], ctx['m'])
        return [pid for pid, _ in build_results(sc, products, top_n) if pid not in interacted]

    improved = method in ('improved', 'improved_norank')
    use_rerank = (method == 'improved')
    user_sim = ctx['user_sim_imp'] if improved else ctx['user_sim_base']
    item_sim = ctx['item_sim_imp'] if improved else ctx['item_sim_base']
    # 候选池至少覆盖所需 Top-N，避免 --top-n 大于生成池时被截断
    pool = max(ctx['pool'], top_n)

    if len(ur) < T_LOW:
        # 冷启动：ItemCF + 热门补位（与后端 buildColdStartResults 一致）
        icf = normalize_scores(itemcf_scores(uid, matrix, item_sim, ctx['m']))
        results = build_results(icf, products, pool, diversify=use_rerank)
        existing = {pid for pid, _ in results}
        for pid, s in hot:
            if len(results) >= pool:
                break
            if pid in existing or pid in interacted:
                continue
            results.append((pid, s))
        return [pid for pid, _ in results[:top_n]]

    sc = hybrid_scores(uid, matrix, user_sim, item_sim, ctx['k'], ctx['m'])
    cands = build_results(sc, products, pool, diversify=use_rerank)
    return [pid for pid, _ in cands if pid not in interacted][:top_n]


def longtail_ids(products, hot, top_ratio=LONGTAIL_TOP_RATIO):
    """长尾商品集合：按热门分（0.7×销量 + 0.3×交互用户数）排序，排名后 (1-top_ratio) 的上架商品。

    与热门兜底口径一致，因此"纯热门基准"的长尾推荐占比理论上接近 0。
    """
    online = [pid for pid, _ in hot]
    n_popular = max(1, int(round(top_ratio * len(online))))
    popular = set(online[:n_popular])
    return {pid for pid in online if pid not in popular}


def build_ctx(train_rows, products, lam=DECAY_LAMBDA, k=USERCF_K, m=ITEMCF_M, pool=POOL_NUM):
    matrix = build_rating_matrix(train_rows, lam)
    hot = hot_rank(products, matrix)
    return {
        'matrix': matrix,
        'products': products,
        'hot': hot,
        'user_sim_base': compute_user_similarity(matrix, False),
        'item_sim_base': compute_item_similarity(matrix, False),
        'user_sim_imp': compute_user_similarity(matrix, True),
        'item_sim_imp': compute_item_similarity(matrix, True),
        'longtail': longtail_ids(products, hot),
        'k': k,
        'm': m,
        'pool': pool,
        'lam': lam,
    }


# ================================================================== 指标
def dcg_at(hits, n):
    return sum(h / math.log2(i + 2) for i, h in enumerate(hits[:n]))


def evaluate_method(ctx, method, test_items, top_n):
    products = ctx['products']
    online_ids = {pid for pid, p in products.items() if p['status'] == 1}
    longtail = ctx['longtail']

    precisions, recalls, f1s, ndcgs, lengths = [], [], [], [], []
    max_share_list = []
    recommended_all = set()
    longtail_slots, total_slots = 0, 0
    eval_users = 0

    for uid, test in test_items.items():
        if not test:
            continue
        if uid not in ctx['matrix'] or not ctx['matrix'][uid]:
            continue  # 训练集为空，无法生成推荐
        recs = recommend(method, uid, ctx, top_n)
        if not recs:
            continue
        eval_users += 1
        hits = [1 if pid in test else 0 for pid in recs]
        hit_count = sum(hits)
        p = hit_count / float(top_n)
        r = hit_count / float(len(test))
        f1 = (2 * p * r / (p + r)) if (p + r) > 0 else 0.0
        ideal = min(len(test), top_n)
        idcg = sum(1.0 / math.log2(i + 2) for i in range(ideal))
        ndcg = (dcg_at(hits, top_n) / idcg) if idcg > 0 else 0.0

        precisions.append(p)
        recalls.append(r)
        f1s.append(f1)
        ndcgs.append(ndcg)
        lengths.append(len(recs))
        recommended_all.update(recs)
        longtail_slots += sum(1 for pid in recs if pid in longtail)
        total_slots += len(recs)

        cat_count = defaultdict(int)
        for pid in recs:
            cat_count[_cat_of(pid, products)] += 1
        max_share_list.append(max(cat_count.values()) / float(len(recs)))

    def avg(xs):
        return sum(xs) / len(xs) if xs else 0.0

    return {
        'users': eval_users,
        'precision': avg(precisions),
        'recall': avg(recalls),
        'f1': avg(f1s),
        'ndcg': avg(ndcgs),
        'coverage': len(recommended_all & online_ids) / float(len(online_ids)) if online_ids else 0.0,
        'longtail_coverage': (len(recommended_all & longtail) / float(len(longtail))) if longtail else 0.0,
        'longtail_share': (longtail_slots / float(total_slots)) if total_slots else 0.0,
        'avg_len': avg(lengths),
        'max_cat_share': avg(max_share_list),
        'recommended': len(recommended_all & online_ids),
    }


# ================================================================== 输出
METHOD_LABELS = [
    ('popularity', 'Popularity（纯热门基准）'),
    ('usercf', 'UserCF（纯用户协同过滤）'),
    ('itemcf', 'ItemCF（纯物品协同过滤）'),
    ('hybrid', 'Hybrid（UserCF+ItemCF 动态加权）'),
    ('improved', 'Hybrid + IIF/IUF + 多样性重排'),
]


def fmt_table(rows, headers, aligns=None):
    widths = [len(h) for h in headers]
    for r in rows:
        for i, cell in enumerate(r):
            widths[i] = max(widths[i], len(cell))
    aligns = aligns or ['l'] * len(headers)
    lines = []
    head = '  '.join(h.ljust(widths[i]) if aligns[i] == 'l' else h.rjust(widths[i])
                     for i, h in enumerate(headers))
    lines.append(head)
    lines.append('  '.join('-' * widths[i] for i in range(len(headers))))
    for r in rows:
        lines.append('  '.join(r[i].ljust(widths[i]) if aligns[i] == 'l' else r[i].rjust(widths[i])
                               for i in range(len(headers))))
    return '\n'.join(lines)


def fmt_md_table(rows, headers):
    out = ['| ' + ' | '.join(headers) + ' |',
           '|' + '|'.join(['---'] * len(headers)) + '|']
    for r in rows:
        out.append('| ' + ' | '.join(r) + ' |')
    return '\n'.join(out)


def main():
    ap = argparse.ArgumentParser(description='推荐算法离线评估（仅依赖 Python 标准库）')
    ap.add_argument('--sql', default=DEFAULT_SQL, help='种子 SQL 路径')
    ap.add_argument('--top-n', type=int, default=10, help='评估 Top-N（默认 10）')
    ap.add_argument('--md-out', default='', help='可选：把结果写成 Markdown 文件')
    args = ap.parse_args()
    if args.top_n < 1:
        print('--top-n 必须 >= 1（当前：%d），否则 P@N 会因除零失效' % args.top_n)
        return 1

    try:
        sys.stdout.reconfigure(encoding='utf-8')
    except Exception:
        pass

    if not os.path.exists(args.sql):
        print('找不到种子 SQL：%s' % args.sql)
        return 1

    products, behaviors, users, categories = load_dataset(args.sql)
    online = [p for p in products.values() if p['status'] == 1]
    train_rows, test_items = split_by_time(behaviors, TEST_RATIO)

    ctx = build_ctx(train_rows, products, pool=max(POOL_NUM, args.top_n))

    md = []
    out = []

    def emit(line=''):
        out.append(line)
        print(line)

    emit('=' * 78)
    emit('推荐算法离线评估（数据源：%s）' % os.path.relpath(args.sql, ROOT).replace('\\', '/'))
    emit('=' * 78)
    emit('')
    emit('[数据集]')
    emit('  商品总数：%d（上架 %d / 待审核 %d / 下架 %d）' % (
        len(products), len(online),
        len([p for p in products.values() if p['status'] == 2]),
        len([p for p in products.values() if p['status'] == 0])))
    emit('  用户行为：%d 条（浏览 %d / 收藏 %d / 购买 %d / 评价 %d）' % (
        len(behaviors),
        len([b for b in behaviors if b[2] == 1]),
        len([b for b in behaviors if b[2] == 2]),
        len([b for b in behaviors if b[2] == 3]),
        len([b for b in behaviors if b[2] == 4])))
    emit('  训练行为：%d 条；测试商品：%d 个（覆盖 %d 个用户）' % (
        len(train_rows), sum(len(v) for v in test_items.values()),
        len([u for u, v in test_items.items() if v])))
    emit('  划分策略：按时间留后 %d%%（按商品去重），训练/测试商品不重叠' % int(TEST_RATIO * 100))
    emit('  参数：K=%d, M=%d, λ=%.2f, T_HIGH=%d, T_LOW=%d, α=%.1f/%.1f, 生成池=%d, 评估@%d' % (
        USERCF_K, ITEMCF_M, DECAY_LAMBDA, T_HIGH, T_LOW, ALPHA_HIGH, ALPHA_MID, POOL_NUM, args.top_n))
    emit('')

    # ---------------- 数据分布诊断（解释指标差异的成因）
    inter_count = defaultdict(int)
    for ratings in ctx['matrix'].values():
        for pid in ratings:
            inter_count[pid] += 1
    online_ids = [pid for pid, p in products.items() if p['status'] == 1]
    counts = sorted([inter_count.get(pid, 0) for pid in online_ids], reverse=True)
    zero_items = sum(1 for c in counts if c == 0)
    median_cnt = counts[len(counts) // 2] if counts else 0
    user_sizes = [len(v) for v in ctx['matrix'].values()]
    density = (sum(user_sizes) / float(len(ctx['matrix']) * len(online_ids))) if ctx['matrix'] and online_ids else 0.0
    emit('[数据分布诊断]')
    emit('  上架商品被交互用户数：最大 %d / 中位数 %d / 最小 %d（训练集中零交互商品 %d 个）' % (
        counts[0] if counts else 0, median_cnt, counts[-1] if counts else 0, zero_items))
    emit('  训练用户 %d 人，人均交互商品 %.2f 个，评分矩阵密度 %.2f%%' % (
        len(ctx['matrix']), (sum(user_sizes) / float(len(user_sizes))) if user_sizes else 0.0, density * 100))
    emit('  热门 Top-%d%% 商品 %d 个，长尾商品 %d 个' % (
        int(LONGTAIL_TOP_RATIO * 100),
        len(online_ids) - len(ctx['longtail']), len(ctx['longtail'])))
    emit('')

    md.append('### 数据集与实验设置')
    md.append('')
    md.append('- 数据源：`%s`（%d 个商品，其中上架 %d 个；%d 条用户行为）' % (
        os.path.relpath(args.sql, ROOT).replace('\\', '/'), len(products), len(online), len(behaviors)))
    md.append('- 划分策略：按时间留后 %d%%（按商品去重），训练/测试商品不重叠；训练行为 %d 条，测试商品 %d 个' % (
        int(TEST_RATIO * 100), len(train_rows), sum(len(v) for v in test_items.values())))
    md.append('- 参数：K=%d、M=%d、λ=%.2f、T_HIGH=%d、T_LOW=%d、α=%.1f/%.1f、生成池=%d、评估 Top-%d' % (
        USERCF_K, ITEMCF_M, DECAY_LAMBDA, T_HIGH, T_LOW, ALPHA_HIGH, ALPHA_MID, POOL_NUM, args.top_n))
    md.append('')

    # ---------------- 5 组基线对比
    emit('[1] 5 组算法基线对比（Top-%d）' % args.top_n)
    rows, md_rows = [], []
    results = {}
    for key, label in METHOD_LABELS:
        r = evaluate_method(ctx, key, test_items, args.top_n)
        results[key] = r
        cells = [label,
                 '%d' % r['users'],
                 '%.4f' % r['precision'],
                 '%.4f' % r['recall'],
                 '%.4f' % r['f1'],
                 '%.4f' % r['ndcg'],
                 '%.4f' % r['coverage'],
                 '%.4f' % r['longtail_coverage'],
                 '%.4f' % r['longtail_share'],
                 '%.4f' % r['max_cat_share']]
        rows.append(cells)
        md_rows.append(cells)
    headers = ['算法', '评估用户', 'P@%d' % args.top_n, 'R@%d' % args.top_n, 'F1@%d' % args.top_n,
               'NDCG@%d' % args.top_n, 'Coverage', '长尾覆盖率', '长尾推荐占比', '最大类目占比']
    emit(fmt_table(rows, headers, ['l', 'r', 'r', 'r', 'r', 'r', 'r', 'r', 'r', 'r']))
    emit('')
    md.append('### 5 组算法基线对比（Top-%d）' % args.top_n)
    md.append('')
    md.append(fmt_md_table(md_rows, headers))
    md.append('')

    ablation_headers = ['参数', 'P@%d' % args.top_n, 'R@%d' % args.top_n, 'F1@%d' % args.top_n,
                        'NDCG@%d' % args.top_n, 'Coverage', '长尾覆盖率', '最大类目占比']
    ablation_align = ['l', 'r', 'r', 'r', 'r', 'r', 'r', 'r']

    # ---------------- 消融：近邻数 K
    emit('[2] 消融实验 A：UserCF 近邻数 K（改进版模型）')
    rows, md_rows = [], []
    for k in (10, 20, 30):
        c = build_ctx(train_rows, products, lam=DECAY_LAMBDA, k=k)
        r = evaluate_method(c, 'improved', test_items, args.top_n)
        cells = ['K=%d' % k, '%.4f' % r['precision'], '%.4f' % r['recall'],
                 '%.4f' % r['f1'], '%.4f' % r['ndcg'], '%.4f' % r['coverage'],
                 '%.4f' % r['longtail_coverage'], '%.4f' % r['max_cat_share']]
        rows.append(cells)
        md_rows.append(cells)
    emit(fmt_table(rows, ablation_headers, ablation_align))
    emit('')
    md.append('### 消融实验 A：近邻数 K（改进版）')
    md.append('')
    md.append(fmt_md_table(md_rows, ablation_headers))
    md.append('')

    # ---------------- 消融：时间衰减 λ
    emit('[3] 消融实验 B：时间衰减系数 λ（改进版模型）')
    rows, md_rows = [], []
    for lam in (0.01, 0.05, 0.10):
        c = build_ctx(train_rows, products, lam=lam)
        r = evaluate_method(c, 'improved', test_items, args.top_n)
        cells = ['λ=%.2f' % lam, '%.4f' % r['precision'], '%.4f' % r['recall'],
                 '%.4f' % r['f1'], '%.4f' % r['ndcg'], '%.4f' % r['coverage'],
                 '%.4f' % r['longtail_coverage'], '%.4f' % r['max_cat_share']]
        rows.append(cells)
        md_rows.append(cells)
    emit(fmt_table(rows, ablation_headers, ablation_align))
    emit('')
    md.append('### 消融实验 B：时间衰减系数 λ（改进版）')
    md.append('')
    md.append(fmt_md_table(md_rows, ablation_headers))
    md.append('')

    # ---------------- 消融：多样性重排
    emit('[4] 消融实验 C：热门/活跃惩罚与多样性重排的独立贡献')
    changed, total = 0, 0
    for uid, test in test_items.items():
        if not test or uid not in ctx['matrix'] or not ctx['matrix'][uid]:
            continue
        a = recommend('improved_norank', uid, ctx, args.top_n)
        b = recommend('improved', uid, ctx, args.top_n)
        if not a or not b:
            continue
        total += 1
        if a != b:
            changed += 1
    rows, md_rows = [], []
    for label, mkey in (('纯 UserCF + IIF 热门惩罚', 'usercf_iif'),
                        ('纯 ItemCF + IUF 活跃惩罚', 'itemcf_iuf'),
                        ('混合 + IIF/IUF（不重排）', 'improved_norank'),
                        ('混合 + IIF/IUF + 类目打散重排', 'improved')):
        r = results[mkey] if mkey in results else evaluate_method(ctx, mkey, test_items, args.top_n)
        cells = [label, '%.4f' % r['precision'], '%.4f' % r['recall'], '%.4f' % r['f1'],
                 '%.4f' % r['ndcg'], '%.4f' % r['coverage'], '%.4f' % r['longtail_coverage'],
                 '%.4f' % r['max_cat_share']]
        rows.append(cells)
        md_rows.append(cells)
    emit(fmt_table(rows, ablation_headers, ablation_align))
    emit('  重排干预率：%d/%d = %.2f%%（重排改变了 Top-%d 列表的用户占比）' % (
        changed, total, (changed / float(total) * 100) if total else 0.0, args.top_n))
    emit('')
    md.append('### 消融实验 C：多样性重排的独立贡献')
    md.append('')
    md.append(fmt_md_table(md_rows, ablation_headers))
    md.append('')
    md.append('- 重排干预率：%d/%d = %.2f%%' % (changed, total, (changed / float(total) * 100) if total else 0.0))
    md.append('')

    # ---------------- 分群效果示例
    emit('[5] 分群推荐效果示例（改进版，Top-5）')
    demo_names = ['user_tech', 'user_beauty', 'user_fashion', 'user_cross', 'user_cold']
    name_to_id = {v: k for k, v in users.items()}
    sample_rows, md_rows = [], []
    for name in demo_names:
        uid = name_to_id.get(name)
        if uid is None or uid not in ctx['matrix']:
            continue
        recs = recommend('improved', uid, ctx, 5)
        desc = '、'.join('%s[%s]' % (products[pid]['name'],
                                     categories.get(_cat_of(pid, products), '分类#%s' % _cat_of(pid, products)))
                         for pid in recs)
        sample_rows.append(['%s(id=%d)' % (name, uid), str(len(ctx['matrix'][uid])), desc])
        md_rows.append(sample_rows[-1])
    if sample_rows:
        emit(fmt_table(sample_rows, ['演示账号', '训练商品数', 'Top-5 推荐'], ['l', 'r', 'l']))
        emit('')
        md.append('### 分群推荐效果示例（改进版 Top-5）')
        md.append('')
        md.append(fmt_md_table(md_rows, ['演示账号', '训练商品数', 'Top-5 推荐']))
        md.append('')

    # ---------------- 结论
    base, imp = results['hybrid'], results['improved']
    emit('[6] 关键结论')
    emit('  Hybrid 基线  F1@%d=%.4f  NDCG@%d=%.4f  Coverage=%.4f  长尾覆盖率=%.4f  最大类目占比=%.4f' % (
        args.top_n, base['f1'], args.top_n, base['ndcg'], base['coverage'],
        base['longtail_coverage'], base['max_cat_share']))
    emit('  改进版       F1@%d=%.4f  NDCG@%d=%.4f  Coverage=%.4f  长尾覆盖率=%.4f  最大类目占比=%.4f' % (
        args.top_n, imp['f1'], args.top_n, imp['ndcg'], imp['coverage'],
        imp['longtail_coverage'], imp['max_cat_share']))
    emit('  F1 相对变化：%+.2f%%；NDCG 相对变化：%+.2f%%；长尾推荐占比：%.4f → %.4f；最大类目占比：%+.2f 个百分点' % (
        (imp['f1'] / base['f1'] - 1) * 100 if base['f1'] else 0.0,
        (imp['ndcg'] / base['ndcg'] - 1) * 100 if base['ndcg'] else 0.0,
        base['longtail_share'], imp['longtail_share'],
        (imp['max_cat_share'] - base['max_cat_share']) * 100))
    emit('')

    if args.md_out:
        with open(args.md_out, 'w', encoding='utf-8') as f:
            f.write('\n'.join(md) + '\n')
        print('Markdown 结果已写入：%s' % args.md_out)

    return 0


if __name__ == '__main__':
    sys.exit(main())
