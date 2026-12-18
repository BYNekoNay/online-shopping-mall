# -*- coding: utf-8 -*-
"""导出"后端算法真实算出的推荐池"到 scripts/recommend_pool.json。

用途：让 backend/scripts/seed-test-data.sql 里预置的 recommend_result 与后端
RecommendCalculateService 的真实输出一致（导入种子后首页"猜你喜欢"直接就是算法结果，
无需先手动点"立即全量刷新推荐"）。

用法（需本机 MySQL 已导入干净种子并已触发一次全量刷新）：
    python scripts/dump_recommend_pool.py
    # 密码非空时用环境变量传入（不落命令行，避免 ps/history 泄露）：
    #   Linux/macOS : DB_PASSWORD=123456 python scripts/dump_recommend_pool.py
    #   Windows     : $env:DB_PASSWORD="123456"; python scripts/dump_recommend_pool.py

支持的环境变量：
    MYSQL_DB / MYSQL_USER / MYSQL_HOST / MYSQL_PORT
    DB_PASSWORD（优先，兼容 docker 的 MYSQL_ROOT_PASSWORD）

实现：只依赖 Python 标准库 + mysql 客户端（避免引入 pymysql 等第三方依赖）。
导出顺序 = recommend_result.sort_order 升序（即"类目打散重排"后的展示顺序），
sort_order 相同时按 score DESC、id ASC；旧库无 sort_order 列时自动回退按 id 升序。
"""
import json
import os
import shutil
import subprocess

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, 'scripts', 'recommend_pool.json')

# 审计修复（P1-17）：不再硬编码 Windows 绝对路径，优先从 PATH 查找；
# 仅在 PATH 缺失时回退到常见安装位置，且用 os.path.join 保持跨平台。
FALLBACK_MYSQL_PATHS = (
    os.path.join('C:', os.sep, 'Program Files', 'MySQL', 'MySQL Server 8.0', 'bin', 'mysql.exe'),
    os.path.join('D:', os.sep, 'MYsql', 'bin', 'mysql.exe'),
    '/usr/bin/mysql',
    '/usr/local/bin/mysql',
    '/opt/homebrew/bin/mysql',
)


def find_mysql():
    path = shutil.which('mysql')
    if path:
        return path
    for cand in FALLBACK_MYSQL_PATHS:
        if os.path.exists(cand):
            return cand
    raise SystemExit('未找到 mysql 客户端，请安装后加入 PATH，或设置环境变量 MYSQL_BIN 指向可执行文件')


def resolve_mysql():
    """允许用 MYSQL_BIN 显式指定客户端，其余走自动查找。"""
    explicit = os.environ.get('MYSQL_BIN')
    if explicit:
        if not os.path.exists(explicit):
            raise SystemExit('MYSQL_BIN 指向的文件不存在：%s' % explicit)
        return explicit
    return find_mysql()


def resolve_password():
    # DB_PASSWORD 优先；docker-compose 注入的 MYSQL_ROOT_PASSWORD 作为回退
    return os.environ.get('DB_PASSWORD') or os.environ.get('MYSQL_ROOT_PASSWORD') or ''


def run_query(mysql, sql, env):
    cmd = [mysql, '-u' + os.environ.get('MYSQL_USER', 'root')]
    host = os.environ.get('MYSQL_HOST')
    port = os.environ.get('MYSQL_PORT')
    if host:
        cmd.append('-h' + host)
    if port:
        cmd.append('-P' + port)
    cmd += ['--default-character-set=utf8mb4', '-D', os.environ.get('MYSQL_DB', 'mall'),
            '-N', '-B', '-e', sql]
    return subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8',
                          errors='replace', env=env)


def main():
    mysql = resolve_mysql()
    # 密码通过 MYSQL_PWD 环境变量传给子进程：不出现在命令行参数里（更安全，也避免特殊字符转义问题）
    env = dict(os.environ)
    password = resolve_password()
    if password:
        env['MYSQL_PWD'] = password
    else:
        env.pop('MYSQL_PWD', None)

    sql = ('SELECT user_id, product_id, algorithm_type FROM recommend_result '
           'WHERE user_id IS NOT NULL ORDER BY user_id ASC, sort_order ASC, score DESC, id ASC')
    out = run_query(mysql, sql, env)
    if out.returncode != 0 and 'sort_order' in (out.stderr or ''):
        # 旧库未执行 V5__recommend_sort_order.sql：回退到按 id 升序导出
        sql = ('SELECT user_id, product_id, algorithm_type FROM recommend_result '
               'WHERE user_id IS NOT NULL ORDER BY user_id ASC, id ASC')
        out = run_query(mysql, sql, env)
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