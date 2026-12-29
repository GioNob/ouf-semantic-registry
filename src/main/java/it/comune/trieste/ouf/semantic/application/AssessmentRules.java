package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.Verdict.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.ClassExpressions;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.Term;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.Triple;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import java.util.*;
import org.apache.jena.vocabulary.*;

public final class AssessmentRules {
  static final String VERSION = "d129-assess-v2";
  // Only for receipts whose outcome can depend on a class union. The others keep their version and key.
  static final String UNION_VERSION = "d129-assess-v3";
  private static final String XSD = "http://www.w3.org/2001/XMLSchema#";
  private final List<Evidence> evidence = new ArrayList<>();
  private final Set<String> gaps = new LinkedHashSet<>();
  private final Set<String> reasons = new LinkedHashSet<>();
  // Generic literals and class unions. Historical receipts never admitted either.
  static final String AUTOMATIC_VERSION = "d129-assess-v5";
  static final String COLUMN_VERSION = "d129-assess-v6";
  // The column rules together with a typed reader on a union of datatypes.
  static final String COLUMN_UNION_VERSION = "d129-assess-v7";
  // Only for receipts that accepted text in an address range, without and with the column rules.
  static final String TEXT_URI_VERSION = "d129-assess-v8";
  static final String COLUMN_TEXT_URI_VERSION = "d129-assess-v9";
  static final String GEOMETRY_VERSION = "d129-assess-v10";
  private static final String TEXT_URI = "TEXT_IN_ANY_URI";
  private final boolean live;
  private boolean textUris;
  private boolean incompatible;
  private com.fasterxml.jackson.databind.JsonNode column;
  private String contract;
  private int domainDistance = Integer.MAX_VALUE;
  private int rangeDistance = Integer.MAX_VALUE;

  record Match(int domain, int range) {
    static final Match UNFILTERED = new Match(0,0);
  }

  private AssessmentRules(boolean live) { this.live = live; }

  private Verdict verdict() {
    return incompatible ? INCOMPATIBLE : gaps.isEmpty() ? FIT : INSUFFICIENT_EVIDENCE;
  }

  static boolean propertyType(String type) {
    return "PROPERTY".equals(type) || "RELATIONSHIP".equals(type);
  }

  // Search asks for proof of just the supplied roles. Receipts also require
  // the path, transform, release and observed values checked in check().
  // Only the live search calls this, possibly without a discovery ontology.
  static Match match(TableOntology ontology, Term term, String domain, String range) {
    var rules = new AssessmentRules(true);
    if (domain != null && ontology != null && !ontology.hasClass(domain)) return null;
    boolean object = range != null && !range.startsWith(XSD) && !RowGeometry.RANGE.equals(range);
    DataType actual = range == null ? null : (object ? DataType.IRI : literalType(range));
    rules.terminal(ontology, domain == null ? null : Set.of(domain), term,
        actual, object ? range : null, 0);
    if (rules.verdict() != FIT) return null;
    return new Match(domain == null ? 0 : rules.domainDistance, range == null ? 0 : rules.rangeDistance);
  }

  static final String CODELIST_VERSION = "d129-assess-v4";
  private static final String REQUIRED = "CODELIST_RESOLUTION_REQUIRED";

  record Result(Verdict verdict, List<Evidence> evidence, List<String> gaps, List<String> reasons) {
    boolean conditional() { return evidence.stream().anyMatch(e -> REQUIRED.equals(e.code())); }
    /** The version of the rules that this outcome needed, given the one its declarations need. */
    String version(String rules) {
      if (evidence.stream().noneMatch(e -> TEXT_URI.equals(e.code()))) return rules;
      return columnRules(rules) ? COLUMN_TEXT_URI_VERSION : TEXT_URI_VERSION;
    }
  }

  // A row-model result never qualifies as a D-129 FIT receipt.
  static RowModelAssessmentService.Status rowModelStatus(boolean schema, boolean failed) {
    if (schema) return failed ? RowModelAssessmentService.Status.DA_RIVEDERE
        : RowModelAssessmentService.Status.VERIFICATO_SU_SCHEMA;
    return failed ? RowModelAssessmentService.Status.BLOCKED : RowModelAssessmentService.Status.PASS;
  }

