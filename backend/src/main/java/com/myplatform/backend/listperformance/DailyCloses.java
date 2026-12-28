package com.myplatform.backend.listperformance;

import java.time.LocalDate;
import java.util.Map;
import java.util.NavigableMap;

/**
 * 날짜별 종가 — 종목코드 → 원, 코스피 종가. 값을 모르는 날은 들어 있지 않다(다른 날의 값으로 채우지 않는다).
 */
public record DailyCloses(NavigableMap<LocalDate, Map<String, Double>> stocks, Map<LocalDate, Double> kospi) {

    /** 그날 그 종목의 종가. 모르면 null. */
    Double of(String code, LocalDate day) {
        Map<String, Double> prices = stocks.get(day);
        return prices == null ? null : prices.get(code);
    }

    /** 그날 종목 값과 코스피 값이 둘 다 있는가. */
    boolean has(LocalDate day) {
        return stocks.containsKey(day) && kospi.containsKey(day);
    }
}
