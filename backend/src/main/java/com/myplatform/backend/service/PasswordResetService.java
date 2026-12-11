package com.myplatform.backend.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.myplatform.backend.entity.PasswordResetToken;
import com.myplatform.backend.entity.User;
import com.myplatform.backend.repository.PasswordResetTokenRepository;
import com.myplatform.backend.repository.UserRepository;
import com.myplatform.backend.util.PasswordPolicy;
import com.myplatform.core.exception.ErrorMessages;
import com.myplatform.jwtredis.service.RedisTokenService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;

@Service
@Transactional
public class PasswordResetService {

    private final UserRepository userRepository;
    private final PasswordResetTokenRepository tokenRepository;
    private final EmailService emailService;
    private final PasswordEncoder passwordEncoder;

    // 이메일별 verifyToken 시도 횟수 — 5회 실패 시 토큰 강제 invalidate (브루트포스 차단)
    private static final int MAX_VERIFY_ATTEMPTS = 5;
    private final Cache<String, AtomicInteger> verifyAttempts = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(10))
            .maximumSize(10_000)
            .build();

    /** 같은 계정으로 한 시간에 보내는 인증번호 수 — 번호를 새로 받을 때마다 틀린 횟수를 다시 세므로 발송도 센다. */
    private static final int MAX_SENDS_PER_HOUR = 5;
    private final Cache<String, AtomicInteger> sendCounts = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(10_000)
            .build();

    /** 로그인 토큰 저장소 — Redis 없는 구성에선 null({@code AuthService} 와 같은 선택 주입). */
    private final RedisTokenService redisTokenService;

    public PasswordResetService(
            UserRepository userRepository,
            PasswordResetTokenRepository tokenRepository,
            EmailService emailService,
            PasswordEncoder passwordEncoder,
            @Autowired(required = false) RedisTokenService redisTokenService) {
        this.userRepository = userRepository;
        this.tokenRepository = tokenRepository;
        this.emailService = emailService;
        this.passwordEncoder = passwordEncoder;
        this.redisTokenService = redisTokenService;
    }

    /**
     * 비밀번호 재설정 인증번호 발송
     */
    public void sendResetToken(String username, String email) {
        // 아이디와 이메일로 사용자 확인
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException("존재하지 않는 아이디입니다."));

        if (!ownsEmail(user, email)) {
            throw new RuntimeException("아이디와 이메일이 일치하지 않습니다.");
        }

        if (sendCounts.get(email, k -> new AtomicInteger(0)).incrementAndGet() > MAX_SENDS_PER_HOUR) {
            throw new RuntimeException("인증번호 요청이 너무 많습니다. 1시간 뒤에 다시 시도해주세요.");
        }

        // 기존 토큰 삭제 — 새 번호이므로 틀린 횟수도 처음부터 센다
        tokenRepository.deleteByEmail(email);
        verifyAttempts.invalidate(email);

        // 6자리 인증번호 생성
        String token = generateToken();

        // 토큰 저장 (10분 유효)
        PasswordResetToken resetToken = new PasswordResetToken();
        resetToken.setEmail(email);
        resetToken.setToken(token);
        resetToken.setExpiresAt(LocalDateTime.now().plusMinutes(10));
        resetToken.setUsed(false);
        tokenRepository.save(resetToken);

        // 이메일 발송
        emailService.sendPasswordResetEmail(email, token);
    }

    /**
     * 인증번호 확인 — 5회 실패 시 토큰 자체 invalidate (1M 조합 brute force 차단).
     * 틀린 횟수는 확정 단계({@link #resetPassword})와 같이 센다 — 5번을 채운 뒤에는 새 번호를 받기 전까지 맞는 번호도 받지 않는다.
     */
    public boolean verifyToken(String email, String token) {
        if (attemptsExhausted(email)) {
            return false;
        }
        boolean valid = findUsableToken(email, token).isPresent();

        if (!valid) {
            if (recordFailure(email) >= MAX_VERIFY_ATTEMPTS) {
                // N회 연속 실패 → 해당 이메일의 모든 토큰을 지워 강제 invalidate (횟수는 남겨 확정 단계도 막는다)
                tokenRepository.deleteByEmail(email);
            }
        } else {
            verifyAttempts.invalidate(email);
        }
        return valid;
    }

    /**
     * 쓸 수 있는 인증번호 행 — 저장된 주소·번호와 글자가 정확히 같을 때만.
     * DB 비교는 대소문자·악센트를 가리지 않아 변형 주소로도 같은 행이 나오는데, 틀린 횟수는 받은 주소 문자열로 세므로
     * 변형 주소를 맞는 것으로 치면 주소만 바꿔 가며 횟수를 새로 셀 수 있다.
     */
    private java.util.Optional<PasswordResetToken> findUsableToken(String email, String token) {
        if (email == null || token == null) {
            return java.util.Optional.empty();
        }
        return tokenRepository
                .findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(email, token, LocalDateTime.now())
                .filter(t -> email.equals(t.getEmail()) && token.equals(t.getToken()));
    }

    /** 이메일을 비운 계정은 재설정할 수 없다 — 빈 주소끼리 '일치'로 통과하지 않게 한다(2026-12-11). */
    private static boolean ownsEmail(User user, String email) {
        return email != null && !email.isBlank() && email.equals(user.getEmail());
    }

    private void revokeSessions(String username) {
        if (redisTokenService == null) {
            return;
        }
        try {
            redisTokenService.deleteToken(username);
            redisTokenService.deleteAllRefreshTokens(username);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(PasswordResetService.class)
                    .warn("[비밀번호 재설정] 기존 로그인 무효화 실패 — 비밀번호는 바뀌었다: {}", e.getMessage());
        }
    }

    private boolean attemptsExhausted(String email) {
        if (email == null) {
            return false;
        }
        AtomicInteger count = verifyAttempts.getIfPresent(email);
        return count != null && count.get() >= MAX_VERIFY_ATTEMPTS;
    }

    private int recordFailure(String email) {
        if (email == null) {
            return 0;
        }
        return verifyAttempts.get(email, k -> new AtomicInteger(0)).incrementAndGet();
    }

    /**
     * 비밀번호 재설정
     */
    public void resetPassword(String username, String email, String token, String newPassword) {
        // 토큰 확인 — 틀린 번호는 확인 단계와 같은 횟수로 센다(확인 단계를 건너뛰고 여기로 바로 번호를 넣어도 5번까지).
        // 실패는 예외로 끝나 이 트랜잭션이 되돌려지므로 횟수는 메모리에만 두고, 5번을 채우면 새 번호를 받기 전까지 전부 거절한다.
        if (attemptsExhausted(email)) {
            throw new RuntimeException(ErrorMessages.INVALID_TOKEN);
        }
        PasswordResetToken resetToken = findUsableToken(email, token).orElse(null);
        if (resetToken == null) {
            recordFailure(email);
            throw new RuntimeException(ErrorMessages.INVALID_TOKEN);
        }

        // 사용자 확인 (아이디 + 이메일)
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException("존재하지 않는 아이디입니다."));

        if (!ownsEmail(user, email)) {
            throw new RuntimeException("아이디와 이메일이 일치하지 않습니다.");
        }

        // 비밀번호 정책 검증
        String pwError = PasswordPolicy.validate(newPassword, username, email);
        if (pwError != null) {
            throw new RuntimeException(pwError);
        }

        // 이전 비밀번호와 동일 여부 차단
        if (passwordEncoder.matches(newPassword, user.getPassword())) {
            throw new RuntimeException("이전 비밀번호와 동일한 비밀번호로 변경할 수 없습니다.");
        }

        // 비밀번호 변경 + 잠긴 계정/실패 카운터 리셋
        user.setPassword(passwordEncoder.encode(newPassword));
        user.setFailedLoginAttempts(0);
        if ("LOCKED".equals(user.getStatus())) {
            user.setStatus("APPROVED");
        }
        userRepository.save(user);

        // 토큰 사용 처리
        resetToken.setUsed(true);
        tokenRepository.save(resetToken);
        verifyAttempts.invalidate(email);

        // 그 계정으로 로그인해 있던 기기를 모두 끊는다(2026-12-10) — 재설정 뒤에도 예전 로그인(리프레시 토큰 7일)이
        // 살아 있으면 계정을 되찾아도 이미 들어와 있는 쪽은 남는다. 저장소 실패는 재설정을 되돌리지 않는다.
        revokeSessions(username);
    }

    /**
     * 6자리 랜덤 인증번호 생성
     */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private String generateToken() {
        return String.format("%06d", SECURE_RANDOM.nextInt(1000000));
    }

    /**
     * 만료된 토큰 삭제 (스케줄러로 주기적 실행 가능)
     */
    public void deleteExpiredTokens() {
        tokenRepository.deleteByExpiresAtBefore(LocalDateTime.now());
    }
}

