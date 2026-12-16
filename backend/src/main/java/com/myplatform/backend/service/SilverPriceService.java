package com.myplatform.backend.service;

import com.myplatform.backend.dto.GoldApiResponse;
import com.myplatform.backend.dto.SilverPriceDto;
import com.myplatform.backend.entity.SilverPrice;
import com.myplatform.backend.repository.SilverPriceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Service
public class SilverPriceService {

    private static final Logger log = LoggerFactory.getLogger(SilverPriceService.class);

    private final RestTemplate restTemplate;
    private final SilverPriceRepository silverPriceRepository;

    @Value("${silver.api.url}")
    private String apiUrl;

    @Value("${silver.api.key}")
    private String apiKey;

    @Value("${silver.api.gram-per-don:3.75}")
    private BigDecimal gramPerDon;

    // 캐시된 은 시세 데이터
    private final AtomicReference<SilverPriceDto> cachedSilverPrice = new AtomicReference<>();

    public SilverPriceService(RestTemplate restTemplate, SilverPriceRepository silverPriceRepository) {
        this.restTemplate = restTemplate;
        this.silverPriceRepository = silverPriceRepository;
    }

    /**
     * 서버 시작 시 DB에서 최신 데이터 로드
     */
    @PostConstruct
    public void init() {
        loadFromDatabase();
    }

    /**
     * DB에서 최신 데이터 로드, 없으면 API 호출
     */
    private void loadFromDatabase() {
        Optional<SilverPrice> latest = silverPriceRepository.findTopByOrderByFetchedAtDesc();
        if (latest.isPresent()) {
            SilverPriceDto dto = entityToDto(latest.get());
            cachedSilverPrice.set(dto);
            log.info("DB에서 은 시세 로드 완료: 1돈 = {}원 (기준: {})", dto.getPricePerDon(), dto.getFetchedAt());
        } else {
            log.info("DB에 은 시세 데이터 없음. API 호출하여 초기 데이터 수집...");
            fetchAndCacheSilverPrice();
        }
    }

