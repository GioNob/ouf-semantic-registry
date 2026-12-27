package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import static it.comune.trieste.ouf.semantic.application.ColumnMeasureTest.*;
import static org.assertj.core.api.Assertions.assertThat;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

/** Invented subjects. A person must be able to tell the proposals apart, and every path must be readable downstream. */
class ColumnProposalsTest {
  private static final String B = "https://w3id.org/italia/onto/Boschi/";
  private static final String NAME = GENERICS.name(), CODE = GENERICS.identifier();
  private static final String GRAPH = """
      @prefix b: <https://w3id.org/italia/onto/Boschi/> .
      @prefix w: <https://w3id.org/italia/controlled-vocabulary/boschi/> .
      @prefix l: <https://w3id.org/italia/onto/l0/> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
      @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
      @prefix dct: <http://purl.org/dc/terms/> .
      l: a owl:Ontology ; dct:publisher <https://example.test/owner> .
      l:name a owl:DatatypeProperty ; rdfs:label "nome"@it ; rdfs:isDefinedBy l: ; rdfs:domain owl:Thing ; rdfs:range rdfs:Literal .
      l:identifier a owl:DatatypeProperty ; rdfs:label "codice"@it ; rdfs:isDefinedBy l: ; rdfs:domain owl:Thing ; rdfs:range rdfs:Literal .
      b: a owl:Ontology ; dct:publisher <https://example.test/boschi> .
      b:Luogo a owl:Class ; rdfs:label "Luogo"@it ; rdfs:isDefinedBy b: .
      b:Rifugio a owl:Class ; rdfs:label "Rifugio"@it ; rdfs:isDefinedBy b: ; rdfs:subClassOf b:Luogo .
      b:Borgo a owl:Class ; rdfs:label "Borgo"@it ; rdfs:isDefinedBy b: .
      b:Valle a owl:Class ; rdfs:label "Valle"@it ; rdfs:isDefinedBy b: .
      b:Casella a owl:Class ; rdfs:label "Casella"@it ; rdfs:isDefinedBy b: .
      b:haBorgo a owl:ObjectProperty ; rdfs:label "ha borgo"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range b:Borgo .
      b:haValle a owl:ObjectProperty ; rdfs:label "ha valle"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range b:Valle .
      b:sigla a owl:DatatypeProperty ; rdfs:label "codice della valle"@it ; rdfs:isDefinedBy b: ;
        rdfs:subPropertyOf l:identifier ; rdfs:domain b:Valle ; rdfs:range xsd:string .
      b:haCasella a owl:ObjectProperty ; rdfs:label "ha casella"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Luogo ; rdfs:range b:Casella .
      """;

  private record Search(ColumnIndex index, TableOntology table) {
    List<Hit> hits(String row, String title, Shape shape) {
      var intent = new Intent("i",title,List.of("it"),TableDiscovery.DataType.STRING,shape,false,
          shape==Shape.INTEGER ? "INTEGER_V1" : shape==Shape.DATE ? "DATE_ISO_V1" : null);
      var hits = index.search(new Request(SET,row,3,5,List.of(intent))).results().getFirst().hits();
      for (var hit : hits) {
        // The caller reads a row, its links, their classes and the column: a repeated term makes a receipt unreadable.
        boolean link = table.property(hit.semanticId()).objectProperty();
        assertThat(table.csvTerms(row,hit.path(),null,null,link)).as(hit.label()).hasSize(2*hit.path().size());
      }
      // The caller refuses a page that is not in this order.
      assertThat(hits).isSortedAccordingTo(Comparator.comparingInt(Hit::score).reversed()
          .thenComparingInt(h -> h.path().size()).thenComparing(h -> String.join("\0",h.path())));
      assertThat(hits).allSatisfy(h -> assertThat(h.label().codePointCount(0,h.label().length())).isLessThanOrEqualTo(90));
      return hits;
    }
    List<List<String>> paths(String title, Shape shape) {
      return hits(B+"Rifugio",title,shape).stream().map(Hit::path).toList();
    }
  }

