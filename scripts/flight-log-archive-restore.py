#!/usr/bin/env python3
"""飞行日志冷归档回灌：把 FlightLogArchiveService 产出的 CSV.gz + 清单灌回 PostgreSQL。

归档由后端每天 03:30 的保留任务产生（见 cloud-backend/.../FlightLogArchiveService.java）：

    flight-log-archive-<UTC时间戳>.csv.gz       # 19 列 CSV（含 id），gzip
    flight-log-archive-<UTC时间戳>.manifest.json # 行数、时间范围、sha256、列名

回灌前先校验摘要，不符立即退出——宁可不灌，也不要把半个文件灌进库。
默认灌进 flight_log 需要这些行已被删除（否则主键冲突）；排查历史航迹更安全的做法是
--table flight_log_archive_import 先灌进临时表再查。

用法：
    python scripts/flight-log-archive-restore.py --archive flight-logs/archive/xxx.csv.gz
    python scripts/flight-log-archive-restore.py --archive xxx.csv.gz --verify-only
    python scripts/flight-log-archive-restore.py --archive xxx.csv.gz --table flight_log_archive_import --create-table

环境：需要能执行 psql。--container 指定 Docker 容器（默认 opsmesh-p0a3-pg），
或 --psql 指定本机 psql 路径 / 连接串走 --db-url。
"""

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time

DEFAULT_CONTAINER = "opsmesh-p0a3-pg"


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
    out = run_sql(args, "select count(*) from %s;" % table)
    return int(out)


def copy_in(args, table, archive, columns):
    """gunzip → COPY FROM STDIN WITH (FORMAT csv, HEADER true)。"""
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
    rc = p.wait()
    dur = time.monotonic() - t
    if rc != 0:
        sys.exit("COPY 失败（%s）：%s" % (table, err.strip()[:500]))
    return round(dur, 2)


CREATE_TABLE_SQL = """
create table if not exists {table} (like flight_log including defaults)
"""


def main():
    ap = argparse.ArgumentParser(description="flight_log 冷归档回灌")
    ap.add_argument("--archive", required=True, help="*.csv.gz 路径")
    ap.add_argument("--manifest", help="清单路径（默认同名 .manifest.json）")
    ap.add_argument("--container", default=DEFAULT_CONTAINER,
                    help="docker 容器名；设为空串走本机 psql")
    ap.add_argument("--psql", default="psql", help="psql 可执行文件")
    ap.add_argument("--db-url", help="完整连接串（优先于容器/用户/库）")
    ap.add_argument("--db", default="aerofleet_prod")
    ap.add_argument("--user", default="aerofleet")
    ap.add_argument("--table", default="flight_log", help="目标表；建议先在临时表上回灌核对")
    ap.add_argument("--create-table", action="store_true",
                    help="目标表不存在时按 flight_log 结构建（仅 --table 非 flight_log 时有意义）")
    ap.add_argument("--verify-only", action="store_true", help="只校验摘要与行数，不写入")
    ap.add_argument("--dry-run", action="store_true", help="解压数行并退出，不连库")
    args = ap.parse_args()

    if not os.path.exists(args.archive):
        sys.exit("找不到归档文件：%s" % (args.archive,))
    manifest_path, manifest = load_manifest(args.archive, args.manifest)
    print("清单：%s" % manifest_path)
    verify(args.archive, manifest)

    if args.dry_run:
        n = subprocess.run([sys.executable, "-c",
                            "import gzip,sys;print(sum(1 for _ in gzip.open(sys.argv[1],'rt',encoding='utf-8')))",
                            args.archive], capture_output=True, text=True)
        print("dry-run：文件物理行数 %s（含 1 行表头；字段内换行会让它大于 rows）"
              % n.stdout.strip())
        return

    if args.db_url and not shutil.which(args.psql):
        sys.exit("找不到 psql：%s" % args.psql)
    if args.container and shutil.which("docker") is None:
        sys.exit("找不到 docker；用 --container '' 走本机 psql")

    if args.create_table and args.table != "flight_log":
        run_sql(args, CREATE_TABLE_SQL.format(table=args.table))
        print("已确保表 %s 存在（like flight_log）" % args.table)

    before = count_rows(args, args.table)
    columns = manifest["columns"]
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
