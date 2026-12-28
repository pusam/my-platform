package com.myplatform.backend.service;

import com.myplatform.backend.dto.RiskAnalysisDto.NewsItem;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 뉴스 제목만 보고 가리는 규칙(2026-12-28) — 순수 함수. 재료 분류(모델)에게 넘기기 전에 쓴다.
 *
 * <p>그날까지의 재료 2,100건을 다시 보니 셋이 섞여 있었다: ① 이름이 더 긴 <b>다른 상장사</b>의 기사('컨텍'에 마이크로컨텍솔루션의 악재,
 * 'LS'에 LS증권의 소송) 50건 ② <b>시세 속보</b>에 이미 알려진 이야기를 덧붙인 제목('… 6.67% 상승…3분기 영업이익 166억원'이 석 달 뒤에도
 * '실적 호재') ③ <b>기부·봉사 소식</b>. 모델은 준 제목 안에서 고르므로 고르기 전에 뺀다 — 남는 게 없으면 묻지 않고 '재료 없음'이다.
 *
 * <p>확실할 때만 뺀다: 새 사실(계약·수주·합병·증자…)이 적혀 있거나 어느 분기 실적인지 모르면 남긴다.
 */
final class NewsTitleRules {

    private NewsTitleRules() {}

    /** 재료가 될 수 있는 기사만 — 시세 속보와 기부 소식을 뺀다. 순서는 그대로다. */
    static List<NewsItem> worthClassifying(List<NewsItem> news, String stockName, LocalDate today) {
        return news.stream()
                .filter(n -> !isPriceBulletin(n.getTitle(), stockName, today) && !isCharity(n.getTitle()))
                .toList();
    }

    // ==================== ① 다른 회사 ====================

    /**
     * 제목 속 종목명이 전부 더 긴 상장사 이름의 일부인가. 제 이름이 한 번이라도 따로 있으면 아니다. 제목에 이름이 없으면 모른다(false).
     *
     * @param longerNames 이 종목명을 품은 다른 상장사 이름들({@link StockMasterService#longerNamesOf})
     */
    static boolean isAboutAnotherCompany(String title, String stockName, Collection<String> longerNames) {
        if (title == null || stockName == null || stockName.isBlank() || longerNames == null || longerNames.isEmpty()) return false;
        String t = title.toLowerCase(Locale.ROOT);
        String own = stockName.trim().toLowerCase(Locale.ROOT);
        int at = t.indexOf(own);
        if (at < 0) return false;
        for (; at >= 0; at = t.indexOf(own, at + 1)) {
            if (!coveredByLongerName(t, at, at + own.length(), longerNames)) return false;
        }
        return true;
    }

    private static boolean coveredByLongerName(String title, int from, int to, Collection<String> longerNames) {
        for (String longer : longerNames) {
            String name = longer.toLowerCase(Locale.ROOT);
            for (int i = title.indexOf(name); i >= 0 && i <= from; i = title.indexOf(name, i + 1)) {
                if (i + name.length() >= to) return true;
            }
        }
        return false;
    }

    // ==================== ② 시세 속보 ====================

    /** 제목 앞의 꼬리표 — '[특징주]' 같은 것. */
    private static final Pattern TAG = Pattern.compile("^(\\s*[\\[(【<][^\\])】>]*[\\])】>]\\s*)+");
    private static final Pattern ELLIPSIS = Pattern.compile("…|⋯|‥|\\.{2,}");
    private static final Pattern PRICE = Pattern.compile("\\d[\\d,.만천]*\\s*(원|%대|%|만주|주)(대|으로|로|선|에)?");
    private static final Pattern MOVE = Pattern.compile("(상승|하락|강세|약세|급등|급락|반등|상한가|하한가|보합|오름세|내림세)(으로|해|하며|했다|했|한|세|로)?"
            + "|올라섰?|올랐다?|오른|내려|내렸다?|내린|뛰어|뛴|↑|↓");
    private static final Pattern FILLER = Pattern.compile("주가|종가|현재가|시세|장\\s?중|장\\s?초반|애프터마켓|프리마켓|오전|오후|전\\s?일|전날|대비|마감"
            + "|거래량|기록|\\d{1,2}월|\\d{1,2}일|[\\s,·'\"’‘“”!?\\-]");
    /** 새 사실 — 하나라도 있으면 남긴다. '수주잔고·수주 부각'과 '투자심리·투자의견'은 새 사실이 아니다. */
    private static final Pattern NEW_FACT = Pattern.compile("계약|체결|공급|납품|수주(?!\\s*(잔고|잔액|기대|부각|주목|주|$))|인수|합병|매각|지분|자사주|소각|배당|증자|사채"
            + "|승인|허가|특허|임상|출시|개발|양산|착공|준공|신축|증설|공장|설비|투자(?!\\s*(심리|자|의견|매력))|소송|판결|기각|제재|과징금|압수|횡령|배임"
            + "|상장|분할|공개매수|최대주주|공시|목표가|선정|협약|파산|회생|상폐|재개|리콜|화재|파업");
    private static final Pattern FIGURE = Pattern.compile("(영업이익|영업익|순이익|순익|매출|흑자|적자|실적).*?(\\d|증가|감소|↑|↓|전환|늘|줄)");
    private static final Pattern QUARTER = Pattern.compile("([1-4])\\s*분기");

