package com.fundmanagement.api.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fundmanagement.api.config.GmailProperties;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.stream.Collectors;
import com.fundmanagement.api.repository.BankTransactionRepository;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Properties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Gmail API adapter with readonly scope; it never labels, marks read, deletes, or sends. */
@Component
@ConditionalOnProperty(prefix = "app.gmail", name = "enabled", havingValue = "true")
public class GmailMailboxIngestionPort implements MailboxIngestionPort {
  private static final Logger log = LoggerFactory.getLogger(GmailMailboxIngestionPort.class);
  private static final int MAX_MESSAGE_LIST_PAGES = 10;
  private final GmailProperties properties; private final GmailOAuthService oauth; private final ObjectMapper mapper; private final HttpClient http; private final SettingsService settings; private final BankTransactionRepository transactions; private final SacombankMessageParser parser;
  public GmailMailboxIngestionPort(GmailProperties properties, GmailOAuthService oauth, ObjectMapper mapper, SettingsService settings, BankTransactionRepository transactions, SacombankMessageParser parser) { this.properties = properties; this.oauth = oauth; this.mapper = mapper; this.settings = settings; this.transactions = transactions; this.parser = parser; this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(); }

  /**
   * Read-only diagnostic for one Gmail thread. It deliberately does not return
   * raw MIME, persist anything, or call the ingestion/reconciliation flow.
   */
  public List<GmailDiagnosticMessage> diagnosticMessages(String requestedMessageId, String requestedThreadId) {
    boolean hasMessage = requestedMessageId != null && !requestedMessageId.isBlank();
    boolean hasThread = requestedThreadId != null && !requestedThreadId.isBlank();
    if (hasMessage == hasThread) throw new IllegalArgumentException("Exactly one Gmail messageId or threadId is required");
    String token = oauth.accessToken();
    String mailbox = URLEncoder.encode(properties.getMonitoredMailbox(), StandardCharsets.UTF_8);
    String threadId = hasThread ? providerId(requestedThreadId) : "";
    Map<String, GmailMessageMetadata> metadata = new LinkedHashMap<>();
    if (hasMessage) {
      String messageId = providerId(requestedMessageId);
      JsonNode message = get(messageUrl(mailbox, messageId, "minimal"), token);
      threadId = providerId(message.path("threadId").asText(""));
      metadata.put(messageId, metadata(message, threadId));
    }
    if (threadId.isBlank()) throw new IllegalArgumentException("Gmail message did not contain a threadId");
    JsonNode thread = get(properties.getApiBaseUrl() + "/users/" + mailbox + "/threads/" +
        URLEncoder.encode(threadId, StandardCharsets.UTF_8) + "?format=minimal", token);
    for (JsonNode message : thread.path("messages")) {
      String messageId = message.path("id").asText("");
      if (!messageId.isBlank()) metadata.put(messageId, metadata(message, threadId));
    }
    if (metadata.isEmpty()) throw new IllegalArgumentException("Gmail thread did not contain messages");
    if (hasMessage && !metadata.containsKey(providerId(requestedMessageId))) {
      throw new IllegalArgumentException("Gmail message was not found in the requested thread");
    }
    String expectedAccount = settings.get().accountNumber() == null ? "" : settings.get().accountNumber().replaceAll("\\D", "");
    List<GmailDiagnosticMessage> result = new ArrayList<>();
    for (Map.Entry<String, GmailMessageMetadata> entry : metadata.entrySet()) {
      byte[] rawBytes = rawMessageBytes(mailbox, entry.getKey(), token);
      result.add(diagnose(entry.getKey(), entry.getValue(), rawBytes, expectedAccount));
    }
    return result;
  }

  public record GmailDiagnosticMessage(String messageId, String threadId, Instant gmailInternalDate,
      Instant mimeDate, int rawLength, List<GmailMimePart> mimeParts, String parserError,
      int parsedAccountDigits, String parsedAccountMasked, boolean parsedAccountMatchesConfigured,
      Long parsedAmount, String parsedDirection, String parsedContent, String redactedStructure) {}

  public record GmailMimePart(String path, String contentType, String charset,
      String transferEncoding, String disposition, int declaredSize) {}

  public record GmailRecentMessageMetadata(String messageId, Instant internalDate,
      String from, String subject) {}

  private record GmailMessageMetadata(String threadId, Instant gmailInternalDate) {}
  public record FetchResult(List<MailboxMessage> messages, int rawFetched, int rejected) {}