  private static Search search(Path dir, String more) throws Exception { return search(RowModelMirror.load(dir,GRAPH+more)); }

  private static Search search(OntopiaMirrorProvider provider) {
    var plan = OntopiaRelease.prepare(provider,true);
    var proofs = new HashMap<String,TableOntology.Proof>();
    plan.forEach((iri,item) -> { if (item.reason()==null && !item.derivation().isEmpty())
      proofs.put(iri,new TableOntology.Proof(UUID.randomUUID(),item.domain(),item.range(),item.derivation())); });
    return new Search(new ColumnIndex(project(plan,provider),GENERICS),new TableOntology(provider,true,proofs));
  }

  private static String text(String local, String more) {
    return "b:"+local+" a owl:DatatypeProperty ; rdfs:isDefinedBy b: ; rdfs:label \"marca\"@it ; rdfs:domain b:Rifugio ; "+more+" .\n";
  }

  @ParameterizedTest @ValueSource(strings = {"alfa beta","beta alfa"})
  void theSameMeaningIsProposedOnce(String names, @TempDir Path temp) throws Exception {
    // Whichever of the two declares more is kept. Its name does not count.
    String rich = names.split(" ")[0], poor = names.split(" ")[1];
    String same = "rdfs:range xsd:string ; rdfs:comment \"Segno inciso.\"@it";
    var search = search(temp.resolve("m"),
        text(rich,same+" ; rdfs:label \"marchio a fuoco\"@it ; rdfs:subPropertyOf l:identifier")+text(poor,same));
    assertThat(search.paths("marca",Shape.UNCERTAIN)).contains(List.of(B+rich)).doesNotContain(List.of(B+poor));
    var equal = search(temp.resolve("e"),text(rich,same)+text(poor,same));
    assertThat(equal.paths("marca",Shape.UNCERTAIN)).contains(List.of(B+"alfa")).doesNotContain(List.of(B+"beta"));
  }

  @Test void twinLinksReachTheirObjectOnce(@TempDir Path temp) throws Exception {
    String link = " a owl:ObjectProperty ; rdfs:label \"ha borgo\"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range b:Borgo ";
    var search = search(temp.resolve("m"),"b:conBorgo"+link+"; rdfs:subPropertyOf b:haBorgo .\n");
    assertThat(search.paths("borgo",Shape.UNCERTAIN))
        .containsExactlyInAnyOrder(List.of(B+"conBorgo",NAME),List.of(B+"conBorgo",CODE));
  }

  @ParameterizedTest @CsvSource(delimiter = '|', value = {
      "rdfs:comment \"Segno inciso a mano.\"@it ; rdfs:range xsd:string | rdfs:comment \"Segno inciso a macchina.\"@it ; rdfs:range xsd:string | macchina",
      "rdfs:range xsd:string  | rdfs:range xsd:boolean                                       | boolean",
      "rdfs:range xsd:string  | rdfs:domain b:Luogo ; rdfs:range xsd:string                  | Luogo",
      "rdfs:range xsd:string ; rdfs:label \"marchio\"@it | rdfs:range xsd:string ; rdfs:label \"marchietto\"@it | marchietto"})
  void aRealDifferenceIsKeptAndShown(String first, String second, String shown, @TempDir Path temp) throws Exception {
    var hits = search(temp.resolve("m"),text("alfa",first)+text("beta",second)).hits(B+"Rifugio","marca",Shape.UNCERTAIN)
        .stream().filter(h -> h.path().size()==1 && h.path().getFirst().startsWith(B)).toList();
    assertThat(hits).extracting(Hit::semanticId).containsExactlyInAnyOrder(B+"alfa",B+"beta");
    assertThat(hits).extracting(Hit::label).doesNotHaveDuplicates().allSatisfy(l -> assertThat(l).startsWith("marca"));
    assertThat(hits).filteredOn(h -> h.semanticId().equals(B+"beta")).singleElement()
        .satisfies(h -> assertThat(h.label()).contains(shown));
  }

