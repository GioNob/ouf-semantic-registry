package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.Verdict.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.Term;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.Triple;
import java.util.*;
import org.apache.jena.vocabulary.*;

public final class AssessmentRules {
  static final String VERSION = "d129-assess-v2";
  private static final String XSD = "http://www.w3.org/2001/XMLSchema#";
  private final List<Evidence> evidence = new ArrayList<>();
  private final Set<String> gaps = new LinkedHashSet<>();
  private final Set<String> reasons = new LinkedHashSet<>();
  private final boolean genericLiterals;
  private boolean incompatible;
  private int domainDistance = Integer.MAX_VALUE;
  private int rangeDistance = Integer.MAX_VALUE;

  record Match(int domain, int range) {
    static final Match UNFILTERED = new Match(0,0);
  }

  private AssessmentRules(boolean genericLiterals) { this.genericLiterals = genericLiterals; }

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
    boolean object = range != null && !range.startsWith(XSD);
    DataType actual = range == null ? null : (object ? DataType.IRI : literalType(range));
    rules.terminal(ontology, domain == null ? null : Set.of(domain), term,
        actual, object ? range : null, 0);
    if (rules.verdict() != FIT) return null;
    return new Match(domain == null ? 0 : rules.domainDistance, range == null ? 0 : rules.rangeDistance);
  }

  record Result(Verdict verdict, List<Evidence> evidence, List<String> gaps, List<String> reasons) {}

  // A row-model result never qualifies as a D-129 FIT receipt.
  static RowModelAssessmentService.Status rowModelStatus(boolean schema, boolean failed) {
    if (schema) return failed ? RowModelAssessmentService.Status.DA_RIVEDERE
        : RowModelAssessmentService.Status.VERIFICATO_SU_SCHEMA;
    return failed ? RowModelAssessmentService.Status.BLOCKED : RowModelAssessmentService.Status.PASS;
  }

  static Result evaluate(TableOntology ontology, AssessRequest request, AssessContext context, Term candidate,
                         boolean releaseAdmitted) {
    var rules = new AssessmentRules(ontology.live());
    rules.check(ontology, request.target(), context, candidate, releaseAdmitted);
    return new Result(rules.verdict(), List.copyOf(rules.evidence), List.copyOf(rules.gaps), List.copyOf(rules.reasons));
  }

  private void check(TableOntology ontology, Target target, AssessContext context, Term candidate, boolean releaseAdmitted) {
    var profile = context.targetProfile();
    if (!target.path().getLast().equals(candidate.iri())) reject("PATH_TERMINAL_MISMATCH");
    if (!propertyType(candidate.type())) reject("CANDIDATE_TYPE_INCOMPATIBLE");
    if (!releaseAdmitted) gap("CANDIDATE_RELEASE_UNPROVEN");
    if (!ontology.hasClass(context.rowClassRef())) gap("ROW_CLASS_UNRESOLVED");
    if (!"IDENTITY".equals(target.transform().id()) || target.transform().version() != 1
        || !target.transform().args().isEmpty()) gap("TRANSFORM_UNSUPPORTED");
    else evidence.add(new Evidence("IDENTITY_TRANSFORM", target.ordinal(), Map.of("version", 1)));
    if (missingValues(profile.nonNullCount())) gap("VALUE_EVIDENCE_MISSING");
    if (profile.invalidCount() != 0) reject("TARGET_VALUES_INVALID");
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
      if (!domainsHold(ontology, subjects, step) || !rangesKnown(step)) return;
      if (!step.ranges().stream().allMatch(ref -> ontology.hasClass(ref) || OWL.Thing.getURI().equals(ref))) {
        gap("PATH_RANGE_CLASS_UNRESOLVED");
        return;
      }
      subjects = step.ranges();
    }
    terminal(ontology, subjects, candidate, profile.dataType(), profile.valueClassRef(), profile.ordinal());
  }

  private void terminal(TableOntology ontology, Set<String> subjects, Term term,
                        DataType actual, String valueClass, int ordinal) {
    // Both checks contribute to the receipt even when one side is missing.
    if (subjects != null) domainsHold(ontology, subjects, term);
    if (actual != null && rangesKnown(term)) targetRange(ontology, actual, valueClass, ordinal, term);
  }

  private static List<Triple> subclassProof(TableOntology ontology, String child, String parent) {
    // Search-only deployments without discovery can establish identity alone.
    if (ontology == null) return child.equals(parent) ? List.of() : null;
    return ontology.subclassProof(child, parent);
  }

  private static int distance(String ref, List<Triple> proof) {
    return OWL.Thing.getURI().equals(ref) ? Integer.MAX_VALUE : proof.size();
  }

  private boolean domainsHold(TableOntology ontology, Set<String> subjects, Term term) {
    if (term.unsupportedDomain() || term.domains().isEmpty()) {
      gap(term.unsupportedDomain() ? "DOMAIN_EXPRESSION_UNRESOLVED" : "DOMAIN_EVIDENCE_MISSING");
      return false;
    }
    boolean satisfied = true;
    for (String domain : new TreeSet<>(term.domains())) {
      List<Triple> proof = null;
      for (String subject : new TreeSet<>(subjects)) {
        proof = subclassProof(ontology, subject, domain);
        if (proof != null) break;
      }
      if (proof == null) {
        // An open-world release without an asserted path cannot prove compatibility.
        gap("DOMAIN_NOT_ESTABLISHED");
        satisfied = false;
      } else {
        domainDistance = Math.min(domainDistance, distance(domain, proof));
        triple("ASSERTED_DOMAIN", term, RDFS.domain, domain);
        for (var link : proof) evidence.add(new Evidence("ASSERTED_SUBCLASS", null, Map.of("triple", link)));
      }
    }
    return satisfied;
  }

  private boolean rangesKnown(Term term) {
    if (term.unsupportedRange() || term.ranges().isEmpty()) {
      gap(term.unsupportedRange() ? "RANGE_EXPRESSION_UNRESOLVED" : "RANGE_EVIDENCE_MISSING");
      return false;
    }
    for (String range : new TreeSet<>(term.ranges())) triple("ASSERTED_RANGE", term, RDFS.range, range);
    return true;
  }

  private void targetRange(TableOntology ontology, DataType actual, String valueClass, int ordinal, Term term) {
    boolean literal = term.rdfTypes().contains(OWL.DatatypeProperty.getURI());
    if (literal == term.objectProperty()) {
      gap("PROPERTY_KIND_UNRESOLVED");
      return;
    }
    triple("ASSERTED_PROPERTY_TYPE", term, RDF.type, (literal ? OWL.DatatypeProperty : OWL.ObjectProperty).getURI());
    for (String range : new TreeSet<>(term.ranges())) {
      if (literal) literalRange(range, actual, genericLiterals);
      else if (valueClass == null) gap("OBJECT_RESOLUTION_REQUIRED");
      else {
        var proof = subclassProof(ontology, valueClass, range);
        if (range.startsWith(XSD)) reject("RANGE_TYPE_INCOMPATIBLE");
        else if (proof == null || ontology != null && !ontology.hasClass(valueClass)) gap("OBJECT_RANGE_NOT_ESTABLISHED");
        else {
          rangeDistance = Math.min(rangeDistance, distance(range, proof));
          evidence.add(new Evidence("VERIFIED_OBJECT_VALUE_CLASS", ordinal,
              Map.of("classRef", valueClass, "range", range)));
          for (var link : proof) evidence.add(new Evidence("ASSERTED_SUBCLASS", null, Map.of("triple", link)));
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

  private void literalRange(String range, DataType actual, boolean generic) {
    var expected = expectedLiteral(actual, range, generic);
    if (expected == DataType.UNKNOWN) gap("DATATYPE_RANGE_UNSUPPORTED");
    else if (actual == DataType.UNKNOWN) gap("TARGET_TYPE_UNRESOLVED");
    else if (!acceptsLiteral(actual, expected)) reject("RANGE_TYPE_INCOMPATIBLE");
    else rangeDistance = Math.min(rangeDistance, !range.startsWith(XSD) ? Integer.MAX_VALUE : actual == expected ? 0 : 1);
  }

  private void triple(String code, Term term, org.apache.jena.rdf.model.Property predicate, String object) {
    evidence.add(new Evidence(code, null,
        Map.of("triple", new Triple(term.iri(), predicate.getURI(), object, term.release().ref()))));
  }

  private void gap(String code) { gaps.add(code); reasons.add(code); }
  private void reject(String code) { incompatible = true; reasons.add(code); }
}