  private GmailDiagnosticMessage diagnose(String messageId, GmailMessageMetadata metadata, byte[] rawBytes, String expectedAccount) {
    MimeMessage mime = null;
    List<GmailMimePart> parts = new ArrayList<>();
    Instant mimeDate = null;
    String mimeError = null;
    try {
      mime = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(rawBytes));
      Date sentDate = mime.getSentDate();
      mimeDate = sentDate == null ? null : sentDate.toInstant();
      inspectMimePart(mime, "1", parts);
    } catch (MessagingException | IOException error) {
      mimeError = error.getClass().getSimpleName();
    }
    SacombankMessageParser.ParsedBankMessage parsed = null;
    String parserError = null;
    try {
      parsed = parser.parse(new String(rawBytes, StandardCharsets.UTF_8));
    } catch (RuntimeException error) {
      parserError = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
    if (mimeError != null && parserError == null) parserError = "MIME: " + mimeError;
    String account = parsed == null ? null : parsed.accountNumber();
    String digits = account == null ? "" : account.replaceAll("\\D", "");
    String parsedContent = parsed == null ? null : redact(parsed.parsedContent(), expectedAccount, digits);
    return new GmailDiagnosticMessage(messageId, metadata.threadId(), metadata.gmailInternalDate(), mimeDate,
        rawBytes.length, List.copyOf(parts), parserError, digits.length(), maskAccount(digits),
        !digits.isBlank() && digits.equals(expectedAccount), parsed == null ? null : parsed.amount(),
        parsed == null ? null : parsed.direction(), parsedContent, redactedStructure(rawBytes));
  }

  private String redactedStructure(byte[] rawBytes) {
    String text = SacombankMessageText.readablePayload(new String(rawBytes, StandardCharsets.UTF_8))
        .replaceAll("(?s)<[^>]*>", " ")
        .replaceAll("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b", "<email>")
        .replaceAll("(?<![A-Za-z])[-+]?\\d[\\d .,/:;-]{1,40}(?![A-Za-z])", "<number>")
        .replaceAll("\\s+", " ").trim();
    return text.length() > 2000 ? text.substring(0, 2000) : text;
  }

  private void inspectMimePart(Part part, String path, List<GmailMimePart> parts) throws MessagingException, IOException {
    Object content = part.getContent();
    if (content instanceof Multipart multipart) {
      for (int index = 0; index < multipart.getCount(); index++) {
        inspectMimePart(multipart.getBodyPart(index), path + "." + (index + 1), parts);
      }
      return;
    }
    String contentType = part.getContentType();
    parts.add(new GmailMimePart(path, baseContentType(contentType), parameter(contentType, "charset"),
        firstHeader(part, "Content-Transfer-Encoding"), firstHeader(part, "Content-Disposition"),
        Math.max(0, part.getSize())));
  }

  private String baseContentType(String contentType) {
    if (contentType == null) return null;
    int separator = contentType.indexOf(';');
    return (separator < 0 ? contentType : contentType.substring(0, separator)).trim().toLowerCase(java.util.Locale.ROOT);
  }

  private String parameter(String contentType, String name) {
    if (contentType == null) return null;
    java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(?i)(?:^|;)\\s*" + name + "\\s*=\\s*(?:\\\"([^\\\"]+)\\\"|([^;\\s]+))").matcher(contentType);
    return matcher.find() ? (matcher.group(1) == null ? matcher.group(2) : matcher.group(1)) : null;
  }

  private String firstHeader(Part part, String name) throws MessagingException {
    String[] values = part.getHeader(name);
    return values == null || values.length == 0 ? null : values[0];
  }

  private String redact(String value, String expectedAccount, String parsedAccount) {
    if (value == null) return null;
    String result = value;
    for (String account : List.of(expectedAccount, parsedAccount)) {
      if (account != null && account.length() >= 8) result = result.replace(account, maskAccount(account));
    }
    return result.replaceAll("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b", "[email-redacted]")
        .replaceAll("(?<!\\d)\\d[\\d .-]{7,}\\d(?!\\d)", "[account-redacted]");
  }

  private String maskAccount(String digits) {
    if (digits == null || digits.isBlank()) return null;
    return digits.substring(0, Math.min(2, digits.length())) + "…" + digits.substring(Math.max(0, digits.length() - 4));
  }

