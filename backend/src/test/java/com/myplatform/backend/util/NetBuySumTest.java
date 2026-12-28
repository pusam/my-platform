package com.myplatform.backend.util;

import com.myplatform.backend.entity.InvestorStockDaily;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 외국인+기관 순매수 합 — 주도주·저평가 두 목록이 같은 계산을 쓴다. */
class NetBuySumTest {

    private static InvestorStockDaily net(String foreign, String institution, String pension) {
        return InvestorStockDaily.builder()
                .foreignNet(foreign == null ? null : new BigDecimal(foreign))
                .institutionNet(institution == null ? null : new BigDecimal(institution))
                .pensionNet(pension == null ? null : new BigDecimal(pension)).build();
    }

    @Test
    @DisplayName("외국인+기관 순매수 합 — 기관 계에 연기금이 들어 있어 연기금을 또 더하지 않는다, 한쪽을 모르는 날은 세지 않는다")
    void addsForeignAndInstitutionOnly() {
        NetBuySum n = NetBuySum.of(List.of(
                net("100.5", "-30.25", "999"),     // 연기금 999 는 기관 −30.25 안에 이미 있다
                net("-20", "5", null),
                net(null, "77", null),             // 외국인을 모른다 — 그날 합은 모른다
                net("1", null, null)));

        assertThat(n.sumEok()).isEqualByComparingTo("55.25");
        assertThat(n.days()).isEqualTo(2);
    }

    @Test
    @DisplayName("더한 날이 하나도 없으면 0 이 아니라 모름(null)")
    void withoutUsableDaysIsUnknown() {
        assertThat(NetBuySum.of(List.of())).isNull();
        assertThat(NetBuySum.of(List.of(net(null, "1", null)))).isNull();
        assertThat(NetBuySum.of(null)).isNull();
    }
}