  static String version(TableOntology ontology, Target target, Term candidate) {
    if (RowGeometry.READER.equals(target.transform().id())) return GEOMETRY_VERSION;
    boolean union = readerUnion(ontology, target, candidate);
    if (ontology.columnRules() && (columnProof(ontology, candidate) || target.path().stream().limit(target.path().size()-1)
        .map(ontology::property).filter(Objects::nonNull).anyMatch(t -> columnProof(ontology, t)))) return union ? COLUMN_UNION_VERSION : COLUMN_VERSION;
    if (target.transform().typed()) return union ? CsvReaderProofs.UNION_RULES : CsvReaderProofs.RULES;
    if (!ontology.live()) return VERSION;
    var terms = new ArrayList<Term>(List.of(candidate));
    for (String link : target.path().subList(0, target.path().size() - 1)) {
      var step = ontology.property(link);
      if (step != null) terms.add(step);
    }
    if (ontology.automatic() && terms.stream().anyMatch(t -> ontology.proof(t) != null
        || t.range().union() && !t.objectProperty())) return AUTOMATIC_VERSION;
    return terms.stream().anyMatch(t -> t.domain().union() || t.range().union()) ? UNION_VERSION : VERSION;
  }

  /** These receipts hold only while the publication supplies column proofs. */
  static boolean columnRules(String version) {
    return COLUMN_VERSION.equals(version) || COLUMN_UNION_VERSION.equals(version)
        || COLUMN_TEXT_URI_VERSION.equals(version);
  }

  /** The final verification reads a union of datatypes only with the automatic rules. */
  static boolean automaticRules(String version) {
    return GEOMETRY_VERSION.equals(version) || AUTOMATIC_VERSION.equals(version) || CsvReaderProofs.UNION_RULES.equals(version)
        || COLUMN_UNION_VERSION.equals(version) || TEXT_URI_VERSION.equals(version)
        || COLUMN_TEXT_URI_VERSION.equals(version);
  }

  private static boolean readerUnion(TableOntology ontology, Target target, Term term) {
    return target.transform().typed() && ontology.live() && ontology.automatic()
        && term.range().union() && !term.objectProperty();
  }

  static Result evaluate(TableOntology ontology, AssessRequest request, AssessContext context, Term candidate,
                         boolean releaseAdmitted) {
    return evaluate(ontology, request, context, candidate, releaseAdmitted, null);
  }

  static Result evaluate(TableOntology ontology, AssessRequest request, AssessContext context, Term candidate,
                         boolean releaseAdmitted, CsvReaderProofs proofs) {
    return evaluate(ontology, request, context, candidate, releaseAdmitted, proofs, null);
  }

  static Result evaluate(TableOntology ontology, AssessRequest request, AssessContext context, Term candidate,
                         boolean releaseAdmitted, CsvReaderProofs proofs, RowModelIndex index) {
    return evaluate(ontology, request, context, candidate, releaseAdmitted, proofs, index, List.of());
  }

  /** An assessment never lists more vocabularies than these for one property. */
  static final int MAX_SCHEMES = 20;

