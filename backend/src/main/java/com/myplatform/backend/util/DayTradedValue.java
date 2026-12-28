package com.myplatform.backend.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 하루 누적 거래대금·거래량을 읽는 규칙(2026-12-28) — 순수 함수.
 *
 * <p>KIS 현재가(FHKST01010100)와 분봉(FHKST03010200 의 output1) 응답은 둘 다 {@code acml_tr_pbmn}(누적 거래대금)과
 * {@code acml_vol}(누적 거래량)을 준다. 단위는 짐작하지 않고 나눈 값이 현재가와 견줄 만한지로 확인한다.
 */
public final class DayTradedValue {

    /**
     * 평균 체결가 ÷ 현재가가 이 배수를 넘으면 단위가 다른 값이다. 하루 가격 제한은 ±30% 지만 상장 첫날(공모가의 60~400%)과
     * 정리매매는 하루에 몇 배씩 움직이므로 넉넉히 둔다 — 단위 오해는 천 배·백만 배라 이 폭으로도 걸린다.
     */
    private static final BigDecimal MAX_RATIO = BigDecimal.valueOf(20);

    private DayTradedValue() {}

    /** 그날의 평균 체결가(VWAP) = 누적 거래대금 ÷ 누적 거래량, 원 단위. 하나라도 없거나 단위가 다른 값이면 null. */
    public static BigDecimal averagePrice(BigDecimal tradedValue, BigDecimal volume, BigDecimal price) {
        if (!positive(tradedValue) || !positive(volume) || !positive(price)) return null;
        BigDecimal average = tradedValue.divide(volume, 0, RoundingMode.HALF_UP);
        if (average.compareTo(price.multiply(MAX_RATIO)) > 0 || average.multiply(MAX_RATIO).compareTo(price) < 0) return null;
        return average;
    }

    /** 누적 거래대금 — KIS 실측이 쓸 만하면 그것, 아니면 현재가 × 거래량 추정, 둘 다 못 하면 null. */
    public static BigDecimal measuredOrEstimate(BigDecimal tradedValue, BigDecimal volume, BigDecimal price) {
        return averagePrice(tradedValue, volume, price) != null ? tradedValue : estimate(volume, price);
    }

    /**
     * 현재가 × 거래량 추정 — 실측이 있어도 <b>종전 정의를 지켜야 하는 곳</b>이 쓴다: 봇 스캘핑의 200억 잣대(봇 규칙은 사용자 결정으로만
     * 바꾼다)와 RVOL(쌓인 스냅샷 {@code signal_outcome.rvol_at_signal} 과 이어져야 한다). 하나라도 없으면 null.
     */
    public static BigDecimal estimate(BigDecimal volume, BigDecimal price) {
        return positive(price) && positive(volume) ? price.multiply(volume) : null;
    }

    private static boolean positive(BigDecimal v) {
        return v != null && v.signum() > 0;
    }
}
