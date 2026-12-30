package com.myplatform.backend.service;

import com.myplatform.backend.dto.RiskAnalysisDto.NewsItem;
import com.myplatform.backend.entity.StockMaster;
import com.myplatform.backend.repository.StockMasterRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 뉴스 제목 규칙(2026-12-28) — 12/28 아침 '컨텍'에 다른 회사(마이크로컨텍솔루션)의 악재가, 'DSR제강'엔 이웃돕기 성금이 호재로,
 * '티엘비'엔 두 달 전 분기 실적을 덧붙인 시세 속보가 실적 호재로 붙었다. 규칙은 그날까지의 재료 2,100건 제목에 대 보고 정했다.
 */
class NewsTitleRulesTest {

    private static final LocalDate DEC_28 = LocalDate.of(2026, 12, 28);

    @Test
    @DisplayName("재현: '컨텍'을 찾았는데 이름이 더 긴 상장사 이야기다 — 제 이름이 한 번이라도 따로 있으면 남긴다")
    void anotherCompany() {
        List<String> longer = List.of("마이크로컨텍솔");
        assertThat(NewsTitleRules.isAboutAnotherCompany("[단독] 마이크로컨텍솔루션, AI 가속기용 소켓 양산 무산", "컨텍", longer)).isTrue();
        assertThat(NewsTitleRules.isAboutAnotherCompany("컨텍, 위성 지상국 공급계약", "컨텍", longer)).isFalse();
        assertThat(NewsTitleRules.isAboutAnotherCompany("마이크로컨텍솔루션·컨텍 나란히 신규 상장", "컨텍", longer)).isFalse();
        // 제목에 이름이 없으면 이 규칙으로는 모른다(구글 뉴스는 이름 없는 제목도 준다)
        assertThat(NewsTitleRules.isAboutAnotherCompany("우주항공주 동반 강세", "컨텍", longer)).isFalse();
        assertThat(NewsTitleRules.isAboutAnotherCompany("마이크로컨텍솔루션 상한가", "컨텍", List.of())).isFalse();
        assertThat(NewsTitleRules.isAboutAnotherCompany(null, "컨텍", longer)).isFalse();
        // 대소문자는 가리지 않는다
        assertThat(NewsTitleRules.isAboutAnotherCompany("ls증권, PF 소송 1심 패소", "LS", List.of("LS증권", "LS에코에너지"))).isTrue();
        assertThat(NewsTitleRules.isAboutAnotherCompany("LS, LS증권 지분 정리", "LS", List.of("LS증권", "LS에코에너지"))).isFalse();
    }

    @ParameterizedTest(name = "{0}: {1} → {2}")
    @CsvSource(delimiter = '|', value = {
            "KT|SKT, 5G 특화망 장비 공급계약|true",
            "KT|KTX-이음 추가 투입…코레일, 증편|true",
            "KT|SKT·KT, 6G 표준 공동 개발|false",
            "KT|KT, 데이터센터 투자 확대|false",
            "KT|KT스튜디오지니 드라마 해외 판매|false",
            "LS|홍콩 ELS 손실 배상 확정|true",
            "LS|LS, 전선 자회사 상장 추진|false",
            "SG|ESG 평가 등급 상향|true",
            "ISC|RISC-V 반도체 표준 확정|true",
            "LG|LGU+ 요금제 개편|true",
            "GS|GS25 편의점 점포 확대|false",
            "DB|KDB산업은행, 구조조정 자금 지원|true",
    })
    @DisplayName("재현(2026-12-30): 영문 이름이 다른 영문 낱말의 일부면 그 회사 이야기가 아니다 — 'KT'로 찾은 SKT·KTX, 'LS'로 찾은 ELS")
    void latinNameInsideAnotherWord(String name, String title, boolean another) {
        assertThat(NewsTitleRules.isAboutAnotherCompany(title, name, List.of())).isEqualTo(another);
    }

    @Test
    @DisplayName("한 제목에 둘이 섞여도 — 영문 낱말의 일부와 더 긴 상장사 이름뿐이면 남의 기사다")
    void latinWordsAndLongerNamesTogether() {
        List<String> longer = List.of("KT&G", "KT알파");
        assertThat(NewsTitleRules.isAboutAnotherCompany("SKT·KT&G 배당 확대", "KT", longer)).isTrue();
        assertThat(NewsTitleRules.isAboutAnotherCompany("SKT·KT&G·KT 배당 확대", "KT", longer)).isFalse();
    }