  static Result evaluate(TableOntology ontology, AssessRequest request, AssessContext context, Term candidate,
                         boolean releaseAdmitted, CsvReaderProofs proofs, RowModelIndex index,
                         List<RowModelNegotiation.Vocabulary> configured) {
    var rules = new AssessmentRules(ontology.live());
    rules.textUris = ontology.live() && ontology.automatic();
    if (request.target().transform().typed()) {
      if (proofs == null) throw new IllegalArgumentException(CsvReaderProofs.CONTEXT);
      rules.column = proofs.check(request.target(), context.targetProfile());
      rules.contract = proofs.contract();
    }
    rules.check(ontology, request.target(), context, candidate, releaseAdmitted);
    if (index != null && ontology.live() && "table:0".equals(context.profile().unitRef())
        && context.targetProfile().dataType() == DataType.STRING
        && rules.reasons.equals(Set.of("OBJECT_RESOLUTION_REQUIRED"))) {
      // A published terminal may have the same IRI but different constraints from the mirror.
      var mirrored = ontology.property(candidate.iri());
      if (index.enumeration(candidate.iri()) && index.revision(candidate.iri()).toString().equals(candidate.release().sourceRef())
          || mirrored != null && candidate.domain().declarations().equals(mirrored.domain().declarations())
          && candidate.range().declarations().equals(mirrored.range().declarations())) {
        var schemes = index.schemes(candidate.iri()).stream()
            .filter(s -> candidate.vocabularies().allows(s.schemeIri())).toList();
        if (schemes.size() > MAX_SCHEMES && !configured.isEmpty()) {
          // Stable partition preserves the index order within each group.
          record Pair(String scheme, String range) {}
          var preferred = new HashSet<Pair>();
          for (var v : configured) preferred.add(new Pair(v.schemeIri(), v.rangeIri()));
          schemes = schemes.stream().sorted(Comparator.comparing(s ->
              !preferred.contains(new Pair(s.schemeIri(), s.rangeIri())))).toList();
        }
        if (!schemes.isEmpty()) {
          rules.gaps.remove("OBJECT_RESOLUTION_REQUIRED");
          rules.reasons.remove("OBJECT_RESOLUTION_REQUIRED");
          rules.evidence.add(new Evidence(REQUIRED, request.target().ordinal(), Map.of(
              "propertyIri", candidate.iri(), "schemes", schemes.stream().limit(MAX_SCHEMES).sorted(RowModelIndex.Scheme.ORDER).toList(),
              "truncated", schemes.size() > MAX_SCHEMES)));
        }
      }
    }
    return new Result(rules.verdict(), List.copyOf(rules.evidence), List.copyOf(rules.gaps), List.copyOf(rules.reasons));
  }

  private void check(TableOntology ontology, Target target, AssessContext context, Term candidate, boolean releaseAdmitted) {
    var profile = context.targetProfile();
    if (!target.path().getLast().equals(candidate.iri())) reject("PATH_TERMINAL_MISMATCH");
    if (!propertyType(candidate.type())) reject("CANDIDATE_TYPE_INCOMPATIBLE");
    if (!releaseAdmitted) gap("CANDIDATE_RELEASE_UNPROVEN");
    if (!ontology.hasClass(context.rowClassRef())) gap("ROW_CLASS_UNRESOLVED");
    boolean union = readerUnion(ontology, target, candidate);
    boolean geometry = profile.dataType() == DataType.GEOMETRY;
    if (geometry) {
      var transform = target.transform();
      if (!live || !ontology.automatic() || !"table:0".equals(context.profile().unitRef())
          || target.path().size() != 1 || !RowGeometry.READER.equals(transform.id())
          || transform.version() != 1 || !RowModelJson.geometryParameters(transform.args()))
        gap("TRANSFORM_UNSUPPORTED");
      else if (!RowGeometry.compatible(candidate.range().declarations())) reject("RANGE_TYPE_INCOMPATIBLE");
      else evidence.add(new Evidence(RowGeometry.READER, target.ordinal(),
          Map.of("version", 1, "transformParams", transform.args())));
    } else if (column != null) typed(target, candidate, profile, union);
    else if (!"IDENTITY".equals(target.transform().id()) || target.transform().version() != 1
        || !target.transform().args().isEmpty()) gap("TRANSFORM_UNSUPPORTED");
    else evidence.add(new Evidence("IDENTITY_TRANSFORM", target.ordinal(), Map.of("version", 1)));
    if (!geometry && missingValues(profile.nonNullCount())) gap("VALUE_EVIDENCE_MISSING");
    if (!geometry && profile.invalidCount() != 0 && (column == null || !CsvReaderProofs.applies(column, target.transform().id()))) reject("TARGET_VALUES_INVALID");
    evidence.add(new Evidence("TYPED_TARGET_PROFILE", target.ordinal(), Map.of("dataType", profile.dataType(),
        "nonNullCount", profile.nonNullCount(), "invalidCount", profile.invalidCount(),
        "targetContextDigest", context.targetContextDigest())));
    if (incompatible || !releaseAdmitted || !ontology.hasClass(context.rowClassRef())) return;

    Set<String> subjects = Set.of(context.rowClassRef());
    for (int i = 0; i < target.path().size() - 1; i++) {
      var step = ontology.property(target.path().get(i));
      if (step == null) {
        gap("PATH_STEP_UNRESOLVED");
        return;
      }
      if (!step.objectProperty() || step.rdfTypes().contains(OWL.DatatypeProperty.getURI())) {
        reject("PATH_STEP_NOT_OBJECT_PROPERTY");
        return;
      }
      if (!domainsHold(ontology, subjects, step) || !rangesKnown(ontology, step, false)) return;
      if (!step.ranges().stream().allMatch(ref -> ontology.hasClass(ref) || OWL.Thing.getURI().equals(ref))) {
        gap("PATH_RANGE_CLASS_UNRESOLVED");
        return;
      }
      subjects = step.ranges();
    }
    if (column == null) terminal(ontology, subjects, candidate, profile.dataType(), profile.valueClassRef(), profile.ordinal());
    else {
      domainsHold(ontology, subjects, candidate);
      rangesKnown(ontology, candidate, union);
    }
  }