  @ParameterizedTest @EnumSource(Shape.class)
  void theShapeOfTheValuesOrdersNameAndCode(Shape shape, @TempDir Path temp) throws Exception {
    var search = search(temp.resolve("m"),"");
    boolean words = shape==Shape.TEXT, code = shape==Shape.CODE || shape==Shape.INTEGER;
    // Generic on both sides: without a clear shape the order is that of the path.
    var borgo = search.paths("borgo",shape);
    assertThat(borgo).containsExactlyElementsOf(words ? List.of(List.of(B+"haBorgo",NAME),List.of(B+"haBorgo",CODE))
        : List.of(List.of(B+"haBorgo",CODE),List.of(B+"haBorgo",NAME)));
    // The code of the class is declared as such by its family.
    var valle = search.paths("valle",shape);
    int own = valle.indexOf(List.of(B+"haValle",B+"sigla")), name = valle.indexOf(List.of(B+"haValle",NAME));
    if (words) assertThat(name).isNotNegative().isLessThan(own);
    if (code) assertThat(own).isZero();
    // A title that says which one it wants is not overruled.
    assertThat(search.paths("codice borgo",shape).getFirst()).containsExactly(B+"haBorgo",CODE);
    assertThat(search.paths("codice valle",shape).getFirst()).containsExactly(B+"haValle",B+"sigla");
    if (!code) assertThat(search.paths("nome valle",shape).getFirst()).containsExactly(B+"haValle",NAME);
  }

  @ParameterizedTest @EnumSource(Shape.class)
  void onlyADeclaredRoleOrdersNameAndCode(Shape shape, @TempDir Path temp) throws Exception {
    // Elsewhere "number" is the head of declared codes. This one declares nothing, and only its name resembles them.
    String text = " a owl:DatatypeProperty ; rdfs:range xsd:string ; ", code = "rdfs:subPropertyOf l:identifier ; ";
    var search = search(temp.resolve("m"),"""
        b:ramoNumero %1$s %2$s rdfs:label "numero del ramo"@it ; rdfs:domain b:Valle ; rdfs:isDefinedBy b: .
        b:tronco_numero %1$s %2$s rdfs:label "numero del tronco"@it ; rdfs:domain b:Valle ; rdfs:isDefinedBy b: .
        l:fogliaNumero %1$s %2$s rdfs:label "numero della foglia"@it ; rdfs:domain b:Valle ; rdfs:isDefinedBy l: .
        b:casellaNumero %1$s rdfs:label "numero di casella"@it ; rdfs:domain b:Casella ; rdfs:isDefinedBy b: .
        """.formatted(text,code));
    if (shape!=Shape.DATE) assertThat(search.paths("casella",shape).getFirst())
        .containsExactly(B+"haCasella",B+"casellaNumero");
  }

  @Test void noPathComesBack(@TempDir Path temp) throws Exception {
    var search = search(temp.resolve("m"),"""
        b:eCasellaDi a owl:ObjectProperty ; rdfs:label "è casella di"@it ; rdfs:isDefinedBy b: ; owl:inverseOf b:haCasella .
        b:usaCasella a owl:ObjectProperty ; rdfs:label "è usata dal rifugio come casella"@it ; rdfs:isDefinedBy b: ;
          rdfs:domain b:Casella ; rdfs:range b:Rifugio .
        """);
    assertThat(search.paths("casella",Shape.TEXT)).contains(List.of(B+"haCasella",NAME));
    for (String title : List.of("casella","rifugio casella","luogo casella","usata casella"))
      assertThat(search.paths(title,Shape.TEXT)).allSatisfy(p -> assertThat(p).doesNotContain(B+"eCasellaDi",B+"usaCasella"));
  }

