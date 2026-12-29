package com.fundmanagement.api.service;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fundmanagement.api.domain.*;
import com.fundmanagement.api.dto.MemberDuesRepairDtos;
import com.fundmanagement.api.dto.ApiDtos;
import com.fundmanagement.api.repository.*;
import com.mongodb.ConnectionString;
import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoClients;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Opt-in real replica-set tests. Refuses any non-loopback MongoDB target. */
@EnabledIfEnvironmentVariable(named = "FUND_TEST_MONGODB_URI", matches = ".+")
@SpringBootTest(properties = {"app.security.admin-username=test-admin",
    "app.security.admin-password=test-only-password", "app.fund.due-scheduler-enabled=false",
    "app.fund.startup-catch-up-enabled=false"})
class ReplicaSetAllocationTest {
  @DynamicPropertySource static void mongoProperties(DynamicPropertyRegistry properties) throws Exception {
    String uri = System.getenv("FUND_TEST_MONGODB_URI");
    ConnectionString connection = new ConnectionString(uri);
    if (connection.getHosts().size() != 1 || !connection.getHosts().getFirst().startsWith("127.0.0.1:")) {
      throw new IllegalArgumentException("Integration tests require a dedicated loopback MongoDB");
    }
    String host = connection.getHosts().getFirst();
    try (var client = MongoClients.create("mongodb://" + host + "/?directConnection=true")) {
      var admin = client.getDatabase("admin");
      try {
        admin.runCommand(new Document("replSetInitiate", new Document("_id", "quybpdev-test")
            .append("members", List.of(new Document("_id", 0).append("host", host)))));
      } catch (MongoCommandException initialized) {
        if (initialized.getErrorCode() != 23) throw initialized;
      }
      for (int attempt = 0; attempt < 80; attempt++) {
        if (Boolean.TRUE.equals(admin.runCommand(new Document("hello", 1)).getBoolean("isWritablePrimary"))) break;
        Thread.sleep(250);
      }
    }
    properties.add("spring.mongodb.uri", () -> uri);
    properties.add("spring.mongodb.database", () -> "fund_allocation_test_" + TEST_DATABASE);
  }
  private static final String TEST_DATABASE = UUID.randomUUID().toString().replace("-", "");
  @Autowired MemberRepository members;
  @Autowired DuePeriodRepository dues;
  @Autowired ManualPaymentRepository payments;
  @Autowired BankTransactionRepository banks;
  @Autowired PaymentIntentRepository intents;
  @Autowired AuditLogRepository audits;
  @Autowired PaymentService paymentService;
  @Autowired DuesService duesService;
  @Autowired MemberDuesRepairService repairs;
  @Autowired FinancialTransactions transactions;
  @Autowired MongoTemplate mongo;
  @Autowired ObjectMapper mapper;
  @Autowired ReconciliationService reconciliationService;
  @Autowired MemberService memberService;
  @Autowired IngestionService ingestionService;

  @BeforeEach void clearOnlyGeneratedTestDatabase() {
    assertThat(mongo.getDb().getName()).isEqualTo("fund_allocation_test_" + TEST_DATABASE);
    dues.deleteAll(); payments.deleteAll(); banks.deleteAll(); intents.deleteAll(); audits.deleteAll(); members.deleteAll();
  }

  @Autowired GmailWatchStateRepository gmailWatches;
  @Autowired GmailPushEventRepository gmailEvents;
  @Autowired GmailIngestionHealthService gmailHealth;

