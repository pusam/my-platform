package com.myplatform.backend.preliminaryresult;

import com.myplatform.backend.preliminaryresult.PreliminaryResultDocument.Annual;
import com.myplatform.backend.preliminaryresult.PreliminaryResultDocument.Parsed;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 거래소 실적 공시 두 서식 읽기 — '영업(잠정)실적(공정공시)' 값은 SK하이닉스 2026년 3분기 공시(2026-10-28 접수), '손익구조 30% 이상 변동' 값은
 * 2025-02-03 접수된 정정공시 그대로다.
 */
class PreliminaryResultDocumentTest {

    static String row(String... cells) {
        StringBuilder out = new StringBuilder("<tr>");
        for (String c : cells) out.append("<td width=\"100\"> <span class=\"xforms_input\" style=\"font-size:10pt;\">").append(c).append("</span> </td>");
        return out.append("</tr>").toString();
    }

    static String period(String from, String to) {
        return "<table id=\"XFormD1_Form0_Table0\"><tbody>" + row("실적기간") + row("당기실적", from, "~", to)
                + row("전기실적", "2026-04-01", "~", "2026-06-30") + row("전년동기실적", "2025-07-01", "~", "2025-09-30") + "</tbody></table>";
    }

    static String results(String unit, String... rows) {
        return "<table><tbody>" + row("1. 연결실적내용", "단위 : " + unit + ", %")
                + row("구분", "당기실적", "전기실적", "전기대비", "전년동기실적", "전년동기대비")
                + row("(2026년 3분기)", "(2026년 2분기)", "증감율(%)", "흑자적자전환여부", "(2025년 3분기)", "증감율(%)", "흑자적자전환여부")
                + String.join("", rows) + "</tbody></table>";
    }

    static final String HYNIX = "<html><head><meta content=\"text/html; charset=euc-kr\" http-equiv=\"Content-Type\"></head><body>"
            + period("2026-07-01", "2026-09-30")
            + results("백만원",
                    row("매출액", "당해실적", "104,615,483", "79,318,746", "31.9", "-", "24,448,929", "327.9", "-"),
                    row("누계실적", "236,510,516", "-", "-", "-", "64,320,022", "267.7", "-"),
                    row("영업이익", "당해실적", "83,333,818", "60,542,608", "37.6", "-", "11,383,390", "632.1", "-"),
                    row("누계실적", "181,486,709", "-", "-", "-", "28,036,745", "547.3", "-"),
                    row("당기순이익", "당해실적", "39,775,593", "93,922,593", "-57.7", "-", "12,597,538", "215.7", "-"),
                    row("지배기업 소유주지분 순이익", "당해실적", "39,534,392", "93,820,236", "-57.9", "-", "12,595,195", "213.9", "-"),
                    row("-", "-", "-", "-", "-", "-", "-", "-", "-"))
            + "</body></html>";

    /** '결산실적공시 예고(안내공시)' — 한미사이언스 2026-07-14 접수분의 표 그대로(회사명 칸은 두 언어로 적는다). */
    static String notice(String from, String to, String expected) {
        return "<table id=\"XFormD5_Form0_Table13\"><tbody>" + row("1. 회사명", "한미사이언스 주식회사 (Hanmi Science. Co., Ltd.)")
                + row("2. 결산대상기간", "시작일", from) + row("종료일", to) + row("3. 결산실적 공시예정일", expected)
                + row("4. 기타 투자판단과 관련한 중요사항", "- 당사는 상기 결산실적 공시예정일에 2026년 2분기 실적을 공시할 예정입니다.<br><br>- 상기 '결산실적 공시예정일'은 당사의 사정에 따라 변경될 수 있습니다.")
                + row("※ 관련공시", "-") + "</tbody></table>";
    }

    @Test
    @DisplayName("실적 발표 예고: 어느 실적을 언제 내겠다는지 읽는다 — 설명 글에 든 같은 낱말은 건너뛴다")
    void readsTheNoticeOfAResultDate() {
        PreliminaryResultDocument.Notice n = PreliminaryResultDocument.parseNotice(notice("2026-04-01", "2026-06-30", "2026-07-28"));
        assertThat(n.periodEnd()).isEqualTo(LocalDate.of(2026, 6, 30));
        assertThat(n.expectedOn()).isEqualTo(LocalDate.of(2026, 7, 28));
    }

