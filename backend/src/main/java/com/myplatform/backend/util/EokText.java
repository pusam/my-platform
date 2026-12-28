package com.myplatform.backend.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

/**
 * 억 원 단위 금액을 사람이 읽는 글자로(2026-12-29) — 화면({@code marketDataLabels.tradedEokText})과 같은 자릿수. 텔레그램 문구용.
 *
 * <p>'195조' · '83.3조' · '909억' · '12.3억' · '4.96억' · '3,300만원'. 0 은 '0원', 음수는 '-'를 앞에 붙인다.
 */
public final class EokText {

    private static final BigDecimal JO = new BigDecimal("10000");
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private EokText() {}

    public static String of(BigDecimal eok) {
        if (eok.signum() == 0) return "0원";
        if (eok.signum() < 0) return "-" + of(eok.negate());
        if (eok.compareTo(JO) >= 0) {
            BigDecimal jo = eok.divide(JO, 4, RoundingMode.HALF_UP);
            return jo.compareTo(HUNDRED) >= 0 ? grouped(jo, 0) + "조" : jo.setScale(1, RoundingMode.HALF_UP).toPlainString() + "조";
        }
        if (eok.compareTo(BigDecimal.ONE) < 0) return grouped(eok.multiply(JO), 0) + "만원";
        int digits = eok.compareTo(HUNDRED) >= 0 ? 0 : eok.compareTo(BigDecimal.TEN) >= 0 ? 1 : 2;
        return (digits == 0 ? grouped(eok, 0) : trimmed(eok, digits)) + "억";
    }

    private static String grouped(BigDecimal v, int digits) {
        return String.format(Locale.ROOT, "%,d", v.setScale(digits, RoundingMode.HALF_UP).longValue());
    }

    private static String trimmed(BigDecimal v, int digits) {
        return v.setScale(digits, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