    @Test
    @DisplayName("더 긴 상장사 이름은 종목마스터에서 — 우선주는 빼고, 마스터에 그대로 없는 표기(한국주철관)는 남의 회사라고 단정하지 않는다")
    void longerNamesComeFromTheMaster() {
        StockMasterRepository repository = mock(StockMasterRepository.class);
        when(repository.findAll()).thenReturn(List.of(master("451760", "컨텍", "KOSDAQ"), master("098120", "마이크로컨텍솔", "KOSDAQ"),
                master("000150", "두산", "KOSPI"), master("000155", "두산우", null), master("034020", "두산에너빌리티", "KOSPI"),
                master("000970", "한국주철관공업", "KOSPI")));
        StockMasterService service = new StockMasterService(repository, new SimpleMeterRegistry());
        service.warmup();

        assertThat(service.longerNamesOf("컨텍")).containsExactly("마이크로컨텍솔");
        assertThat(service.longerNamesOf(" 두산 ")).containsExactly("두산에너빌리티");
        assertThat(service.longerNamesOf("한국주철관")).isEmpty();
        assertThat(service.longerNamesOf("두산에너빌리티")).isEmpty();
        assertThat(service.longerNamesOf(null)).isEmpty();
    }

    @ParameterizedTest(name = "{0}: {1}")
    @DisplayName("재현: 시세 속보에 이미 알려진 이야기를 덧붙인 제목은 재료가 아니다")
    @CsvSource(delimiter = '|', value = {
            "티엘비 | 티엘비 4만8000원, 장중 6.67% 상승…3분기 영업이익 166억원",        // 석 달 전에 끝난 분기다
            "티엘비 | 티엘비 2.74% 내려 4만850원…고부가 PCB 실적은",
            "원익홀딩스 | 원익홀딩스 3만1350원…3분기 연결 영업이익 약 253억원",
            "SK이노베이션 | SK이노베이션 주가, 10월 19일 163,000원 7.24% 상승",
            "비츠로테크 | 비츠로테크 주가, 9월 17일 애프터마켓 30.00% 올라 11,440원 상한가",
            "DSC인베스트먼트 | DSC인베스트먼트, 종가 8,120원…29.92% 급등으로 마감",
            "LS ELECTRIC | LS ELECTRIC 15만9400원으로 4.25% 상승…데이터센터 전력 수주 부각",
            "효성중공업 | 효성중공업 201만1000원으로 5.07% 상승…전력기기 수주잔고 주목",
            "대한광통신 | 대한광통신 5.68% 상승, 거래량 655만주…실적 개선 흐름 부각",
            "삼성에스디에스 | [특징주] 삼성에스디에스 2.23% 상승…3분기 실적발표 앞둬",
            "가나다전자 | 가나다전자 4% 상승…투자 분위기 개선 기대",
            "JYP Ent. | JYP Ent. 4만6000원대 약세…분기 매출 신기록 뒤 조정"})
    void priceBulletins(String name, String title) {
        assertThat(NewsTitleRules.isPriceBulletin(title, name, DEC_28)).isTrue();
    }

