package com.fundmanagement.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import com.fundmanagement.api.domain.GmailWatchStateDocument;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class GmailWatchHealthTest {
  @Test void onlyDeferPollingAfterDeliveryForThisRegistration() {
    Instant now = Instant.now();
    var state = new GmailWatchStateDocument();
    state.expirationAt = now.plusSeconds(60);
    state.registeredAt = now;
    var health = new GmailIngestionHealthService.Snapshot(null,null,null,null,0,0,0,now,now,null,null);
    assertThat(GmailPushService.receiving(state,health,now)).isTrue();
    assertThat(GmailPushService.receiving(state,health,now.plusSeconds(61))).isFalse();
    state.registeredAt = now.plusSeconds(1);
    assertThat(GmailPushService.receiving(state,health,now.plusSeconds(2))).isFalse();
  }
}
