package com.myplatform.backend.preliminaryresult;

import com.myplatform.backend.util.EokText;

import java.math.BigDecimal;

/**
 * 먼저 나온 실적을 글로(2026-12-29) — 텔레그램 두 알림(보유·관심 종목의 실적 공시, 목록 회사의 새 실적)이 같은 말로 적는다. 순수 함수.
 * 좋고 나쁨을 말하지 않는다: 1년 전 값과 나란히만 적고, 모르는 값은 줄을 뺀다.
 */
public final class PreliminaryResultText {

    private PreliminaryResultText() {}

    /** '7~9월 실적(잠정)' — 한 해 실적 공시에서 만든 분기면 어떻게 만들었는지 적는다. */
    public static String period(PreliminaryResult r, boolean fromAnnual) {
        int last = r.getPeriodEnd().getMonthValue();
        int first = r.getPeriodEnd().minusMonths(2).getMonthValue();
        int start = r.getPeriodEnd().minusMonths(11).getMonthValue();   // 회계연도의 첫 달
        int before = r.getPeriodEnd().minusMonths(3).getMonthValue();
        return String.format("%d~%d월 실적(%s)", first, last, fromAnnual ? "한 해 실적에서 " + start + "~" + before + "월을 뺀 값" : "잠정");
    }

    /** 매출·영업이익·순이익 줄 — 줄마다 줄바꿈으로 끝난다. */
    public static String figures(PreliminaryResult r) {
        return (r.getRevenue() == null ? "" : "매출 " + EokText.of(r.getRevenue())
                + (r.getRevenueYearAgo() == null ? "" : " · 1년 전 " + EokText.of(r.getRevenueYearAgo())) + "\n")
                + profitLine("영업", r.getOperatingProfit(), r.getOperatingProfitYearAgo())
                + profitLine("순", r.getNetIncome(), r.getNetIncomeYearAgo());
    }

    /** '영업이익 107조 · 1년 전 12.2조' — 부호가 바뀌었으면 '1년 전엔 손실 3억'처럼 말로 적는다. */
    private static String profitLine(String kind, BigDecimal now, BigDecimal yearAgo) {
        if (now == null) return "";
        String text = kind + (now.signum() < 0 ? "손실 " : "이익 ") + EokText.of(now.abs());
        if (yearAgo != null) {
            boolean flipped = now.signum() < 0 != yearAgo.signum() < 0;
            text += " · 1년 전" + (flipped ? yearAgo.signum() < 0 ? "엔 손실 " : "엔 이익 " : " ") + EokText.of(yearAgo.abs());
        }
        return text + "\n";
    }
}
