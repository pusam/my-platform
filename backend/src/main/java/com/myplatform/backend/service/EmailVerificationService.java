package com.myplatform.backend.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.myplatform.backend.entity.EmailVerificationToken;
import com.myplatform.backend.repository.EmailVerificationTokenRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

@Service
@Transactional
public class EmailVerificationService {

    private final EmailVerificationTokenRepository tokenRepository;
    private final EmailService emailService;

    /**
     * 틀린 횟수·발송 횟수 (2026-12-10, 비밀번호 재설정과 같은 값 — 집계는 프로세스 메모리).
     * 6자리 번호를 5번 틀리면 새 번호를 받기 전까지 맞는 번호도 받지 않고, 같은 주소로는 한 시간에 5번까지만 보낸다
     * (번호를 새로 받을 때마다 틀린 횟수를 다시 세므로 발송도 세야 추측 횟수가 묶인다 · 남의 주소로 메일을 쏟아붓는 것도 막는다).
     */
    private static final int MAX_VERIFY_ATTEMPTS = 5;
    private static final int MAX_SENDS_PER_HOUR = 5;
    private final Cache<String, AtomicInteger> verifyAttempts = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(10))
            .maximumSize(10_000)
            .build();
    private final Cache<String, AtomicInteger> sendCounts = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(10_000)
            .build();

    public EmailVerificationService(
            EmailVerificationTokenRepository tokenRepository,
            EmailService emailService) {
        this.tokenRepository = tokenRepository;
        this.emailService = emailService;
    }

    /**
     * 이메일 인증번호 발송
     */
    public void sendVerificationToken(String email) {
        // 발송 횟수는 같은 편지함으로 가는 주소끼리 같이 센다(대소문자·앞뒤 공백)
        String mailbox = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
        if (sendCounts.get(mailbox, k -> new AtomicInteger(0)).incrementAndGet() > MAX_SENDS_PER_HOUR) {
            throw new RuntimeException("인증번호 요청이 너무 많습니다. 1시간 뒤에 다시 시도해주세요.");
        }

        // 기존 토큰 삭제 — 새 번호이므로 틀린 횟수도 처음부터 센다
        tokenRepository.deleteByEmail(email);
        verifyAttempts.invalidate(email);

        // 6자리 인증번호 생성
        String token = generateToken();

        // 토큰 저장 (10분 유효)
        EmailVerificationToken verificationToken = new EmailVerificationToken();
        verificationToken.setEmail(email);
        verificationToken.setToken(token);
        verificationToken.setExpiresAt(LocalDateTime.now().plusMinutes(10));
        verificationToken.setVerified(false);
        tokenRepository.save(verificationToken);

        // 이메일 발송
        emailService.sendVerificationEmail(email, token);
    }

    /**
     * 인증번호 확인 — 검증 후 만료시간을 30분 연장하여 회원가입 윈도우 확보
     */
    public boolean verifyToken(String email, String token) {
        if (email == null || token == null) {
            return false;
        }
        AtomicInteger failures = verifyAttempts.getIfPresent(email);
        if (failures != null && failures.get() >= MAX_VERIFY_ATTEMPTS) {
            return false; // 5번을 채웠다 — 새 번호를 받기 전까지 맞는 번호도 받지 않는다
        }

        // 저장된 주소·번호와 글자가 정확히 같을 때만 맞는 번호다. DB 비교는 대소문자·악센트를 가리지 않아 변형 주소로도
        // 같은 행이 나오는데, 틀린 횟수는 받은 주소 문자열로 세므로 변형을 맞는 것으로 치면 주소만 바꿔 횟수를 새로 셀 수 있다.
        EmailVerificationToken verificationToken = tokenRepository
                .findByEmailAndTokenAndVerifiedFalseAndExpiresAtAfter(
                        email, token, LocalDateTime.now()
                )
                .filter(t -> email.equals(t.getEmail()) && token.equals(t.getToken()))
                .orElse(null);

        if (verificationToken != null) {
            verifyAttempts.invalidate(email);
            verificationToken.setVerified(true);
            // 회원가입 게이트는 expiresAt 만료 전까지만 통과 — 30분 윈도우
            verificationToken.setExpiresAt(LocalDateTime.now().plusMinutes(30));
            tokenRepository.save(verificationToken);
            return true;
        }
        verifyAttempts.get(email, k -> new AtomicInteger(0)).incrementAndGet();
        return false;
    }

    /**
     * 이메일 인증 완료 여부 확인 (회원가입 시 사용)
     * verified=true 이면서 expiresAt 안 지났을 때만 true — 오래된 verified 토큰 재사용 차단
     */
    public boolean isEmailVerified(String email) {
        return tokenRepository.existsByEmailAndVerifiedTrueAndExpiresAtAfter(email, LocalDateTime.now());
    }

    /**
     * 6자리 랜덤 인증번호 생성
     */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private String generateToken() {
        return String.format("%06d", SECURE_RANDOM.nextInt(1000000));
    }

    /**
     * 만료된 토큰 삭제
     */
    public void deleteExpiredTokens() {
        tokenRepository.deleteByExpiresAtBefore(LocalDateTime.now());
    }
}

