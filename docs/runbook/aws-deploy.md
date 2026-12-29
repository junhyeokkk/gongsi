# AWS 배포 런북 — EC2 + RDS (시드니)

수집 서버를 EC2 1대에 상시 띄우고, 매일 KST 09:00(실패 시 17:50 까지 백오프 재시도, 슬랙 알림)에 `dailyCollectJob` 을 돌린다.
결정 배경은 [ADR-0006](../adr/0006-ec2-rds-hosting.md).

```
main 머지 → GitHub Actions(release.yml) → GitHub Release build-<sha>
                                              ▲ 10분마다 확인 (gongsi-update.timer)
EC2 t4g.micro (퍼블릭 서브넷, 인바운드 0) ──5432──▶ RDS PostgreSQL 16 (프라이빗 서브넷)
비밀값: SSM Parameter Store /gongsi/*  → 기동 시 run.sh 가 읽음
```

프로젝트(Blank Slate) 계정 제약 — 2026-10-30 확인
- 리전은 **아시아 태평양(시드니) ap-southeast-2** 만 쓸 수 있다. 콘솔 헤더에 리전 메뉴가 없다
- OIDC 공급자·RDS 백업 7일 등은 '고급 기능 활성화'/'플랜 업그레이드'가 필요하다 — 누르지 않는다
- 계정 ID `437075213716`, VPC `vpc-05252c3b712ee4362`

> **데이터 보호**: 서버 첫 수집이 그날 15:00 KST 까지 확인되지 않으면 로컬에서 수동 실행한다.
> ```bash
> set -a && . ./.env && set +a && ./gradlew bootRun --args='--spring.main.web-application-type=none --spring.batch.job.enabled=true --spring.batch.job.name=dailyCollectJob targetDate=YYYY-MM-DD'
> ```
> 로컬에서 받은 날짜는 8단계로 RDS 에 옮긴다.

---

## 0. 예산 알림 (선택)

Billing → 예산 → **월별 비용 예산** `gongsi-monthly` 40 USD. 남은 크레딧은 콘솔 오른쪽 위 계정 메뉴에서 본다.

## 1. VPC

**VPC → VPC 생성 → VPC 등**: 이름 `gongsi`, `10.0.0.0/16`, AZ 2, 퍼블릭 2, 프라이빗 2,
NAT **없음**, VPC 엔드포인트 **S3 게이트웨이**(무료), DNS 두 개 체크.

## 2. 보안 그룹

| 이름 | 인바운드 | 아웃바운드 |
|---|---|---|
| `gongsi-ec2-sg` | **없음** (접속은 Session Manager) | 기본값 |
| `gongsi-rds-sg` | PostgreSQL 5432, 소스 `gongsi-ec2-sg` | 기본값 |

## 3. IAM — EC2 역할

