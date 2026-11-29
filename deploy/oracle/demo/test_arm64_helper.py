"""전용 로컬 MySQL에서 ARM64 helper의 실제 생성/검증/정리 왕복. 운영 사용 금지."""
import json
import os
import platform
import secrets
import sys
from pathlib import Path

import demo
from safety import fingerprints, read_all, require


def main():
    require(platform.system() == "Linux" and platform.machine() in {"aarch64", "arm64"}, "Linux ARM64 helper 전용 검사입니다.")
    require(os.environ.get("DEMO_DB_NAME") == "calfit_demo_test" and os.environ.get("DEMO_DB_PORT") == "3306", "로컬 테스트 DB/공유 네임스페이스 전용입니다.")
    args = demo.parser().parse_args()
    require(args.command == "apply" and args.dataset == "arm64-helper-smoke-v1", "고정 테스트 데이터셋만 허용합니다.")
    def guard(event, values):
        if event == "socket.connect":
            address = values[1]
            require(isinstance(address, tuple) and address[0] == "127.0.0.1" and address[1] == 3306, "테스트 helper 외부 연결 금지")
    sys.addaudithook(guard)
    db = demo.connect()
    try:
        contract = demo.load_contract()
        before = read_all(db, contract)
        expected = {"workspaces": 3, "users": 3, "workspace_members": 3, "schedule": 3, "costs": 1}
        require({t: len(r) for t, r in before.items() if r} == expected and {r["workspace_id"] for r in before["workspaces"]} == {f"existing-test-{i}" for i in range(3)}, "MySQL 통합 테스트의 보존 fixture만 허용합니다.")
        baseline = fingerprints(before)
        db.rollback()
        for command in ("precheck", "dry-run"):
            args.command = command
            demo.execute(db, args)
        os.environ["DEMO_HR_PASSWORD"] = secrets.token_urlsafe(24)
        os.environ["DEMO_INTERVIEWER_PASSWORD"] = secrets.token_urlsafe(24)
        args.command = "apply"
        created = demo.execute(db, args)
        again = demo.execute(db, args)
        require("추가 삽입 0건" in again["결과"], "ARM64 재실행 멱등성 실패")
        args.command = "verify"
        verified = demo.execute(db, args)
        args.command = "cleanup"
        preview = demo.execute(db, args)
        args.approve = preview["명시적_승인_토큰"]
        cleaned = demo.execute(db, args)
        require(fingerprints(read_all(db, contract)) == baseline, "기존 데이터 지문 변경")
        require(sum(created["counts"].values()) == cleaned["삭제_수량"] == 1397, "ARM64 수량 불일치")
        output = dict(성공=True, 실행환경=f"{platform.system()}/{platform.machine()}", Python=platform.python_version(), MySQL="8.4.13", DB="calfit_demo_test", 네트워크="container:calfit-demo-mysql8413; loopback 3306", 운영_접속=False, 생성_수량=created["counts"], 삭제_수량=cleaned["삭제_수량"], 기존_행_지문_보존=True, 검증=verified["검증"], as_of=created["as_of"])
        (Path(args.state_dir) / "arm64-results.json").write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding="utf-8")
        print(json.dumps(output, ensure_ascii=False), flush=True)
    finally:
        db.rollback()
        db.close()


if __name__ == "__main__":
    main()
