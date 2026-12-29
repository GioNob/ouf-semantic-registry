package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.util.*;
import java.util.function.Function;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.*;

/** One immutable, already authorized publication. A subject may have multiple proven types. */
final class ColumnIndex {
  enum Kind { CLASS, LINK, LITERAL }
  /** What a person can read of a term, and how much it declares: names and comments in Italian, or in what it has. */
  record Meaning(Set<String> names, String comment, long declarations,
                 Map<String,String> unit, String vocabularyRef) {
    Meaning(Set<String> names, String comment, long declarations) { this(names,comment,declarations,null,null); }
  }
  record Term(String iri, UUID revision, String version, Kind kind, String namespace,
              Map<String,String> labels, ColumnLexicon.Forms forms, Set<String> parents,
              List<Set<String>> domains, List<Set<String>> ranges, boolean vocabulary, Meaning meaning) {
    String label(List<String> languages) {
      for (String lang : languages) {
        String label = labels.getOrDefault(lang, labels.get(lang.split("-",2)[0]));
        if (label != null) return label;
      }
      return labels.get("");
    }
  }

  static Term project(String iri, UUID revision, String version, String type, Map<String,String> labels,
                      Model model, TableOntology.Proof proof, Set<String> visible,
                      Function<String,List<RowModelIndex.Scheme>> schemes) {
    if (!CatalogTerm.valid(iri,revision,version) || labels == null || !("PROPERTY".equals(type) || "CLASS".equals(type))) {
      CatalogTerm.exclude(revision,"SEM_TERM_IDENTITY_INVALID");
      return null;
    }
    if (proof != null && (!revision.equals(proof.revision()) || !proof.valid())) {
      CatalogTerm.exclude(revision,"ONTOPIA_PROOF_INVALID");
      return null;
    }
    var subject = model.getResource(iri);
    var asserted = TableOntology.assertedTerm(model, iri, type,
        new TableOntology.Release(null, revision.toString(), null, null));
    Kind kind = Kind.CLASS;
    String vocabulary = asserted.vocabularies().schemes().size()==1
        ? asserted.vocabularies().schemes().iterator().next() : null;
    var domain = asserted.domain();
    var range = asserted.range();
    if ("PROPERTY".equals(type)) {
      if (asserted.objectProperty() == asserted.rdfTypes().contains(OWL.DatatypeProperty.getURI())) return null;
      kind = asserted.objectProperty() ? Kind.LINK : Kind.LITERAL;
      if (proof != null) {
        // A derived declaration may depend on several other properties.
        for (var assertions : proof.derivation().values()) for (String assertion : assertions) {
          String[] words = assertion.split(" ");
          if (words.length > 1 && !visible.contains(words[0])) return null;
          if (words.length == 3 && !words[1].equals(RDF.type.getURI()) && !visible.contains(words[2])) return null;
        }
        domain = proof.domain();
        range = proof.range();
      }
      if (domain.problem() != null || range.problem() != null || range.declarations().isEmpty()) return null;
      if (kind == Kind.LINK && range.union()) return null;
      if (domain.declarations().isEmpty() && (kind != Kind.LITERAL || proof == null || !proof.unrestricted()))
        return null;
      if (kind == Kind.LINK && range.declarations().stream().flatMap(Set::stream)
          .anyMatch(c -> !THING.equals(c) && !visible.contains(c)
              && !(vocabulary != null && SKOS.Concept.getURI().equals(c)))) return null;
    }
    var parents = new TreeSet<String>();
    subject.listProperties(kind == Kind.CLASS ? RDFS.subClassOf : RDFS.subPropertyOf).forEachRemaining(s -> {
      if (s.getObject().isURIResource() && visible.contains(s.getResource().getURI()))
        parents.add(s.getResource().getURI());
    });
    var names = new TreeMap<String,TreeSet<String>>();
    labels.forEach((lang,value) -> add(names, lang, value));
    for (var property : List.of(RDFS.label, SKOS.prefLabel, SKOS.altLabel))
      subject.listProperties(property).forEachRemaining(s -> {
        if (s.getObject().isLiteral()) add(names,s.getLanguage(),s.getString());
      });
    String local = subject.getLocalName();
    if (local == null || local.isBlank()) local = iri.substring(iri.lastIndexOf(':')+1);
    if (local.isBlank() && names.isEmpty()) return null;
    var display = new TreeMap<String,String>();
    var forms = new TreeMap<String,List<String>>();
    names.forEach((lang,values) -> {
      display.put(lang,values.first());
      forms.put(lang,List.copyOf(values));
    });
    if (local.isBlank()) local=display.firstEntry().getValue();
    display.putIfAbsent("",display.getOrDefault("it",display.getOrDefault("en",local)));
    var comments = new TreeMap<String,TreeSet<String>>();
    subject.listProperties(RDFS.comment).forEachRemaining(s -> {
      if (s.getObject().isLiteral()) add(comments,s.getLanguage(),s.getString().replaceAll("\\s+"," "));
    });
    var comment = comments.containsKey("it") ? comments.get("it")
        : comments.values().stream().flatMap(Set::stream).collect(java.util.stream.Collectors.toCollection(TreeSet::new));
    Map<String,String> unit = null;
    var measure = subject.getPropertyResourceValue(model.createProperty(
        it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec.MU+"hasMeasurementUnit"));
    if (measure!=null && measure.hasProperty(RDFS.label) && measure.getProperty(RDFS.label).getObject().isLiteral()) {
      var label = measure.getProperty(RDFS.label).getString();
      unit = measure.isURIResource() ? Map.of("iri",measure.getURI(),"label",label) : Map.of("label",label);
    }
    var meaning = new Meaning(names.containsKey("it") ? Set.copyOf(names.get("it")) : Set.of(display.get("")),
        String.join(" ",comment),subject.listProperties().toList().size(),unit,vocabulary);
    return new Term(iri,revision,version,kind,subject.getNameSpace(),Map.copyOf(display),
        ColumnLexicon.Forms.of(forms,local),Set.copyOf(parents),
        kind == Kind.CLASS ? List.of() : freeze(domain), kind == Kind.CLASS ? List.of() : freeze(range),
        kind == Kind.LINK && selective(schemes.apply(iri),asserted.vocabularies()),meaning);
  }

