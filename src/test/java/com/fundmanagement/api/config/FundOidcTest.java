package com.fundmanagement.api.config;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import static org.junit.jupiter.api.Assertions.*;

class FundOidcTest {
  private static final String ISSUER = "https://example.invalid/realms/test";
  private Jwt.Builder token() {
    return Jwt.withTokenValue("fixture").header("alg", "RS256").issuer(ISSUER)
        .subject("account").audience(List.of(FundOidc.CLIENT)).claim("azp", FundOidc.CLIENT)
        .claim("typ", "Bearer").expiresAt(Instant.now().plusSeconds(300));
  }

  @Test void rejectsOtherClientsAndIdentityTokens() {
    var validator = FundOidc.validator(ISSUER);
    assertFalse(validator.validate(token().build()).hasErrors());
    for (var invalid : List.of(token().issuer(ISSUER+"/other"),token().audience(List.of("other")),
        token().claim("azp","other"),token().claim("typ","ID"),token().expiresAt(Instant.now().minusSeconds(120)))) {
      assertTrue(validator.validate(invalid.build()).hasErrors());
    }
  }

  @Test void grantsBothRolesWithoutClientRoleClaims() {
    var roles = FundOidc.converter().convert(token().build()).getAuthorities().stream()
        .map(authority -> authority.getAuthority()).toList();
    assertTrue(roles.containsAll(List.of("ROLE_ADMIN", "ROLE_SUPER_ADMIN")));
  }
}