**역할 생성 → AWS 서비스 → EC2**, 정책 `AmazonSSMManagedInstanceCore`, 이름 `gongsi-ec2-role`.
인라인 정책 `gongsi-ec2-app`:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    { "Effect": "Allow", "Action": "ssm:GetParametersByPath",
      "Resource": "arn:aws:ssm:ap-southeast-2:437075213716:parameter/gongsi" },
    { "Effect": "Allow", "Action": ["ssm:GetParameter", "ssm:GetParameters"],
      "Resource": "arn:aws:ssm:ap-southeast-2:437075213716:parameter/gongsi/*" },
    { "Effect": "Allow", "Action": "s3:ListBucket",
      "Resource": "arn:aws:s3:::gongsi-deploy-437075213716" },
    { "Effect": "Allow", "Action": "s3:GetObject",
      "Resource": "arn:aws:s3:::gongsi-deploy-437075213716/*" },
    { "Effect": "Allow", "Action": "s3:PutObject",
      "Resource": "arn:aws:s3:::gongsi-deploy-437075213716/raw_snapshot/*" }
  ]
}
```

S3 읽기는 8단계 데이터 이전, `raw_snapshot/*` 쓰기는 10단계 일별 백업에 쓴다.

## 4. EC2

**인스턴스 시작**: 이름 `gongsi-app`, Amazon Linux 2023 **64비트(Arm)**, **t4g.micro**,
키 페어 **없이 진행**, VPC `gongsi-vpc`, 서브넷 **public1**, 퍼블릭 IP **활성화**, 보안 그룹 `gongsi-ec2-sg`,
IAM 인스턴스 프로파일 `gongsi-ec2-role`, 사용자 데이터 [user-data.sh](../../deploy/ec2/user-data.sh).

상태 검사 2/2 후 **연결 → Session Manager**:

```bash
java -version 2>&1 | head -1; psql --version; free -m | grep -i swap
# 금감원은 curl 기본 User-Agent 를 끊는다 - Java UA 로 확인 (미등록 인증키 응답이면 통과)
curl -sS -A 'Java/21' 'https://finlife.fss.or.kr/finlifeapi/depositProductsSearch.json?auth=test&topFinGrpNo=020000&pageNo=1'
```

## 5. RDS

1. **서브넷 그룹** `gongsi-db-subnets`: `gongsi-vpc`, 2a·2b 의 **private 서브넷 2개만**
2. **데이터베이스 생성 → 전체 구성**(손쉬운 생성은 Default VPC 로 고정되므로 쓰지 않는다)

| 항목 | 값 |
|---|---|
| 엔진 / 버전 | PostgreSQL **16.x** |
| 템플릿 / 배포 | 프리 티어 / **단일 AZ** |
| 식별자 / 마스터 사용자 | `gongsi-db` / `gongsi` |
| 자격 증명 | **자체 관리** (`/ ' " @` 금지) |
| 클래스 / 스토리지 | **db.t4g.micro** / gp3 20GiB, 자동 조정 끔 |
| VPC / 서브넷 그룹 | `gongsi-vpc` / `gongsi-db-subnets` |
| 퍼블릭 액세스 / 보안 그룹 | **아니요** / `gongsi-rds-sg` 만 |
| 포트 | **5432** |
| 초기 DB 이름 | `gongsi` |
| 백업 보존 | **1일** (무료 플랜 상한, 7일은 거부됨) |
| 향상된 모니터링·로그 내보내기·백업 복제 | 끔 |
| 삭제 방지 | 켬 |

## 6. SSM Parameter Store

표준 계층으로 여섯 개. 이름 끝부분이 환경변수 이름이 된다 ([run.sh](../../deploy/ec2/run.sh)).

| 이름 | 유형 | 값 |
|---|---|---|
| `/gongsi/FINLIFE_API_KEY` | SecureString | 금감원 인증키 |
| `/gongsi/DB_PASS` | SecureString | RDS 마스터 암호 |
| `/gongsi/DB_HOST` | String | RDS 엔드포인트 (호스트 이름만) |
| `/gongsi/DB_USER` | String | `gongsi` |
| `/gongsi/DB_NAME` | String | `gongsi` |
| `/gongsi/ALERT_SLACK_WEBHOOK_URL` | SecureString | 슬랙 Incoming Webhook URL (없으면 알림을 로그로만 남김) |

run.sh 는 기동할 때만 읽으므로 값을 바꾸면 `sudo systemctl restart gongsi`.

## 7. 첫 배포

1. PR 을 main 에 머지 → **Actions → Release** 가 `build-<sha>` 릴리스를 만든다
2. Session Manager 에서 **한 번만**:

```bash
curl -fsSL https://github.com/junhyeokkk/gongsi/releases/latest/download/deploy.sh | sudo bash
```

3. `배포 완료: <sha>` 가 나오면 성공. 이후 main 머지는 타이머가 10분 안에 반영한다

```bash
systemctl status gongsi --no-pager
systemctl list-timers gongsi-update.timer --no-pager
sudo journalctl -u gongsi -n 50 --no-pager          # Flyway V1 적용, Started GongsiApplication
sudo journalctl -u gongsi-update -n 20 --no-pager   # 배포 기록
```

- 기동 확인에 실패하면 직전 jar 로 자동 복구하고 그 버전을 `/opt/gongsi/FAILED_VERSION` 에 남겨 다시 시도하지 않는다
- 즉시 재배포: `sudo systemctl start gongsi-update`

## 8. 데이터 이전 (다시 받을 수 없는 날짜)

7단계로 RDS 에 스키마가 생긴 **뒤에** 한다. 2026-10-30 기대값: `rows = 15`, `fingerprint = fe6888041ca597774d58bec43ded7193`

**로컬 PC** (레포 루트):

```bash
deploy/migrate/export-raw-snapshot.sh 2026-10-30 > .migration/raw_snapshot_2026-10-30.csv
docker compose exec -T postgres psql -U gongsi -d gongsi -v d=2026-10-30 < deploy/migrate/fingerprint.sql
```

**S3 콘솔**: 버킷 `gongsi-deploy-437075213716`(없으면 기본값으로 생성) → 폴더 `migration` → 업로드
`.migration/raw_snapshot_2026-10-30.csv`, `deploy/migrate/import.sql`, `deploy/migrate/fingerprint.sql`

**EC2 Session Manager**:

```bash
export AWS_REGION=ap-southeast-2 B=gongsi-deploy-437075213716
cd /tmp && aws s3 cp --recursive s3://$B/migration/ migration/ && cd migration

export PGHOST=$(aws ssm get-parameter --name /gongsi/DB_HOST --query Parameter.Value --output text)
export PGPASSWORD=$(aws ssm get-parameter --name /gongsi/DB_PASS --with-decryption --query Parameter.Value --output text)
export PGUSER=gongsi PGDATABASE=gongsi PGSSLMODE=require

psql -v d=2026-10-30 -f fingerprint.sql                              # 이전 전: rows 0
psql -v ON_ERROR_STOP=1 -f import.sql < raw_snapshot_2026-10-30.csv  # COPY 15, COMMIT
psql -v d=2026-10-30 -f fingerprint.sql                              # 로컬과 같아야 함
```

- 지문이 다르면 멈추고 RDS 의 그 날짜를 지운 뒤 다시 한다 — 로컬 원본은 지우지 않는다
- 같은 날짜를 두 번 넣으면 UNIQUE 위반으로 전체 롤백된다
- 끝나면 S3 `migration/` 삭제, `unset PGPASSWORD`

## 9. 매일 실행 확인

스케줄러는 KST 09:00~17:50 10분마다 깨어나 오늘 실행 기록(배치 메타 테이블)을 보고 판단한다.

- 완료됐으면 건너뛰고, 실패하면 마지막 종료 뒤 10분 → 30분 → 60분(이후 60분마다) 기다려 실패한 Step 부터 다시 돈다
- 상품이 급변한 상품군·권역은 보류하고 나머지만 적재한다. 종료 코드 `FAILED_NO_RETRY` 로 남고 재시도하지 않는다 → 아래 "급변 보류 처리"
- 수집 도중 앱이 재기동(배포·장애)되면 그 실행은 `STARTED` 로 남는다. 앱이 뜰 때 이전 JVM 이 남긴 running 실행을 찾아 Job·미완료 Step 을 `FAILED` 로 닫고 슬랙 "중단된 수집 정리" 를 보낸다. 그 뒤로는 일반 실패와 같아서 백오프 뒤 끊긴 Step 부터 다시 돈다 — DB 를 손으로 고칠 일은 없다
- 슬랙 알림: 매일 완료 요약(원문·상품·금리 변동·정규화 오류 — 안 오면 서버를 의심), 실패(단계·사유·다음 재시도 시각), 실패 뒤 복구, 급변 "원문 확인 필요", 오늘 자동 재시도 끝 "수동 실행 필요"

```bash
sudo journalctl -u gongsi --since today --no-pager | grep dailyCollectJob
psql -c "SELECT fetched_on, count(*) FROM raw_snapshot GROUP BY 1 ORDER BY 1"
psql -c "SELECT e.job_execution_id, e.status, s.step_name, s.exit_code, e.end_time
         FROM batch_job_execution e JOIN batch_step_execution s USING (job_execution_id)
         WHERE s.status <> 'COMPLETED' ORDER BY 1 DESC LIMIT 10"
```

"수동 실행 필요" 알림을 받으면 서버에서 수동 실행 (서비스를 멈출 때 끊긴 실행도 수동 실행 JVM 이 먼저 정리하고 이어 돈다):

```bash
sudo systemctl stop gongsi
sudo -u gongsi AWS_REGION=ap-southeast-2 /opt/gongsi/run.sh \
  --spring.main.web-application-type=none --spring.batch.job.enabled=true \
  --spring.batch.job.name=dailyCollectJob targetDate=YYYY-MM-DD
sudo systemctl start gongsi
```

### 급변 보류 처리

`psql -c "SELECT * FROM diff_hold WHERE accepted_at IS NULL ORDER BY held_on"` 로 보류한 권역과 상품 수를 본다.

- **원문 누락이면** 할 일이 없다. 상품이 돌아온 날 보류 전 수집일과 비교해 이어진다
- **실제 변동이면** 승인하고, 보류한 날부터 어제까지 날짜 순서로 변동 감지만 다시 돌린다

```bash
psql -c "UPDATE diff_hold SET accepted_at = now() WHERE held_on = 'YYYY-MM-DD' AND product_type = 'MORT' AND fin_grp_no = '050000'"
sudo systemctl stop gongsi   # 켜 두면 수동 JVM 이 돌고 있는 수집을 고아로 보고 닫는다
sudo -u gongsi AWS_REGION=ap-southeast-2 /opt/gongsi/run.sh \
  --spring.main.web-application-type=none --spring.batch.job.enabled=true \
  --spring.batch.job.name=diffReplayJob targetDate=YYYY-MM-DD
sudo systemctl start gongsi
```

다시 돌리기는 행을 더하기만 한다. 보류한 뒤 이미 적재된 날짜가 있으면, 그 상품군·권역의 `change_event`·이력 행을 먼저 지운다(알림이 나간 이벤트는 제외).

지난 날짜를 `dailyCollectJob` 으로 새로 돌리지 않는다. API 에 날짜 파라미터가 없어 오늘 원문이 그날 원문을 덮어쓴다.

## 10. 일별 백업 (raw_snapshot → S3)

RDS 자동 백업은 무료 플랜에서 1일만 남으므로, 매일 16:00 KST `gongsi-backup.timer` 가 그날치를
`s3://gongsi-deploy-437075213716/raw_snapshot/<날짜>.csv.gz` 와 `<날짜>.fingerprint` 로 남긴다.
그날 수집이 0행이면 백업하지 않고 실패로 journal 에 남긴다.

처음 도입할 때 한 번 — 3단계 정책에 `s3:PutObject` 문을 추가한 뒤, 새 Release 가 나오면:

```bash
curl -fsSL https://github.com/junhyeokkk/gongsi/releases/latest/download/deploy.sh | sudo FORCE=1 bash
sudo -u gongsi AWS_REGION=ap-southeast-2 BACKUP_BUCKET=gongsi-deploy-437075213716 /opt/gongsi/backup.sh 2026-10-30
sudo -u gongsi AWS_REGION=ap-southeast-2 BACKUP_BUCKET=gongsi-deploy-437075213716 /opt/gongsi/backup.sh 2026-10-31
systemctl list-timers gongsi-backup.timer --no-pager
```

확인: `sudo journalctl -u gongsi-backup --since today --no-pager | tail -3` → `백업 완료: <날짜> rows=15 fingerprint=15|...`

복구(빈 날짜에만): S3 에서 받은 파일로

```bash
gzip -dc 2026-10-30.csv.gz | psql -v ON_ERROR_STOP=1 -f deploy/migrate/import.sql
psql -At -v d=2026-10-30 -f /opt/gongsi/fingerprint.sql   # .fingerprint 파일과 같아야 함
```

## 롤백 · 정리

- 롤백: `sudo cp /opt/gongsi/app.jar.prev /opt/gongsi/app.jar && sudo systemctl restart gongsi`
- 중단: RDS 최종 스냅샷 → 삭제 방지 끄고 삭제 → EC2 종료 → S3·파라미터·역할 삭제.
  크레딧이 끝나기 전에 반드시 `pg_dump` 를 로컬로 받아 둔다 (ADR-0006)