  private void typed(Target target, Term term, TargetProfile profile, boolean union) {
    if (!"PROPERTY".equals(term.type()) || term.objectProperty()
        || !term.rdfTypes().contains(OWL.DatatypeProperty.getURI())) {
      reject("RANGE_TYPE_INCOMPATIBLE");
      return;
    }
    triple("ASSERTED_PROPERTY_TYPE", term, RDF.type, OWL.DatatypeProperty.getURI());
    if (!union && (term.range().declarations(false) == null || term.ranges().size() != 1)) {
      gap("DATATYPE_RANGE_UNSUPPORTED");
      return;
    }
    String reader = target.transform().id();
    String range = union ? CsvReaderProofs.member(reader, term.range().declarations()) : term.ranges().iterator().next();
    // Without a member the values are still examined first, then the range stays in doubt.
    String error = CsvReaderProofs.problem(column, reader, Objects.toString(range, ""));
    if (error != null) {
      switch (error) {
        case "VALUE_EVIDENCE_MISSING", "DATATYPE_RANGE_UNSUPPORTED", "CSV_READER_LIMIT" -> gap(error);
        default -> reject(error);
      }
      return;
    }
    var details = new HashMap<String,Object>(Map.ofEntries(
        Map.entry("contract", contract), Map.entry("reader", reader), Map.entry("readerVersion", 1),
        Map.entry("physicalType", "string"), Map.entry("dataType", profile.dataType()), Map.entry("rangeIri", range),
        Map.entry("nonNullCount", profile.nonNullCount()), Map.entry("invalidCount", profile.invalidCount()),
        Map.entry("validCount", column.get(reader).get("validCount").intValue()),
        Map.entry("proofHash", target.transform().args().get("proofHash").textValue()),
        Map.entry("columnHash", column.get("columnHash").textValue())));
    // A doubt on the order of day and month never blocks: the person settles it on the card.
    var ambiguous = column.get(reader).get("ambiguousCount");
    if (ambiguous != null) details.put("ambiguousCount", ambiguous.intValue());
    evidence.add(new Evidence("CSV_READER_PROVEN", target.ordinal(), details));
  }

  private void terminal(TableOntology ontology, Set<String> subjects, Term term,
                        DataType actual, String valueClass, int ordinal) {
    // Both checks contribute to the receipt even when one side is missing.
    if (subjects != null) domainsHold(ontology, subjects, term);
    if (actual != null && rangesKnown(ontology, term, live && (term.objectProperty()
        || ontology != null && ontology.automatic()))) targetRange(ontology, actual, valueClass, ordinal, term);
  }

  private static List<Triple> subclassProof(TableOntology ontology, String child, String parent) {
    // Search-only deployments without discovery can establish identity alone.
    if (ontology == null) return child.equals(parent) ? List.of() : null;
    return ontology.subclassProof(child, parent);
  }

  private static int distance(String ref, List<Triple> proof) {
    return OWL.Thing.getURI().equals(ref) ? Integer.MAX_VALUE : proof.size();
  }

  private record Proof(String ref, List<Triple> links) {}

  /** The nearest member of one declaration that a subject is proven to belong to, or null. */
  private static Proof nearest(TableOntology ontology, Set<String> subjects, Set<String> members) {
    Proof best = null;
    for (String member : new TreeSet<>(members)) {
      for (String subject : new TreeSet<>(subjects)) {
        var links = subclassProof(ontology, subject, member);
        if (links == null) continue;
        if (best == null || distance(member, links) < distance(best.ref(), best.links())) best = new Proof(member, links);
        break;
      }
    }
    return best;
  }

