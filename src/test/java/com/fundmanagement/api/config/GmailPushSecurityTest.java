package com.fundmanagement.api.config;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class GmailPushSecurityTest {
  private final String audience = "https://example.test/push";
  private final String email = "delivery@example.test";

  private Jwt.Builder token() {
    return Jwt.withTokenValue("test").header("alg","RS256").issuer("https://accounts.google.com")
        .audience(List.of(audience)).claim("email",email).claim("email_verified",true)
        .expiresAt(Instant.now().plusSeconds(120));
  }

  @Test void limitsGoogleIdentityAndDestination() {
    var validator = GmailPushSecurity.validator(email,audience);
    assertThat(validator.validate(token().build()).hasErrors()).isFalse();
    assertThat(validator.validate(token().claim("email","other").build()).hasErrors()).isTrue();
    assertThat(validator.validate(token().claim("email_verified",false).build()).hasErrors()).isTrue();
    assertThat(validator.validate(token().audience(List.of("other")).build()).hasErrors()).isTrue();
    assertThat(validator.validate(token().claims(c -> c.remove("exp")).build()).hasErrors()).isTrue();
    assertThat(validator.validate(token().issuer("https://example.test").build()).hasErrors()).isTrue();
  }
}
