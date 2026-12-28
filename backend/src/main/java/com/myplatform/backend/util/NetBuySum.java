package com.myplatform.backend.util;

import com.myplatform.backend.entity.InvestorStockDaily;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;

/**
 * 외국인 + 기관 순매수 합(억 원)과 그 합에 든 날 수 — 확정치 표의 행에서. 순수. 주도주·저평가 두 목록이 같은 계산을 쓴다.
 *
 * <p>두 값이 다 있는 날만 더한다(한쪽만 있으면 그날 합은 모른다). 기관 계에 연기금이 들어 있으므로 연기금을 따로 더하지 않는다(§4c 수급).
 */
public record NetBuySum(BigDecimal sumEok, int days) {

    /** 더한 날이 없으면 null — 0 이 아니라 모름이다. */
    public static NetBuySum of(Collection<InvestorStockDaily> rows) {
        if (rows == null) return null;
        BigDecimal sum = BigDecimal.ZERO;
        int days = 0;
        for (InvestorStockDaily r : rows) {
            if (r == null || r.getForeignNet() == null || r.getInstitutionNet() == null) continue;
            sum = sum.add(r.getForeignNet()).add(r.getInstitutionNet());
            days++;
        }
        return days == 0 ? null : new NetBuySum(sum.setScale(2, RoundingMode.HALF_UP), days);
    }
}