  private static boolean columnProof(TableOntology ontology, Term term) {
    if (ontology == null || !ontology.live()) return false;
    var proof = ontology.proof(term);
    return proof != null && proof.columnRule();
  }

  private boolean domainsHold(TableOntology ontology, Set<String> subjects, Term term) {
    var declarations = term.domain().declarations(live);
    if (declarations != null && declarations.isEmpty() && columnProof(ontology, term)
        && ontology.proof(term).unrestricted() && "PROPERTY".equals(term.type())
        && term.rdfTypes().contains(OWL.DatatypeProperty.getURI()) && !term.objectProperty()) {
      evidence.add(new Evidence("DOMAIN_UNRESTRICTED", null,
          Map.of("subject", term.iri(), "revision", ontology.proof(term).revision())));
      return true;
    }
    if (declarations == null || declarations.isEmpty()) {
      gap(declarations == null ? "DOMAIN_EXPRESSION_UNRESOLVED" : "DOMAIN_EVIDENCE_MISSING");
      return false;
    }
    boolean satisfied = true;
    for (var members : declarations) {
      var proof = nearest(ontology, subjects, members);
      if (proof == null) {
        // An open-world release without an asserted path cannot prove compatibility.
        gap("DOMAIN_NOT_ESTABLISHED");
        satisfied = false;
      } else {
        domainDistance = Math.min(domainDistance, distance(proof.ref(), proof.links()));
        declaration(ontology, "domain", term, term.domain(), RDFS.domain, members);
        // The receipt keeps the whole union next to the member that satisfied it.
        if (!term.domain().names(members))
          evidence.add(new Evidence("DOMAIN_UNION_MEMBER", null, Map.of("classRef", proof.ref())));
        for (var link : proof.links()) evidence.add(new Evidence("ASSERTED_SUBCLASS", null, Map.of("triple", link)));
      }
    }
    return satisfied;
  }

  // A union range never proves the class of the next subject: a path step does not admit it. The
  // terminal may, because the value brings its own proven class.
  private boolean rangesKnown(TableOntology ontology, Term term, boolean unions) {
    var declarations = term.range().declarations(unions);
    if (declarations == null || declarations.isEmpty()) {
      gap(declarations == null ? "RANGE_EXPRESSION_UNRESOLVED" : "RANGE_EVIDENCE_MISSING");
      return false;
    }
    for (var members : declarations) declaration(ontology, "range", term, term.range(), RDFS.range, members);
    return true;
  }

  private void targetRange(TableOntology ontology, DataType actual, String valueClass, int ordinal, Term term) {
    boolean literal = term.rdfTypes().contains(OWL.DatatypeProperty.getURI());
    if (literal == term.objectProperty()) {
      gap("PROPERTY_KIND_UNRESOLVED");
      return;
    }
    triple("ASSERTED_PROPERTY_TYPE", term, RDF.type, (literal ? OWL.DatatypeProperty : OWL.ObjectProperty).getURI());
    for (var members : term.range().declarations()) {
      if (literal) {
        var compatible = members.stream().filter(r -> acceptsLiteral(actual, expectedLiteral(actual, r, live)))
            .sorted().findFirst();
        if (compatible.isPresent()) literalRange(compatible.get(), actual, live);
        else if (textUris && textAsUri(actual, members)) {
          rangeDistance = Math.min(rangeDistance, 1);
          evidence.add(new Evidence(TEXT_URI, ordinal, Map.of("rangeIri", XSD + "anyURI", "dataType", actual,
              "converted", false, "addressChecked", false)));
        }
        else if (members.stream().anyMatch(r -> expectedLiteral(actual, r, live) == DataType.UNKNOWN))
          gap("DATATYPE_RANGE_UNSUPPORTED");
        else literalRange(members.iterator().next(), actual, live);
      }
      else if (valueClass == null) gap("OBJECT_RESOLUTION_REQUIRED");
      else {
        var proof = nearest(ontology, Set.of(valueClass), members);
        if (members.stream().allMatch(ref -> ref.startsWith(XSD))) reject("RANGE_TYPE_INCOMPATIBLE");
        else if (proof == null || ontology != null && !ontology.hasClass(valueClass)) gap("OBJECT_RANGE_NOT_ESTABLISHED");
        else {
          rangeDistance = Math.min(rangeDistance, distance(proof.ref(), proof.links()));
          evidence.add(new Evidence("VERIFIED_OBJECT_VALUE_CLASS", ordinal,
              Map.of("classRef", valueClass, "range", proof.ref())));
          for (var link : proof.links()) evidence.add(new Evidence("ASSERTED_SUBCLASS", null, Map.of("triple", link)));
        }
      }
    }
  }

