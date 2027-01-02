package it.comune.trieste.ouf.semantic.application;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static it.comune.trieste.ouf.semantic.application.ReferenceDefinitionV1.*;

class ReferenceDefinitionTest {
  static ObjectNode sample() throws Exception {
    try (var in = ReferenceDefinitionTest.class.getResourceAsStream("/e-definition.json")) {
      return RowModelJson.read(in.readAllBytes());
    }
  }

  @Test void e02ClosedDocument() throws Exception {
    var d=sample();
    for (var field : d.properties()) {
      var removed=d.deepCopy();
      removed.remove(field.getKey());
      assertThrows(Invalid.class,() -> check(removed));
    }
    for (var bad : List.of(d.deepCopy().put("extra",1),d.deepCopy().putNull("domain"),
        d.deepCopy().put("revisionId","1"),d.deepCopy().put("definitionId","00000000-0000-0000-0000-000000000000"),
        d.deepCopy().put("iri","relative"),d.deepCopy().put("inverseIri","urn:"+"x".repeat(253)),
        d.deepCopy().put("maxIn",-1),d.deepCopy().put("maxOut",2147483648L),
        d.deepCopy().put("maxIn",1.0),d.deepCopy().put("maxIn","1"),d.deepCopy().put("origin","OUF"),
        d.deepCopy().put("version",0),d.deepCopy().put("version",9007199254740992L)))
      assertThrows(Invalid.class,() -> check(bad));
    check(d.deepCopy().put("maxIn",0).put("maxOut",Integer.MAX_VALUE).put("version",9007199254740991L));
    var incomplete=read("""
        {"contract":"ReferenceDefinitionV1","definitionId":"00000000-0000-4000-8000-000000000006",
         "version":1,"origin":"ouf","iri":"https://v.invalid/r","profiles":[]}
        """.getBytes(UTF_8));
    assertEquals(INVALID,assertThrows(Invalid.class,() -> check(incomplete)).getMessage());
    String raw=d.toString();
    assertThrows(Invalid.class,() -> ReferenceRevisions.stored(raw,"sha256:"+"0".repeat(64)));
    assertThrows(Invalid.class,() -> ReferenceRevisions.stored(raw,"bad"));
    for (String invalid : List.of(raw+"{}", "\ufeff"+raw, "{\"iri\":\"secret\","+raw.substring(1),
        raw.replace("\"precise\":false","\"precise\":false,\"precise\":true"))) {
      var failure=assertThrows(Invalid.class,() -> read(invalid.getBytes(UTF_8)));
      assertFalse(failure.reason.contains("secret"));
    }
    assertThrows(Invalid.class,() -> materialize(RowModelJson.JSON.convertValue(d,Map.class),
        UUID.randomUUID(),1,UUID.randomUUID()));
  }

  @Test void selectorIsClosedAndUsesPositive() {
    String base="{\"definitionId\":\"00000000-0000-4000-8000-000000000006\",\"version\":";
    for (String token : List.of("0","null","1.0","1e1","\"1\"","9007199254740992","1,\"version\":1",
        "1,\"other\":true","1,\"definitionHash\":\"bad\""))
      assertThrows(Invalid.class,() -> Selector.parse((base+token+"}").getBytes(UTF_8)));
    assertThrows(Invalid.class,() -> Selector.parse("{}".getBytes(UTF_8)));
    assertEquals(9007199254740991L,Selector.parse((base+"9007199254740991}").getBytes(UTF_8)).version());
  }

  private static ObjectNode extended() {
    return read("""
        {"id":"p2","modes":["nome","identico","normalizzato"],"context":[2],
         "aliases":[{"component":0,"from":"ABR","to":"ESTESO"}],"precise":true}
        """.getBytes(UTF_8));
  }