  /** The properties that say nothing another one does not say too. A person would read the same proposal twice. */
  private static Set<String> repeated(Collection<Term> terms) {
    record Reading(Kind kind, String label, String comment, Map<String,String> unit, String vocabulary, Set<Set<String>> domains, Set<Set<String>> ranges) {}
    var readings = new HashMap<Reading,List<Term>>();
    var repeated = new HashSet<String>();
    // The one that declares more comes first. The name only makes the choice stable.
    terms.stream().filter(t -> t.kind() != Kind.CLASS)
        .sorted(Comparator.comparingInt((Term t) -> t.meaning().names().size()).reversed()
            .thenComparing(t -> !t.vocabulary()).thenComparing(t -> -t.meaning().declarations()).thenComparing(Term::iri))
        .forEach(t -> {
          var kept = readings.computeIfAbsent(new Reading(t.kind(),t.labels().get(""),t.meaning().comment(),
              t.meaning().unit(),t.meaning().vocabularyRef(),              Set.copyOf(t.domains()),Set.copyOf(t.ranges())),k -> new ArrayList<>());
          if (kept.stream().anyMatch(k -> k.meaning().names().containsAll(t.meaning().names())
              && (k.vocabulary() || !t.vocabulary()))) repeated.add(t.iri());
          else kept.add(t);
        });
    return repeated;
  }

  /** The values of a column can choose between the active vocabularies of a category. A range that admits more
   * of them than an assessment can list (for instance any entity) does not state a category. */
  private static boolean selective(List<RowModelIndex.Scheme> schemes, TableOntology.Vocabularies declared) {
    long allowed = schemes.stream().map(RowModelIndex.Scheme::schemeIri).filter(declared::allows).distinct().count();
    return allowed > 0 && allowed <= AssessmentRules.MAX_SCHEMES;
  }

  private static List<Set<String>> freeze(ClassExpressions role) {
    return role.declarations().stream().map(Set::copyOf).toList();
  }

  private static void add(Map<String,TreeSet<String>> names,String lang,String value) {
    if (value != null && !value.isBlank())
      names.computeIfAbsent(lang.toLowerCase(Locale.ROOT),k -> new TreeSet<>()).add(value.strip());
  }

  static Map<String,Integer> ancestors(Set<String> roots, Map<String,Term> terms) {
    var found = new HashMap<String,Integer>();
    var queue = new ArrayDeque<String>();
    for (var root : roots) { found.put(root,0); queue.add(root); }
    while (!queue.isEmpty()) {
      var here = queue.removeFirst();
      var term = terms.get(here);
      if (term == null) continue;
      for (String parent : term.parents()) {
        var next = terms.get(parent);
        if (next != null && next.kind() == term.kind() && found.putIfAbsent(parent,found.get(here)+1) == null)
          queue.add(parent);
      }
    }
    return found;
  }

  private static final String THING = OWL.Thing.getURI();
  private static final int UNIVERSAL = Integer.MAX_VALUE-1;
  static int distance(List<Set<String>> domains, Map<String,Integer> ancestors) {
    int nearest = Integer.MAX_VALUE;
    for (var group : domains) {
      int best = -1;
      for (var ref : group) {
        int d = THING.equals(ref) ? UNIVERSAL : ancestors.getOrDefault(ref,-1);
        if (d >= 0 && (best < 0 || d < best)) best = d;
      }
      if (best < 0) return -1;
      nearest = Math.min(nearest,best);
    }
    return nearest;
  }

