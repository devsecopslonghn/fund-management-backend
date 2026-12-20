package com.fundmanagement.api.controller;

import com.fundmanagement.api.service.MemberAliases;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/members/{memberId}/aliases")
public class MemberAliasController {
  private final MemberAliases aliases;
  public MemberAliasController(MemberAliases aliases) { this.aliases=aliases; }
  public record Change(String previous,String alias) {}

  @GetMapping public List<String> list(@PathVariable String memberId) { return aliases.list(memberId); }
  @PostMapping public List<String> save(@PathVariable String memberId,@RequestBody Change change,Principal actor) {
    if (change.alias()==null) throw new IllegalArgumentException("Missing alias");
    return aliases.change(memberId,change.previous(),change.alias(),actor.getName());
  }
  @DeleteMapping("/{key}") public List<String> delete(@PathVariable String memberId,@PathVariable String key,Principal actor) {
    return aliases.change(memberId,key,null,actor.getName());
  }
}