    @Test
    @DisplayName("고쳐 낸 예고는 앞에 '정정 전 · 정정 후' 표가 붙는다 — 날짜가 둘인 그 줄이 아니라 본문의 날짜를 읽는다")
    void correctedNoticeUsesTheFormItself() {
        String corrected = "<table>" + row("정정항목", "정정사유", "정정전", "정정후") + row("3. 결산실적 공시예정일", "일정 변경", "2026-07-28", "2026-07-30") + "</table>"
                + notice("2026-04-01", "2026-06-30", "2026-07-30");
        assertThat(PreliminaryResultDocument.parseNotice(corrected).expectedOn()).isEqualTo(LocalDate.of(2026, 7, 30));

        String postponed = "<table>" + row("3. 결산실적 공시예정일", "일정 변경", "2026-07-28", "미정") + "</table>" + notice("2026-04-01", "2026-06-30", "미정");
        assertThat(PreliminaryResultDocument.parseNotice(postponed)).as("미룬 뒤 날짜를 정하지 않았다 — 옛 날짜를 말하지 않는다").isNull();
    }

    @Test
    @DisplayName("예정일이 날짜가 아니거나('추후 공시') 그 줄이 없으면 모른다")
    void noticeWithoutADateIsUnknown() {
        assertThat(PreliminaryResultDocument.parseNotice(notice("2026-04-01", "2026-06-30", "추후 공시"))).isNull();
        assertThat(PreliminaryResultDocument.parseNotice("<table>" + row("1. 회사명", "A") + "</table>")).isNull();
        assertThat(PreliminaryResultDocument.parseNotice(null)).isNull();
    }

