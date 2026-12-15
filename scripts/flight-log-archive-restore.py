#!/usr/bin/env python3
"""飞行日志冷归档回灌：把 FlightLogArchiveService 产出的 CSV.gz + 清单灌回 PostgreSQL。

归档由后端每天 03:30 的保留任务产生（见 cloud-backend/.../FlightLogArchiveService.java）：

    flight-log-archive-<UTC时间戳>.csv.gz       # 19 列 CSV（含 id），gzip
    flight-log-archive-<UTC时间戳>.manifest.json # 行数、时间范围、sha256、列名

回灌前先校验摘要，不符立即退出——宁可不灌，也不要把半个文件灌进库。
默认灌进 flight_log 需要这些行已被删除（否则主键冲突）；排查历史航迹更安全的做法是
--table flight_log_archive_import 先灌进临时表再查。

安全约束（2026-12-15 上线前全检 F-07 / P2-6）：
  * --table 与清单里的 columns 一律按标识符白名单校验（^[a-z_][a-z0-9_]*$），
    columns 还必须与格式 v1 的 19 列固定清单完全一致——清单本身无签名，
    只校验 sha256 无法阻止"同时改 csv 与 manifest"的注入。
  * 回灌 flight_log 前自动按清单时间范围补建月度分区（调用库内
    ensure_flight_log_partition(date)，若函数不存在则提示并继续），
    否则 ≥30 天前的归档行会撞 `no partition of relation "flight_log"`。
  * 不设默认数据库/容器：--db 或 --db-url 必须显式给出，避免误灌生产库。

用法：
    python scripts/flight-log-archive-restore.py --archive flight-logs/archive/xxx.csv.gz --db aerofleet_prod
    python scripts/flight-log-archive-restore.py --archive xxx.csv.gz --verify-only
    python scripts/flight-log-archive-restore.py --archive xxx.csv.gz --db aerofleet_prod \
        --table flight_log_archive_import --create-table
    python scripts/flight-log-archive-restore.py --self-test

环境：需要能执行 psql。--container 指定 Docker 容器（默认空=走本机 psql），
或 --psql 指定本机 psql 路径 / 连接串走 --db-url。
"""

import argparse
import datetime
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time

IDENT_RE = re.compile(r"^[a-z_][a-z0-9_]*$")

# 与 FlightLogArchiveService.COLUMNS 完全一致（清单格式 flight-log-archive/1 固定 19 列）
EXPECTED_COLUMNS = [
    "id", "timestamp", "type", "sysid", "lat", "lon", "relative_alt",
    "groundspeed", "battery", "voltage", "mode", "armed", "online",
    "severity", "text", "tenant_id", "task_id", "formation_id", "seq",
]

# 默认走本机 psql；不再默认指向某个具体容器/库（原默认 opsmesh-p0a3-pg + aerofleet_prod
# 是别的项目的容器名与生产库名，照抄即误灌）。
DEFAULT_CONTAINER = ""


def validate_identifier(value, what):
    """标识符白名单：只允许小写字母/数字/下划线且不以数字开头。"""
    if not isinstance(value, str) or not IDENT_RE.match(value):
        sys.exit("非法%s：%r（只允许 ^[a-z_][a-z0-9_]*$）" % (what, value))
    return value


def validate_columns(columns, fmt):
    """校验清单列名：先逐个过标识符白名单，再与格式 v1 的固定列清单比对。"""
    if not isinstance(columns, list) or not columns:
        sys.exit("清单 columns 缺失或不是数组")
    for c in columns:
        validate_identifier(c, "列名")
    if fmt == "flight-log-archive/1" and columns != EXPECTED_COLUMNS:
        sys.exit("清单 columns 与 flight-log-archive/1 固定列清单不一致，拒绝回灌")
    return columns


def months_between(min_ts, max_ts):
    """返回 [min_ts, max_ts] 覆盖到的月份首日列表（UTC，'YYYY-MM-01'）。"""
    def parse(ts):
        s = ts.replace("Z", "+00:00")
        return datetime.datetime.fromisoformat(s).astimezone(datetime.timezone.utc)

    start = parse(min_ts)
    end = parse(max_ts)
    if end < start:
        start, end = end, start
    months = []
    y, m = start.year, start.month
    while (y, m) <= (end.year, end.month):
        months.append("%04d-%02d-01" % (y, m))
        m += 1
        if m == 13:
            y, m = y + 1, 1
    return months


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_manifest(archive, manifest_path):
    if manifest_path is None:
        manifest_path = archive[:-len(".csv.gz")] + ".manifest.json"
    if not os.path.exists(manifest_path):
        sys.exit("找不到清单 %s（归档必须带同名的 .manifest.json 才能回灌）" % manifest_path)
    with open(manifest_path, encoding="utf-8") as f:
        m = json.load(f)
    if m.get("format") != "flight-log-archive/1":
        sys.exit("不支持的清单格式：%r" % m.get("format"))
    return manifest_path, m