    @ParameterizedTest(name = "{0}: {1}")
    @DisplayName("시세로 시작해도 새 사실이 적혀 있으면 남긴다")
    @CsvSource(delimiter = '|', value = {
            "네오셈 | 네오셈 8.35% 상승… 삼성전자와 64억원대 검사장비 부품 계약",
            "삼성E&A | 삼성E&A 6만1700원 마감…세종 증설 수주 7103억원",
            "SK이노베이션 | SK이노베이션 0.51% 약세…SKIET 합병 절차에 시선",
            "한미반도체 | 한미반도체 16만8100원…7공장 신축 일정 조정",
            "대주전자재료 | 대주전자재료 11만2500원…시설투자 종료일 2028년 3월로 변경",
            "안랩 | 안랩 3%대 강세…보안사업 성장에 영업이익 39%↑",                    // 어느 분기인지 모르면 묵었다고 하지 않는다
            "우리금융지주 | 우리금융지주, 자사주 매입·소각 발표에 주가 7% 상승",
            "동방선기 | [특징주] 동방선기 3분기 영업익 19억원, 장중 6.9% 하락",
            "한미반도체 | 한미반도체, 100억원 규모 자사주 취득",
            "티엘비 | 반도체 기판주 동반 급등…티엘비 상한가",
            // 어느 목록에도 없는 사실 — 모르는 말이면 남긴다(모르는 악재를 '시세 속보'로 빼지 않는다)
            "가나다전자 | 가나다전자 28.4% 급락…대표이사 돌연 사임",
            "가나다전자 | 가나다전자 12.3% 급락…검찰 수사 착수",
            "가나다전자 | 가나다전자 25% 급락…감사의견 거절",
            "가나다전자 | 가나다전자, 장중 18% 급락…1000억 유증 결정",
            "가나다전자 | 가나다전자 20% 급락…무상감자",
            "가나다전자 | 가나다전자 9% 하락…거래정지 예고",
            "가나다전자 | 가나다전자 11% 상승…1조원 기술수출",
            "가나다전자 | 가나다전자 5% 하락…해킹으로 고객정보 유출",
            "가나다전자 | 가나다전자 7% 급등…경영권 분쟁",
            "가나다전자 | 가나다전자 3% 상승…증권가 목표주가 상향",
            "가나다전자 | 가나다전자 6% 하락…대규모 구조조정",
            "가나다전자 | 가나다전자 15% 급락…유동성 위기 우려",
            "가나다전자 | 가나다전자 8% 하락…영업이익 반토막",
            // 나쁜 사실에 분위기 말이 붙어도 남긴다
            "가나다전자 | 가나다전자 17% 급락…대표이사 사임에 매도세 집중",
            "가나다전자 | 가나다전자 9% 하락…신약 허가 불발에 투자심리 위축",
            "가나다전자 | 가나다전자 6% 하락…신용등급 강등, 외국인 순매도",
            // 아직 끝나지 않은 분기·내년 이야기는 묵은 실적이 아니라 전망이다
            "가나다전자 | 가나다전자 4% 상승…4분기 영업이익 500억 전망",
            "가나다전자 | 가나다전자 4% 상승…내년 1분기 흑자전환"})
    void realNewsStays(String name, String title) {
        assertThat(NewsTitleRules.isPriceBulletin(title, name, DEC_28)).isFalse();
    }

    @Test
    @DisplayName("분기 실적은 공시되는 때(분기가 끝난 뒤 60일, 4분기는 95일)까지만 새 소식이다")
    void quarterFiguresGoStale() {
        String q3 = "HMM 2만2500원, 0.90% 상승…3분기 영업이익 1조3947억원";
        assertThat(NewsTitleRules.isPriceBulletin(q3, "HMM", LocalDate.of(2026, 11, 20))).isFalse();
        assertThat(NewsTitleRules.isPriceBulletin(q3, "HMM", LocalDate.of(2026, 11, 29))).isFalse();
        assertThat(NewsTitleRules.isPriceBulletin(q3, "HMM", LocalDate.of(2026, 11, 30))).isTrue();
        String loss = "가나다전자 3% 하락…3분기 영업손실 20억원";
        assertThat(NewsTitleRules.isPriceBulletin(loss, "가나다전자", LocalDate.of(2026, 11, 10))).isFalse();
        assertThat(NewsTitleRules.isPriceBulletin(loss, "가나다전자", DEC_28)).as("이익과 손실을 같이 다룬다").isTrue();
        String shock = "가나다전자 9% 급락…3분기 어닝쇼크";
        assertThat(NewsTitleRules.isPriceBulletin(shock, "가나다전자", LocalDate.of(2026, 11, 10))).isFalse();
        assertThat(NewsTitleRules.isPriceBulletin(shock, "가나다전자", DEC_28)).isTrue();
        String q4 = "HMM 2만2500원, 0.90% 상승…4분기 영업이익 1조3947억원";
        assertThat(NewsTitleRules.isPriceBulletin(q4, "HMM", DEC_28)).as("진행 중인 분기는 묵지 않았다").isFalse();
        assertThat(NewsTitleRules.isPriceBulletin(q4, "HMM", LocalDate.of(2027, 3, 31))).isFalse();
        assertThat(NewsTitleRules.isPriceBulletin(q4, "HMM", LocalDate.of(2027, 5, 3))).isTrue();
    }

