package com.myplatform.backend.service;

import com.myplatform.backend.dto.RiskAnalysisDto.NewsItem;

import java.time.LocalDate;
import java.time.YearMonth;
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
 * '실적 호재') ③ <b>기부·봉사 소식</b>(브랜드평판 순위도 같다, 2026-12-30). 모델은 준 제목 안에서 고르므로 고르기 전에 뺀다 — 남는 게 없으면 묻지 않고 '재료 없음'이다.
 *
 * <p>확실할 때만 뺀다: 시세 뒤에 붙은 말이 없거나, 분위기뿐이거나(기대·주목·부각…), 묵은 분기의 숫자일 때만이다. 새 사실(계약·수사·증자…)이 적혀
 * 있거나 <b>모르는 말이면 남긴다</b> — 처음 보는 악재를 시세 속보로 빼면 그날은 '재료 없음'으로 굳고 보유·관심종목의 악재 알림도 안 간다.
 */
final class NewsTitleRules {

    private NewsTitleRules() {}

    /** 재료가 될 수 있는 기사만 — 시세 속보와 기부 소식·브랜드평판 순위를 뺀다. 순서는 그대로다. */
    static List<NewsItem> worthClassifying(List<NewsItem> news, String stockName, LocalDate today) {
        return news.stream()
                .filter(n -> !isPriceBulletin(n.getTitle(), stockName, today) && !isCharity(n.getTitle()) && !isBrandRanking(n.getTitle()))
                .toList();
    }

    // ==================== ① 다른 회사 ====================

    /**
     * 제목 속 종목명이 전부 남의 이름의 일부인가 — 더 긴 상장사 이름이거나, 영문 이름이 다른 영문 낱말에 붙어 있다(2026-12-30 — 'KT'로 찾은
     * SKT·KTX, 'LS'로 찾은 ELS). 제 이름이 한 번이라도 따로 있으면 아니다. 제목에 이름이 없으면 모른다(false).
     *
     * @param longerNames 이 종목명을 품은 다른 상장사 이름들({@link StockMasterService#longerNamesOf})
     */
    static boolean isAboutAnotherCompany(String title, String stockName, Collection<String> longerNames) {
        return isAboutAnotherCompany(title, stockName, longerNames, false);
    }

    /**
     * @param headOnly 낱말 첫머리에 있을 때만 제 이름으로 본다 — 두 글자 줄임말('한전')은 '대한전선'·'북한전문가' 속에도 있다(2026-12-30)
     */
    static boolean isAboutAnotherCompany(String title, String stockName, Collection<String> longerNames, boolean headOnly) {
        if (title == null || stockName == null || stockName.isBlank()) return false;
        Collection<String> longer = longerNames == null ? List.of() : longerNames;
        String t = title.toLowerCase(Locale.ROOT);
        String own = stockName.trim().toLowerCase(Locale.ROOT);
        int at = t.indexOf(own);
        if (at < 0) return false;
        for (; at >= 0; at = t.indexOf(own, at + 1)) {
            int end = at + own.length();
            if (headOnly && at > 0 && isHangul(t.charAt(at - 1))) continue;
            if (!insideLatinWord(t, at, end) && !coveredByLongerName(t, at, end, longer)) return false;
        }
        return true;
    }

    /** 이름의 영문 끝이 다른 영문자에 바로 붙어 있는가 — 한글·숫자·기호가 붙은 것은 제 이름이다('KT스튜디오지니'·'GS25'). 제목은 소문자다. */
    private static boolean insideLatinWord(String title, int from, int to) {
        return (from > 0 && isLatin(title.charAt(from)) && isLatin(title.charAt(from - 1)))
                || (to < title.length() && isLatin(title.charAt(to - 1)) && isLatin(title.charAt(to)));
    }

    private static boolean isLatin(char c) {
        return c >= 'a' && c <= 'z';
    }

    private static boolean isHangul(char c) {
        return c >= '가' && c <= '힣';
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
            + "|유증|무증|감자|블록딜|승인|허가|특허|임상|기술\\s?(수출|이전)|출시|개발|양산|착공|준공|신축|증설|공장|설비|투자(?!\\s*(심리|분위기|자|의견|매력))"
            + "|소송|판결|기각|제재|과징금|압수|수사|기소|구속|횡령|배임|상장|분할|공개매수|최대주주|경영권|공시|목표\\s?주?가|선정|협약"
            + "|파산|부도|회생|상폐|거래\\s?정지|감사\\s?의견|재개|리콜|화재|사고|해킹|유출|파업"
            + "|사임|사퇴|해임|퇴진|체포|고발|고소|(?<!실)적발|위반|의혹|논란|(?<!분)위기|구조조정|감원|중단|취소|철회|무산|부결|불발|실패|탈락|결함|불량"
            + "|사망|피해|경고|강등|하향|부실|연체|체불|압류|디폴트");
    private static final Pattern FIGURE = Pattern.compile("(영업이익|영업익|영업손실|순이익|순익|순손실|매출|흑자|적자|실적|어닝).*?(\\d|증가|감소|↑|↓|전환|늘|줄|쇼크|서프라이즈|반토막|급증|급감)"
            + "|깜짝\\s?실적");
    private static final Pattern QUARTER = Pattern.compile("([1-4])\\s*분기");
    private static final Pattern FORECAST = Pattern.compile("전망|예상|추정|내년");
    /** 분위기뿐인 말 — 시세에 붙인 이야기다. '우려·부담'은 넣지 않는다: 나쁜 소식에 붙는 말이라 모델이 보게 둔다. */
    private static final Pattern MOOD = Pattern.compile("기대|부각|주목|관심|수혜|훈풍|재평가|교차|(투자|매수|매도)\\s?심리|매수세|매도세|순매[수도]|(거래|매수|매도)\\s?집중"
            + "|(?<!현금)(?<!현금\\s)흐름|(뒤|후)\\s?조정|조정\\s?(국면|장세)|숨\\s?고르기|혼조|저가권|고가권|신고가|신저가|앞[둬두]|대체로|일제히"
            + "|동반\\s?(상승|하락|강세|약세|급등|급락)|관련주|테마|시총|시가총액|수주\\s?잔[고액]|[가-힣][은는]\\s*\\??\\s*$");