def verify(archive, manifest):
    actual = sha256_of(archive)
    if actual != manifest["sha256"]:
        sys.exit("摘要不一致：文件 %s，清单 %s —— 归档已损坏或被改过，拒绝回灌"
                 % (actual, manifest["sha256"]))
    print("摘要校验通过：sha256=%s… 行数=%d 时间=%s ~ %s"
          % (actual[:12], manifest["rows"], manifest["minTimestamp"], manifest["maxTimestamp"]))


def psql_cmd(args):
    if args.db_url:
        return [args.psql, args.db_url]
    base = [args.psql, "-U", args.user, "-d", args.db]
    if args.container:
        return ["docker", "exec", "-i", args.container] + base
    return base


def run_sql(args, sql):
    r = subprocess.run(psql_cmd(args) + ["-t", "-A", "-c", sql],
                       capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit("SQL 失败：%s\n%s" % (sql[:120], (r.stderr or "").strip()[:400]))
    return r.stdout.strip()


def count_rows(args, table):
    validate_identifier(table, "表名")
    out = run_sql(args, "select count(*) from %s;" % table)
    return int(out)


def ensure_partitions(args, manifest):
    """回灌 flight_log 前按清单时间范围补建月度分区（函数不存在时提示并继续）。"""
    if args.table != "flight_log" or args.no_ensure_partitions:
        return
    has_fn = run_sql(args, "select (to_regprocedure('ensure_flight_log_partition(date)') is not null)::text;")
    if has_fn.lower() not in ("t", "true", "1"):
        print("提示：库里没有 ensure_flight_log_partition(date) 函数；"
              "若 flight_log 已分区且目标月份分区缺失，COPY 会报 no partition。")
        return
    for month in months_between(manifest["minTimestamp"], manifest["maxTimestamp"]):
        created = run_sql(args, "select ensure_flight_log_partition('%s'::date);" % month)
        print("分区就绪：%s → %s" % (month, created))


def copy_in(args, table, archive, columns):
    """gunzip → COPY FROM STDIN WITH (FORMAT csv, HEADER true)。"""
    validate_identifier(table, "表名")
    for c in columns:
        validate_identifier(c, "列名")
    sql = ("COPY %s (%s) FROM STDIN WITH (FORMAT csv, HEADER true)"
           % (table, ",".join(columns)))
    cmd = psql_cmd(args) + ["-v", "ON_ERROR_STOP=1", "-c", sql]
    t = time.monotonic()
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE,
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    gunzip = subprocess.Popen([sys.executable, "-c",
                               "import gzip,sys,shutil;"
                               "shutil.copyfileobj(gzip.open(sys.argv[1],'rb'), sys.stdout.buffer)",
                               archive],
                              stdout=p.stdin, stderr=subprocess.PIPE)
    p.stdin.close()
    err = p.stderr.read().decode("utf-8", "replace")
    gunzip.wait()
    if gunzip.returncode != 0:
        p.kill()
        p.wait()
        gerr = gunzip.stderr.read().decode("utf-8", "replace")
        sys.exit("解压失败（%s）：%s" % (archive, gerr.strip()[:400]))
    rc = p.wait()
    dur = time.monotonic() - t
    if rc != 0:
        sys.exit("COPY 失败（%s）：%s" % (table, err.strip()[:500]))
    return round(dur, 2)


CREATE_TABLE_SQL = """
create table if not exists {table} (like flight_log including defaults)
"""


def self_test():
    """无库自测：标识符白名单、列清单校验、月份枚举。CI repo-gates 会跑。"""
    ok = 0

    def check(cond, msg):
        nonlocal ok
        if not cond:
            sys.exit("self-test FAILED: " + msg)
        ok += 1

    # 标识符白名单
    for good in ("flight_log", "flight_log_archive_import", "_tmp", "a1"):
        check(validate_identifier(good, "t") == good, "合法标识符被拒: %s" % good)
    for bad in ("x; drop table y", "Flight", "1abc", "", None, "a b", "a.b"):
        try:
            validate_identifier(bad, "t")
            sys.exit("self-test FAILED: 非法标识符被放行: %r" % (bad,))
        except SystemExit as e:
            if "self-test FAILED" in str(e):
                raise
        ok += 1

    # 列清单：v1 固定清单通过；改一列/注入都拒
    check(validate_columns(list(EXPECTED_COLUMNS), "flight-log-archive/1") == EXPECTED_COLUMNS,
          "固定列清单被拒")
    for bad_cols in (["id", "x; drop table flight_log"], EXPECTED_COLUMNS[:-1],
                     ["id", "id"], "id,timestamp"):
        try:
            validate_columns(bad_cols, "flight-log-archive/1")
            sys.exit("self-test FAILED: 非法 columns 被放行: %r" % (bad_cols,))
        except SystemExit as e:
            if "self-test FAILED" in str(e):
                raise
        ok += 1

    # 月份枚举：跨年 + 同月
    check(months_between("2026-11-20T00:00:00Z", "2027-02-01T00:00:00Z")
          == ["2026-11-01", "2026-12-01", "2027-01-01", "2027-02-01"], "跨年月份枚举错")
    check(months_between("2026-12-05T10:00:00Z", "2026-12-06T10:00:00Z")
          == ["2026-12-01"], "同月枚举错")
    print("flight-log-archive-restore self-test OK: %d checks" % ok)


def main():
    ap = argparse.ArgumentParser(description="flight_log 冷归档回灌")
    ap.add_argument("--archive", help="*.csv.gz 路径")
    ap.add_argument("--manifest", help="清单路径（默认同名 .manifest.json）")
    ap.add_argument("--container", default=DEFAULT_CONTAINER,
                    help="docker 容器名；默认空串=走本机 psql")
    ap.add_argument("--psql", default="psql", help="psql 可执行文件")
    ap.add_argument("--db-url", help="完整连接串（优先于容器/用户/库）")
    ap.add_argument("--db", help="数据库名（非 --db-url 时必填；不再默认指向任何库）")
    ap.add_argument("--user", default="aerofleet")
    ap.add_argument("--table", default="flight_log", help="目标表；建议先在临时表上回灌核对")
    ap.add_argument("--create-table", action="store_true",
                    help="目标表不存在时按 flight_log 结构建（仅 --table 非 flight_log 时有意义）")
    ap.add_argument("--no-ensure-partitions", action="store_true",
                    help="跳过回灌 flight_log 前的月度分区自动补建")
    ap.add_argument("--verify-only", action="store_true", help="只校验摘要与行数，不写入")
    ap.add_argument("--dry-run", action="store_true", help="解压数行并退出，不连库")
    ap.add_argument("--self-test", action="store_true", help="无库自测后退出")
    args = ap.parse_args()

    if args.self_test:
        self_test()
        return

    if not args.archive:
        ap.error("--archive is required（除非 --self-test）")
    if not os.path.exists(args.archive):
        sys.exit("找不到归档文件：%s" % (args.archive,))
    validate_identifier(args.table, "表名")
    manifest_path, manifest = load_manifest(args.archive, args.manifest)
    print("清单：%s" % manifest_path)
    verify(args.archive, manifest)
    columns = validate_columns(manifest.get("columns"), manifest.get("format"))

    if args.dry_run:
        n = subprocess.run([sys.executable, "-c",
                            "import gzip,sys;print(sum(1 for _ in gzip.open(sys.argv[1],'rt',encoding='utf-8')))",
                            args.archive], capture_output=True, text=True)
        print("dry-run：文件物理行数 %s（含 1 行表头；字段内换行会让它大于 rows）"
              % n.stdout.strip())
        return

    if args.verify_only:
        return

    if not args.db_url and not args.db:
        sys.exit("必须显式指定 --db（或 --db-url）；不再默认指向任何数据库")
    if args.db_url and not shutil.which(args.psql):
        sys.exit("找不到 psql：%s" % args.psql)
    if args.container and shutil.which("docker") is None:
        sys.exit("找不到 docker；用 --container '' 走本机 psql")

    if args.create_table and args.table != "flight_log":
        run_sql(args, CREATE_TABLE_SQL.format(table=args.table))
        print("已确保表 %s 存在（like flight_log）" % args.table)

    ensure_partitions(args, manifest)

    before = count_rows(args, args.table)
    dur = copy_in(args, args.table, args.archive, columns)
    after = count_rows(args, args.table)
    delta = after - before
    print("COPY 完成：%.2fs，目标表 %s 行数 %d → %d（+%d，清单 %d）"
          % (dur, args.table, before, after, delta, manifest["rows"]))
    if delta != manifest["rows"]:
        sys.exit("行数不符：清单 %d，实际写入 %d —— 请检查是否部分行已存在或有重复"
                 % (manifest["rows"], delta))

    if args.table == "flight_log":
        run_sql(args, "select setval(pg_get_serial_sequence('flight_log','id'),"
                      " greatest((select coalesce(max(id),1) from flight_log),1));")
        print("已把 flight_log 的 id 序列推进到 max(id)")
    else:
        print("提示：临时表回灌可用 select * from %s where tenant_id=? order by timestamp" % args.table)


if __name__ == "__main__":
    main()
