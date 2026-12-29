package com.gongsi.collect.diff;

import com.gongsi.common.ProductType;

import java.time.LocalDate;

// 급변으로 비교를 보류한 권역 하나 - 사라진·생긴 상품 수와 직전·오늘 상품 수
public record DiffHold(LocalDate heldOn, ProductType type, String finGrpNo,
                       int closed, int added, int prevProducts, int todayProducts) {

    // 예) MORT/050000 closed=10/20 new=0/10
    String describe() {
        return "%s/%s closed=%d/%d new=%d/%d".formatted(type, finGrpNo, closed, prevProducts, added, todayProducts);
    }
}
