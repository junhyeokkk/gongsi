package com.gongsi.collect.diff;

import com.gongsi.common.ProductType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

// diff_hold 읽기·쓰기
@Repository
public class DiffHoldRepository {

    private final JdbcTemplate jdbc;

    public DiffHoldRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // 사람이 실제 변동으로 승인한 권역
    public Set<String> acceptedGroups(ProductType type, LocalDate day) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT fin_grp_no FROM diff_hold
                WHERE held_on = ? AND product_type = ? AND accepted_at IS NOT NULL
                """, String.class, Date.valueOf(day), type.name()));
    }

    // 보류 기록 (다시 돌리면 수만 갱신)
    public void hold(DiffHold h) {
        jdbc.update("""
                INSERT INTO diff_hold (held_on, product_type, fin_grp_no, closed_count, new_count, prev_count, today_count)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (held_on, product_type, fin_grp_no)
                DO UPDATE SET closed_count = EXCLUDED.closed_count, new_count = EXCLUDED.new_count,
                    prev_count = EXCLUDED.prev_count, today_count = EXCLUDED.today_count
                """, Date.valueOf(h.heldOn()), h.type().name(), h.finGrpNo(),
                h.closed(), h.added(), h.prevProducts(), h.todayProducts());
    }

    // 급변이 아니게 된 권역의 보류 해제 (승인 기록은 남긴다)
    public void release(ProductType type, LocalDate day, String finGrpNo) {
        jdbc.update("""
                DELETE FROM diff_hold
                WHERE held_on = ? AND product_type = ? AND fin_grp_no = ? AND accepted_at IS NULL
                """, Date.valueOf(day), type.name(), finGrpNo);
    }
}
