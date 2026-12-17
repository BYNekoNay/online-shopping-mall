# -*- coding: utf-8 -*-
"""导出"后端算法真实算出的推荐池"到 scripts/recommend_pool.json。

用途：让 backend/scripts/seed-test-data.sql 里预置的 recommend_result 与后端
RecommendCalculateService 的真实输出一致（导入种子后首页"猜你喜欢"直接就是算法结果，
无需先手动点"立即全量刷新推荐"）。

用法（需本机 MySQL 已导入干净种子并已触发一次全量刷新）：
    python scripts/dump_recommend_pool.py

实现：只依赖 Python 标准库 + 本机 mysql 客户端（避免引入 pymysql 等第三方依赖）。
导出顺序为 recommend_result.id 升序 = 离线"类目打散重排"后的展示顺序。
"""
import json
import os
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, 'scripts', 'recommend_pool.json')


def find_mysql():
    for cand in ('mysql', 'mysql.exe'):
        path = shutil.which(cand)
        if path:
            return path
    for cand in (r'D:\MYsql\bin\mysql.exe', '/usr/bin/mysql', '/usr/local/bin/mysql'):
        if os.path.exists(cand):
            return cand
    raise SystemExit('未找到 mysql 客户端，请先安装或加入 PATH')


def main():
    db = os.environ.get('MYSQL_DB', 'mall')
    user = os.environ.get('MYSQL_USER', 'root')
    mysql = find_mysql()
    sql = ('SELECT user_id, product_id, algorithm_type FROM recommend_result '
           'WHERE user_id IS NOT NULL ORDER BY user_id ASC, id ASC')
    cmd = [mysql, '-u' + user, '--default-character-set=utf8mb4', '-D', db, '-N', '-B', '-e', sql]
    out = subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8', errors='replace')
    if out.returncode != 0:
        raise SystemExit('查询失败：%s' % out.stderr.strip())

    pool = {}
    for line in out.stdout.splitlines():
        if not line.strip():
            continue
        uid, pid, algo = line.split('\t')
        pool.setdefault(int(uid), []).append({'productId': int(pid), 'algorithmType': int(algo)})

    if not pool:
        raise SystemExit('recommend_result 为空，请先触发一次全量推荐刷新（POST /api/admin/recommend/refresh）')

    with open(OUT, 'w', encoding='utf-8') as f:
        json.dump({'_comment': '由 scripts/dump_recommend_pool.py 从后端算法真实输出导出（顺序=类目打散重排后的展示顺序）',
                   'pool': {str(k): v for k, v in sorted(pool.items())}}, f, ensure_ascii=False, indent=1)
    total = sum(len(v) for v in pool.values())
    print('已导出 %d 个用户 / %d 条推荐结果 -> %s' % (len(pool), total, OUT))


if __name__ == '__main__':
    main()
