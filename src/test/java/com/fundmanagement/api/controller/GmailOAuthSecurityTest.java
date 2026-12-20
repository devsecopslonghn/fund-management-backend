package com.fundmanagement.api.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.when;

import com.fundmanagement.api.config.SecurityConfig;
import com.fundmanagement.api.service.GmailMailboxIngestionPort;
import com.fundmanagement.api.service.GmailOAuthService;
import com.fundmanagement.api.service.GmailPushService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import java.net.URI;
import com.fundmanagement.api.service.*;
import com.fundmanagement.api.dto.ApiDtos.*;
import java.util.List;
import java.util.Optional;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

@WebMvcTest(value = {GmailOAuthController.class, GmailOAuthLegacyCallbackController.class, GmailPubSubAdminController.class, GmailRescanController.class}, properties = {"app.security.admin-username=test-admin", "app.security.admin-password=test-only-password", "app.gmail.event-enabled=true", "app.gmail.enabled=true"})
@Import(SecurityConfig.class)
class GmailOAuthSecurityTest {
  @Autowired MockMvc mvc;
  @MockitoBean GmailOAuthService oauth;
  @MockitoBean GmailPushService push;
  @MockitoBean GmailMailboxIngestionPort mailbox;
  @BeforeEach void callbackStub() { when(oauth.callback(nullable(String.class), nullable(String.class), nullable(String.class))).thenReturn(new com.fundmanagement.api.dto.ApiDtos.GmailOAuthCallbackResponse(true, "ok")); when(oauth.frontendCallbackRedirect(anyBoolean())).thenReturn(URI.create("https://frontend.example.test/?gmailOAuth=connected")); }
  @Test void callbackIsReachableWithoutBasicAuthForBrowserRedirect() throws Exception { mvc.perform(get("/api/v1/admin/gmail/oauth/callback").param("error", "access_denied")).andExpect(status().isFound()).andExpect(header().string("Location", "https://frontend.example.test/?gmailOAuth=connected")); }
  @Test void registeredGoogleRedirectAliasIsAlsoPublicAndRedirects() throws Exception { mvc.perform(get("/api/v1/admin/integrations/gmail/oauth/callback").param("state", "state").param("code", "code")).andExpect(status().isFound()).andExpect(header().string("Location", "https://frontend.example.test/?gmailOAuth=connected")); }
  @Test void startRequiresAuthentication() throws Exception { mvc.perform(post("/api/v1/admin/gmail/oauth/start")).andExpect(status().isUnauthorized()); }
  @Test @WithMockUser(roles = "ADMIN") void startRequiresSuperAdmin() throws Exception { mvc.perform(post("/api/v1/admin/gmail/oauth/start")).andExpect(status().isForbidden()); }
  @Test @WithMockUser(roles = "SUPER_ADMIN") void superAdminMayReadStatus() throws Exception { mvc.perform(get("/api/v1/admin/gmail/oauth/status")).andExpect(status().isOk()); }
  @Test void diagnosticRequiresAuthentication() throws Exception { mvc.perform(get("/api/v1/admin/gmail/pubsub/diagnostic-messages").param("messageId", "message-1")).andExpect(status().isUnauthorized()); }
  @Test @WithMockUser(roles = "ADMIN") void diagnosticRequiresSuperAdmin() throws Exception { mvc.perform(get("/api/v1/admin/gmail/pubsub/diagnostic-messages").param("messageId", "message-1")).andExpect(status().isForbidden()); }
  @Test @WithMockUser(roles = "SUPER_ADMIN") void superAdminMayReadDiagnosticProjection() throws Exception {
    when(mailbox.diagnosticMessages("message-1", null)).thenReturn(java.util.List.of());
    mvc.perform(get("/api/v1/admin/gmail/pubsub/diagnostic-messages").param("messageId", "message-1")).andExpect(status().isOk());
  }

  @MockitoBean SettingsService settings;
  @MockitoBean GmailPollingLeaseService leases;
  @MockitoBean IngestionService ingestion;
  private static final String SCAN = "/api/v1/admin/gmail/rescan";
  private final GmailPollingLeaseService.LeaseHandle handle = new GmailPollingLeaseService.LeaseHandle("test", "lease");

  private void connected() {
    when(settings.ingestionStatus()).thenReturn(new IngestionStatusResponse(true,true,false,null,"gmail"));
    when(oauth.status()).thenReturn(new GmailOAuthStatusResponse(true,true,null,null,null,null,null,null,null,null));
  }
  @Test void anonymousCannotScan() throws Exception {
    mvc.perform(post(SCAN)).andExpect(status().isUnauthorized());
  }
  @Test @WithMockUser(roles="ADMIN") void adminCannotScan() throws Exception {
    mvc.perform(post(SCAN)).andExpect(status().isForbidden());
    verifyNoInteractions(mailbox);
  }
  @Test @WithMockUser(roles="SUPER_ADMIN") void disabledAndBusy() throws Exception {
    when(settings.ingestionStatus()).thenReturn(new IngestionStatusResponse(false,true,false,null,"gmail"));
    mvc.perform(post(SCAN)).andExpect(status().isPreconditionFailed());
    connected();
    when(leases.tryAcquire()).thenReturn(Optional.empty());
    mvc.perform(post(SCAN)).andExpect(status().isConflict());
    verifyNoInteractions(mailbox);
  }
  @Test @WithMockUser(roles="SUPER_ADMIN") void scanCountsActualResultsAndReleases() throws Exception {
    connected();
    when(leases.tryAcquire()).thenReturn(Optional.of(handle));
    var messages = List.of("1","2","3").stream().map(id -> new MailboxIngestionPort.MailboxMessage(id,"payload")).toList();
    when(mailbox.scanBankAlerts()).thenReturn(new GmailMailboxIngestionPort.FetchResult(messages,4,1));
    var matched = mock(BankTransactionResponse.class);
    when(matched.reconciliationStatus()).thenReturn("MATCHED");
    var pending = mock(BankTransactionResponse.class);
    when(pending.reconciliationStatus()).thenReturn("NEEDS_REVIEW");
    when(ingestion.ingest(any())).thenReturn(matched).thenThrow(new IllegalArgumentException()).thenReturn(pending);
    mvc.perform(post(SCAN)).andExpect(status().isOk()).andExpect(jsonPath("$.matched").value(1))
        .andExpect(jsonPath("$.pending").value(1)).andExpect(jsonPath("$.failed").value(1))
        .andExpect(jsonPath("$.rejected").value(1)).andExpect(jsonPath("$.fetched").value(4));
    verify(leases).release(handle);
  }
  @Test @WithMockUser(roles="SUPER_ADMIN") void scanFailureStillReleases() throws Exception {
    connected();
    when(leases.tryAcquire()).thenReturn(Optional.of(handle));
    when(mailbox.scanBankAlerts()).thenThrow(new IllegalStateException("private"));
    mvc.perform(post(SCAN)).andExpect(status().isBadGateway());
    verify(leases).release(handle);
  }
}