    /**
     * 평일 9시, 12시, 15시30분, 18시 은 시세 갱신 (금 시세와 동일한 스케줄)
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 1 9,12,18 * * MON-FRI", zone = "Asia/Seoul")
    @Scheduled(scheduler = "batchScheduler", cron = "0 31 15 * * MON-FRI", zone = "Asia/Seoul")
    public void scheduledFetchSilverPrice() {
        log.info("스케줄 작업: 은 시세 갱신 시작");
        // 실패한 회차는 던진다(2026-12-16) — 삼키면 배치 모니터가 '성공'으로 적는다. 화면은 직전 시세를 그대로 쓰고, 다음 회차가 다시 받는다.
        String failure = fetchAndCacheSilverPrice();
        if (failure != null) throw new IllegalStateException("은 시세를 받지 못했다 — " + failure);
    }

    /**
     * GoldAPI.io API 호출 및 캐시/DB 저장 (은 시세)
     *
     * @return 받지 못한 사유, 받았으면 null. 던지지 않는다 — 부팅 때 첫 수집과 화면 조회도 이 메서드를 쓴다
     */
    private String fetchAndCacheSilverPrice() {
        if (apiKey == null || apiKey.isBlank()) {
            log.warn("은 시세 API 키가 설정되지 않았습니다. SILVER_API_KEY 환경변수를 설정하세요.");
            return "API 키가 없다(SILVER_API_KEY)";
        }

        try {
            log.debug("은 시세 API 호출: {}", apiUrl);

            HttpHeaders headers = new HttpHeaders();
            headers.set("x-access-token", apiKey);
            HttpEntity<String> entity = new HttpEntity<>(headers);

            ResponseEntity<GoldApiResponse> responseEntity = restTemplate.exchange(
                    apiUrl, HttpMethod.GET, entity, GoldApiResponse.class);
            GoldApiResponse response = responseEntity.getBody();

            if (response != null && response.getError() == null && response.getPriceGram24k() != null) {
                SilverPriceDto dto = convertToDto(response);

                // 메모리 캐시 저장
                cachedSilverPrice.set(dto);

                // DB 저장 (히스토리)
                SilverPrice priceEntity = dtoToEntity(dto);
                silverPriceRepository.save(priceEntity);

                log.info("은 시세 갱신 완료: 1돈 = {}원, 1g = {}원 (기준: {})",
                        dto.getPricePerDon(), dto.getPricePerGram(), dto.getBaseDate());
                return null;
            } else {
                String errorMsg = response != null ? response.getError() : "응답 없음";
                log.warn("은 시세 API 응답 오류: {}", errorMsg);
                return "응답 오류: " + errorMsg;
            }
        } catch (Exception e) {
            log.error("은 시세 조회 실패", e);
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
    }

    /**
     * API 응답을 DTO로 변환
     */
    // package-private — 결측 처리 회귀 테스트(GoldSilverPriceMissingFieldsTest)
    SilverPriceDto convertToDto(GoldApiResponse response) {
        SilverPriceDto dto = new SilverPriceDto();

        // 은 1g 가격
        BigDecimal pricePerGram = response.getPriceGram24k().setScale(0, RoundingMode.HALF_UP);
        dto.setPricePerGram(pricePerGram);
        dto.setPricePerDon(pricePerGram.multiply(gramPerDon).setScale(0, RoundingMode.HALF_UP));
        dto.setPricePerKg(pricePerGram.multiply(new BigDecimal("1000")).setScale(0, RoundingMode.HALF_UP));

        // 시가, 고가, 저가(1돈 환산) — 응답에 없으면 null. 종가 칸은 조회 시점 가격
        BigDecimal pricePerDon = dto.getPricePerDon();
        dto.setOpenPrice(response.getOpenPrice() != null
                ? response.getOpenPrice().multiply(gramPerDon).setScale(0, RoundingMode.HALF_UP)
                : null);
        dto.setHighPrice(response.getHighPrice() != null
                ? response.getHighPrice().multiply(gramPerDon).setScale(0, RoundingMode.HALF_UP)
                : null);
        dto.setLowPrice(response.getLowPrice() != null
                ? response.getLowPrice().multiply(gramPerDon).setScale(0, RoundingMode.HALF_UP)
                : null);
        dto.setClosePrice(pricePerDon);

        // 변동률
        // 응답에 없으면 null(모름) — 예전엔 0 으로 채워 화면이 늘 "0.00%"(보합)였다: 2026-01~10-02 저장 행 100% 가
        // change_rate=0·시고저가=현재가(이 API 의 KRW 응답엔 chp·open/high/low 가 오지 않는다, §4c).
        // ⚠ open/high/low 가 오게 되면 단위(트로이온스/그램)부터 확인할 것 — 위 환산은 그램 가정이고 검증된 적이 없다.
        dto.setChangeRate(response.getChp());

        // 기준일/시간
        if (response.getTimestamp() != null) {
            LocalDateTime dateTime = LocalDateTime.ofInstant(
                    Instant.ofEpochSecond(response.getTimestamp()),
                    ZoneId.of("Asia/Seoul")
            );
            dto.setBaseDate(dateTime.format(DateTimeFormatter.ofPattern("yyyyMMdd")));
            dto.setBaseDateTime(dateTime);
        } else {
            LocalDateTime now = LocalDateTime.now();
            dto.setBaseDate(now.format(DateTimeFormatter.ofPattern("yyyyMMdd")));
            dto.setBaseDateTime(now);
        }

        dto.setFetchedAt(LocalDateTime.now());

        return dto;
    }

    /**
     * DTO를 Entity로 변환
     */
    private SilverPrice dtoToEntity(SilverPriceDto dto) {
        SilverPrice entity = new SilverPrice();
        entity.setPricePerGram(dto.getPricePerGram());
        entity.setPricePerDon(dto.getPricePerDon());
        entity.setOpenPrice(dto.getOpenPrice());
        entity.setHighPrice(dto.getHighPrice());
        entity.setLowPrice(dto.getLowPrice());
        entity.setClosePrice(dto.getClosePrice());
        entity.setChangeRate(dto.getChangeRate());
        entity.setBaseDate(dto.getBaseDate());
        entity.setBaseDateTime(dto.getBaseDateTime());
        entity.setFetchedAt(dto.getFetchedAt());
        return entity;
    }

    /**
     * Entity를 DTO로 변환
     */
    private SilverPriceDto entityToDto(SilverPrice entity) {
        SilverPriceDto dto = new SilverPriceDto();
        dto.setPricePerGram(entity.getPricePerGram());
        dto.setPricePerDon(entity.getPricePerDon());
        dto.setPricePerKg(entity.getPricePerGram().multiply(new BigDecimal("1000")).setScale(0, RoundingMode.HALF_UP));
        dto.setOpenPrice(entity.getOpenPrice());
        dto.setHighPrice(entity.getHighPrice());
        dto.setLowPrice(entity.getLowPrice());
        dto.setClosePrice(entity.getClosePrice());
        dto.setChangeRate(entity.getChangeRate());
        dto.setBaseDate(entity.getBaseDate());
        dto.setBaseDateTime(entity.getBaseDateTime());
        dto.setFetchedAt(entity.getFetchedAt());
        return dto;
    }

    /**
     * 캐시된 은 시세 반환 (캐시 없으면 DB → API 순으로 조회)
     */
    public SilverPriceDto getSilverPrice() {
        SilverPriceDto cached = cachedSilverPrice.get();
        if (cached != null) {
            return cached;
        }

        // 캐시 없으면 DB에서 조회
        Optional<SilverPrice> latest = silverPriceRepository.findTopByOrderByFetchedAtDesc();
        if (latest.isPresent()) {
            SilverPriceDto dto = entityToDto(latest.get());
            if (dto != null) {
                cachedSilverPrice.set(dto);
                return dto;
            }
        }

        // DB에도 없거나 변환 실패 시 API 호출
        fetchAndCacheSilverPrice();
        SilverPriceDto result = cachedSilverPrice.get();
        if (result == null) {
            log.error("은 시세 조회 실패: 캐시, DB, API 모두에서 데이터를 가져올 수 없습니다.");
        }
        return result;
    }

    /**
     * 은 시세 히스토리 조회
     */
    public Page<SilverPriceDto> getSilverPriceHistory(Pageable pageable) {
        return silverPriceRepository.findAllByOrderByFetchedAtDesc(pageable)
                .map(this::entityToDto);
    }

    /**
     * 최근 30일 은 시세 조회 (차트용)
     */
    public List<SilverPriceDto> getMonthlyHistory() {
        LocalDateTime thirtyDaysAgo = LocalDateTime.now().minusDays(30);
        List<SilverPrice> history = silverPriceRepository.findByFetchedAtAfterOrderByFetchedAtAsc(thirtyDaysAgo);

        if (history.isEmpty()) {
            // 저장된 이력이 없으면 빈 목록 — 예전엔 현재가 ±5% 난수로 30일치를 지어내 '최근 한 달' 차트로 그렸다(2026-10-03, §4c)
            return List.of();
        }

        return history.stream()
                .map(this::entityToDto)
                .collect(Collectors.toList());
    }
}
