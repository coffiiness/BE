#!/usr/bin/env python3
"""자동 초기화용 읽기 전용 DB 점검 및 일반 Workspace/보존 계정 검증 helper."""
import argparse
import json
from pathlib import Path
import sys

import pymysql

import demo
import reset
from safety import SafetyError, digest, query, read_all, require, schema_check


def preserved_summary(current, manifest, args):
    old_plan = demo.plan_for(args, manifest)
    require(len(manifest["order"]) == len(old_plan["nodes"]), "상태 파일의 생성 행 수가 계획과 다릅니다.")
    indexed = {t: {r.get("id", r.get("name")): r for r in rows} for t, rows in current.items()}
    preserved_ids = {t: set() for t in current}
    for node, (table, record_id) in zip(old_plan["nodes"], manifest["order"]):
        require(node["table"] == table, "상태 파일의 생성 순서가 계획과 다릅니다.")
        if table in reset.PRESERVE:
            row = indexed[table].get(record_id)
            require(row is not None and digest(row) == manifest["records"].get(table, {}).get(str(record_id)),
                    f"보존 행이 누락되거나 변경되었습니다: {table}")
            preserved_ids[table].add(record_id)
    emails = {r["email"] for r in current["users"] if r["id"] in preserved_ids["users"]}
    require(len(emails) == 20, "보존 대상 시연 계정 20명이 필요합니다.")
    owned_ids = {}
    for table, rows in current.items():
        ids = set()
        for row in rows:
            if ((table == "users" and row["id"] in preserved_ids["users"]) or
                    (table == "email_verification_tokens" and row["user_email"] in emails) or
                    row.get("tenant_id") == reset.TENANT or row.get("workspace_id") == reset.TENANT):
                ids.add(row["id"])
        owned_ids[table] = ids
    normal_rows = {
        table: [row for row in rows if row.get("id") not in owned_ids[table]]
        for table, rows in current.items()
    }
    preserved_demo_rows = {
        table: [row for row in current[table] if row["id"] in preserved_ids[table]]
        for table in sorted(reset.PRESERVE)
    }
    preserved_demo_count = sum(len(rows) for rows in preserved_demo_rows.values())
    require(preserved_demo_count == 46, f"보존 시연 행 수가 46이 아닙니다: {preserved_demo_count}")
    return {
        "normal_digest": reset.snapshot(normal_rows),
        "preserved_demo_digest": reset.snapshot(preserved_demo_rows),
        "normal_workspace_count": len(normal_rows["workspaces"]),
        "normal_row_counts": {t: len(rows) for t, rows in normal_rows.items() if rows},
        "preserved_demo_count": preserved_demo_count,
    }


def run_pre_check(db, args):
    require(args.dataset == reset.DATASET, "고정 coffininess-demo-v1 Dataset만 허용합니다.")
    target = demo.binding(db)
    demo.check_target(args, target)
    contract = demo.load_contract()
    schema_check(db, contract)
    reset.require_process_privilege(db)
    path = Path(args.state_dir).resolve() / (reset.DATASET + ".json")
    reset.assert_no_pending_reset(path)
    manifest = demo.read_manifest(path, args, target, contract)
    require(manifest and manifest["phase"] == "APPLIED", "기존 APPLIED 상태 파일이 필요합니다.")
    others = query(db, "SELECT ID, COMMAND, TIME FROM information_schema.PROCESSLIST "
                       "WHERE ID<>CONNECTION_ID() AND COMMAND<>'Daemon'")
    active_trx = query(db, "SELECT COUNT(*) AS n FROM information_schema.INNODB_TRX "
                           "WHERE trx_mysql_thread_id <> CONNECTION_ID()")[0]["n"]
    active_locks = query(db, "SELECT name FROM shedlock WHERE lock_until > CURRENT_TIMESTAMP(3)")
    current = read_all(db, contract, lock=False)
    summary = preserved_summary(current, manifest, args)
    db.rollback()
    ready = (len(others) == 0 and active_trx == 0 and len(active_locks) == 0)
    return {
        "결과": "사전 DB 상태 확인 통과" if ready else "사전 DB 활성 연결/트랜잭션/잠금 대기 필요",
        "ready_for_backup": ready,
        "binding": target,
        "other_session_count": len(others),
        "active_trx_count": int(active_trx),
        "active_shedlock_count": len(active_locks),
        **summary,
    }, (0 if ready else 2)


def run_post_verify(db, args):
    require(args.dataset == reset.DATASET, "고정 coffininess-demo-v1 Dataset만 허용합니다.")
    verify_args = demo.parser().parse_args([
        "verify",
        "--dataset", reset.DATASET,
        "--state-dir", args.state_dir,
        "--expected-server-uuid", args.expected_server_uuid,
        "--expected-db-name", args.expected_db_name,
    ])
    verify_result = demo.execute(db, verify_args)
    require(sum(verify_result["counts"].values()) == 1397, "초기화 후 시연 데이터 총 행 수가 1,397이 아닙니다.")
    contract = demo.load_contract()
    target = demo.binding(db)
    path = Path(args.state_dir).resolve() / (reset.DATASET + ".json")
    manifest = demo.read_manifest(path, verify_args, target, contract)
    require(manifest and manifest["phase"] == "APPLIED", "초기화 후 APPLIED 상태 파일이 아닙니다.")
    current = read_all(db, contract, lock=False)
    summary = preserved_summary(current, manifest, verify_args)
    db.rollback()
    if args.expected_normal_digest:
        require(summary["normal_digest"] == args.expected_normal_digest,
                "일반 Workspace 또는 전역 데이터 스냅샷이 초기화 전후 일치하지 않습니다.")
    if args.expected_preserved_demo_digest:
        require(summary["preserved_demo_digest"] == args.expected_preserved_demo_digest,
                "보존 시연 46행(Workspace/계정/비밀번호/멤버십/기본 그룹) 스냅샷이 일치하지 않습니다.")
    return {
        "결과": "초기화 결과 및 일반 데이터 보존 검증 통과",
        "binding": target,
        "as_of": manifest.get("as_of"),
        "anchor": manifest.get("anchor"),
        "counts": verify_result["counts"],
        "총_행수": sum(verify_result["counts"].values()),
        "검증": verify_result["검증"],
        "대시보드": verify_result["대시보드"],
        **summary,
    }, 0


def build_parser():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("mode", choices=["pre-check", "post-verify"])
    p.add_argument("--dataset", default=reset.DATASET)
    p.add_argument("--state-dir", required=True)
    p.add_argument("--expected-server-uuid", required=True)
    p.add_argument("--expected-db-name", required=True)
    p.add_argument("--expected-normal-digest")
    p.add_argument("--expected-preserved-demo-digest")
    return p


def main():
    args = build_parser().parse_args()
    # demo.check_target requires args.command
    args.command = "verify"
    db = None
    try:
        db = demo.connect()
        if args.mode == "pre-check":
            result, code = run_pre_check(db, args)
        else:
            result, code = run_post_verify(db, args)
        print(json.dumps(result, ensure_ascii=False, indent=2, default=str))
        return code
    except (SafetyError, ValueError, OSError, pymysql.MySQLError) as error:
        if db:
            db.rollback()
        message = str(error) if isinstance(error, SafetyError) else f"{type(error).__name__}: 읽기 전용 DB 검증 실패"
        print(json.dumps({"결과": "중단", "이유": message}, ensure_ascii=False), file=sys.stderr)
        return 1
    finally:
        if db:
            db.close()


if __name__ == "__main__":
    sys.exit(main())