  private GmailMessageMetadata metadata(JsonNode message, String fallbackThreadId) {
    String threadId = message.path("threadId").asText(fallbackThreadId);
    String internalDate = message.path("internalDate").asText("");
    Instant timestamp = internalDate.isBlank() ? null : Instant.ofEpochMilli(Long.parseLong(internalDate));
    return new GmailMessageMetadata(threadId, timestamp);
  }

  /** Read-only metadata probe used to verify the configured sender filter. */
  public List<GmailRecentMessageMetadata> recentMessageMetadata() {
    String token = oauth.accessToken();
    String mailbox = URLEncoder.encode(properties.getMonitoredMailbox(), StandardCharsets.UTF_8);
    String sender = properties.getSenderFilter();
    String query = sender == null || sender.isBlank() ? "newer_than:3d" : "newer_than:3d from:" + sender.trim();
    JsonNode list = get(properties.getApiBaseUrl() + "/users/" + mailbox + "/messages?maxResults=25&q=" +
        URLEncoder.encode(query, StandardCharsets.UTF_8), token);
    List<String> ids = new ArrayList<>();
    for (JsonNode item : list.path("messages")) {
      String id = item.path("id").asText("");
      if (!id.isBlank()) ids.add(id);
    }
    return ids.parallelStream().map(id -> recentMessageMetadata(mailbox, token, id))
        .filter(java.util.Objects::nonNull).toList();
  }

  private GmailRecentMessageMetadata recentMessageMetadata(String mailbox, String token, String id) {
    try {
      JsonNode message = get(messageUrl(mailbox, id, "metadata") + "&metadataHeaders=From&metadataHeaders=Subject", token);
      Instant internalDate = message.path("internalDate").asText("").isBlank() ? null :
          Instant.ofEpochMilli(Long.parseLong(message.path("internalDate").asText()));
      String from = ""; String subject = "";
      for (JsonNode header : message.path("payload").path("headers")) {
        String name = header.path("name").asText("");
        if ("From".equalsIgnoreCase(name)) from = header.path("value").asText("");
        if ("Subject".equalsIgnoreCase(name)) subject = header.path("value").asText("");
      }
      return new GmailRecentMessageMetadata(id, internalDate, from, subject);
    } catch (RuntimeException failure) {
      log.warn("Gmail recent metadata probe failed providerId={} reason={}", id, failure.getMessage());
      return null;
    }
  }

  private String providerId(String value) {
    if (value == null || !value.matches("[A-Za-z0-9_-]{1,255}")) throw new IllegalArgumentException("Gmail provider identifier is invalid");
    return value;
  }

  /**
   * Reads every message matching the configured receiving account.
   *
   * <p>The query intentionally does not require an unread label. Gmail messages
   * are paged in batches of 100 so the periodic reconciliation run can catch
   * alerts that arrived while the mailbox was already opened or while the
   * application was unavailable. Provider message IDs make repeated scans
   * idempotent in {@link IngestionService}.
   */
  @Override public List<MailboxMessage> fetchSacombankMessages() {
    return scanBankAlerts().messages();
  }

  public FetchResult scanBankAlerts() { return scanBankAlerts(false); }

  // Snapshot before listing. Later changes will still follow this cursor.
  public String currentHistoryId() {
    String mailbox = URLEncoder.encode(properties.getMonitoredMailbox(), StandardCharsets.UTF_8);
    String id = get(properties.getApiBaseUrl() + "/users/" + mailbox + "/profile", oauth.accessToken())
        .path("historyId").asText("");
    if (!id.matches("[0-9]{1,20}")) throw new IllegalStateException("Invalid Gmail profile historyId");
    return id;
  }

  public List<MailboxMessage> recoverHistory() { return scanBankAlerts(true).messages(); }