  @Test void anObjectOfTheSameClass(@TempDir Path temp) throws Exception {
    String link = " a owl:ObjectProperty ; rdfs:isDefinedBy b: ; ";
    var search = search(temp.resolve("m"),
        "b:haVicino"+link+"rdfs:label \"ha luogo vicino\"@it ; rdfs:domain b:Luogo ; rdfs:range b:Luogo .\n"
        +"b:haGemello"+link+"rdfs:label \"ha gemello\"@it ; rdfs:domain b:Borgo ; rdfs:range b:Borgo .\n"
        +"w:borghi a skos:ConceptScheme ; rdfs:label \"Borghi\"@it .\n"
        +"w:b1 a skos:Concept, b:Borgo ; skos:inScheme w:borghi ; skos:prefLabel \"Uno\"@it ; skos:notation \"1\" .\n");
    // The row is a shelter and its neighbour is any place: two classes, a readable receipt.
    assertThat(search.paths("vicino",Shape.TEXT)).contains(List.of(B+"haVicino",NAME));
    assertThat(search.paths("vicino",Shape.TEXT)).allSatisfy(p -> assertThat(p).containsOnlyOnce(B+"haVicino"));
    // From a village to a village: only the vocabulary itself, whose receipt names no second class.
    assertThat(search.hits(B+"Borgo","gemello",Shape.TEXT)).extracting(Hit::path).containsExactly(List.of(B+"haGemello"));
  }

  @ParameterizedTest @ValueSource(strings = {"numero civico", "codice postale", "codice fiscale", "nome botanico"})
  void aQualifiedTitleKeepsItsFifthMatch(String title, @TempDir Path temp) throws Exception {
    var more = new StringBuilder();
    String head = title.split(" ")[0];
    String parent = head.equals("nome") ? "name" : "identifier";
    for (int i=0;i<6;i++) {
      String space = i<3 ? "b" : "l";
      more.append("""
          %1$s:sigla%2$d a owl:DatatypeProperty ; rdfs:label "%3$s parte%2$d"@it ; rdfs:isDefinedBy %1$s: ;
            rdfs:subPropertyOf l:%4$s ; rdfs:domain b:Casella ; rdfs:range xsd:string .
          b:campo%2$d a owl:DatatypeProperty ; rdfs:label "%5$s"@it ; rdfs:comment "Definizione %2$d"@it ;
            rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range xsd:string .
          """.formatted(space,i,head,parent,title.split(" ")[1]+" "+head));
    }
    // The qualifier is common in this catalogue, the role word carries most of the weight.
    for (int i=0;i<60;i++) more.append("b:tipo"+i+" a owl:DatatypeProperty ; rdfs:domain b:Borgo ; rdfs:range xsd:string ; rdfs:label \""+title.split(" ")[1]
        +"\"@it ; rdfs:isDefinedBy b: .\n");
    var search = search(temp.resolve("m"),more.toString());
    var lexicon = search.index.lexicon;
    var role = head.equals("nome") ? ColumnLexicon.Role.NAME : ColumnLexicon.Role.IDENTIFIER;
    assertThat(lexicon.new Title(head).asks(role, Map.of())).isTrue();
    var paths = search.paths(title,Shape.TEXT);
    assertThat(paths).containsExactly(List.of(B+"campo0"),List.of(B+"campo1"),List.of(B+"campo2"),
        List.of(B+"campo3"),List.of(B+"campo4"));
    assertThat(lexicon.new Title(title).asks(role, Map.of())).isFalse();
  }