    /**
     * '종목명 + 가격·등락률'로 시작하는 시세 속보이고, 뒤에 붙은 말에 새 사실이 없는가. 실적 숫자는 그 분기가 공시되는 때까지만 새 사실이다
     * ({@link #isStillReporting}) — 어느 분기인지 적혀 있지 않으면 묵었다고 하지 않는다.
     */
    static boolean isPriceBulletin(String title, String stockName, LocalDate today) {
        if (title == null || stockName == null || stockName.isBlank()) return false;
        String t = TAG.matcher(title).replaceFirst("");
        Matcher cut = ELLIPSIS.matcher(t);
        boolean hasTail = cut.find();
        String head = hasTail ? t.substring(0, cut.start()) : t;
        String tail = hasTail ? t.substring(cut.end()) : "";

        head = Pattern.compile(Pattern.quote(stockName.trim()), Pattern.CASE_INSENSITIVE).matcher(head).replaceAll("");
        String withoutPrice = PRICE.matcher(head).replaceAll("");
        if (withoutPrice.equals(head)) return false;   // 시세가 없다
        String left = FILLER.matcher(MOVE.matcher(withoutPrice).replaceAll("")).replaceAll("");
        if (!left.isEmpty() || NEW_FACT.matcher(tail).find()) return false;

        if (!FIGURE.matcher(tail).find()) return true;
        Matcher quarter = QUARTER.matcher(tail);
        return quarter.find() && !isStillReporting(Integer.parseInt(quarter.group(1)), today);
    }

    /** 그 분기 실적이 아직 새 소식인가 — 분기보고서 기한(45일)과 사업보고서 기한(3월 말)에 여유를 더해 60일·95일. */
    private static boolean isStillReporting(int quarter, LocalDate today) {
        LocalDate end = switch (quarter) {
            case 1 -> LocalDate.of(today.getYear(), 3, 31);
            case 2 -> LocalDate.of(today.getYear(), 6, 30);
            case 3 -> LocalDate.of(today.getYear(), 9, 30);
            default -> LocalDate.of(today.getYear(), 12, 31);
        };
        if (!end.isBefore(today)) end = end.minusYears(1);
        return ChronoUnit.DAYS.between(end, today) <= (quarter == 4 ? 95 : 60);
    }

    // ==================== ③ 기부 소식 ====================

    /** '2분기부터'·'동기부여'의 '기부'와 사람 이름('김장우')은 뺀다. */
    private static final Pattern CHARITY = Pattern.compile("기부(?!터|여)|기탁|성금|봉사|이웃돕기|이웃\\s?사랑|사회공헌|사회적\\s?기업|나눔|헌혈|장학금|연탄"
            + "|김장(?=\\s|김치|나눔|담그)");
    private static final Pattern BUSINESS = Pattern.compile("수주|계약|실적|영업이익|영업익|매출|인수|합병|증자|자사주|배당|소송|임상|특허|공시");

    /** 기부·성금·봉사 소식인가 — 사업 이야기가 같이 있으면 아니다. */
    static boolean isCharity(String title) {
        return title != null && CHARITY.matcher(title).find() && !BUSINESS.matcher(title).find();
    }
}
