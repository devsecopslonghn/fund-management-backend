package com.fundmanagement.api.config;

import java.util.List;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

final class FundOidc {
  static final String CLIENT = "fund-management";

  static OAuth2TokenValidator<Jwt> validator(String issuer) {
    return new DelegatingOAuth2TokenValidator<>(
        JwtValidators.createDefaultWithIssuer(issuer),
        new JwtClaimValidator<List<String>>("aud", values -> values != null && values.contains(CLIENT)),
        new JwtClaimValidator<String>("azp", CLIENT::equals),
        new JwtClaimValidator<String>("typ", "Bearer"::equals),
        new JwtClaimValidator<String>("sub", sub -> sub != null && !sub.isBlank()),
        new JwtClaimValidator<Object>("exp", value -> value != null));
  }

  static JwtDecoder decoder(String issuer) {
    var decoder = NimbusJwtDecoder.withJwkSetUri(issuer + "/protocol/openid-connect/certs").build();
    decoder.setJwtValidator(validator(issuer));
    return decoder;
  }

  static JwtAuthenticationConverter converter() {
    var converter = new JwtAuthenticationConverter();
    // Every authenticated account for this client administers this fund.
    converter.setJwtGrantedAuthoritiesConverter(jwt -> List.of(
        new SimpleGrantedAuthority("ROLE_ADMIN"),
        new SimpleGrantedAuthority("ROLE_SUPER_ADMIN")));
    return converter;
  }
}