    /**
     * '종목명 + 가격·등락률'로 시작하는 시세 속보이고, 뒤에 붙은 말이 없거나 분위기뿐인가. 실적 숫자는 그 분기가 공시되는 때까지만 새 사실이다
     * ({@link #isStillReporting}) — 어느 분기인지 적혀 있지 않거나 전망이면 묵었다고 하지 않는다.
     */
    static boolean isPriceBulletin(String title, String stockName, LocalDate today) {
        if (title == null || stockName == null || stockName.isBlank()) return false;
        String t = TAG.matcher(title).replaceFirst("");
        Matcher cut = ELLIPSIS.matcher(t);
        boolean hasTail = cut.find();
        String head = hasTail ? t.substring(0, cut.start()) : t;
        String tail = hasTail ? t.substring(cut.end()) : "";

        head = Pattern.compile(Pattern.quote(stockName.trim()), Pattern.CASE_INSENSITIVE).matcher(head).replaceAll("");
        if (!PRICE.matcher(head).find()) return false;   // 시세가 없다
        if (!onlyPrice(head) || NEW_FACT.matcher(tail).find()) return false;

        if (FIGURE.matcher(tail).find()) {
            Matcher quarter = QUARTER.matcher(tail);
            return quarter.find() && !FORECAST.matcher(tail).find() && !isStillReporting(Integer.parseInt(quarter.group(1)), today);
        }
        return onlyPrice(tail) || MOOD.matcher(tail).find();
    }

    /** 가격·등락·때를 지우면 남는 말이 없는가. */
    private static boolean onlyPrice(String text) {
        return FILLER.matcher(MOVE.matcher(PRICE.matcher(text).replaceAll("")).replaceAll("")).replaceAll("").isEmpty();
    }

    /** 그 분기 실적이 아직 새 소식인가 — 분기보고서 기한(45일)과 사업보고서 기한(3월 말)에 여유를 더해 60일·95일. 아직 끝나지 않은 이번 분기도 새 소식이다. */
    private static boolean isStillReporting(int quarter, LocalDate today) {
        LocalDate end = YearMonth.of(today.getYear(), quarter * 3).atEndOfMonth();
        if (!end.isBefore(today)) {
            if (ChronoUnit.DAYS.between(today, end) < 92) return true;
            end = end.minusYears(1);
        }
        return ChronoUnit.DAYS.between(end, today) <= (quarter == 4 ? 95 : 60);
    }

    // ==================== ③ 기부 소식 ====================

    /** '기부·성금·연탄'은 낱말의 첫머리일 때만 — 중기부·경기부양·항공기부품·단기부채·기성금·유연탄이 있다. 재건축 '기부채납'과 사람 이름('김장우')도 아니다. */
    private static final Pattern CHARITY = Pattern.compile("(?<![가-힣])(기부(?!터|여|채납)|성금|연탄)|(재능|현금|물품|식품|생필품|김치|쌀)\\s?기부|의연금|기탁|봉사|이웃돕기"
            + "|이웃\\s?사랑|사회공헌|사회적\\s?기업|나눔|헌혈|장학금|김장(?=\\s|김치|나눔|담그)");
    private static final Pattern BUSINESS = Pattern.compile("수주|계약|실적|영업이익|영업익|매출|인수|합병|증자|자사주|배당|소송|임상|특허|공시"
            + "|횡령|배임|의혹|논란|수사|고발|기소|구속|위반|과징금|제재");

    /** 기부·성금·봉사 소식인가 — 사업 이야기나 나쁜 소식이 같이 있으면 아니다. */
    static boolean isCharity(String title) {
        return title != null && CHARITY.matcher(title).find() && !BUSINESS.matcher(title).find();
    }

    private static final Pattern BRAND_RANKING = Pattern.compile("브랜드\\s?평판");

    /** 달마다 나오는 '브랜드평판 N위'인가 — 검색량으로 매긴 순위라 회사에 생긴 일이 아니다. 사업 이야기가 같이 있으면 남긴다. */
    static boolean isBrandRanking(String title) {
        return title != null && BRAND_RANKING.matcher(title).find() && !BUSINESS.matcher(title).find();
    }
}
