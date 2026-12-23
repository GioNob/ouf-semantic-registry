package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OntopiaValuesV2Test {
  @Test void declaredLevelsAndDatesAreNotInferred(@TempDir Path temp) throws Exception {
    var mirror = RowModelMirror.load(temp.resolve("fixture"), OntopiaClosureTest.TTL + """
        cv:s a s:ConceptScheme .
        cv:c s:inScheme cv:s ; cv:level "03" ; a:hasIdentifier cv:j ;
            a:hasSOValidity cv:empty, cv:reversed, cv:open .
        cv:j l:identifier " 0" ; a:identifierType "synthetic" .
        cv:empty ti:startTime "2020-03-01" ; ti:endTime "2020-03-01" .
        cv:reversed ti:startTime "2020-03-01" ; ti:endTime "2020-02-29" .
        cv:open ti:endTime "2020-03-01" .
        cv:orphan a s:Concept ; s:inScheme cv:s ; cv:level "03" ; s:broader cv:unresolved .
        """);
    var values = new RowModelIndex(mirror).values();
    var prefix = OntopiaSnapshot.CV+"test/";
    var rows = OntopiaValuesV2.read(mirror,values).concepts(prefix+"s",prefix+"level").iterator();
    var row = rows.next();
    assertEquals(2,row.path("identifiers").size());
    assertTrue(row.at("/identifiers/1/identifierType/datatype").isTextual());
    assertFalse(row.at("/identifiers/1/identifierType").has("language"));
    assertTrue(" 0".equals(row.at("/identifiers/1/value").textValue()));
    assertEquals(4,row.path("intervals").size());
    assertEquals(1,row.path("levels").size());
    var incomplete = rows.next();
    assertEquals(0,incomplete.path("levels").size());
    assertEquals(1,incomplete.path("branches").size());
    assertFalse(rows.hasNext());
  }

  @Test void sealedJoinAndNoTemporaryCopy(@TempDir Path temp) throws Exception {
    var dir = temp.resolve("release");
    var mirror = RowModelMirror.load(dir, OntopiaClosureTest.TTL + """
        cv:s a s:ConceptScheme .
        cv:c s:inScheme cv:s ; s:notation " 01 " ; s:prefLabel "Name" ; s:broader cv:parent .
        cv:parent a s:Concept ; s:inScheme cv:s .
        cv:empty a s:ConceptScheme .
        cv:bad a s:ConceptScheme .
        cv:x a s:Concept ; s:inScheme cv:bad ; a:hasSOValidity cv:unknown .
        """);
    var values = new RowModelIndex(mirror).forV2().values();
    var prefix = OntopiaSnapshot.CV + "test/";
    var tmp = System.setProperty("java.io.tmpdir",dir.resolve("absent").toString());
    OntopiaValuesV2 v2;
    try {
      v2 = OntopiaValuesV2.read(mirror,values);
      Files.writeString(dir.resolve(OntopiaClosure.FILE)," ",StandardOpenOption.APPEND);
      assertThrows(IOException.class, () -> OntopiaValuesV2.read(mirror,values));
    } finally { System.setProperty("java.io.tmpdir",tmp); }
    var invalid = v2.concepts(prefix+"bad",null).iterator().next();
    assertEquals("INVALID",invalid.at("/intervals/0/from").asText());
    assertTrue(invalid.path("identities").isEmpty());
    assertFalse(v2.concepts(prefix+"empty",null).iterator().hasNext());
    var chunks = new java.util.ArrayList<byte[]>();
    v2.checkpoint(chunks::add);
    var restored = OntopiaValuesV2.restore(mirror,values,chunks);
    var row = v2.concepts(prefix+"s",null).iterator().next();
    assertTrue(row.equals(restored.concepts(prefix+"s",null).iterator().next()));
    assertEquals(1,row.path("identifiers").size());
    assertTrue(row.at("/identifiers/0/identifierType/language").isTextual());
    assertFalse(row.at("/identifiers/0/identifierType").has("datatype"));
    assertTrue(row.at("/labels/0/language").isNull());
    assertTrue(" 01 ".equals(row.at("/notations/0").textValue()));
    assertEquals(1,row.path("intervals").size());
    assertTrue(row.at("/intervals/0/until").isNull());
    assertEquals(1,row.path("identities").size());
    assertEquals(3,row.path("branches").size());
  }
}
