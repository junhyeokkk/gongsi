-- 상품이 급변해 변동 감지를 보류한 날짜·상품군·권역 (수집 전용)
-- 보류한 날의 원문은 다음 날 비교 기준으로 쓰지 않는다. 실제 변동이면 accepted_at 을 채우고 다시 돌린다
CREATE TABLE diff_hold (
    id           BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    held_on      DATE         NOT NULL,
    product_type VARCHAR(8)   NOT NULL,
    fin_grp_no   VARCHAR(6)   NOT NULL,
    closed_count INT          NOT NULL,  -- 사라진 상품 수
    new_count    INT          NOT NULL,  -- 생긴 상품 수
    prev_count   INT          NOT NULL,  -- 직전 원문 상품 수
    today_count  INT          NOT NULL,  -- 그날 원문 상품 수
    accepted_at  TIMESTAMPTZ,            -- 사람이 실제 변동으로 확인한 시각
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uk_diff_hold UNIQUE (held_on, product_type, fin_grp_no)
);