  /** Every object around the row has a code of its own that fits the title better than the generic one of the row. */
  @ParameterizedTest @EnumSource(value = Shape.class, names = "DATE", mode = EnumSource.Mode.EXCLUDE)
  void theRowKeepsItsOwnCode(Shape shape, @TempDir Path temp) throws Exception {
    var around = new StringBuilder(text("rifugioNota","rdfs:range xsd:string"));
    for (int i=0;i<7;i++) around.append("""
        b:Cosa%1$d a owl:Class ; rdfs:label "Cosa%1$d"@it ; rdfs:isDefinedBy b: .
        b:haCosa%1$d a owl:ObjectProperty ; rdfs:label "ha cosa%1$d"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range b:Cosa%1$d .
        %2$s:cosa%1$dCodice a owl:DatatypeProperty ; rdfs:label "codice"@it ; rdfs:isDefinedBy %2$s: ; rdfs:subPropertyOf l:identifier ;
          rdfs:domain b:Cosa%1$d ; rdfs:range xsd:string .
        """.formatted(i,i<4 ? "b" : "l"));
    var search = search(temp.resolve("m"),around.toString());
    for (String title : List.of("codice","CODICE","Codici","cod.","cod"))
      assertThat(search.paths(title,shape)).as(title).contains(List.of(CODE)).hasSizeLessThanOrEqualTo(5);
    assertThat(search.paths("codice cosa3",shape)).doesNotContain(List.of(CODE));
    // The other objects still come first, and a title that names one of them gets that one.
    assertThat(search.paths("codice",shape).getFirst()).hasSize(2);
    assertThat(search.paths("codice cosa3",shape).getFirst()).containsExactly(B+"haCosa3",B+"cosa3Codice");
    // A title that does not ask for a code gets none added, even when it names the row.
    assertThat(search.paths("cosa3",shape)).doesNotContain(List.of(CODE));
    var named = search(temp.resolve("n"),around+"b:Cosa7 a owl:Class ; rdfs:label \"Cosa7 rifugio\"@it ; rdfs:isDefinedBy b: .\n"
        + "b:haCosa7 a owl:ObjectProperty ; rdfs:label \"rifugio\"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range b:Cosa7 .\n"
        + "b:rifugio a owl:DatatypeProperty ; rdfs:label \"rifugio\"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range xsd:string .\n");
    assertThat(named.paths("rifugio",shape).getFirst()).containsExactly(B+"rifugio");
    assertThat(named.paths("rifugio",shape)).doesNotContain(List.of(CODE));
  }

  /** Three words mean "code" elsewhere. The code of the row says so only in its labels, not in its local name. */
  @ParameterizedTest @CsvSource(delimiter = '|', value = {
      "RIFID    | \"identificativo rifugio\"@it , \"altitude du refuge\"@fr | true",
      "RIFID    | \"identificativo rifugio\"@it , \"quota rifugio\"@it-IT | false",
      "RIFID    | \"identificativo rifugio\"@it-IT | true",
      "RIFID    | \"identificativo rifugio\"@it , \"shelter altitude\"@en-GB | false",
      "RIFID    | \"identificativo rifugio\"@it , \"shelter identifier\"@en | true",
      "RIFID    | \"identificativo rifugio\"@it                           | true",
      "RIFID    | \"identificativo rifugio\"@it , \"shelter altitude\"@en   | false",
      "rifQuota | \"quota rifugio\"@it , \"shelter altitude\"@en            | false"})
  void aCodeIsKnownByItsLabels(String local, String labels, boolean code, @TempDir Path temp) throws Exception {
    var more = new StringBuilder("b:"+local+" a owl:DatatypeProperty ; rdfs:label "+labels
        +" ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range xsd:string .\n");
    int n = 0;
    for (String word : List.of("codice|code","identificativo|identifier","matricola|serial")) for (String space : List.of("b","l","b"))
      more.append("%s:parte%d a owl:DatatypeProperty ; rdfs:label \"%s parte%d\"@it , \"part%d %s\"@en ; rdfs:isDefinedBy %s: ; "
          .formatted(space,++n,word.split("\\|")[0],n,n,word.split("\\|")[1],space)
          +"rdfs:subPropertyOf l:identifier ; rdfs:domain b:Casella ; rdfs:range xsd:string .\n");
    var search = search(temp.resolve("m"),more.toString());
    for (String title : List.of("codice","matricola","code")) {
      var paths = search.paths(title,Shape.TEXT);
      // The generic code is only for a row whose class has none of its own.
      if (code) assertThat(paths.getFirst()).as(title).containsExactly(B+local);
      else assertThat(paths).as(title).contains(List.of(CODE)).doesNotContain(List.of(B+local));
    }
  }

