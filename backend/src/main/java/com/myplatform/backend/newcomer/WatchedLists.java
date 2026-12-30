package com.myplatform.backend.newcomer;

import com.myplatform.backend.service.QuantScreenerService;
import com.myplatform.backend.service.RecommendationService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 아침 '새로 든 종목' 알림이 지켜보는 목록들 — 저평가(화면과 같은 전체 보기 10종목)·마법의 공식 5·턴어라운드 2(종전 08:30 알림과 같은 수).
 * 주도주 상위 20 은 {@code leaders} 패키지가 내어 준다({@code @Order(2)}).
 */
@Configuration
class WatchedLists {

    static final int MAGIC_FORMULA = 5;
    static final int TURNAROUND = 2;

    @Bean
    @Order(1)
    WatchedList valueWatchedList(RecommendationService recommendationService) {
        return of("value", "💎 저평가 TOP 10", () -> {
            RecommendationService.Top5Response list = recommendationService.getValueTop10();
            if (!list.isDataAvailable()) throw new IllegalStateException("저평가 목록을 계산하지 못했다");
            return ranked(list.getItems(), RecommendationService.RecommendationDto::getStockCode,
                    RecommendationService.RecommendationDto::getStockName,
                    d -> parts(number("PER", d.getValuePer(), 1, "배"), number("PBR", d.getValuePbr(), 2, "배"),
                            capText(d.getValueMarketCapEok()), moveText(d.getReturn20d())));
        });
    }

    @Bean
    @Order(3)
    WatchedList magicFormulaWatchedList(QuantScreenerService quantScreenerService) {
        return of("magic-formula", "✨ 마법의 공식 상위 " + MAGIC_FORMULA, () -> ranked(
                quantScreenerService.getMagicFormulaStocks(MAGIC_FORMULA, null),
                com.myplatform.backend.dto.ScreenerResultDto::getStockCode, com.myplatform.backend.dto.ScreenerResultDto::getStockName,
                s -> parts(number("PER", s.getPer(), 1, "배"), number("ROE", s.getRoe(), 1, "%"),
                        number("영업이익률", s.getOperatingMargin(), 1, "%"))));
    }

    @Bean
    @Order(4)
    WatchedList turnaroundWatchedList(QuantScreenerService quantScreenerService) {
        return of("turnaround", "🔄 턴어라운드 상위 " + TURNAROUND, () -> ranked(
                quantScreenerService.getTurnaroundStocks(TURNAROUND),
                com.myplatform.backend.dto.ScreenerResultDto::getStockCode, com.myplatform.backend.dto.ScreenerResultDto::getStockName,
                s -> parts(QuantScreenerService.turnaroundText(s))));
    }

    private static WatchedList of(String key, String title, Supplier<List<WatchedList.Stock>> source) {
        return new WatchedList() {
            @Override
            public String key() {
                return key;
            }

            @Override
            public String title() {
                return title;
            }

            @Override
            public List<Stock> stocks() {
                return source.get();
            }
        };
    }

    private static <T> List<WatchedList.Stock> ranked(List<T> rows, java.util.function.Function<T, String> code,
                                                      java.util.function.Function<T, String> name,
                                                      java.util.function.Function<T, List<String>> detail) {
        List<WatchedList.Stock> out = new ArrayList<>();
        for (T row : rows) {
            List<String> words = new ArrayList<>();
            words.add((out.size() + 1) + "위");
            words.addAll(detail.apply(row));
            out.add(new WatchedList.Stock(code.apply(row), name.apply(row), String.join(" · ", words)));
        }
        return out;
    }

    /** 아는 값만 — 모르는 값은 0 이나 '-' 로 채우지 않고 뺀다. */
    private static List<String> parts(String... words) {
        List<String> out = new ArrayList<>();
        for (String w : words) if (w != null) out.add(w);
        return out;
    }

    private static String number(String label, BigDecimal value, int digits, String unit) {
        return value == null || value.signum() == 0 ? null
                : label + " " + value.setScale(digits, RoundingMode.HALF_UP).toPlainString() + unit;
    }

    /** '20거래일 +56.7%' — 주도주 줄과 같은 말. 싼 목록에 새로 든 까닭이 이익인지 주가 하락인지 가늠할 수 있게(2026-12-30). */
    static String moveText(BigDecimal pct) {
        return pct == null ? null : "20거래일 " + (pct.signum() > 0 ? "+" : "") + pct.setScale(1, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    /** 시가총액(억 원) — 1조 이상이면 '2.3조', 아니면 '1,457억'. */
    static String capText(BigDecimal eok) {
        if (eok == null || eok.signum() <= 0) return null;
        BigDecimal jo = new BigDecimal("10000");
        return "시가총액 " + (eok.compareTo(jo) >= 0
                ? String.format("%,.1f조", eok.divide(jo, 1, RoundingMode.HALF_UP))
                : String.format("%,.0f억", eok.setScale(0, RoundingMode.HALF_UP)));
    }
}