  @Test void twoGmailWorkersSerializeDeliveryAndAcknowledgeReplay() throws Exception {
    var cfg = new com.fundmanagement.api.config.GmailProperties();
    cfg.setMonitoredMailbox("fund@example.test");
    var mailbox = org.mockito.Mockito.mock(GmailMailboxIngestionPort.class);
    var settings = org.mockito.Mockito.mock(SettingsService.class);
    org.mockito.Mockito.when(settings.ingestionStatus()).thenReturn(
        new com.fundmanagement.api.dto.ApiDtos.IngestionStatusResponse(true,true,false,"","gmail"));
    var creds = org.mockito.Mockito.mock(GmailCredentialRepository.class);
    var state = new GmailWatchStateDocument();
    state.id = "singleton";
    state.historyId = "100";
    gmailWatches.save(state);
    var started = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    org.mockito.Mockito.when(mailbox.fetchMessagesSinceHistoryId("100")).thenAnswer(invocation -> {
      started.countDown();
      if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
      return List.of();
    });
    var a = new GmailPushService(cfg, mailbox, null, gmailWatches, gmailEvents, creds, null, mapper,
        gmailHealth, new GmailPollingLeaseService(mongo,cfg,"a"), settings);
    var b = new GmailPushService(cfg, mailbox, null, gmailWatches, gmailEvents, creds, null, mapper,
        gmailHealth, new GmailPollingLeaseService(mongo,cfg,"b"), settings);
    var data = mapper.writeValueAsBytes(Map.of("historyId","102","emailAddress","fund@example.test"));
    var envelope = mapper.valueToTree(Map.of("message",Map.of("messageId","concurrent","data",Base64.getEncoder().encodeToString(data))));
    try (var executor = Executors.newSingleThreadExecutor()) {
      var first = executor.submit(() -> a.process(envelope));
      try {
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> b.process(envelope)).hasMessage("Gmail worker busy");
      } finally { resume.countDown(); }
      first.get(10, TimeUnit.SECONDS);
      b.process(envelope);
      org.mockito.Mockito.verify(mailbox).fetchMessagesSinceHistoryId("100");
      assertThat(gmailWatches.findById("singleton").orElseThrow().historyId).isEqualTo("102");
      assertThat(gmailEvents.findById("concurrent").orElseThrow().status).isEqualTo("COMPLETED");
    }
  }

  @Test void gmailLeaseFencesExpiredReplicaAndRollsBackIncompleteCheckpoint() {
    var config = new com.fundmanagement.api.config.GmailProperties();
    var a = new GmailPollingLeaseService(mongo, config, "a");
    var b = new GmailPollingLeaseService(mongo, config, "b");
    var old = a.tryAcquire().orElseThrow();
    assertThat(b.tryAcquire()).isEmpty();
    a.renew(old);
    mongo.getCollection("job_leases").updateOne(new Document("_id", "gmail-polling"),
        new Document("$set", new Document("expiresAt", new Date(0))));
    var current = b.tryAcquire().orElseThrow();
    assertThat(a.release(old)).isFalse();
    var state = new GmailWatchStateDocument();
    state.id = "test-watch"; state.historyId = "103";
    b.commit(current, () -> mongo.save(state));
    state.historyId = "101";
    assertThatThrownBy(() -> a.commit(old, () -> mongo.save(state))).hasMessage("Gmail lease lost");
    assertThatThrownBy(() -> b.commit(current, () -> {
      mongo.save(state);
      throw new IllegalStateException("rollback");
    })).hasMessage("rollback");
    assertThat(mongo.findById(state.id, GmailWatchStateDocument.class).historyId).isEqualTo("103");
    assertThat(b.release(current)).isTrue();
  }

  @Test void directTransferAndWebsiteLookupProduceTheSameThreePaidMonths() {
    MemberDocument direct = member("DIRECT");
    due(direct, "2026-09", 100_000, 0); due(direct, "2026-10", 100_000, 0);
    MemberDocument website = member("WEBSITE");
    due(website, "2026-09", 100_000, 0); due(website, "2026-10", 100_000, 0);
    duesService.publicPaymentOptionsByMember(null, website.memberCode, 2026);
    var first = automatic(direct, "gmail:direct", 300_000);
    automatic(website, "gmail:website", 300_000);
    assertThat(first.unallocatedAmount()).isZero();
    assertThat(paidMonths(direct)).containsExactly("2026-08", "2026-09", "2026-10");
    assertThat(paidMonths(website)).isEqualTo(paidMonths(direct));
    assertThat(dues.findByMemberIdOrderByMonthAsc(direct.id)).hasSize(7);
    automatic(direct, "gmail:direct", 300_000);
    assertThat(payments.findByMemberIdOrderByOccurredAtAscCreatedAtAsc(direct.id)).hasSize(1);
    assertThat(paidMonths(direct)).hasSize(3);
  }

  @Autowired MemberAliases aliases;

  @Test void automaticAliasAllocationNeedsConfirmationAndOutstandingDues() {
    var owner=member("PANDAAB54321");
    due(owner,"2026-08",100000,0);
    var bank=pendingManualBank("alias-check",100000);
    bank.parsedContent="MoMo-PandaAB-dong quy";
    banks.save(bank);
    org.springframework.test.util.ReflectionTestUtils.invokeMethod(ingestionService,"tryAutoMatch",bank);
    assertThat(banks.findById(bank.id).orElseThrow().conflictReason).isEqualTo("ALIAS_REVIEW");
    aliases.change(owner.id,null,"pandaab","admin");
    org.springframework.test.util.ReflectionTestUtils.invokeMethod(ingestionService,"tryAutoMatch",bank);
    var result=banks.findById(bank.id).orElseThrow();
    assertThat(result.matchMethod).isEqualTo("SAVED_ALIAS");
    assertThat(result.matchedMemberId).isEqualTo(owner.id);
    assertThat(result.matchedDuePeriodIds).hasSize(1);
    aliases.change(owner.id,"pandaab",null,"admin");
  }

  @Test void learnsOnlyOnSuccessfulReviewAndRevokesOnReversal() {
    var owner=member("TESTAB12345");
    var other=member("OTHERXY12345");
    var bank=pendingManualBank("alias-source",100000);
    var bad=new com.fundmanagement.api.dto.ApiDtos.ReconciliationReviewRequest(false, owner.id,null,List.of("testab","otherxy"));
    assertThatThrownBy(() -> reconciliationService.review(bank.id,bad,"admin")).isInstanceOf(IllegalArgumentException.class);
    assertThat(aliases.list(owner.id)).isEmpty();
    assertThat(banks.findById(bank.id).orElseThrow().reconciliationStatus).isEqualTo("NEEDS_REVIEW");
    var request=new com.fundmanagement.api.dto.ApiDtos.ReconciliationReviewRequest(false,owner.id,null,List.of("TESTAB","luckybee"));
    reconciliationService.review(bank.id,request,"admin");
    reconciliationService.review(bank.id,request,"admin");
    assertThat(aliases.list(owner.id)).containsExactly("luckybee","testab");
    assertThatThrownBy(() -> aliases.change(other.id,null,"LuckyBee","admin")).isInstanceOf(IllegalArgumentException.class);
    bank.parsedContent="MoMo-testab-dong quy";
    assertThat(aliases.detect(bank,List.of(),null,0.85).eligible()).isTrue();
    assertThat(aliases.detect(bank,List.of(),other.id,0.85).eligible()).isFalse();
    bank.parsedContent="testab99999 dong quy";
    assertThat(aliases.detect(bank,List.of(),null,0.85).candidates()).isEmpty();
    bank.parsedContent="testab dong ho otherxy quy";
    assertThat(aliases.detect(bank,List.of(),null,0.85).candidates()).hasSize(2);
    aliases.change(owner.id,"luckybee","nickname","admin");
    reconciliationService.reverse(bank.id,new com.fundmanagement.api.dto.ApiDtos.PaymentReversalRequest("synthetic reversal"),"admin");
    assertThat(aliases.list(owner.id)).containsExactly("nickname");
    aliases.change(owner.id,"nickname",null,"admin");
  }

  @Test void manualBankReviewCreatesMissingJulyAndAugustBeforeAllocatingFourHundredThousand() throws Exception {
    MemberDocument target = member("MANUALFOUR");
    target.baselineMonth = target.contributionStartMonth = "2026-07";
    target.contributionRates = new ArrayList<>(List.of(new ContributionRate(100_000, "2026-07", null)));
    members.save(target);
    due(target, "2026-09", 100_000, 0); due(target, "2026-10", 100_000, 0);
    BankTransactionDocument bank = pendingManualBank("manual-four", 400_000);
    var request = new com.fundmanagement.api.dto.ApiDtos.ReconciliationReviewRequest(false, target.id, "synthetic review");
    var result = reconciliationService.review(bank.id, request, "test-admin");
    assertThat(result.matchedDuePeriodIds()).hasSize(4);
    assertThat(result.matchMethod()).isEqualTo("MANUAL");
    assertThat(result.conflictReason()).isNull();
    assertThat(result.matchCandidates()).isEmpty();
    assertThat(paidMonths(target)).containsExactly("2026-07", "2026-08", "2026-09", "2026-10");
    assertThat(dues.findByMemberIdOrderByMonthAsc(target.id)).hasSize(8);
    assertThat(payments.findAll()).singleElement().satisfies(p -> {
      assertThat(p.amount).isEqualTo(400_000); assertThat(p.unallocatedAmount).isZero();
      assertThat(p.allocations).hasSize(4);
    });
    String committed = snapshot();
    reconciliationService.review(bank.id, request, "test-admin");
    assertThat(snapshot()).isEqualTo(committed);
    assertThatThrownBy(() -> reconciliationService.review(bank.id,
        new com.fundmanagement.api.dto.ApiDtos.ReconciliationReviewRequest(true, null, null), "test-admin"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(snapshot()).isEqualTo(committed);
  }

  @Test void legacyMatchedReviewClearsStaleLabelsWithoutReallocatingOrRecordingAnotherPayment() throws Exception {
    MemberDocument target = legacyFixture();
    BankTransactionDocument bank = banks.findAll().getFirst();
    bank.conflictReason = "NO_MEMBER_IDENTIFIER"; banks.save(bank);
    String ledger = mapper.writeValueAsString(List.of(dues.findAll(), payments.findAll()));
    var request = new com.fundmanagement.api.dto.ApiDtos.ReconciliationReviewRequest(false, target.id, "metadata only");
    var result = reconciliationService.review(bank.id, request, "test");
    assertThat(result.matchMethod()).isEqualTo("MANUAL"); assertThat(result.conflictReason()).isNull();
    assertThat(result.matchedDuePeriodIds()).isEqualTo(bank.matchedDuePeriodIds);
    assertThat(mapper.writeValueAsString(List.of(dues.findAll(), payments.findAll()))).isEqualTo(ledger);
    assertThat(audits.findAll()).singleElement().satisfies(a ->
        assertThat(a.action).isEqualTo("BANK_TRANSACTION_REVIEW_METADATA_CORRECTED"));
    String committed = snapshot();
    reconciliationService.review(bank.id, request, "test");
    assertThat(snapshot()).isEqualTo(committed);
  }

  @Test void manualPaymentConsumesOlderCreditBeforeTheNewPayment() {
    MemberDocument target = legacyFixture();
    var result = paymentService.record(new com.fundmanagement.api.dto.ApiDtos.ManualPaymentRequest(
        target.id, 100_000, Instant.parse("2026-10-23T03:45:00Z"), "manual-new-credit", "synthetic"), "test");
    assertThat(result.unallocatedAmount()).isZero();
    assertThat(paidMonths(target)).containsExactly("2026-08", "2026-09", "2026-10", "2026-11");
    ManualPaymentDocument old = payments.findByIdempotencyKey("gmail:synthetic-target").orElseThrow();
    assertThat(old.unallocatedAmount).isZero(); assertThat(old.allocations).hasSize(3);
    assertThat(banks.findAll()).singleElement().satisfies(b -> assertThat(b.matchedDuePeriodIds).hasSize(3));
    String november = dues.findByMemberIdAndMonth(target.id, "2026-11").orElseThrow().id;
    assertThat(result.allocations()).extracting(com.fundmanagement.api.dto.ApiDtos.AllocationResponse::duePeriodId)
        .containsExactly(november);
  }

  @Test void retryReloadsAnExistingPaymentAfterItsCreditIsConsumedAndUsesItsStoredDate() {
    MemberDocument target = legacyFixture();
    var result = paymentService.record(new com.fundmanagement.api.dto.ApiDtos.ManualPaymentRequest(
        target.id, 300_000, Instant.parse("2027-01-01T00:00:00Z"), "gmail:synthetic-target", "retry"), "test");
    assertThat(result.unallocatedAmount()).isZero(); assertThat(result.allocations()).hasSize(3);
    assertThat(paidMonths(target)).containsExactly("2026-08", "2026-09", "2026-10");
    assertThat(dues.findByMemberIdOrderByMonthAsc(target.id)).hasSize(7);
    assertThat(payments.findAll()).singleElement().satisfies(p -> assertThat(p.amount).isEqualTo(300_000));
  }

  @Test void manualFifoStillPaysExistingPriorYearDebtFirst() {
    MemberDocument target = member("MANUALOLDDEBT");
    target.baselineMonth = target.contributionStartMonth = "2025-08";
    target.contributionRates = new ArrayList<>(List.of(new ContributionRate(100_000, "2025-08", null)));
    members.save(target); due(target, "2025-12", 100_000, 0);
    paymentService.record(new com.fundmanagement.api.dto.ApiDtos.ManualPaymentRequest(target.id,
        200_000, Instant.parse("2026-10-23T03:45:00Z"), "manual-prior-year", "synthetic"), "test");
    assertThat(paidMonths(target)).containsExactly("2025-12", "2026-01");
    assertThat(payments.findAll()).singleElement().satisfies(p -> assertThat(p.unallocatedAmount).isZero());
  }

  @Test void manualPaymentUsesVietnamCalendarYearAtNewYearBoundary() {
    MemberDocument target = member("MANUALNEWYEAR");
    target.baselineMonth = target.contributionStartMonth = "2026-01";
    target.contributionRates = new ArrayList<>(List.of(new ContributionRate(100_000, "2026-01", null)));
    members.save(target);
    paymentService.record(new com.fundmanagement.api.dto.ApiDtos.ManualPaymentRequest(target.id,
        100_000, Instant.parse("2025-12-31T18:00:00Z"), "manual-new-year-01", "synthetic"), "test");
    assertThat(paidMonths(target)).containsExactly("2026-01");
  }

  @Test void failedManualBankAuditRollsBackPlanPaymentAndBankLinkTogether() throws Exception {
    MemberDocument target = member("MANUALROLLBACK");
    BankTransactionDocument bank = pendingManualBank("manual-rollback", 400_000);
    AuditService failingAudit = org.mockito.Mockito.spy(mongoAudit());
    org.mockito.Mockito.doThrow(new IllegalStateException("synthetic bank audit failure"))
        .when(failingAudit).record(org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("BANK_TRANSACTION_MATCHED"), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.anyMap());
    NotificationService notifications = org.mockito.Mockito.mock(NotificationService.class);
    ReconciliationService service = new ReconciliationService(banks, ingestionService, paymentService,
        failingAudit, memberService, notifications);
    service.setFinancialTransactions(transactions);
    String before = snapshot();
    assertThatThrownBy(() -> service.review(bank.id,
        new com.fundmanagement.api.dto.ApiDtos.ReconciliationReviewRequest(false, target.id, "synthetic"), "test"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("synthetic bank audit failure");
    assertThat(snapshot()).isEqualTo(before);
    org.mockito.Mockito.verifyNoInteractions(notifications);
  }

  @Test void concurrentManualReviewsCannotAssignOneBankTransactionToTwoMembers() throws Exception {
    MemberDocument first = member("REVIEWFIRST"); MemberDocument second = member("REVIEWSECOND");
    BankTransactionDocument bank = pendingManualBank("manual-competing", 400_000);
    try (var workers = Executors.newFixedThreadPool(2)) {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Boolean>> results = new ArrayList<>();
      for (MemberDocument target : List.of(first, second)) results.add(workers.submit(() -> {
        start.await();
        try {
          reconciliationService.review(bank.id, new com.fundmanagement.api.dto.ApiDtos.ReconciliationReviewRequest(
              false, target.id, "synthetic"), "test"); return true;
        } catch (IllegalStateException rejected) { return false; }
      }));
      start.countDown();
      assertThat(List.of(results.get(0).get(30, TimeUnit.SECONDS), results.get(1).get(30, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(true, false);
    }
    BankTransactionDocument matched = banks.findById(bank.id).orElseThrow();
    assertThat(payments.findAll()).singleElement().satisfies(p -> {
      assertThat(p.memberId).isEqualTo(matched.matchedMemberId);
      assertThat(p.amount).isEqualTo(400_000); assertThat(p.unallocatedAmount).isZero();
    });
    String losingMember = matched.matchedMemberId.equals(first.id) ? second.id : first.id;
    assertThat(dues.findByMemberIdOrderByMonthAsc(losingMember)).isEmpty();
  }

  private BankTransactionDocument pendingManualBank(String provider, long amount) {
    BankTransactionDocument bank = new BankTransactionDocument(); bank.providerMessageId = provider;
    bank.occurredAt = Instant.parse("2026-10-23T03:45:00Z"); bank.amount = amount; bank.direction = "IN";
    bank.reconciliationStatus = "NEEDS_REVIEW"; bank.conflictReason = "NO_MEMBER_IDENTIFIER";
    return banks.insert(bank);
  }

  @Test void previewsAndRepairsOnlyTargetCreditWithoutChangingIncomeOrExistingPayments() throws Exception {
    MemberDocument target = legacyFixture();
    MemberDocument other = member("UNTOUCHED");
    due(other, "2026-09", 200_000, 200_000);
    String otherBefore = mapper.writeValueAsString(dues.findByMemberIdOrderByMonthAsc(other.id));
    long auditCount = audits.count();
    String state = snapshot();
    var preview = repairs.repair(request(true, null), "operator");
    assertThat(preview.createdPeriods()).containsExactly("2026-08", "2026-11", "2026-12", "2026-13", "2026-14");
    assertThat(preview.creditBefore()).isEqualTo(100_000);
    assertThat(preview.creditAfter()).isZero();
    assertThat(preview.totalReceivedBefore()).isEqualTo(300_000);
    assertThat(snapshot()).isEqualTo(state); // Includes all document versions and audit count.
    assertThat(audits.count()).isEqualTo(auditCount);
    var applied = repairs.repair(request(false, preview.previewToken()), "operator");
    assertThat(applied.totalReceivedAfter()).isEqualTo(300_000);
    assertThat(paidMonths(target)).containsExactly("2026-08", "2026-09", "2026-10");
    assertThat(payments.findAll()).singleElement().satisfies(p -> {
      assertThat(p.amount).isEqualTo(300_000); assertThat(p.unallocatedAmount).isZero();
      assertThat(p.allocations).hasSize(3);
    });
    assertThat(banks.findAll()).singleElement().satisfies(b -> assertThat(b.matchedDuePeriodIds).hasSize(3));
    assertThat(mapper.writeValueAsString(dues.findByMemberIdOrderByMonthAsc(other.id))).isEqualTo(otherBefore);
    assertThat(audits.findAll()).singleElement().satisfies(a -> assertThat(a.action).isEqualTo("MEMBER_DUES_REPAIRED"));
    var next = repairs.repair(request(true, null), "operator");
    String after = snapshot();
    repairs.repair(request(false, next.previewToken()), "operator");
    assertThat(snapshot()).isEqualTo(after);
    assertThatThrownBy(() -> repairs.repair(request(false, preview.previewToken()), "operator"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("stale");
  }

  @Test void stalePreviewAndMissingTokenCannotModifyAnything() throws Exception {
    MemberDocument target = legacyFixture();
    var preview = repairs.repair(request(true, null), "operator");
    DuePeriodDocument september = dues.findByMemberIdAndMonth(target.id, "2026-09").orElseThrow();
    september.notes = "Changed after preview"; dues.save(september);
    String before = snapshot();
    assertThatThrownBy(() -> repairs.repair(request(false, preview.previewToken()), "operator"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("stale");
    assertThatThrownBy(() -> repairs.repair(request(false, null), "operator"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(snapshot()).isEqualTo(before);
  }

  @Test void failedTransactionRollsBackNewPeriodsLedgerAllocationsAndAudit() throws Exception {
    MemberDocument target = member("ROLLBACK");
    String before = snapshot();
    assertThatThrownBy(() -> transactions.run(() -> {
      automatic(target, "gmail:rollback", 300_000);
      throw new IllegalStateException("synthetic failure after allocation");
    })).isInstanceOf(IllegalStateException.class);
    assertThat(snapshot()).isEqualTo(before);
  }

  @Test void concurrentReplicasCannotDuplicateTheSamePaymentOrDue() throws Exception {
    MemberDocument target = member("CONCURRENT");
    try (var workers = Executors.newFixedThreadPool(2)) {
      CountDownLatch start = new CountDownLatch(1);
      Callable<Object> work = () -> { start.await(); return automatic(target, "gmail:same", 300_000); };
      var one = workers.submit(work); var two = workers.submit(work); start.countDown();
      one.get(30, TimeUnit.SECONDS); two.get(30, TimeUnit.SECONDS);
    }
    assertThat(payments.findAll()).hasSize(1);
    assertThat(dues.findAll()).hasSize(7);
    assertThat(paidMonths(target)).hasSize(3);
  }

  @Test void partialAndExcessTransfersPreserveIntegerAmountsAndYearBoundary() {
    MemberDocument target = member("PARTIAL");
    var partial = automatic(target, "gmail:partial", 150_000);
    assertThat(partial.unallocatedAmount()).isZero();
    assertThat(dues.findByMemberIdAndMonth(target.id, "2026-09").orElseThrow().amountPaid).isEqualTo(50_000);
    var excess = automatic(target, "gmail:excess", 600_000);
    assertThat(excess.unallocatedAmount()).isEqualTo(50_000);
    assertThat(dues.findAll()).allMatch(d -> d.month.startsWith("2026-"));
    assertThat(payments.findAll().stream().mapToLong(p -> p.amount).sum()).isEqualTo(750_000);
  }

  @Test void lookupPreservesAdjustedDuesAndAllocatesOnlyExistingCredit() {
    MemberDocument target = legacyFixture();
    DuePeriodDocument september = dues.findByMemberIdAndMonth(target.id, "2026-09").orElseThrow();
    september.amountDue = 90_000; september.status = DueStatus.OVERPAID; dues.save(september);
    duesService.publicPaymentOptionsByMember(null, target.memberCode, 2026);
    DuePeriodDocument after = dues.findById(september.id).orElseThrow();
    assertThat(after.amountDue).isEqualTo(90_000);
    assertThat(after.amountPaid).isEqualTo(100_000);
    assertThat(after.payments).singleElement().satisfies(a -> assertThat(a.amount).isEqualTo(100_000));
    assertThat(payments.findAll().getFirst().unallocatedAmount).isZero();
    assertThat(banks.findAll().getFirst().matchedDuePeriodIds).hasSize(3);
  }

  @Test void explicitQrSelectionsStayOnTheirChosenPeriodsAndCanBeReversed() {
    MemberDocument target = member("SELECTED");
    DuePeriodDocument august = due(target, "2026-08", 100_000, 0);
    DuePeriodDocument october = due(target, "2026-10", 100_000, 0);
    PaymentIntentDocument intent = new PaymentIntentDocument(); intent.memberId = target.id;
    intent.duePeriodIds = List.of(october.id); intent.totalAmount = 100_000; intent.status = IntentStatus.PENDING;
    intents.insert(intent);
    var response = paymentService.recordForIntent(intent, 100_000, Instant.parse("2026-10-21T01:14:00Z"), "gmail:selected", "test");
    assertThat(dues.findById(august.id).orElseThrow().amountPaid).isZero();
    assertThat(dues.findById(october.id).orElseThrow().amountPaid).isEqualTo(100_000);
    paymentService.reverse(response.id(), "test", "Synthetic reversal");
    assertThat(dues.findById(october.id).orElseThrow().amountPaid).isZero();
    assertThat(payments.findById(response.id()).orElseThrow().reversed).isTrue();
    assertThat(intents.findById(intent.id).orElseThrow().status).isEqualTo(IntentStatus.PENDING);
  }

  @Test void importedSeedsAndEffectiveRatesRemainSeparateFromLedgerIncome() {
    MemberDocument target = member("IMPORTED");
    target.initiallyPaidMonths = List.of("2026-08");
    target.contributionRates = new ArrayList<>(List.of(new ContributionRate(100_000, "2026-08", "2026-09"),
        new ContributionRate(200_000, "2026-10", null)));
    members.save(target);
    automatic(target, "gmail:imported", 300_000);
    assertThat(paidMonths(target)).containsExactly("2026-08", "2026-09", "2026-10");
    assertThat(dues.findByMemberIdAndMonth(target.id, "2026-08").orElseThrow().seededPaid).isTrue();
    assertThat(payments.findAll()).singleElement().satisfies(p -> assertThat(p.amount).isEqualTo(300_000));
  }

  @Test void repairDoesNotAllocateIntentOrReversedCreditAndRefreshesPendingIntentStatuses() {
    MemberDocument target = legacyFixture();
    DuePeriodDocument august = due(target, "2026-08", 100_000, 0);
    PaymentIntentDocument pending = new PaymentIntentDocument(); pending.memberId = target.id;
    pending.duePeriodIds = List.of(august.id); pending.totalAmount = 100_000; pending.status = IntentStatus.PENDING;
    intents.insert(pending);
    for (String mode : List.of("INTENT", "REVERSED")) {
      ManualPaymentDocument extra = new ManualPaymentDocument(); extra.memberId = target.id;
      extra.amount = 100_000; extra.unallocatedAmount = 100_000; extra.idempotencyKey = "synthetic:" + mode;
      extra.allocationMode = mode.equals("INTENT") ? "INTENT" : "FIFO"; extra.reversed = mode.equals("REVERSED");
      extra.occurredAt = Instant.parse("2026-10-21T01:14:00Z"); payments.insert(extra);
    }
    var preview = repairs.repair(request(true, null), "test");
    var response = repairs.repair(request(false, preview.previewToken()), "test");
    assertThat(response.creditBefore()).isEqualTo(200_000); assertThat(response.creditAfter()).isEqualTo(100_000);
    assertThat(intents.findById(pending.id).orElseThrow().status).isEqualTo(IntentStatus.FULFILLED);
    assertThat(paidMonths(target)).containsExactly("2026-08", "2026-09", "2026-10");
  }

  @Test void existingCreditIsUsedBeforeTheNextIncomingTransfer() {
    MemberDocument target = legacyFixture();
    automatic(target, "gmail:next", 100_000);
    assertThat(paidMonths(target)).containsExactly("2026-08", "2026-09", "2026-10", "2026-11");
    assertThat(payments.findAll()).allMatch(p -> p.unallocatedAmount == 0);
    assertThat(payments.findByIdempotencyKey("gmail:synthetic-target").orElseThrow().allocations).hasSize(3);
  }

  @Test void pausedMembersDoNotAccrueNewAnnualPeriods() {
    MemberDocument target = member("PAUSED"); target.status = MemberStatus.PAUSED; members.save(target);
    assertThatThrownBy(() -> automatic(target, "gmail:paused", 300_000)).isInstanceOf(IllegalStateException.class);
    assertThat(dues.findAll()).isEmpty(); assertThat(payments.findAll()).isEmpty();
  }

  @Test void offlineCommandUsesSamePreviewAndApplyWithoutStartingTheApp(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
    MemberDocument target = legacyFixture();
    var preview = command(request(true, null), null, temp);
    String token = preview.path("repair").path("previewToken").asText();
    java.nio.file.Path backup = temp.resolve("before.json");
    var applied = command(request(false, token), backup, temp);
    assertThat(applied.path("ledgerBefore")).isEqualTo(applied.path("ledgerAfter"));
    assertThat(java.nio.file.Files.exists(backup)).isTrue();
    assertThat(java.nio.file.Files.getPosixFilePermissions(backup))
        .isEqualTo(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    assertThat(paidMonths(target)).containsExactly("2026-08", "2026-09", "2026-10");
  }

  private com.fasterxml.jackson.databind.JsonNode command(MemberDuesRepairDtos.Request request,
      java.nio.file.Path backup, java.nio.file.Path temp) throws Exception {
    List<String> args = new ArrayList<>(List.of(System.getProperty("java.home") + "/bin/java", "-cp",
        System.getProperty("java.class.path"), "com.fundmanagement.api.ops.MemberDuesRepairCommand"));
    if (backup != null) args.add(backup.toString());
    ProcessBuilder builder = new ProcessBuilder(args);
    builder.environment().put("MONGODB_URI", System.getenv("FUND_TEST_MONGODB_URI"));
    builder.environment().put("MONGODB_DATABASE", mongo.getDb().getName());
    builder.environment().put("FUND_REPAIR_ACTOR", "test:offline-command");
    java.nio.file.Path stderr = temp.resolve("stderr.txt"); builder.redirectError(stderr.toFile());
    Process process = builder.start();
    try (var stdin = process.getOutputStream()) { stdin.write(mapper.writeValueAsBytes(request)); }
    byte[] stdout = process.getInputStream().readAllBytes();
    assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).withFailMessage(java.nio.file.Files.readString(stderr)).isZero();
    return mapper.readTree(stdout);
  }

  @Test void bankMatchAndPaymentCommitTogetherAndRollbackTogether() {
    MemberDocument target = member("MAILTARGET");
    IngestionService success = ingestion(false, target);
    success.ingest(new com.fundmanagement.api.dto.ApiDtos.BankTransactionIngestionRequest("synthetic-success", "synthetic"));
    assertThat(paidMonths(target)).containsExactly("2026-08", "2026-09", "2026-10");
    assertThat(banks.findByProviderMessageId("synthetic-success").orElseThrow().reconciliationStatus).isEqualTo("MATCHED");
    assertThat(banks.findByProviderMessageId("synthetic-success").orElseThrow().matchedDuePeriodIds).hasSize(3);
    success.ingest(new com.fundmanagement.api.dto.ApiDtos.BankTransactionIngestionRequest("synthetic-success", "synthetic"));
    assertThat(payments.findAll()).hasSize(1);
    MemberDocument failing = member("MAILFAIL");
    long incomeBefore = payments.findAll().stream().mapToLong(p -> p.amount).sum();
    ingestion(true, failing).ingest(new com.fundmanagement.api.dto.ApiDtos.BankTransactionIngestionRequest("synthetic-failure", "synthetic"));
    assertThat(dues.findByMemberIdOrderByMonthAsc(failing.id)).isEmpty();
    assertThat(payments.findByMemberIdOrderByOccurredAtAscCreatedAtAsc(failing.id)).isEmpty();
    assertThat(banks.findByProviderMessageId("synthetic-failure").orElseThrow().reconciliationStatus).isEqualTo("NEEDS_REVIEW");
    assertThat(payments.findAll().stream().mapToLong(p -> p.amount).sum()).isEqualTo(incomeBefore);
  }

  private IngestionService ingestion(boolean failAudit, MemberDocument member) {
    var settings = org.mockito.Mockito.mock(SettingsService.class);
    org.mockito.Mockito.when(settings.ingestionStatus()).thenReturn(new com.fundmanagement.api.dto.ApiDtos.IngestionStatusResponse(true, false, false, "synthetic", "test"));
    org.mockito.Mockito.when(settings.get()).thenReturn(new com.fundmanagement.api.dto.ApiDtos.SettingsResponse(100_000, .85,
        "Synthetic", "000000", "123456789", "Synthetic", false, false, true, false, "synthetic", false, "", 587, ""));
    var parser = org.mockito.Mockito.mock(SacombankMessageParser.class);
    org.mockito.Mockito.when(parser.parse("synthetic")).thenReturn(new SacombankMessageParser.ParsedBankMessage(
        Instant.parse("2026-10-21T01:14:00Z"), 300_000, "IN", "123456789", "Userid " + member.memberCode, 900_000L));
    var audit = mongoAudit();
    if (failAudit) {
      audit = org.mockito.Mockito.spy(audit);
      org.mockito.Mockito.doThrow(new IllegalStateException("synthetic audit failure")).when(audit).record(
          org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("BANK_TRANSACTION_AUTO_MATCHED"),
          org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.anyMap());
    }
    var references = new org.springframework.data.mongodb.repository.support.MongoRepositoryFactory(mongo).getRepository(PaymentReferenceRepository.class);
    IngestionService service = new IngestionService(banks, parser, settings, intents, paymentService, audit,
        new com.fundmanagement.api.config.GmailProperties(), mongo, references, members);
    service.setFinancialTransactions(transactions);
    return service;
  }
  private AuditService mongoAudit() { return new AuditService(audits, banks, payments, members); }

  @Test void distinctConcurrentTransfersShareOnePlanWithoutOverwritingEachOther() throws Exception {
    MemberDocument target = member("TWOPAYMENTS");
    try (var workers = Executors.newFixedThreadPool(2)) {
      CountDownLatch start = new CountDownLatch(1);
      var one = workers.submit(() -> { start.await(); return automatic(target, "gmail:first", 300_000); });
      var two = workers.submit(() -> { start.await(); return automatic(target, "gmail:second", 300_000); });
      start.countDown(); one.get(30, TimeUnit.SECONDS); two.get(30, TimeUnit.SECONDS);
    }
    assertThat(payments.findAll()).hasSize(2);
    assertThat(dues.findAll()).hasSize(7);
    assertThat(dues.findAll().stream().mapToLong(d -> d.amountPaid).sum()).isEqualTo(600_000);
  }

  @Test void repairMergesAnExistingPartialAllocationInsteadOfDuplicatingItsDueId() {
    MemberDocument target = member("ANPH44225");
    DuePeriodDocument august = due(target, "2026-08", 100_000, 50_000);
    ManualPaymentDocument p = new ManualPaymentDocument(); p.memberId = target.id; p.amount = 150_000;
    p.idempotencyKey = "synthetic:partial-credit"; p.unallocatedAmount = 100_000;
    p.allocations.add(new ManualPaymentDocument.ManualAllocation(august.id, 50_000)); payments.insert(p);
    august.payments.add(new PaymentAllocation(p.id, 50_000, Instant.now(), "manual")); dues.save(august);
    var preview = repairs.repair(request(true, null), "test");
    repairs.repair(request(false, preview.previewToken()), "test");
    ManualPaymentDocument after = payments.findById(p.id).orElseThrow();
    assertThat(after.unallocatedAmount).isZero();
    assertThat(after.allocations).hasSize(2);
    assertThat(after.allocations.stream().filter(a -> a.duePeriodId.equals(august.id))).singleElement()
        .satisfies(a -> assertThat(a.amount).isEqualTo(100_000));
    paymentService.reverse(after.id, "test", "Verify merged allocation reversal");
    assertThat(dues.findAll()).allMatch(d -> d.amountPaid == 0);
  }

  @Test void repairRetainsUnknownHistoricalMetadata() {
    MemberDocument target = legacyFixture();
    var p = payments.findAll().getFirst();
    mongo.getCollection("manual_payments").updateOne(new Document("_id", new org.bson.types.ObjectId(p.id)), new Document("$set", new Document("legacyProvenance", "retain")));
    var b = banks.findAll().getFirst();
    mongo.getCollection("bank_transactions").updateOne(new Document("_id", new org.bson.types.ObjectId(b.id)), new Document("$set", new Document("legacyProvenance", "retain")));
    var preview = repairs.repair(request(true, null), "test");
    repairs.repair(request(false, preview.previewToken()), "test");
    assertThat(mongo.getCollection("manual_payments").find(new Document("_id", new org.bson.types.ObjectId(p.id))).first().getString("legacyProvenance")).isEqualTo("retain");
    assertThat(mongo.getCollection("bank_transactions").find(new Document("_id", new org.bson.types.ObjectId(b.id))).first().getString("legacyProvenance")).isEqualTo("retain");
  }

  private MemberDocument member(String code) {
    MemberDocument m = new MemberDocument(); m.memberCode = code; m.fullName = "Synthetic " + code;
    m.normalizedFullName = m.fullName.toLowerCase(); m.status = MemberStatus.ACTIVE;
    m.joinMonth = "2026-07"; m.baselineMonth = "2026-08"; m.contributionStartMonth = "2026-08";
    m.annualContributionMonths = 14; m.contributionRates.add(new ContributionRate(100_000, "2026-08", null));
    return members.insert(m);
  }
  private DuePeriodDocument due(MemberDocument m, String month, long amount, long paid) {
    DuePeriodDocument d = new DuePeriodDocument(); d.memberId = m.id; d.month = month;
    d.amountDue = amount; d.amountPaid = paid; d.status = paid == 0 ? DueStatus.UNPAID : DueStatus.PAID;
    return dues.insert(d);
  }
  private MemberDocument legacyFixture() {
    MemberDocument m = member("ANPH44225");
    DuePeriodDocument september = due(m, "2026-09", 100_000, 100_000);
    DuePeriodDocument october = due(m, "2026-10", 100_000, 100_000);
    ManualPaymentDocument p = new ManualPaymentDocument(); p.memberId = m.id; p.amount = 300_000;
    p.unallocatedAmount = 100_000; p.idempotencyKey = "gmail:synthetic-target";
    p.occurredAt = Instant.parse("2026-10-21T01:14:00Z"); p.createdAt = p.occurredAt;
    p.allocations.add(new ManualPaymentDocument.ManualAllocation(september.id, 100_000));
    p.allocations.add(new ManualPaymentDocument.ManualAllocation(october.id, 100_000));
    payments.insert(p);
    for (DuePeriodDocument d : List.of(september, october)) {
      d.payments.add(new PaymentAllocation(p.id, 100_000, p.occurredAt, "automatic")); dues.save(d);
    }
    BankTransactionDocument b = new BankTransactionDocument(); b.providerMessageId = "synthetic-target";
    b.matchedMemberId = m.id; b.amount = 300_000; b.reconciliationStatus = "MATCHED";
    b.matchedDuePeriodIds = List.of(september.id, october.id); banks.insert(b);
    return m;
  }
  private com.fundmanagement.api.dto.ApiDtos.ManualPaymentResponse automatic(MemberDocument m, String key, long amount) {
    return paymentService.recordAutomatic(m.id, amount, Instant.parse("2026-10-21T01:14:00Z"), key, 2026, "test");
  }
  private List<String> paidMonths(MemberDocument m) {
    return dues.findByMemberIdOrderByMonthAsc(m.id).stream().filter(d -> d.status == DueStatus.PAID).map(d -> d.month).toList();
  }
  private MemberDuesRepairDtos.Request request(boolean dryRun, String token) {
    return new MemberDuesRepairDtos.Request("ANPH44225", 2026, dryRun, "Repair missing August period", token);
  }
  private String snapshot() throws Exception {
    return mapper.writeValueAsString(List.of(members.findAll(), dues.findAll(), payments.findAll(), banks.findAll(), audits.findAll()));
  }
  @Autowired DashboardService dashboard;

  @Test void decemberJoinUsesOnlyBonus13UntilNextYear() {
    var created = memberService.create(new ApiDtos.MemberUpsertRequest("DEC01", "Synthetic December",
        "test@example.org", null, "2026-12", null, 100000, MemberStatus.ACTIVE), "admin");
    assertThat(created.baselineMonth()).isEqualTo("2027-01");
    var board = dashboard.publicContributionBoard(2026).members().getFirst().duePeriods();
    assertThat(board.subList(11, 14)).extracting(ApiDtos.PublicPaymentDashboardDue::displayStatus)
        .containsExactly("WAIVED", "UNPAID", "WAIVED");
    assertThat(board).extracting(ApiDtos.PublicPaymentDashboardDue::outstandingAmount)
        .containsOnly(0L, 100000L);
    assertThat(duesService.generate("2026-12").created()).isZero();
    var options = duesService.publicPaymentOptionsByMember(null, "DEC01", 2026).duePeriods();
    assertThat(options).extracting(ApiDtos.PublicDuePeriodResponse::month).containsExactly("2026-13");
    var qr = duesService.createPublicIntent(new ApiDtos.PublicPaymentIntentRequest(
        created.fullName(), created.memberCode(), List.of(options.getFirst().id())));
    assertThat(qr.amount()).isEqualTo(100000);
    var plan = duesService.listPaymentPlans(2026).content().getFirst();
    assertThatThrownBy(() -> duesService.savePaymentPlan(created.id(), new ApiDtos.PaymentPlanRequest(
        2026, "2027-01", 14, List.of(), plan.version(), List.of()), "admin"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("active QR");
    assertThat(duesService.generateYear(2026).created()).isZero();
    assertThat(duesService.generateYear(2027).created()).isEqualTo(14);
  }

  @Test void waiversExcludeHistoricalUnpaidRowsFromQrFifoAndHistory() {
    var m = member("EXCEPT");
    var old = due(m, "2026-08", 100000, 0);
    var request = new ApiDtos.PaymentPlanRequest(2026, "2026-08", 14, List.of(), m.version, List.of("2026-13"));
    var saved = duesService.savePaymentPlan(m.id, request, "admin");
    assertThat(saved.firstYearPeriods()).containsExactly("2026-13");
    assertThat(duesService.detail(old.id).waived()).isTrue();
    assertThatThrownBy(() -> duesService.savePaymentPlan(m.id, request, "admin")).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> duesService.createPublicIntent(new ApiDtos.PublicPaymentIntentRequest(
        m.fullName, m.memberCode, List.of(old.id)))).isInstanceOf(IllegalArgumentException.class);
    var history = duesService.publicPaymentHistory(m.memberCode, 2026);
    assertThat(history.totalDue()).isEqualTo(100000);
    paymentService.record(new ApiDtos.ManualPaymentRequest(m.id, 100000, Instant.parse("2026-12-10T00:00:00Z"),
        "synthetic-first-year", "test"), "admin");
    assertThat(dues.findById(old.id).orElseThrow().amountPaid).isZero();
    assertThat(dues.findByMemberIdAndMonth(m.id, "2026-13").orElseThrow().amountPaid).isEqualTo(100000);
    assertThatThrownBy(() -> duesService.savePaymentPlan(m.id, new ApiDtos.PaymentPlanRequest(
        2026, "2026-08", 14, List.of(), saved.version(), List.of()), "admin"))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("paid");
    assertThat(members.findById(m.id).orElseThrow().firstYearPeriods).containsExactly("2026-13");
  }

  @Test void legacyDecemberJoinKeepsHistoryUntilAdminSelectsPeriods() {
    var m = member("LEGACY");
    m.joinMonth = "2026-12";
    m.contributionStartMonth = m.baselineMonth = "2027-01";
    members.save(m);
    assertThat(duesService.listPaymentPlans(2026).content().getFirst().periods()).isEmpty();
    for (String invalid : List.of("2026-11", "2027-01", "2026-15")) {
      assertThatThrownBy(() -> duesService.savePaymentPlan(m.id, new ApiDtos.PaymentPlanRequest(
          2026, "2027-01", 14, List.of(), m.version, List.of(invalid)), "admin"))
          .isInstanceOf(IllegalArgumentException.class);
    }
    var empty = duesService.savePaymentPlan(m.id, new ApiDtos.PaymentPlanRequest(
        2026, "2027-01", 14, List.of(), m.version, List.of()), "admin");
    assertThat(empty.periods()).isEmpty();
    var restored = duesService.savePaymentPlan(m.id, new ApiDtos.PaymentPlanRequest(
        2026, "2027-01", 14, List.of(), empty.version(), List.of("2026-13", "2026-14")), "admin");
    assertThat(restored.periods()).hasSize(2);
    assertThat(duesService.listPaymentPlans(2027).content().getFirst().periods()).hasSize(14);
  }
}