  private FetchResult scanBankAlerts(boolean recovery) {
    String token = oauth.accessToken(); String mailbox = URLEncoder.encode(properties.getMonitoredMailbox(), StandardCharsets.UTF_8);
    String expectedAccount = settings.get().accountNumber() == null ? "" : settings.get().accountNumber().replaceAll("\\D", "");
    if (expectedAccount.isBlank()) throw new IllegalStateException("Missing receiving account");
    List<String> candidateIds = listMessageIds(mailbox, token, gmailSearchQuery(expectedAccount));
    // Keep the scan bounded by the configured account. A broad sender/subject
    // query can return hundreds of unrelated threaded messages and exhaust
    // Gmail API quota before the actual bank alert is inspected.

    String senderFilter = properties.getSenderFilter();
    if (senderFilter != null && !senderFilter.isBlank()) {
      List<String> senderAccountIds = listMessageIds(mailbox, token, senderSearchQuery(senderFilter, expectedAccount));
      candidateIds.addAll(senderAccountIds);
      // Also query the same sender without the account term. Gmail can fail to
      // index account text in forwarded HTML/MIME; the bounded sender query
      // still avoids the previous full-mailbox scan and local validation stays
      // fail-closed.
      String senderQuery = senderSearchQuery(senderFilter);
      if (recovery) senderQuery = senderQuery.replace("newer_than:3d ", "newer_than:30d ");
      candidateIds.addAll(listMessageIds(mailbox, token, senderQuery));
    }
    candidateIds = new ArrayList<>(new LinkedHashSet<>(candidateIds));
    if (candidateIds.isEmpty()) return new FetchResult(List.of(), 0, 0);
    // The list endpoint is cheap; raw MIME retrieval is not. Repeated 5s/30m
    // scans therefore fetch only provider IDs not already persisted locally.
    // A provider id is only terminally known after reconciliation is complete.
    // Older PARSE_FAILED/NEEDS_REVIEW records must be fetched again so parser
    // fixes and transient Gmail/MIME failures can repair them automatically.
    Set<String> known = transactions.findByProviderMessageIdIn(candidateIds).stream()
        .filter(tx -> isTerminal(tx.reconciliationStatus))
        .map(tx -> tx.providerMessageId).filter(java.util.Objects::nonNull).collect(Collectors.toSet());
    FetchResult result = fetchNewMessages(mailbox, token, candidateIds, known);
    log.info("Gmail mailbox scan candidates={} known={} rawFetched={} matched={} rejected={} configuredAccount={}",
        candidateIds.size(), known.size(), result.rawFetched(), result.messages().size(), result.rejected(), maskAccount(expectedAccount));
    return result;
  }

  private List<String> listMessageIds(String mailbox, String token, String query) {
    List<String> ids = new ArrayList<>();
    String pageToken = "";
    int pages = 0;
    do {
      pages++;
      String url = properties.getApiBaseUrl() + "/users/" + mailbox + "/messages?maxResults=100";
      if (query != null && !query.isBlank()) url += "&q=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
      if (!pageToken.isBlank()) url += "&pageToken=" + URLEncoder.encode(pageToken, StandardCharsets.UTF_8);
      JsonNode list = get(url, token);
      for (JsonNode item : list.path("messages")) {
        String id = item.path("id").asText("");
        if (!id.isBlank()) ids.add(id);
      }
      pageToken = list.path("nextPageToken").asText("");
    } while (!pageToken.isBlank() && pages < MAX_MESSAGE_LIST_PAGES);
    if (!pageToken.isBlank()) throw new IllegalStateException("Gmail scan incomplete at page limit");
    return new ArrayList<>(new LinkedHashSet<>(ids));
  }

  private static class NotFound extends IllegalStateException {
    NotFound() { super("Gmail API request failed: http_404:not_found"); }
  }

  static class ExpiredHistory extends RuntimeException {}