    @ParameterizedTest(name = "{0} → {1}")
    @DisplayName("재현: 기부·성금·봉사 소식은 재료가 아니다 — '2분기부터 공급'·'동기부여'는 기부가 아니고, 사업 소식이 같이 있으면 남긴다")
    @CsvSource(delimiter = '|', value = {
            "DSR제강, 이웃돕기 성금 2억원 순천시에 기탁 | true",
            "S-OIL, 환경 분야 사회적기업 5개사 판로 지원 | true",
            "KT&G 강원본부, 연말 온정 쌀 나눔 행사 진행 | true",
            "카카오페이, 35만여명 참여 기부 마라톤 | true",
            "엑시콘, 내년 2분기부터 삼성전자 베트남공장 공급 | false",
            "선수단 '동기부여' 삼아 최선 다하겠다 | false",
            "에코프로 사장단 인사 - 김장우 공동대표 | false",
            "가나다전자, 1000억 수주에 성금 2억 기탁도 | false",
            "가나다전자, 재능기부로 어르신 스마트폰 교육 | true",
            "가나다전자 노사, 사랑의 연탄 5천장 배달 | true",
            // 다른 낱말 속의 '기부·성금·연탄'
            "가나다전자, 중기부 아기유니콘 선정 | false",
            "가나다전자, 과기부 국책과제 주관기관 | false",
            "정부 경기부양책에 건설주 화색 | false",
            "가나다전자, 항공기부품 증산 | false",
            "가나다건설, 공사 기성금 못 받아 | false",
            "유연탄 가격 급등에 시멘트 업계 비상 | false",
            "가나다건설, 단기부채 만기 연장 | false",
            "가나다건설, 재건축 기부채납 협상 | false",
            // 기부 이야기여도 나쁜 소식이면 남긴다
            "가나다전자 회장, 기부금 횡령 의혹 | false"})
    void charity(String title, boolean expected) {
        assertThat(NewsTitleRules.isCharity(title)).isEqualTo(expected);
    }

    @Test
    @DisplayName("재료가 될 수 있는 기사만 남긴다 — 순서는 그대로")
    void keepsOnlyWhatCanBeACatalyst() {
        List<NewsItem> news = List.of(item("티엘비 4만8000원, 장중 6.67% 상승…3분기 영업이익 166억원"),
                item("티엘비, 12월 PCB 상장기업 브랜드평판 1위"),
                item("티엘비, 고부가 PCB 공급계약 체결"), item("티엘비, 이웃돕기 성금 기탁"), item("티엘비 새 공장 착공"));
        assertThat(NewsTitleRules.worthClassifying(news, "티엘비", DEC_28)).extracting(NewsItem::getTitle)
                .containsExactly("티엘비, 고부가 PCB 공급계약 체결", "티엘비 새 공장 착공");
    }

    @Test
    @DisplayName("재현(2026-12-30): '브랜드평판 1위'는 재료가 아니다 — 실적 같은 사업 이야기가 같이 있으면 남긴다")
    void brandRanking() {
        assertThat(NewsTitleRules.isBrandRanking("LG에너지솔루션 12월 브랜드평판 1위…삼성SDI·에코프로비엠 추격")).isTrue();
        assertThat(NewsTitleRules.isBrandRanking("[브랜드 평판] 현대건설, 건설회사 8월 1위")).isTrue();
        assertThat(NewsTitleRules.isBrandRanking("브랜드평판 1위 메가스터디교육, 3분기 영업이익 40% 증가")).isFalse();
        assertThat(NewsTitleRules.isBrandRanking("LG에너지솔루션, 새 브랜드 공개")).isFalse();
        assertThat(NewsTitleRules.isBrandRanking(null)).isFalse();
    }

    private static NewsItem item(String title) {
        return NewsItem.builder().title(title).build();
    }

    private static StockMaster master(String code, String name, String market) {
        StockMaster m = new StockMaster();
        m.setStockCode(code);
        m.setStockName(name);
        m.setMarket(market);
        m.setIsActive(true);
        return m;
    }
}
