-- 2026-11-24 보험 주담대 원문 누락으로 11-25 에 잘못 생긴 신규 상품 10건의 이벤트·이력 삭제
-- 순서: diffReplayJob 11-24 → 이 파일 → diffReplayJob 11-25
-- 사용: psql -v ON_ERROR_STOP=1 -f recover-diff-2026-11-24.sql
BEGIN;

CREATE TEMP TABLE false_new ON COMMIT DROP AS
SELECT e.id AS event_id, e.product_id
FROM change_event e JOIN product p ON p.id = e.product_id
WHERE e.occurred_on = '2026-11-25' AND e.event_type = 'NEW' AND e.product_option_id IS NULL
  AND p.product_type = 'MORT' AND p.fin_grp_no = '050000'
  AND p.first_seen_on < '2026-11-25' AND e.consumed_at IS NULL;

-- 대상이 10건이 아니거나 11-24 보류 기록이 없으면 전체 롤백
DO $$
BEGIN
    IF (SELECT count(*) FROM false_new) <> 10 THEN
        RAISE EXCEPTION '삭제 대상이 10건이 아님: %', (SELECT count(*) FROM false_new);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM diff_hold WHERE held_on = '2026-11-24' AND product_type = 'MORT'
                   AND fin_grp_no = '050000' AND accepted_at IS NULL) THEN
        RAISE EXCEPTION '11-24 보류 기록 없음 - diffReplayJob 11-24 를 먼저 돌린다';
    END IF;
END $$;

DELETE FROM rate_history h USING product_option o, false_new f
WHERE h.product_option_id = o.id AND o.product_id = f.product_id
  AND h.changed_on = '2026-11-25' AND h.old_value IS NULL;

DELETE FROM change_event e USING false_new f WHERE e.id = f.event_id;

COMMIT;