  /** Fetches messages added after a Gmail history cursor for Pub/Sub delivery. */
  public List<MailboxMessage> fetchMessagesSinceHistoryId(String historyId) {
    if (historyId == null || historyId.isBlank()) throw new IllegalArgumentException("Gmail history cursor is required");
    String token = oauth.accessToken();
    String mailbox = URLEncoder.encode(properties.getMonitoredMailbox(), StandardCharsets.UTF_8);
    Set<String> ids = new LinkedHashSet<>();
    String pageToken = "";
    do {
      String url = properties.getApiBaseUrl() + "/users/" + mailbox + "/history?startHistoryId=" + URLEncoder.encode(historyId, StandardCharsets.UTF_8)
          + "&historyTypes=messageAdded&maxResults=100";
      if (!pageToken.isBlank()) url += "&pageToken=" + URLEncoder.encode(pageToken, StandardCharsets.UTF_8);
      JsonNode history;
      try { history = get(url, token); }
      catch (IllegalStateException error) {
        if (error instanceof NotFound) throw new ExpiredHistory();
        throw error;
      }
      for (JsonNode record : history.path("history")) {
        for (JsonNode added : record.path("messagesAdded")) {
          String id = added.path("message").path("id").asText("");
          if (!id.isBlank()) ids.add(id);
        }
        // Older Gmail responses may expose message ids directly.
        for (JsonNode message : record.path("messages")) {
          String id = message.path("id").asText("");
          if (!id.isBlank()) ids.add(id);
        }
      }
      pageToken = history.path("nextPageToken").asText("");
    } while (!pageToken.isBlank());
    if (ids.isEmpty()) return List.of();
    Set<String> known = transactions.findByProviderMessageIdIn(ids).stream()
        .map(tx -> tx.providerMessageId).filter(java.util.Objects::nonNull).collect(Collectors.toSet());
    // Do not download unrelated mailbox bodies on push.
    List<String> alerts = new ArrayList<>();
    String sender = properties.getSenderFilter();
    if (sender == null || sender.isBlank()) throw new IllegalStateException("Missing bank sender");
    for (String id : ids) if (!known.contains(id)) {
      JsonNode metadata;
      try { metadata = get(messageUrl(mailbox,id,"metadata") + "&metadataHeaders=From",token); }
      catch (IllegalStateException error) {
        // Deleted between the history event and the delivery.
        if (error instanceof NotFound) continue;
        throw error;
      }
      for (var header : metadata.path("payload").path("headers")) {
        if (!"From".equalsIgnoreCase(header.path("name").asText())) continue;
        try {
          var addresses = jakarta.mail.internet.InternetAddress.parse(header.path("value").asText(),true);
          if (addresses.length == 1 && sender.trim().equalsIgnoreCase(addresses[0].getAddress())) alerts.add(id);
        } catch (jakarta.mail.internet.AddressException ignored) { /* Ignore malformed sender */ }
        break;
      }
    }
    return fetchNewMessages(mailbox, token, alerts, known).messages();
  }

