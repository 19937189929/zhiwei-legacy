package com.zhiwei.agent.common.jwt;

import com.zhiwei.agent.common.enums.Role;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenServiceTest {

    private JwtTokenService service(Duration ttl) {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("unit-test-secret-0123456789abcdefghijklmn");
        properties.setAccessTtl(ttl);
        return new JwtTokenService(properties);
    }

    @Test
    void issuesAndParsesIdentity() {
        JwtTokenService service = service(Duration.ofMinutes(5));
        String token = service.issueAccessToken(new LoginUser(42L, 2L, "demo", "演示", Role.USER));

        var parsed = service.parse(token);
        assertThat(parsed).isPresent();
        assertThat(parsed.get().id()).isEqualTo(42L);
        assertThat(parsed.get().username()).isEqualTo("demo");
        assertThat(parsed.get().role()).isEqualTo(Role.USER);
        assertThat(parsed.get().tenantId()).isEqualTo(2L);
    }

    @Test
    void rejectsTamperedToken() {
        JwtTokenService service = service(Duration.ofMinutes(5));
        String token = service.issueAccessToken(new LoginUser(1L, 1L, "a", "a", Role.ADMIN));
        String tampered = token.substring(0, token.length() - 2) + "xx";
        assertThat(service.parse(tampered)).isEmpty();
    }

    @Test
    void rejectsShortSecret() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("too-short");
        assertThatThrownBy(() -> new JwtTokenService(properties))
                .isInstanceOf(IllegalStateException.class);
    }
}