  static boolean missingValues(long nonNullCount) { return nonNullCount == 0; }

  public static DataType literalType(String range) {
    return switch (range) {
      case XSD + "string" -> DataType.STRING;
      case XSD + "integer" -> DataType.INTEGER;
      case XSD + "decimal" -> DataType.DECIMAL;
      case XSD + "boolean" -> DataType.BOOLEAN;
      case XSD + "date" -> DataType.DATE;
      case XSD + "dateTime" -> DataType.DATETIME;
      case XSD + "time" -> DataType.TIME;
      case XSD + "anyURI" -> DataType.URI;
      case RowGeometry.RANGE -> DataType.GEOMETRY;
      default -> DataType.UNKNOWN;
    };
  }

  /**
   * The type required by a range. rdfs:Literal is the class of every literal, so it imposes none.
   * Historical receipts never admitted the generic ranges: callers enable them explicitly.
   */
  public static DataType expectedLiteral(DataType actual, String range, boolean generic) {
    if (generic && range.equals(RDF.getURI() + "PlainLiteral")) return DataType.STRING;
    if (!generic || !range.equals(RDFS.Literal.getURI())) return literalType(range);
    return actual == DataType.IRI || actual == DataType.UNKNOWN ? DataType.STRING : actual;
  }

  public static boolean acceptsLiteral(DataType actual, DataType expected) {
    return actual == expected || actual == DataType.INTEGER && expected == DataType.DECIMAL;
  }

  /**
   * Every text is a lexical anyURI (XSD 1.1, part 2, 3.3.17): an address without a scheme is a relative one.
   * The cells stay as they are, and nothing here proves that they are addresses.
   */
  static boolean textAsUri(DataType actual, Set<String> range) {
    return actual == DataType.STRING && range.contains(XSD + "anyURI");
  }

  private void literalRange(String range, DataType actual, boolean generic) {
    var expected = expectedLiteral(actual, range, generic);
    if (expected == DataType.UNKNOWN) gap("DATATYPE_RANGE_UNSUPPORTED");
    else if (actual == DataType.UNKNOWN) gap("TARGET_TYPE_UNRESOLVED");
    else if (!acceptsLiteral(actual, expected)) reject("RANGE_TYPE_INCOMPATIBLE");
    else if (range.startsWith(XSD) || RowGeometry.RANGE.equals(range))
      rangeDistance = Math.min(rangeDistance, actual == expected ? 0 : 1);
  }

  private void declaration(TableOntology ontology, String name, Term term, ClassExpressions role,
                           org.apache.jena.rdf.model.Property predicate, Set<String> members) {
    var proof = ontology == null ? null : ontology.proof(term);
    var suffix = name.toUpperCase(Locale.ROOT);
    if (proof != null && proof.derivation().containsKey(name)) {
      evidence.add(new Evidence("DERIVED_" + suffix, null, Map.of("subject", term.iri(),
          "alternatives", List.copyOf(new TreeSet<>(members)), "sources", proof.derivation().get(name),
          "release", term.release().ref())));
      return;
    }
    var code = "ASSERTED_" + suffix;
    if (role.names(members)) triple(code, term, predicate, members.iterator().next());
    else evidence.add(new Evidence(code + "_UNION", null, Map.of("subject", term.iri(), "predicate", predicate.getURI(),
        "unionOf", List.copyOf(members), "release", term.release().ref())));
  }

  private void triple(String code, Term term, org.apache.jena.rdf.model.Property predicate, String object) {
    evidence.add(new Evidence(code, null,
        Map.of("triple", new Triple(term.iri(), predicate.getURI(), object, term.release().ref()))));
  }

  private void gap(String code) { gaps.add(code); reasons.add(code); }
  private void reject(String code) { incompatible = true; reasons.add(code); }
}