  /** A text. A link with a vocabulary needs none, because its destination node is already an answer. */
  record Leaf(Term property, int distance, String identification) {}
  record Edge(Term link, Set<String> targets, int extra) {}
  record Node(List<Term> classes, Set<String> kin, Set<String> words, List<Edge> edges, List<Leaf> leaves) {}
  final ColumnLexicon lexicon;
  final Map<Set<String>,Node> nodes;
  final Map<String,Term> terms;

  ColumnIndex(Map<String,Term> input, ColumnLexicon.Generics generics) {
    var terms = new TreeMap<>(input);
    lexicon = new ColumnLexicon(terms,generics);
    terms.keySet().removeAll(repeated(input.values()));
    this.terms = terms;
    var graph = new HashMap<Set<String>,Node>();
    var links = new HashMap<String,Edge>();
    var byDomain = new HashMap<String,List<Term>>();
    for (Term term : terms.values()) {
      if (term.kind() == Kind.CLASS) { graph.put(Set.of(term.iri()),null); continue; }
      if (term.domains().isEmpty()) byDomain.computeIfAbsent(THING,k -> new ArrayList<>()).add(term);
      for (var group : term.domains()) for (var ref : group)
        byDomain.computeIfAbsent(ref,k -> new ArrayList<>()).add(term);
      if (term.kind() != Kind.LINK || term.ranges().stream().anyMatch(g -> g.size()!=1)) continue;
      var targets = new TreeSet<String>();
      for (var group : term.ranges()) targets.addAll(group);
      targets.remove(THING);
      if (term.vocabulary() && targets.equals(Set.of(SKOS.Concept.getURI())) && !terms.containsKey(SKOS.Concept.getURI())) {
        var key = Set.copyOf(targets);
        links.put(term.iri(),new Edge(term,key,0));
        graph.put(key,new Node(List.of(),key,Set.of(),List.of(),List.of()));
        continue;
      }
      if (targets.isEmpty() || targets.stream().anyMatch(c -> !terms.containsKey(c) || terms.get(c).kind()!=Kind.CLASS))
        continue;
      var words = new HashSet<String>();
      targets.forEach(c -> words.addAll(terms.get(c).forms().words()));
      int extra = term.forms().labels().stream().mapToInt(f -> (int) f.stream().filter(w -> !words.contains(w)).count())
          .min().orElse(0);
      var key = Set.copyOf(targets);
      links.put(term.iri(),new Edge(term,key,extra));
      graph.put(key,null);
    }
    graph.replaceAll((roots,terminal) -> terminal != null ? terminal : node(roots,terms,links,byDomain));
    nodes = Map.copyOf(graph);
  }

  private Node node(Set<String> roots, Map<String,Term> terms, Map<String,Edge> links, Map<String,List<Term>> byDomain) {
    var classes = roots.stream().sorted().map(terms::get).toList();
    var words = new HashSet<String>();
    classes.forEach(c -> words.addAll(c.forms().words()));
    var ancestors = ancestors(roots,terms);
    var applicable = new TreeMap<String,Term>();
    var kin = Set.copyOf(ancestors.keySet());
    ancestors.put(THING,UNIVERSAL);
    for (var parent : ancestors.keySet())
      for (var term : byDomain.getOrDefault(parent,List.of())) applicable.put(term.iri(),term);
    var edges = new ArrayList<Edge>();
    var terminals = new LinkedHashMap<String,Integer>();
    int own = 0;
    for (var term : applicable.values()) {
      int d = distance(term.domains(),ancestors);
      if (d < 0) continue;
      if (links.containsKey(term.iri())) edges.add(links.get(term.iri()));
      if (term.kind()==Kind.LITERAL) {
        terminals.put(term.iri(),d);
        if (d == 0) own++;
      }
    }
    var leaves = new ArrayList<Leaf>();
    for (var e : terminals.entrySet()) {
      var p = terms.get(e.getKey());
      int d = e.getValue();
      String reason = null;
      var generic = lexicon.generics.role(p.iri());
      if (generic != null) reason = generic == ColumnLexicon.Role.NAME ? "GENERIC_NAME" : "GENERIC_IDENTIFIER";
      else if (d <= 3 && lexicon.role(p.iri()) != null && !p.parents().isEmpty()) reason = "IDENTIFYING_SUBPROPERTY";
      else if (d==0 && own==1) reason = "SOLE_PROPERTY";
      else if (d==0 && !Collections.disjoint(words,p.forms().words())) reason = "CLASS_NAMED_PROPERTY";
      leaves.add(new Leaf(p,d,reason));
    }
    return new Node(classes,kin,Set.copyOf(words),List.copyOf(edges),List.copyOf(leaves));
  }

  Response search(Request request) {
    return ColumnRanking.search(this,request,24576);
  }
}
