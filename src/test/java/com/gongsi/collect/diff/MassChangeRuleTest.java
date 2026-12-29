package com.gongsi.collect.diff;

import com.gongsi.common.ProductType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

// 권역 급변 기준 - 운영 원문 60일에서 나온 값으로 고정
class MassChangeRuleTest {

    @ParameterizedTest
    @CsvSource({
            "10, 0, 20, 10, true",    // 2026-11-24 보험 주담대 누락
            "0, 10, 10, 20, true",    // 누락된 날을 기준으로 삼았을 때
            "4, 7, 56, 59, false",    // 2026-12-22 저축은행 주담대 월 공시
            "2, 0, 396, 394, false",  // 2026-11-04 저축은행 예금
            "5, 0, 8, 3, false",      // 5개까지는 허용
            "6, 0, 8, 2, true",
            "100, 0, 394, 294, true"  // 한 페이지 누락
    })
    void 실제_변동은_통과하고_누락은_막음(int closed, int added, int prev, int today, boolean expected) {
        DiffHold change = new DiffHold(LocalDate.of(2026, 11, 24), ProductType.MORT, "050000", closed, added, prev, today);

        assertThat(RateDiffService.isMassChange(change)).isEqualTo(expected);
    }
}