    @Test
    @DisplayName("기간·단위·당기·작년 같은 분기를 읽는다 — 누계와 지배주주 줄은 섞지 않는다")
    void readsTheStandardForm() {
        Parsed p = PreliminaryResultDocument.parse(HYNIX);

        assertThat(p.periodStart()).isEqualTo(LocalDate.of(2026, 7, 1));
        assertThat(p.periodEnd()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(p.isQuarter()).isTrue();
        assertThat(p.revenue().current()).isEqualByComparingTo("1046154.83");
        assertThat(p.operatingProfit().current()).isEqualByComparingTo("833338.18");
        assertThat(p.operatingProfit().yearAgo()).isEqualByComparingTo("113833.90");
        assertThat(p.netIncome().current()).isEqualByComparingTo("397755.93");
        assertThat(p.netIncome().yearAgo()).isEqualByComparingTo("125975.38");
        assertThat(p.hasProfit()).isTrue();
    }

    @Test
    @DisplayName("삼성전자의 분기 초 잠정실적(2026-10-08 접수)은 '조원' 단위이고 순이익이 비어 있다 — 누계 기간 줄도 섞여 있다")
    void readsSamsungInTrillions() {
        Parsed p = PreliminaryResultDocument.parse("<table>" + row("실적기간") + row("당기실적", "2026-07-01", "~", "2026-09-30")
                + row("전기실적", "2026-04-01", "~", "2026-06-30") + row("전년동기실적", "2025-07-01", "~", "2025-09-30")
                + row("당기누계실적", "2026-01-01", "~", "2026-09-30") + row("전년동기누적실적", "2025-01-01", "~", "2025-09-30") + "</table>"
                + results("조원",
                        row("매출액", "당해실적", "195.00", "171.50", "13.70", "-", "86.06", "126.59", "-"),
                        row("누계실적", "500.37", "-", "-", "-", "239.77", "108.69", "-"),
                        row("영업이익", "당해실적", "107.40", "89.49", "20.01", "-", "12.17", "782.50", "-"),
                        row("누계실적", "254.13", "-", "-", "-", "23.53", "980.03", "-"),
                        row("당기순이익", "당해실적", "-", "-", "-", "-", "-", "-", "-")));

        assertThat(p.isQuarter()).isTrue();
        assertThat(p.periodEnd()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(p.revenue().current()).isEqualByComparingTo("1950000");
        assertThat(p.revenue().previous()).isEqualByComparingTo("1715000");
        assertThat(p.operatingProfit().current()).isEqualByComparingTo("1074000");
        assertThat(p.operatingProfit().yearAgo()).isEqualByComparingTo("121700");
        assertThat(p.netIncome().current()).isNull();
        assertThat(p.hasProfit()).isTrue();
    }

    @Test
    @DisplayName("손실 표기(-, △, 괄호)와 단위(원·천원·억원) — 빈칸(-)은 0 이 아니라 모름이다. 전환 칸이 없는 옛 서식(7칸)도 읽는다")
    void lossesUnitsAndBlanks() {
        Parsed p = PreliminaryResultDocument.parse(period("2026-07-01", "2026-09-30") + results("원",
                row("매출액", "당해실적", "-", "1", "-", "-", "-", "-", "-"),
                row("영업이익", "당해실적", "-20,828,000,000", "1", "-", "적자전환", "84,434,000,000", "-", "적자전환"),
                row("당기순이익", "당해실적", "△22,000,000,000", "1", "-", "-", "(1,500,000,000)", "-", "-")));
        assertThat(p.revenue().current()).isNull();
        assertThat(p.operatingProfit().current()).isEqualByComparingTo("-208.28");
        assertThat(p.operatingProfit().yearAgo()).isEqualByComparingTo("844.34");
        assertThat(p.netIncome().current()).isEqualByComparingTo("-220");
        assertThat(p.netIncome().yearAgo()).isEqualByComparingTo("-15");

        Parsed old = PreliminaryResultDocument.parse(period("2026-07-01", "2026-09-30")
                + results("억원", row("영업이익", "당해실적", "320", "300", "6.7", "290", "10.3")));
        assertThat(old.operatingProfit().current()).isEqualByComparingTo("320");
        assertThat(old.operatingProfit().yearAgo()).isEqualByComparingTo("290");
    }

    @Test
    @DisplayName("정정공시는 앞의 정정 전후 표가 아니라 뒤에 다시 나온 서식의 값이다")
    void correctionUsesTheLastForm() {
        String before = "<table>" + row("정정항목", "정정전", "정정후") + row("영업이익", "당해실적", "100", "1", "1", "-", "90", "1", "-") + "</table>";
        Parsed p = PreliminaryResultDocument.parse(before + results("억원", row("영업이익", "당해실적", "111", "1", "1", "-", "95", "1", "-"))
                + period("2026-10-01", "2026-12-31") + results("억원", row("영업이익", "당해실적", "120", "1", "1", "-", "97", "1", "-")));
        assertThat(p.periodEnd()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(p.operatingProfit().current()).isEqualByComparingTo("120");
        assertThat(p.operatingProfit().yearAgo()).isEqualByComparingTo("97");
    }

    @Test
    @DisplayName("한 분기가 아닌 실적(월별·연간·누적)은 분기로 읽지 않는다 · 모르는 단위·모르는 모양은 값을 만들지 않는다")
    void doesNotGuess() {
        String op = row("영업이익", "당해실적", "10", "1", "1", "-", "9", "1", "-");
        assertThat(PreliminaryResultDocument.parse(period("2026-11-01", "2026-11-30") + results("억원", op)).isQuarter()).isFalse();
        assertThat(PreliminaryResultDocument.parse(period("2026-01-01", "2026-12-31") + results("억원", op)).isQuarter()).isFalse();
        assertThat(PreliminaryResultDocument.parse(period("2026-10-01", "2026-12-30") + results("억원", op)).isQuarter()).isFalse();

        assertThat(PreliminaryResultDocument.parse(period("2026-07-01", "2026-09-30") + results("천달러", op)).hasProfit()).as("외화").isFalse();
        assertThat(PreliminaryResultDocument.parse(period("2026-07-01", "2026-09-30")
                + results("억원", row("영업이익", "당해실적", "10", "9"))).hasProfit()).as("칸 수가 다르다").isFalse();
        assertThat(PreliminaryResultDocument.parse("<html><body><p>첨부 파일 참조</p></body></html>")).isNull();
        assertThat(PreliminaryResultDocument.parse(null)).isNull();
    }

    /** '매출액또는손익구조 30% 이상 변동' — 한 해 값. */
    static String annual(String kind, String unit, String... rows) {
        return "<table><tbody>" + row("1. 재무제표의 종류", kind)
                + row("2. 매출액 또는 손익구조변동내용(단위: " + unit + ")", "당해사업연도", "직전사업연도", "증감금액", "증감비율(%)", "흑자적자전환여부")
                + String.join("", rows) + row("- 대규모법인여부", "미해당") + row("3. 재무현황(단위 : " + unit + ")", "당해사업연도", "직전사업연도")
                + row("- 자산총계", "49,039,236,064", "47,884,804,302") + "</tbody></table>";
    }

    @Test
    @DisplayName("한 해 실적 공시: 당해·직전 사업연도와 연결 여부를 읽는다 — 앞에 붙은 정정 전후 표는 읽지 않는다")
    void readsTheAnnualForm() {
        String corrections = "<table>" + row("정정항목", "정정전", "정정후")
                + row("영업이익", "당해사업연도: 368,275 증감금액: -1,397,979,109", "당해사업연도: -79,622,763 증감금액: -1,477,970,147") + "</table>";
        Annual a = PreliminaryResultDocument.parseAnnual(corrections + annual("연결", "원",
                row("- 매출액(재화의 판매 및 용역의 제공에 따른 수익액에 한함)", "13,103,612,792", "14,193,832,035", "-1,090,219,243", "-7.6"),
                row("- 영업이익", "-79,622,763", "1,398,347,384", "-1,477,970,147", "적자전환"),
                row("- 법인세비용차감전계속사업이익", "-436,797,253", "1,830,712,163", "-2,267,509,416", "적자전환"),
                row("- 당기순이익", "-670,234,853", "1,399,546,409", "-2,069,781,262", "적자전환")));

        assertThat(a.consolidated()).isTrue();
        assertThat(a.revenue().current()).isEqualByComparingTo("131.04");
        assertThat(a.revenue().yearAgo()).isEqualByComparingTo("141.94");
        assertThat(a.operatingProfit().current()).isEqualByComparingTo("-0.80");
        assertThat(a.operatingProfit().yearAgo()).isEqualByComparingTo("13.98");
        assertThat(a.netIncome().current()).isEqualByComparingTo("-6.70");
        assertThat(a.hasProfit()).isTrue();

        String op = row("- 영업이익", "5", "4", "1", "25", "-");
        assertThat(PreliminaryResultDocument.parseAnnual(annual("별도", "억원", op)).consolidated()).isFalse();
        assertThat(PreliminaryResultDocument.parseAnnual(annual("개별", "천원", op)).consolidated()).isFalse();
        assertThat(PreliminaryResultDocument.parseAnnual(annual("О", "억원", op)).consolidated()).as("읽지 못한 종류").isNull();
        assertThat(PreliminaryResultDocument.parseAnnual(annual("연결", "USD", op))).as("외화 — 값을 만들지 않는다").isNull();
        assertThat(PreliminaryResultDocument.parseAnnual("<p>첨부 참조</p>")).isNull();
    }

    @Test
    @DisplayName("DART 고유 태그(TE·TU)로 적은 표도 읽는다")
    void readsDartOwnCellTags() {
        String xml = (period("2026-10-01", "2026-12-31") + results("백만원", row("영업이익", "당해실적", "100", "90", "1", "-", "80", "1", "-")))
                .replace("<td", "<TE").replace("</td>", "</TE>").replace("<tr>", "<TR>").replace("</tr>", "</TR>");
        Parsed p = PreliminaryResultDocument.parse("<?xml version=\"1.0\" encoding=\"utf-8\"?><DOCUMENT><BODY>" + xml + "</BODY></DOCUMENT>");
        assertThat(p.isQuarter()).isTrue();
        assertThat(p.operatingProfit().current()).isEqualByComparingTo("1");
        assertThat(p.operatingProfit().previous()).isEqualByComparingTo("0.9");
        assertThat(p.operatingProfit().yearAgo()).isEqualByComparingTo("0.8");
    }

    @Test
    @DisplayName("원본은 zip — UTF-8 과 EUC-KR 을 다 읽는다. zip 이 아닌 응답(오류 XML)은 null")
    void unzipsBothEncodings() throws Exception {
        for (Charset charset : new Charset[]{StandardCharsets.UTF_8, Charset.forName("EUC-KR")}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("20261028800036.xml"));
                zip.write(HYNIX.getBytes(charset));
            }
            assertThat(PreliminaryResultDocument.parse(PreliminaryResultDocument.unzip(bytes.toByteArray())).operatingProfit().current())
                    .as(charset.name()).isEqualByComparingTo("833338.18");
        }
        assertThat(PreliminaryResultDocument.unzip("<result><status>014</status></result>".getBytes(StandardCharsets.UTF_8))).isNull();
    }
}
