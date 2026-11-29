# 공개 산출물 분리 및 재검증 결과

검증일: 2026-11-29, Asia/Seoul. 공개 대상은 더미 데이터 생성기·안전성 검사·의존성·스키마 계약·ARM64 helper·생성기 테스트·운영 매뉴얼·수량 및 안전성 보고서입니다. 내부 API·브라우저 검증 실행기, 재현 자료, 결과 JSON 및 접근제어 설계는 저장소 외부에 비공개로 보관합니다. 공개 파일에는 비공개 자료의 링크나 보관 경로를 기재하지 않습니다.

## 분리와 원본 보존

분리 전 Staging 원본 44개를 SHA256 검증 후 별도 보관했습니다. Git 줄바꿈 정규화로 바이트가 다른 작업 파일 8개도 함께 보존했습니다. 원래 API 실험실의 실행 코드·JSON·브라우저 자료·로컬 산출물과 필요한 원본 생성기 의존 파일을 함께 보관하여 의존성을 유지했습니다. 보관소와 하위 자료의 ACL을 전수 검사하여 현재 Windows 계정과 SYSTEM 이외의 허용 규칙이 없음을 확인했습니다.

기존 경로 24개를 공개 인덱스에서 제외했습니다. 나머지 20개에 독립 helper 파일 2개와 이 보고서를 추가하여 공개 파일은 23개입니다. API 검증 코드가 사용하던 Dockerfile은 동일한 Python digest·requirements를 사용하는 독립 `helper/` 경로로 분리했습니다. 공개 문서에서 내부 검증 자료 참조를 제거하고 일반적인 운영 전 정책 점검 안내만 유지했습니다.

## 스키마 계약

- `schema-contract.json`의 테이블 옵션 `AUTO_INCREMENT=<숫자>` 20개만 제거했습니다.
- 기존 `canonical_ddl`이 이미 이 카운터를 비교에서 제외하므로 계약 검증에 필요하지 않은 값입니다.
- 수정 전후 39개 DDL의 정규화 결과가 모두 같습니다. 컬럼의 AUTO_INCREMENT 속성 38개, 생성 컬럼, 인덱스, UNIQUE/FK, Enum 등은 보존했습니다.
- AUTO_INCREMENT 컬럼 속성을 제거한 DDL은 여전히 비교 불일치가 됨을 별도 확인했습니다. 생성기와 안전성 검사 코드는 변경하지 않았습니다.
- 원본 스키마 출처 체크섬은 원본 자료를 식별하는 값으로 유지합니다. 계약에는 데이터 행이 포함되어 있지 않습니다.

## 공개 파일만으로 실행한 테스트

내부 자료가 없는 별도 복사본에 공개 파일만 넣고 기존 Python 의존성·Spring crypto 6.5.1/spring-jcl 6.2.8과 새 로컬 Docker MySQL 8.4.13으로 실행했습니다. 생성기·안전성 코드와 기존 테스트 소스가 분리 전 원본과 동일함을 확인했습니다.

| 검증 | 결과 |
|---|---|
| 기존 MySQL 통합·회귀 테스트 | **25/25 성공**, 실패 0, 오류 0, 건너뜀 0; 테스트 실행 33.442초 |
| 수량·참조·워크스페이스·대표 계정 | 1,397행 및 기존 식별 정보 유지 |
| 잠금·최신 상태 재조회·접속 대상 핀·시간 경계 | 기존 회귀 검사 통과 |
| 실제 Spring BCrypt 검증·스키마 드리프트 거부 | 통과 |
| 실패 롤백·멱등 재실행·승인 정리·기존 행 보존 | 통과 |
| 공개 ARM64 Dockerfile 빌드 | 성공; 기존 빌드 캐시 사용, 컨텍스트는 requirements만 포함 |
| Linux/aarch64 helper 왕복 | precheck/dry-run/apply/멱등 재실행/verify/승인 cleanup 성공 |
| ARM64 생성·정리 및 보존 | 1,397행 생성·삭제, 기존 행 지문 동일, 충돌·외부 실행 대기행 0 |

완전한 네트워크 차단 상태의 별도 이미지 빌드는 의존성을 다운로드할 수 없어 실패했습니다. 캐시 없는 오프라인 신규 빌드는 지원한다고 주장하지 않습니다. 매뉴얼대로 네트워크를 사용할 수 있는 준비 환경에서 의존성 이미지를 먼저 만들고, 실행 환경에는 준비된 이미지를 전달해야 합니다.

재현 명령은 [README](README.md)의 로컬 Docker 통합 테스트와 [운영 helper 절차](PRODUCTION-HELPER.md)의 이미지 준비 부분을 참고하세요. 내부 API 실행기·Node 패키지는 필요하지 않습니다. 원시 실행 결과·상태 파일·캐시는 공개 인덱스에서 제외합니다. 이전 보고서와 JSON은 각 문서에 명시된 당시 실행 기록입니다.

## 최종 공개 범위

아래 경로는 모두 `deploy/oracle/demo/` 기준입니다.

```text
.gitignore
ANALYSIS.md
COUNTS.md
PRODUCTION-HELPER.md
PRODUCTION-SAFETY-RESULTS.json
PRODUCTION-SAFETY-RESULTS.md
PUBLICATION-RESULTS.md
PasswordCompatibility.java
README.md
TEST-RESULTS.json
TEST-RESULTS.md
dataset.py
demo.py
helper/Dockerfile
helper/Dockerfile.dockerignore
requirements.txt
safety.py
schema-contract.json
test-arm64-helper.ps1
test-local.ps1
test_arm64_helper.py
test_integration.py
test_safety_regressions.py
```

## 검증의 한계

이 기록은 생성기와 공개 파일의 독립 실행 검증입니다. 운영 서버·DB 접속, 운영 배포, 운영 환경변수 대조, Oracle 네이티브 성능·권한, 실제 BE/FE API 및 내부 보안 문제의 운영 수정 여부는 미검증입니다. 생성기는 공개 채용 접근 정책을 변경하지 않습니다. 운영 적용 전 공개 노출·신규 지원 허용 정책을 담당자가 별도로 확인해야 합니다.

BE/FE, 별도 접근제어 worktree, CI/CD는 수정하지 않았고 Commit·Push·PR을 수행하지 않았습니다. 공개 저장소 게시 전 최종 인덱스를 대상으로 인증정보·개인정보·운영 행 데이터·내부 재현 자료·불필요한 실행 파일의 부재와 문서 링크를 검사했습니다. 실제 인증정보로 보이는 값이나 실제 인물의 기록은 발견되지 않았습니다. 인증정보의 외부 유효성 확인이나 운영 값과의 대조는 수행하지 않았습니다.
