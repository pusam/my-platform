package com.myplatform.backend.config;

import com.myplatform.jwtredis.provider.JwtTokenProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.DeflaterOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 로그인 토큰은 서명을 확인하기 전에 크게 펼쳐지지 않는다(2026-12-24).
 *
 * <p>토큰 라이브러리는 머리표에 압축 표시가 있으면 <b>서명을 보기 전에</b> 본문을 푼다. 우리 토큰은 압축하지 않고 길이도 수백 자라,
 * 압축 표시가 있거나 지나치게 긴 것은 열어 보지 않고 거절한다.
 */
class JwtCompressedTokenTest {

    private static final int INFLATED_MB = 40;

    private static final String SECRET = "test-only-secret-for-compressed-token-0123456789abcdef";

    private final JwtTokenProvider tokens = new JwtTokenProvider(SECRET, 60_000, 60_000, 120_000);

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** 압축 머리표 + 압축된 본문. {@code paddingMb} 만큼 부풀어 오른다. */
    private static String compressedHeadAndBody(int paddingMb) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream z = new DeflaterOutputStream(out)) {
            z.write(utf8("{\"sub\":\"a\",\"exp\":" + (System.currentTimeMillis() / 1000 + 60) + ",\"x\":\""));
            byte[] zeros = utf8("0".repeat(1 << 20));
            for (int i = 0; i < paddingMb; i++) z.write(zeros);
            z.write(utf8("\"}"));
        }
        return b64(utf8("{\"alg\":\"HS256\",\"zip\":\"DEF\"}")) + "." + b64(out.toByteArray());
    }

    /** 이 스레드가 할당한 메모리(MB). */
    private static long allocatedMb(Runnable work) {
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long id = Thread.currentThread().getId(), before = mx.getThreadAllocatedBytes(id);
        work.run();
        return (mx.getThreadAllocatedBytes(id) - before) >> 20;
    }

    @Test
    @DisplayName("재현: 압축 표시가 붙은 토큰은 풀지 않고 거절한다")
    void compressedTokenIsNotInflated() throws Exception {
        String token = compressedHeadAndBody(INFLATED_MB) + "." + b64(utf8("not-a-signature"));
        tokens.validateToken("a.b.c");   // 라이브러리 초기화는 재는 값에서 뺀다

        long mb = allocatedMb(() -> assertThat(tokens.validateRefreshToken(token)).isFalse());

        assertThat(mb).as("서명도 맞지 않는 토큰을 여느라 쓴 메모리(MB)").isLessThan(5);
    }

    @Test
    @DisplayName("재현: 압축 표시가 있으면 짧아도 거절한다 — 우리 키로 서명됐어도")
    void shortCompressedTokenIsRefused() throws Exception {
        String headAndBody = compressedHeadAndBody(0);
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(utf8(SECRET), "HmacSHA256"));

        assertThat(tokens.validateToken(headAndBody + "." + b64(mac.doFinal(utf8(headAndBody))))).isFalse();
    }

    @Test
    @DisplayName("재현: 지나치게 긴 토큰은 열어 보지 않는다")
    void oversizedTokenIsNotParsed() {
        String token = "a".repeat(20) + "." + "b".repeat(8 << 20) + "." + "c".repeat(20);
        tokens.validateToken("a.b.c");

        long mb = allocatedMb(() -> assertThat(tokens.validateAccessToken(token)).isFalse());

        assertThat(mb).isLessThan(5);
    }

    @Test
    @DisplayName("평소 토큰은 그대로 통과한다 — 기기 표시가 붙은 것도, 아이디가 길어도")
    void ordinaryTokensStillPass() {
        String longName = "u".repeat(255);
        assertThat(tokens.validateAccessToken(tokens.generateAccessToken("user", "device-1"))).isTrue();
        assertThat(tokens.validateRefreshToken(tokens.generateRefreshToken(longName, "device-1"))).isTrue();
        assertThat(tokens.getUsernameFromToken(tokens.generateRefreshToken(longName, "device-1"))).isEqualTo(longName);
    }
}
