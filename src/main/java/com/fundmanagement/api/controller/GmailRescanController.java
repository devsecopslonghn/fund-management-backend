package com.fundmanagement.api.controller;

import com.fundmanagement.api.dto.ApiDtos.BankTransactionIngestionRequest;
import com.fundmanagement.api.service.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@RestController
@ConditionalOnProperty(prefix = "app.gmail", name = "enabled", havingValue = "true")
public class GmailRescanController {
  private static final Logger log = LoggerFactory.getLogger(GmailRescanController.class);
  private final GmailMailboxIngestionPort mailbox;
  private final GmailPollingLeaseService leases;
  private final IngestionService ingestion;
  private final SettingsService settings;
  private final GmailOAuthService oauth;

  public GmailRescanController(GmailMailboxIngestionPort mailbox, GmailPollingLeaseService leases,
      IngestionService ingestion, SettingsService settings, GmailOAuthService oauth) {
    this.mailbox = mailbox;
    this.leases = leases;
    this.ingestion = ingestion;
    this.settings = settings;
    this.oauth = oauth;
  }

  public record Result(int fetched, int rejected, int matched, int pending, int failed) {}

  /** Independent of scheduled polling and watch cursor. Never returns message content or IDs. */
  @PostMapping("/api/v1/admin/gmail/rescan")
  public ResponseEntity<Result> rescan() {
    var config = settings.ingestionStatus();
    if (!config.enabled() || !config.gmailEnabled() || !oauth.status().connected()) {
      return ResponseEntity.status(412).build();
    }
    var handle = leases.tryAcquire();
    if (handle.isEmpty()) return ResponseEntity.status(409).build();
    try {
      var scan = mailbox.scanBankAlerts();
      int matched = 0, pending = 0, failed = 0;
      for (var message : scan.messages()) {
        leases.renew(handle.get());
        try {
          var tx = ingestion.ingest(new BankTransactionIngestionRequest(
              message.providerMessageId(), message.rawPayload()));
          if ("MATCHED".equals(tx.reconciliationStatus())) matched++;
          else pending++;
        } catch (RuntimeException failure) {
          failed++;
        }
      }
      var result = new Result(scan.rawFetched(), scan.rejected(), matched, pending, failed);
      log.info("Manual Gmail scan completed {}", result);
      return ResponseEntity.ok(result);
    } catch (RuntimeException failure) {
      log.warn("Manual Gmail scan failed ({})", failure.getClass().getSimpleName());
      return ResponseEntity.status(502).build();
    } finally {
      try { leases.release(handle.get()); }
      catch (RuntimeException error) { log.warn("Gmail lease release failed; waiting for expiry"); }
    }
  }
}
