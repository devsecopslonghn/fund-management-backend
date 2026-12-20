package com.fundmanagement.api.config;

import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;

/** Google tokens are valid only for this POST. Never give them fund user roles. */
@Configuration
@ConditionalOnProperty(prefix="app.gmail", name="push-oidc", havingValue="true")
public class GmailPushSecurity {
  static OAuth2TokenValidator<Jwt> validator(String email, String audience) {
    if (email.isBlank() || !audience.startsWith("https://")) throw new IllegalArgumentException("Invalid Gmail push identity");
    return new DelegatingOAuth2TokenValidator<>(
        JwtValidators.createDefaultWithIssuer("https://accounts.google.com"),
        new JwtClaimValidator<List<String>>("aud", a -> a != null && a.equals(List.of(audience))),
        new JwtClaimValidator<String>("email", email::equals),
        new JwtClaimValidator<Boolean>("email_verified", Boolean.TRUE::equals),
        new JwtClaimValidator<Object>("exp", e -> e != null));
  }

  @Bean @Order(1)
  SecurityFilterChain pushOnly(HttpSecurity http, GmailProperties config) throws Exception {
    var decoder = NimbusJwtDecoder.withJwkSetUri("https://www.googleapis.com/oauth2/v3/certs").build();
    decoder.setJwtValidator(validator(config.getPushEmail(), config.getPushAudience()));
    return http.securityMatcher("/api/v1/integrations/gmail/pubsub")
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .csrf(s -> s.disable())
        .authorizeHttpRequests(a -> a.requestMatchers(org.springframework.http.HttpMethod.POST, "/api/v1/integrations/gmail/pubsub").authenticated().anyRequest().denyAll())
        .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(decoder))).build();
  }
}