  /** Whatever the row is, each word that means "code" in this release finds a code of the row. No word is listed here. */
  @Test @EnabledIfSystemProperty(named = "column.mirror.dir", matches = ".+")
  void everyRowOffersItsCode() throws Exception {
    var search = search(new OntopiaMirrorProvider(RowModelMirror.settings(Path.of(System.getProperty("column.mirror.dir"))),true));
    allCategories(search);
  }

  @Test void allFixtureCategoriesOfferTheirCode(@TempDir Path temp) throws Exception {
    allCategories(search(temp.resolve("m"), """
        b:uno a owl:DatatypeProperty ; rdfs:label "codice uno"@it ; rdfs:isDefinedBy b: ;
          rdfs:subPropertyOf l:identifier ; rdfs:domain b:Borgo ; rdfs:range xsd:string .
        l:due a owl:DatatypeProperty ; rdfs:label "codice due"@it ; rdfs:isDefinedBy l: ;
          rdfs:subPropertyOf l:identifier ; rdfs:domain b:Casella ; rdfs:range xsd:string .
        """));
  }

  private void allCategories(Search search) {
    var words = search.index.lexicon.signals.entrySet().stream()
        .filter(e -> e.getValue().role()==ColumnLexicon.Role.IDENTIFIER).map(Map.Entry::getKey).sorted().toList();
    assertThat(words).isNotEmpty();
    for (var row : search.index.nodes.keySet()) if (row.size()==1) for (String word : words) {
      var intent = new Intent("i",word,List.of("it"),TableDiscovery.DataType.STRING,Shape.TEXT,false,null);
      var hits = search.index.search(new Request(SET,row.iterator().next(),3,5,List.of(intent))).results().getFirst().hits();
      assertThat(hits).as(word+" "+row).anyMatch(h -> h.path().size()==1 && h.reader().equals("IDENTITY")
          && search.index.lexicon.role(h.semanticId())==ColumnLexicon.Role.IDENTIFIER);
    }
  }

  @Test @EnabledIfSystemProperty(named = "column.mirror.dir", matches = ".+")
  void theColumnsSeenInPractice() throws Exception {
    var search = search(new OntopiaMirrorProvider(RowModelMirror.settings(Path.of(System.getProperty("column.mirror.dir"))),true));
    String o = "https://w3id.org/italia/onto/";
    for (String row : List.of("PARK/ParkingFacility","CulturalHeritage/CulturalInstituteOrSite","POI/PointOfInterest","ACCO/Accommodation"))
      for (String title : List.of("cap","via","comune","email","sito web","telefono","indirizzo"))
        if (search.index.nodes.containsKey(Set.of(o+row))) {
          var hits = search.hits(o+row,title,title.equals("cap") ? Shape.INTEGER : Shape.TEXT);
          assertThat(hits).extracting(Hit::label).doesNotHaveDuplicates();
          System.out.println("PROPOSTE "+row+" "+title);
          for (var h : hits) System.out.println("PROPOSTE   "+h.score()+" "+h.label()+" "+h.reasons());
        }
  }