  @Test void e10AndE11ExactTokensOrderedKeyAndMissingContext() {
    var profile=ReferenceProfile.parse(extended());
    var first=profile.key(List.of("Abr. Àlfa"," 12\u00a0"," z-1 / "));
    assertEquals(Optional.of(List.of("ALFA ESTESO","12","Z1")),first);
    assertEquals(first,profile.key(List.of("alfa, esteso","12","z1")));
    assertNotEquals(first,profile.key(List.of("alfa, abr","12","z2")));
    assertNotEquals(first,profile.key(List.of("alfa, abracadabra","12","z1")));
    assertTrue(profile.key(List.of("alfa, abr","12"," ")).isEmpty());
    assertTrue(profile.key(List.of("alfa, abr","12")).isEmpty());
    assertEquals("A\u034f",ReferenceProfile.Mode.normalizzato.apply("à\u034f",Map.of()));
    assertEquals("\ue000 \ud800\udc00",ReferenceProfile.Mode.nome.apply("\ud800\udc00 \ue000",Map.of()));
    var chain=extended();
    chain.withArray("aliases").addObject().put("component",0).put("from","ESTESO").put("to","Z");
    assertEquals(first,ReferenceProfile.parse(chain).key(List.of("abr alfa","12","z1")));
  }

  @Test void malformedProfilesAndAliases() throws Exception {
    var d=sample();
    var profiles=d.withArray("profiles");
    profiles.removeAll();
    assertThrows(Invalid.class,() -> check(d));
    profiles.add(extended()).add(extended());
    assertThrows(Invalid.class,() -> check(d));
    profiles.removeAll();
    for (int i=0;i<32;i++) profiles.add(extended().put("id","p"+i));
    check(d);
    profiles.add(extended().put("id","p32"));
    assertThrows(Invalid.class,() -> check(d));
    for (var bad : List.of(extended().put("extra",1),extended().put("id","P"),extended().put("id",true),extended().put("precise",1),
        extended().putNull("modes"),extended().putNull("aliases"),extended().putNull("context")))
      assertThrows(Invalid.class,() -> ReferenceProfile.parse(bad));
    for (String context : List.of("[2,1]","[3]","[-1]","[1,1]","[\"1\"]")) {
      var p=read(extended().toString().replace("[2]",context).getBytes(UTF_8));
      assertThrows(Invalid.class,() -> ReferenceProfile.parse(p));
    }
    for (String token : List.of("a\u0301","","A A","x".repeat(65),"abr")) {
      var p=extended();
      ((ObjectNode)p.at("/aliases/0")).put("to",token);
      assertThrows(Invalid.class,() -> ReferenceProfile.parse(p));
    }
    for (String from : List.of("ESTESO","àbr","ABR")) {
      var p=extended();
      p.withArray("aliases").addObject().put("component",0).put("from",from).put("to","ABR");
      assertThrows(Invalid.class,() -> ReferenceProfile.parse(p));
    }
    var p=extended();
    p.withArray("modes").removeAll();
    assertThrows(Invalid.class,() -> ReferenceProfile.parse(p));
    for (int i=0;i<16;i++) p.withArray("modes").add("identico");
    for (int i=1;i<256;i++) p.withArray("aliases").addObject().put("component",1).put("from","x"+i).put("to","y");
    ReferenceProfile.parse(p);
    p.withArray("modes").add("nome");
    assertThrows(Invalid.class,() -> ReferenceProfile.parse(p));
    p.withArray("modes").remove(16);
    p.withArray("aliases").addObject().put("component",1).put("from","last").put("to","y");
    assertThrows(Invalid.class,() -> ReferenceProfile.parse(p));
  }

  @Test void e19AndE20CompatibilityIsPerSelectedProfile() throws Exception {
    var first=check(sample());
    var next=sample().put("version",2).put("revisionId",UUID.randomUUID().toString())
        .put("origin","ontopia").put("iri","urn:next").put("inverseIri","urn:inverse");
    assertTrue(first.compatible(check(next),"p1"));
    assertNotEquals(first.definitionHash(),check(next).definitionHash());
    for (var change : List.of(next.deepCopy().put("range","urn:b"),next.deepCopy().put("domain","urn:a"),
        next.deepCopy().put("maxIn",2),next.deepCopy().put("maxOut",0),next.deepCopy().put("definitionId",UUID.randomUUID().toString())))
      assertFalse(first.compatible(check(change),"p1"));
    ((ObjectNode)next.at("/profiles/0")).put("precise",true);
    assertFalse(first.compatible(check(next),"p1"));
  }

  @Test void e01FrozenProjection() throws Exception {
    var definition = sample();
    assertEquals("sha256:dba00e16362ea4125dbf66fd1f518ac1783fa83ae72c0d6abe337db4ec933443",
        ReferenceDefinitionV1.check(definition).definitionHash());
  }
}
