package com.fundmanagement.api.service;

import com.fundmanagement.api.domain.*;
import com.fundmanagement.api.repository.*;
import java.text.Normalizer;
import java.time.Instant;
import java.util.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.*;
import org.springframework.stereotype.Service;

@Service
public class MemberAliases {
  @Document("member_aliases")
  public record Alias(@Id String id, String memberId, String source, Instant createdAt) {}
  private final MongoTemplate db;
  private final MemberRepository members;
  private final DuePeriodRepository dues;
  private final AuditService audit;
  private final FinancialTransactions atomic;
  private static final Set<String> COMMON = Set.of("momo","zalopay","chuyen","tien","khoan","dong","dongquy","nopquy","chuyentien","chuyenkhoan","quydev","quybpdev","bpdev","thang","thanh","toan","sacombank","vietcombank","nganhang","ibft","payment","transfer","nguyen","tran","fund","team","quychung","ngan","hang","vietqr","napas");

  public MemberAliases(MongoTemplate db, MemberRepository members, DuePeriodRepository dues,
                       AuditService audit, FinancialTransactions atomic) {
    this.db=db; this.members=members; this.dues=dues; this.audit=audit; this.atomic=atomic;
  }

  static String normalize(String text) {
    return Normalizer.normalize(Objects.toString(text,"").toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
        .replaceAll("\\p{M}", "").replace('đ','d').replaceAll("[^a-z0-9]+"," ").trim();
  }

  static String shortened(String code) {
    return normalize(code).replaceFirst("^([a-z]{4,})[0-9]{5}$","$1");
  }

  private static Query by(String field,String value) {
    return Query.query(Criteria.where(field).is(value));
  }

  public List<String> list(String memberId) {
    return db.find(by("memberId",memberId),Alias.class).stream().map(Alias::id).sorted().toList();
  }

  public void checkCode(MemberDocument member) {
    for (String key : List.of(normalize(member.memberCode), shortened(member.memberCode))) {
      Alias alias=db.findById(key,Alias.class);
      if (alias!=null && !alias.memberId.equals(member.id)) throw new IllegalArgumentException("Member code conflicts with alias");
    }
  }

  public void remember(String memberId, String value, String source, String actor) {
    String key=normalize(value);
    if (!Objects.toString(value,"").strip().matches("[a-zA-Z]{4,24}") || COMMON.contains(key)) throw new IllegalArgumentException("Invalid alias");
    var all=members.findAll();
    if (all.stream().noneMatch(m -> m.id.equals(memberId) && m.status==MemberStatus.ACTIVE))
      throw new IllegalArgumentException("Active member required");
    for (var m:all) {
      if (!m.id.equals(memberId) && (key.equals(shortened(m.memberCode)) || key.equals(normalize(m.memberCode))
          || key.equals(normalize(m.fullName)))) throw new IllegalArgumentException("Reserved alias");
    }
    Alias previous=db.findById(key,Alias.class);
    if (previous!=null) {
      if (previous.memberId.equals(memberId)) return;
      throw new IllegalArgumentException("Alias taken");
    }
    db.insert(new Alias(key,memberId,source,Instant.now()));
    audit.record(actor,"MEMBER_ALIAS_ADDED","member",memberId,Map.of(),Map.of("alias",key,"source",source));
  }

  public List<String> change(String memberId,String oldKey,String value,String actor) {
    return atomic.run(() -> {
      if (oldKey!=null) remove(memberId,oldKey,actor);
      if (value!=null) remember(memberId,value,"profile",actor);
      return list(memberId);
    });
  }

  private void remove(String memberId,String key,String actor) {
    var query=by("memberId",memberId).addCriteria(Criteria.where("_id").is(key));
    Alias removed=db.findAndRemove(query,Alias.class);
    if (removed==null) throw new IllegalArgumentException("Unknown alias");
    audit.record(actor,"MEMBER_ALIAS_REMOVED","member",memberId,Map.of("alias",key,"source",removed.source),Map.of());
  }

  public void reverse(String transactionId,String actor) {
    for (Alias alias:db.find(by("source",transactionId),Alias.class)) remove(alias.memberId,alias.id,actor);
  }

  public record Decision(List<BankTransactionDocument.MatchCandidate> candidates, boolean eligible) {}

  public Decision detect(BankTransactionDocument tx, List<MemberDocument> direct, String intentMember, double threshold) {
    String content=normalize(tx.parsedContent);
    Set<String> tokens=new HashSet<>(Arrays.asList(content.split(" ")));
    var saved=db.find(Query.query(Criteria.where("_id").in(tokens)),Alias.class);
    var signals=new LinkedHashMap<String,Set<String>>();
    for (var alias:saved) add(signals,alias.memberId,"SAVED_ALIAS");
    var active=members.findByStatus(MemberStatus.ACTIVE);
    for (var m:active) {
      String key=shortened(m.memberCode);
      if (!key.equals(normalize(m.memberCode)) && tokens.contains(key)) add(signals,m.id,"SHORT_ID");
    }
    if (signals.isEmpty()) return new Decision(List.of(),false);
    for (String token:tokens) {
      if (token.length()==10) {
        var ref=db.findOne(by("code",token.toUpperCase(Locale.ROOT)),PaymentReferenceDocument.class);
        if (ref!=null) add(signals,ref.memberId,"PAYMENT_REFERENCE");
      }
    }
    for (var m:active) {
      if (tokens.contains(normalize(m.memberCode))) add(signals,m.id,"MEMBER_CODE");
      String name=normalize(m.fullName);
      if (!name.isBlank() && (" "+content+" ").contains(" "+name+" ")) add(signals,m.id,"FULL_NAME");
    }
    for (var m:direct) add(signals,m.id,"MEMBER_IDENTIFIER");
    if (intentMember!=null) add(signals,intentMember,"PAYMENT_REFERENCE");
    var result=new ArrayList<BankTransactionDocument.MatchCandidate>();
    boolean eligible=false;
    for (var entry:signals.entrySet()) {
      var candidate=new BankTransactionDocument.MatchCandidate();
      candidate.memberId=entry.getKey();
      var flags=entry.getValue();
      boolean confirmed=flags.contains("SAVED_ALIAS");
      boolean owed=signals.size()==1 && confirmed && tx.occurredAt!=null && "IN".equals(tx.direction)
          && saved.stream().anyMatch(a -> a.id.length()>=5)
          && active.stream().anyMatch(m->m.id.equals(candidate.memberId)) && matchesDues(candidate.memberId,tx);
      if (owed) flags.add("EXACT_DUES");
      if (tokens.contains("quy")) flags.add("FUND_KEYWORD");
      candidate.confidence=confirmed ? (owed && tokens.contains("quy") ? 0.90 : 0.70) : 0.55;
      candidate.signals=new ArrayList<>(flags);
      result.add(candidate);
      eligible=owed && tokens.contains("quy") && candidate.confidence>=threshold;
    }
    return new Decision(result,eligible);
  }

  private static void add(Map<String,Set<String>> signals,String id,String signal) {
    signals.computeIfAbsent(id,k -> new LinkedHashSet<>()).add(signal);
  }

  private boolean matchesDues(String id,BankTransactionDocument tx) {
    String year=tx.occurredAt.toString().substring(0,4);
    long sum=0;
    for (var due:dues.findByMemberIdOrderByMonthAsc(id)) {
      if (!due.month.startsWith(year+"-") || due.amountPaid>=due.amountDue) continue;
      sum+=due.amountDue-due.amountPaid;
      if (sum>=tx.amount) return sum==tx.amount;
    }
    return false;
  }
}