  /** The rules the Gateway applies to every answer: one broken proposal makes it refuse all the columns. */
  static List<String> broken(Result result, int limit) {
    var wrong = new ArrayList<String>();
    var hits = result.hits();
    if (hits.size()>limit || result.hasMore() && hits.size()<limit) wrong.add("SIZE");
    var seen = new HashSet<List<Object>>();
    for (int i=0; i<hits.size(); i++) {
      var h = hits.get(i);
      if (h.path().isEmpty() || h.path().size()>4 || new HashSet<>(h.path()).size()!=h.path().size()) wrong.add("PATH "+h.path());
      if (!h.path().getLast().equals(h.semanticId())) wrong.add("LAST "+h.path());
      for (String iri : h.path()) if (!iri.matches("[A-Za-z][A-Za-z0-9+.-]*:[^\\s<>\"{}|\\\\^`\\x00-\\x1f]+")) wrong.add("IRI "+iri);
      int label = h.label().codePointCount(0,h.label().length());
      if (label<1 || label>90) wrong.add("LABEL "+label);
      if (h.semanticVersion()==null || h.semanticVersion().isEmpty() || h.semanticVersion().length()>128) wrong.add("VERSION "+h.semanticId());
      if (h.score()<0 || h.score()>13000) wrong.add("SCORE "+h.score());
      if (h.reasons().isEmpty() || h.reasons().size()>6 || new HashSet<>(h.reasons()).size()!=h.reasons().size())
        wrong.add("REASONS "+h.reasons()+" "+h.path());
      if (!seen.add(List.of(h.path(),h.revisionId()))) wrong.add("TWICE "+h.path());
    }
    var order = Comparator.comparingInt(Hit::score).reversed().thenComparingInt(h -> h.path().size())
        .thenComparing(h -> String.join("\0",h.path()));
    for (int i=1; i<hits.size(); i++) if (order.compare(hits.get(i-1),hits.get(i))>0) wrong.add("ORDER");
    return wrong;
  }

  @Test @EnabledIfSystemProperty(named = "column.mirror.dir", matches = ".+")
  void everyAnswerOfTheWholeCatalogueIsReadable() throws Exception {
    var search = search(new OntopiaMirrorProvider(RowModelMirror.settings(Path.of(System.getProperty("column.mirror.dir"))),true));
    var titles = List.of("codice impianto","nome","comune","indirizzo","disciplina","posti spettatori","coperto","data apertura",
        "tipo","descrizione","stato","numero","sede","gestore","orario","telefono","parte di","relazione","zona","ente");
    var count = new TreeMap<String,Integer>();
    var example = new TreeMap<String,String>();
    int asked = 0;
    var rows = search.index.nodes.keySet().stream().filter(r -> r.size()==1).sorted(Comparator.comparing(Object::toString))
        .filter(r -> r.iterator().next().matches(System.getProperty("column.rows",".*"))).toList();
    for (var row : rows) for (var shape : Shape.values()) for (int at=0; at<titles.size(); at+=5) {
      var intents = new ArrayList<Intent>();
      for (String title : titles.subList(at,at+5)) intents.add(new Intent("i"+intents.size(),title,List.of("it"),
          TableDiscovery.DataType.STRING,shape,false,shape==Shape.INTEGER ? "INTEGER_V1" : shape==Shape.DATE ? "DATE_ISO_V1" : null));
      var results = search.index.search(new Request(SET,row.iterator().next(),3,5,intents)).results();
      for (int i=0; i<results.size(); i++) {
        asked++;
        for (String wrong : broken(results.get(i),5)) {
          count.merge(wrong.split(" ")[0],1,Integer::sum);
          example.putIfAbsent(wrong.split(" ")[0]+(row.iterator().next().endsWith("PointOfInterest") ? " POI" : ""),
              row+" «"+intents.get(i).title()+"» "+shape+" "+wrong);
        }
      }
    }
    System.out.println("CONTRATTO chieste="+asked+" rotte="+count);
    example.forEach((k,v) -> System.out.println("CONTRATTO "+k+": "+v));
    assertThat(count).isEmpty();
  }
}