  private FetchResult fetchNewMessages(String mailbox, String token, Collection<String> ids, Set<String> known) {
    List<MailboxMessage> messages = new ArrayList<>();
    int rawFetched = 0;
    int rejected = 0;
    int rejectionDiagnostics = 0;
    for (String id : ids) if (!known.contains(id)) {
      String raw = rawMessage(mailbox, id, token);
      rawFetched++;
      // Gmail search can match a thread because another message in that
      // thread contains the configured account. Re-check each expanded raw
      // message before handing it to ingestion.
      if (isConfiguredReceivingAlert(raw)) {
        log.info("Gmail candidate accepted providerId={} rawLength={}", id, raw == null ? 0 : raw.length());
        messages.add(new MailboxMessage(id, raw));
      }
      else { rejected++; if (rejectionDiagnostics++ < 100) logRejectedDiagnostic(id, raw); }
    }
    return new FetchResult(List.copyOf(messages), rawFetched, rejected);
  }
  private static boolean isTerminal(String status) {
    return "MATCHED".equals(status) || "IGNORED".equals(status) || "REVERSED".equals(status);
  }
  private void logRejectedDiagnostic(String id, String raw) {
    try {
      var parsed = parser.parse(raw); String expected = settings.get().accountNumber() == null ? "" : settings.get().accountNumber().replaceAll("\\D", ""); String actual = parsed.accountNumber() == null ? "" : parsed.accountNumber().replaceAll("\\D", "");
      log.warn("Gmail candidate rejected providerId={} rawLength={} parserAccountDigits={} accountMatches={} amountRecognized={} direction={} hasAccountLabel={} hasTransactionLabel={} hasDescriptionLabel={}", id, raw == null ? 0 : raw.length(), actual.length(), expected.equals(actual), parsed.amount() > 0, parsed.direction(), containsLabel(raw, "account", "tài khoản"), containsLabel(raw, "transaction", "phát sinh", "amount", "số tiền"), containsLabel(raw, "description", "nội dung", "diễn giải"));
    } catch (RuntimeException failure) { log.warn("Gmail candidate rejected providerId={} rawLength={} parserError={}", id, raw == null ? 0 : raw.length(), failure.getMessage()); }
  }
  private boolean containsLabel(String raw, String... labels) { String value = raw == null ? "" : raw.toLowerCase(java.util.Locale.ROOT); for (String label : labels) if (value.contains(label)) return true; return false; }
  private boolean isConfiguredReceivingAlert(String raw) {
    String expected = settings.get().accountNumber() == null ? "" : settings.get().accountNumber().replaceAll("\\D", "");
    if (expected.isBlank()) return false;
    try {
      SacombankMessageParser.ParsedBankMessage parsed = parser.parse(raw);
      if (parsed.amount() <= 0 || parsed.direction() == null || parsed.direction().isBlank()) return false;
      String actual = parsed.accountNumber() == null ? "" : parsed.accountNumber().replaceAll("\\D", "");
      if (expected.equals(actual)) return true;
      if (actual.isBlank()) return SacombankMessageText.readablePayload(raw).replaceAll("\\D", "").contains(expected);
      return false;
    } catch (RuntimeException ignored) { }
    return false;
  }
  static String gmailSearchQuery(String accountNumber) {
    String digits = accountNumber == null ? "" : accountNumber.replaceAll("\\D", "");
    if (digits.isBlank()) throw new IllegalArgumentException("Configured receiving account is required");
    return recentMailQuery(accountNumber);
  }
  private static String recentMailQuery(String accountNumber) {
    String digits = accountNumber == null ? "" : accountNumber.replaceAll("\\D", "");
    if (digits.isBlank()) throw new IllegalArgumentException("Configured receiving account is required");
    String dashed = digits.length() == 12 ? digits.substring(0, 3) + "-" + digits.substring(3, 6) + "-" + digits.substring(6) : digits;
    String spaced = digits.length() == 12 ? digits.substring(0, 3) + " " + digits.substring(3, 6) + " " + digits.substring(6) : digits;
    return "newer_than:30d (\"" + digits + "\" OR \"" + dashed + "\" OR \"" + spaced + "\")";
  }
  private static String senderSearchQuery(String senderFilter) {
    String sender = senderFilter == null ? "" : senderFilter.trim();
    if (!sender.matches("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+")) {
      throw new IllegalArgumentException("Configured Gmail sender filter is invalid");
    }
    return "newer_than:3d from:" + sender;
  }
  private static String senderSearchQuery(String senderFilter, String accountNumber) {
    String senderQuery = senderSearchQuery(senderFilter);
    String digits = accountNumber == null ? "" : accountNumber.replaceAll("\\D", "");
    if (digits.isBlank()) return senderQuery;
    String dashed = digits.length() == 12 ? digits.substring(0, 3) + "-" + digits.substring(3, 6) + "-" + digits.substring(6) : digits;
    return senderQuery + " (\"" + digits + "\" OR \"" + dashed + "\")";
  }
  private String messageUrl(String mailbox, String id, String format) {
    return properties.getApiBaseUrl() + "/users/" + mailbox + "/messages/" + URLEncoder.encode(id, StandardCharsets.UTF_8) + "?format=" + format;
  }
  private byte[] rawMessageBytes(String mailbox, String id, String token) {
    JsonNode body = get(messageUrl(mailbox, id, "raw"), token);
    String raw = body.path("raw").asText("");
    if (raw.isBlank()) throw new IllegalStateException("Gmail message payload was empty");
    try { return Base64.getUrlDecoder().decode(raw); }
    catch (IllegalArgumentException ex) { throw new IllegalStateException("Gmail message payload was invalid"); }
  }
  private String rawMessage(String mailbox, String id, String token) {
    return new String(rawMessageBytes(mailbox, id, token), StandardCharsets.UTF_8);
  }
  private JsonNode get(String url, String token) { try { HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + token).header("Accept", "application/json").GET().build(); HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString()); if (response.statusCode() == 404) throw new NotFound(); JsonNode body = mapper.readTree(response.body()); if (response.statusCode() / 100 != 2) throw new IllegalStateException("Gmail API request failed: http_" + response.statusCode() + ":" + providerError(body)); return body; } catch (java.net.http.HttpTimeoutException ex) { throw new IllegalStateException("Gmail API request failed: timeout", ex); } catch (java.io.IOException ex) { throw new IllegalStateException("Gmail API request failed: transport", ex); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IllegalStateException("Gmail API request interrupted", ex); } }
  private String providerError(JsonNode body) { if (body == null) return "unknown"; String reason = body.path("error").path("errors").path(0).path("reason").asText(""); if (!reason.isBlank()) return reason; String status = body.path("error").path("status").asText(""); return status.isBlank() ? "unknown" : status.toLowerCase(java.util.Locale.ROOT); }
}
