package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.ClassExpressions;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.Release;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.Term;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.apache.jena.rdf.model.Model;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class DiscoveryAssessmentService {
  static final int MAX_REUSE_BYTES = 64 * 1024;
  private static final Duration TTL = Duration.ofMinutes(15);
  private static final List<String> INACTIVE = List.of("PUBLISHED_TERM_NOT_ACTIVE");
  private static final String STALE = "SEM_ASSESS_BINDING_STALE";
  private final JdbcClient db;
  private final ObjectMapper json;
  private final ReviewBatchProperties batch;
  private final TableOntology ontology;
  private final RdfInterchangeCodec rdf;

  private DiscoveryService sources;
  @Autowired
  void sources(DiscoveryService sources){this.sources=sources;}

  private RowModelPins pins;
  @Autowired(required = false)
  private RowModelNegotiation negotiation;
  private TransactionTemplate transactions;

  @Autowired
  public void configure(PlatformTransactionManager manager, Optional<RowModelPins> selections) {
    pins = selections.orElse(null);
    transactions = new TransactionTemplate(manager);
    transactions.setTimeout(10);
  }

  public DiscoveryAssessmentService(JdbcClient db, ObjectMapper json, ReviewBatchProperties batch,
      TableOntology ontology, RdfInterchangeCodec rdf) {
    this.db = db;
    this.json = json;
    this.batch = batch;
    this.ontology = ontology;
    this.rdf = rdf;
  }

  public record AuthorityGeneration(String bundleId, long version, String sha256) {}
  record CandidateEvidence(String iri, String type, String provider, String sourceRef, String mediaType,
                           String contentHash, String companionHash) {}
  record Publication(UUID artifactId, UUID revisionId, String semanticId, String semanticVersion,
                     String artifactType, UUID publicationSetId, String contentHash, String rdfHash, long rowVersion) {}
  record Binding(String rules, String scope, String mirrorGeneration, AuthorityGeneration authority,
                 AssessRequest request, AssessContext context, CandidateEvidence discovered, Publication published,
                 String candidateEvidenceHash, AssessmentRules.Result result, String expiresAt,
                 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                 String pinHash,
                 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                 CsvBinding csv) {}
  record CsvBinding(CsvTerm term, Publication publication,
                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    ProofBasis basis) {}
  record Receipt(Binding binding, UUID ref, String hash, Instant expiresAt) {}
  record CandidateRow(CandidateEvidence evidence, Instant expiresAt) {}

  public void requireEnabled() {
    if (!batch.enabled()) throw new GovernanceService.Forbidden("SEM_REVIEW_BATCH_DISABLED");
  }

  public RowClasses rowClasses(RowClassesRequest request) {
    requireEnabled();
    if (pins != null) throw new SecurityException();
    if (request.profileSummary().rowCount()==null) throw new IllegalArgumentException(CsvDiscoveryProfile.INVALID);
    return ontology.historicalRowClasses(request);
  }

  public RowClasses rowClasses(PrincipalContext principal, RowClassesRequest request) {
    requireEnabled();
    if (pins == null) return rowClasses(request);
    var summary = request.profileSummary();
    if (summary.rowCount()!=null) pins.pageSize(summary.rowCount(), summary.columns().size());
    if (!request.analysisId().matches("[0-9a-f]{64}")
        || summary.columns().stream().anyMatch(c -> c.ordinal() >= summary.columns().size()))
      throw new IllegalArgumentException("SEM_DISCOVERY_ARGUMENTS_INVALID");
    var selected = pins.discovery(principal.tenantId(), request.profile(), request.catalogHash());
    if (selected.csv()!=null) selected.csv().check(summary);
    else if (summary.rowCount()==null) throw new IllegalArgumentException(CsvDiscoveryProfile.INVALID);
    var result = selected.ontology().rowClasses(request);
    var set = selected.view().catalog().publicationSetId();
    var classes = result.candidates().stream().map(candidate -> {
      var publication = publishedClass(candidate.classRef(), set);
      return new RowClass(candidate.classRef(), candidate.definition(), candidate.evidence(), candidate.gaps(),
          publication, pins.live() ? new Availability(publication) : null);
    }).toList();
    if (!selected.view().equals(pins.current(principal.tenantId()))) throw stale();
    return new RowClasses(classes, result.recommendedRef(), request.catalogHash());
  }

  private PublicationRef publishedClass(String iri, UUID set) {
    var rows = db.sql("""
        select r.semantic_version,r.revision_id
        from ouf_sem.semantic_publication_member m join ouf_sem.semantic_publication_set p using(publication_set_id)
        join ouf_sem.artifact_revision r on r.revision_id=m.revision_id
        join ouf_sem.semantic_artifact a on a.artifact_id=r.artifact_id and a.semantic_id=m.semantic_id
        join ouf_sem.artifact_active_revision ar on ar.artifact_id=a.artifact_id and ar.revision_id=r.revision_id
        where m.publication_set_id=:set and m.semantic_id=:iri and p.status='PUBLISHED' and a.retired_at is null
          and a.artifact_type='CLASS' and r.lifecycle_status='ACTIVE'
        """).param("set", set).param("iri", iri).query((rs, i) ->
            new PublicationRef(iri, rs.getString(1), rs.getObject(2, UUID.class), set)).list();
    return rows.size() == 1 ? rows.getFirst() : null;
  }

  public Assessment assess(PrincipalContext principal, AuthorityGeneration generation, Supplier<AuthorityGeneration> active,
      AssessRequest request, AssessContext context) {
    try {
      return assessCurrent(principal, generation, active, request, context);
    } catch (RuntimeException failure) {
      // The delegated worker resumes the same question. A lost commit reconciles through reserve().
      if (request.previousProof() != null && RowModelFailure.transientDatabase(failure))
        throw new RowModelCatalog.Temporary();
      throw failure;
    }
  }

  private Assessment assessCurrent(PrincipalContext principal, AuthorityGeneration generation,
      Supplier<AuthorityGeneration> active, AssessRequest request, AssessContext context) {
    var selected=selection(principal.tenantId(),request,context);
    String scope=SemanticDiscoveryDelegation.jobSubject(principal,json);
    return transactions.execute(status -> evaluate(principal.tenantId(),scope,generation,active,request,context,selected,null));
  }

  private RowModelPins.Selection selection(String tenant,AssessRequest request,AssessContext context) {
    requireEnabled();
    if (!request.target().ordinal().equals(context.targetProfile().ordinal()) ||
        !request.target().subjectRef().equals(context.targetProfile().subjectRef()))
      throw new IllegalArgumentException("SEM_ASSESS_TARGET_CONTEXT_MISMATCH");
    if (pins != null) {
      var target = RowModelJson.JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(context.targetProfile());
      if (context.targetProfile().valueClassRef() == null) target.remove("valueClassRef");
      if (context.targetProfile().nonNullCount()!=null)
        pins.pageSize(context.targetProfile().nonNullCount(), request.target().ordinal() + 1);
      if (!request.analysisId().matches("[0-9a-f]{64}") ||
          context.catalogMembership() != null ||
          !RowModelJson.hash(target).equals("sha256:" + context.targetContextDigest()))
        throw new IllegalArgumentException("SEM_ASSESS_TARGET_CONTEXT_MISMATCH");
    }
    var selected = pins == null ? null : pins.discovery(tenant, context.profile(), context.catalogHash());
    if (selected!=null && selected.csv()!=null)
      selected.csv().check(request.target(),context.targetProfile(),context.rowClassRef());
    else if (context.targetProfile().nonNullCount()==null) throw new IllegalArgumentException(CsvDiscoveryProfile.INVALID);
    if (request.target().transform().typed()) {
      if (selected == null || selected.proofs() == null) throw new IllegalArgumentException(CsvReaderProofs.CONTEXT);
      selected.proofs().check(request.target(), context.targetProfile());
    }
    return selected;
  }

  public byte[] csvProof(byte[] input,RowModelRemote.Authority reader) {
    var tenant=reader.actor().tenantId();
    var query=CsvDiscoveryProof.parse(input,tenant);
    if(pins==null || !pins.live())throw new SecurityException();
    var view=pins.current(tenant);
    var catalog=view.catalog();
    var job=transactions.execute(status->query.search(db,sources,catalog));
    if(query.candidate()==null){
      if(!view.equals(pins.current(tenant)))
        throw new RowModelRemote.Stale();
      return query.complete();
    }
    try {
      var scope=job.scope();
      var analysis=receiptAnalysis(query.assessRef(),scope);
      var stored=receipt(query.assessRef(),analysis,scope);
      var binding=stored.binding();
      var request=binding.request();
      var context=binding.context();
      if(!scope.equals(binding.scope()) || !analysis.equals(request.analysisId()) || request.previousProof()!=null
          || !query.assessRef().equals(stored.ref()) || !query.bindingHash().equals(stored.hash()) || !query.candidate().equals(request.candidate())
          || binding.csv()==null || binding.csv().basis()==null || !"COLUMN".equals(binding.csv().term().role())
          || !query.publicationSetId().equals(binding.csv().basis().publicationSetId())
          || binding.result().verdict()!=Verdict.FIT || binding.discovered()==null
          || DiscoverySourcePolicy.mirrorId(binding.discovered().provider()))throw new SecurityException();
      if(!stored.expiresAt().toString().equals(binding.expiresAt()))throw new SecurityException();
      if(!catalog.publicationSetId().equals(query.publicationSetId()) || !catalog.hash().equals("sha256:"+context.catalogHash()))
        throw new RowModelRemote.Stale();
      if(!stored.expiresAt().isAfter(now()))throw expired();
      // Resolve the authenticated Row Model pin before taking any job or candidate locks.
      var selected=selection(tenant,request,context);
      if(!view.equals(selected.view()) || !selected.pinHash().equals(binding.pinHash()))throw new RowModelRemote.Stale();
      return transactions.execute(status->{
        if(!scope.equals(query.search(db,sources,catalog).scope()))throw new SecurityException();
        var fit=evaluate(tenant,scope,binding.authority(),reader::generation,request,context,selected,stored);
        var display=db.sql("""
            select content_bytes,provider_name from ouf_sem.discovery_candidate
            where candidate_id=? and request_id=? and adopted_artifact_id is null
            """).param(query.candidate().candidateId()).param(job.id())
            .query((rs,n)->ExternalCandidateEvidence.display(binding.discovered(),rs.getBytes(1),rs.getString(2)))
            .optional().orElseThrow(SecurityException::new);
        return query.verified(json,fit,context,analysis,display);
      });
    } catch(NoSuchElementException missing){throw new SecurityException();}
  }

  private Assessment evaluate(String tenant,String scope,AuthorityGeneration generation,Supplier<AuthorityGeneration> active,
      AssessRequest request,AssessContext context,RowModelPins.Selection selected,Receipt reread) {
    var ontology = selected == null ? this.ontology : selected.ontology();
    String mirrorGeneration = ontology.generation();
    Instant now = now();
    Instant expiresAt = reread==null ? now.plus(TTL) : reread.expiresAt();
    var previous = request.previousProof();
    Receipt prior = null;
    if (previous != null) {
      if (selected == null || !pins.live()) throw new SecurityException();
      prior = receipt(previous.assessRef(), request.analysisId(), scope);
      if (!previous.bindingHash().equals(prior.hash()) || prior.binding().result().verdict() != Verdict.FIT
          || prior.binding().csv() == null || !"COLUMN".equals(prior.binding().csv().term().role())) throw stale();
      // The selector must never become part of the persisted question or its idempotency key.
      request = new AssessRequest(request.analysisId(), request.expectedRevision(), request.candidate(), request.target());
      fenceRelease(tenant, selected);
      if (!generation.equals(active.get())) throw stale();
      var revision = memberRevision(request.target().path().getLast(), selected.view().catalog().publicationSetId());
      var origin = prior.binding().csv().basis();
      var destination = basis(selected.view(), request, context, revision.orElse(null), null, null);
      String reason = null;
      if (origin == null) reason = "BASIS_UNAVAILABLE";
      else if (!prior.expiresAt().isAfter(now)) reason = "EXPIRED";
      else if (revision.isEmpty() || !revision.get().equals(origin.revisionId())
          || request.candidate().termRef() != null && !request.candidate().termRef().equals(revision.get()))
        reason = "REVISION_CHANGED";
      else if (!origin.profileHash().equals(destination.profileHash())) reason = "PROFILE_CHANGED";
      else if (!origin.transformHash().equals(destination.transformHash())) reason = "TRANSFORM_CHANGED";
      if (reason != null) return Assessment.reassess(RowModelCatalog.Release.attest(previous, origin, destination, reason));
      if (prior.expiresAt().isBefore(expiresAt)) expiresAt = prior.expiresAt();
    }
    var ref = request.candidate();
    Term term;
    CandidateEvidence discovered = null;
    ExternalCandidateEvidence external = null;
    Publication published = null;
    boolean admitted = true;
    boolean inactive = false;
    if (ref.termRef() == null) {
      var row = candidate(ref, scope, reread==null ? CandidateLock.NONE : CandidateLock.SHARE);
      if (!row.expiresAt().isAfter(now))
        throw reread==null ? new GovernanceService.Conflict("CANDIDATE_EXPIRED") : expired();
      if(reread!=null && row.expiresAt().isBefore(expiresAt))throw new SecurityException();
      if (row.expiresAt().isBefore(expiresAt)) expiresAt = row.expiresAt();
      discovered = row.evidence();
      boolean mirror=OntopiaMirrorProvider.ID.equals(discovered.provider());
      if(!mirror && selected!=null && pins.live())external=external(ref,scope,discovered,false);
      if(reread!=null && external==null)throw new SecurityException();
      term = external==null ? ontology.property(discovered.iri(), discovered.type()) : external.term();
      admitted = external!=null || matchesMirror(discovered, term);
      if (!admitted) term = new Term(discovered.iri(), discovered.type(), Set.of(), ClassExpressions.NONE,
          ClassExpressions.NONE, new Release(discovered.provider(), discovered.sourceRef(), discovered.contentHash(), discovered.companionHash()));
      else if (selected != null && pins.live()) {
        // prepareTerms compares an RDF snapshot with the candidate. A native revision has none:
        // only its own published definition can prove the column.
        var set = selected.view().catalog().publicationSetId();
        var revision = memberRevision(term.iri(), set);
        try {
          var member = revision.isEmpty() ? null : publication(revision.get(), true, set);
          if (external!=null && member!=null) {
            // Never replace an external fact with a native or different publisher's homonym.
            if(!sameExternalRevision(member,ref,discovered))throw new GovernanceService.Conflict(STALE,"PUBLISHED_DEFINITION_DIFFERS");
            published=member;
          } else if (member != null && member.rdfHash() == null) {
            published = member;
            term = publishedTerm(member);
          } else if (member != null && selected.codelists() != null) {
            // Keep the candidate's provenance, but enforce the same RDF constraints as termRef.
            term = new Term(term.iri(), term.type(), term.rdfTypes(), term.domain(), term.range(), term.release(),
                publishedTerm(member).vocabularies());
          }
        } catch (NoSuchElementException notActive) { inactive = true; }
      }
    } else {
      try {
        published = publication(ref.termRef(), selected != null, selected == null ? null : selected.view().catalog().publicationSetId());
      } catch (NoSuchElementException inactiveTerm) {
        if (prior == null) throw inactiveTerm;
        return Assessment.reassess(RowModelCatalog.Release.attest(previous, prior.binding().csv().basis(),
            basis(selected.view(), request, context, ref.termRef(), null, null), "PUBLISHED_TERM_NOT_ACTIVE"));
      }
      if (selected == null && !inCatalog(published, context)) throw new NoSuchElementException("SEM_ASSESS_PUBLISHED_TERM_NOT_FOUND");
      term = ontology.effective(publishedTerm(published));
    }

    var result = inactive ? new AssessmentRules.Result(Verdict.INSUFFICIENT_EVIDENCE, List.of(), INACTIVE, INACTIVE)
        : AssessmentRules.evaluate(ontology, request, context, term, admitted, selected == null ? null : selected.proofs(),
            selected == null ? null : selected.codelists(),
            selected == null || selected.codelists() == null || negotiation == null ? List.of()
                : negotiation.applicable(selected.view(), term.iri()));
    String rules = result.version(AssessmentRules.version(ontology, request.target(), term));
    List<CsvTerm> terms = List.of();
    if (selected != null && pins.live() && result.verdict() == Verdict.FIT) {
      terms = ontology.csvTerms(context.rowClassRef(), request.target().path(), context.targetProfile().valueClassRef(),
          published == null && external == null ? null : term, result.conditional());
      if (terms.isEmpty()) result = new AssessmentRules.Result(Verdict.INSUFFICIENT_EVIDENCE, result.evidence(),
          List.of("CSV_PATH_UNRESOLVED"), List.of("CSV_PATH_UNRESOLVED"));
      else if (!publishedLinksHold(selected, request.target().path())) {
        terms = List.of();
        result = new AssessmentRules.Result(Verdict.INSUFFICIENT_EVIDENCE, List.of(),
            List.of("PUBLISHED_LINK_MISMATCH"), List.of("PUBLISHED_LINK_MISMATCH"));
      }
    }
    if(external!=null)result=result.verifiedExternal(discovered.provider(),request.target().ordinal());
    String evidenceHash = ref.termRef()==null ? evidenceHash(discovered,external) : hash(encode(published));
    if (result.conditional() && !AssessmentRules.COLUMN_VERSION.equals(rules)) rules = AssessmentRules.CODELIST_VERSION;
    var binding = new Binding(rules, scope, mirrorGeneration, generation, request, context,
        discovered, published, evidenceHash, result, expiresAt.toString(), selected == null ? null : selected.pinHash(), null);
    if (selected != null) {
      if (prior == null) fenceRelease(tenant, selected);
      if (!terms.isEmpty()) return prepareTerms(binding, terms, selected, active, term, prior, reread!=null);
      if (reread!=null) throw new SecurityException();
      if (prior != null) return Assessment.reassess(RowModelCatalog.Release.attest(previous,
          prior.binding().csv().basis(), basis(selected.view(), request, context,
              published == null ? null : published.revisionId(), null, null), "FIT_NOT_CONFIRMED"));
      var receipt = reconcile(binding, generation, active);
      if (!pins.live()) return receipt;
      var set = selected.view().catalog().publicationSetId();
      var member = published;
      if (member == null && admitted && !inactive) member = member(term.iri(), set);
      return new Assessment(receipt.verdict(), receipt.assessRef(), receipt.bindingHash(), receipt.expiresAt(),
          receipt.evidence(), receipt.gaps(), receipt.reasonCodes(), List.of(), new Availability(reference(member)));
    }
    UUID id = UUID.randomUUID();
    fenceAtCommit(generation, active, expiresAt);
    String hash = db.sql("""
        insert into ouf_sem.discovery_assessment(assess_ref, scope_ref, analysis_id, verdict, binding, binding_hash, expires_at)
        select :id, :scope, :analysis, :verdict, payload, encode(public.digest(convert_to(payload::text,'UTF8'),'sha256'),'hex'), :expires
        from (select cast(:binding as jsonb) payload) source
        returning binding_hash
        """).param("id", id).param("scope", scope).param("analysis", request.analysisId()).param("verdict", result.verdict().name())
        .param("binding", encode(binding)).param("expires", expiresAt.atOffset(ZoneOffset.UTC)).query(String.class).single();
    return new Assessment(result.verdict(), id, hash, expiresAt, result.evidence(), result.gaps(), result.reasons());
  }

  private Publication member(String iri, UUID set) {
    return memberRevision(iri, set).map(id -> publication(id, true, set)).orElse(null);
  }

  private Optional<UUID> memberRevision(String iri, UUID set) {
    return db.sql("""
        select revision_id from ouf_sem.semantic_publication_member
        where publication_set_id=:set and semantic_id=:iri
        """).param("set", set).param("iri", iri).query(UUID.class).optional();
  }

  // Read the revision's own assertions (including native views), under the same shared locks
  // as the receipts. A matching IRI alone does not establish a step in the path.
  private boolean publishedLinksHold(RowModelPins.Selection selection, List<String> path) {
    for (String iri : new LinkedHashSet<>(path.subList(0, path.size() - 1))) {
      var link = member(iri, selection.view().catalog().publicationSetId());
      if (link != null && !provesLink(selection.ontology().property(iri),
          selection.ontology().effective(publishedTerm(link)))) return false;
    }
    return true;
  }

  static boolean provesLink(Term expected, Term actual) {
    return expected != null && expected.iri().equals(actual.iri()) && expected.objectProperty()
        && actual.objectProperty() && !actual.rdfTypes().contains(org.apache.jena.vocabulary.OWL.DatatypeProperty.getURI())
        && sameDeclarations(expected.domain(), actual.domain(), true)
        && sameDeclarations(expected.range(), actual.range(), false);
  }

  private static boolean sameDeclarations(ClassExpressions expected, ClassExpressions actual, boolean unions) {
    var declarations = expected.declarations(unions);
    return declarations != null && !declarations.isEmpty() && declarations.equals(actual.declarations(unions));
  }

  private static PublicationRef reference(Publication member) {
    return member == null ? null : new PublicationRef(member.semanticId(), member.semanticVersion(),
        member.revisionId(), member.publicationSetId());
  }

  private static ProofBasis basis(RowModelCatalog.View view, AssessRequest request, AssessContext context,
      UUID revision, String path, String vocabularies) {
    var profile = List.of(context.profile(), context.targetProfile(), context.targetContextDigest());
    return new ProofBasis(view.catalog().publicationSetId(), view.catalog().hash(), revision,
        RowModelJson.hash(RowModelJson.JSON.valueToTree(profile)),
        RowModelJson.hash(RowModelJson.JSON.valueToTree(request.target().transform())), path, vocabularies);
  }

  private static String refusal(Binding old, Binding current, Instant now) {
    if (!Instant.parse(old.expiresAt()).isAfter(now)) return "EXPIRED";
    if (!old.authority().equals(current.authority())) return "AUTHORITY_CHANGED";
    if (!old.request().expectedRevision().equals(current.request().expectedRevision())
        || !old.request().candidate().equals(current.request().candidate())
        || !Objects.equals(old.context().groupDigest(), current.context().groupDigest())) return "QUESTION_CHANGED";
    if (!Objects.equals(old.discovered(), current.discovered())) return "CANDIDATE_CHANGED";
    if (!old.mirrorGeneration().equals(current.mirrorGeneration())) return "MIRROR_CHANGED";
    if (!old.rules().equals(current.rules())) return "RULES_CHANGED";
    return null;
  }

  // Every member is authorized by the same column proof, not by an arbitrary caller-supplied IRI.
  private Assessment prepareTerms(Binding proof, List<CsvTerm> terms, RowModelPins.Selection selection,
      Supplier<AuthorityGeneration> active, Term terminalTerm, Receipt prior, boolean readOnly) {
    var set = selection.view().catalog().publicationSetId();
    var target = proof.request().target().path().getLast();
    var members = new ArrayList<AssessedTerm>();
    Assessment terminal = null;
    PublicationRef published = null;
    var resolved = new LinkedHashMap<CsvTerm,Publication>();
    Publication column = null;
    var path = RowModelJson.JSON.createArrayNode().add(proof.context().rowClassRef());
    path.add(RowModelJson.JSON.valueToTree(proof.request().target().path()));
    // A derived declaration may change without replacing the terminal revision.
    for (var iri : proof.request().target().path()) {
      var step = target.equals(iri) ? terminalTerm : selection.ontology().property(iri);
      path.add(RowModelJson.JSON.valueToTree(step == null ? null : selection.ontology().proof(step)));
    }
    for (var term : terms) {
      var member = member(term.iri(), set);
      resolved.put(term, member);
      if (target.equals(term.iri())) column = member;
      var step = path.addObject();
      step.set("term", RowModelJson.JSON.valueToTree(term));
      if (member != null) {
        var facts = RowModelJson.JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(member);
        facts.remove("publicationSetId");
        step.set("member", facts);
      }
      if (target.equals(term.iri()) && proof.published() != null && !proof.published().equals(member)) throw stale();
      if (member != null) {
        if (!term.type().equals(member.artifactType()) &&
            !("LINK".equals(term.role()) && "RELATIONSHIP".equals(member.artifactType()))) throw stale();
        // The same candidate can never pass: the caller has to assess the published revision (termRef).
        if (target.equals(term.iri()) && proof.published() == null &&
            !proof.discovered().contentHash().equals(member.rdfHash()))
          throw new GovernanceService.Conflict(STALE, "PUBLISHED_DEFINITION_DIFFERS");
      }
    }
    var basis = basis(selection.view(), proof.request(), proof.context(), column == null ? null : column.revisionId(),
        RowModelJson.hash(path), RowModelCatalog.Release.vocabularyHash(selection.view(), negotiation,
            selection.codelists(), terminalTerm));
    Reuse reuse = null;
    if (prior != null) {
      reuse = RowModelCatalog.Release.attest(new PreviousProof(prior.ref(), prior.hash()), prior.binding().csv().basis(),
          basis, refusal(prior.binding(), proof, now()));
      if (!reuse.reusable()) return Assessment.reassess(reuse);
      fenceAtCommit(proof.authority(), active, prior.expiresAt());
    }
    for (var term : terms) {
      var member = resolved.get(term);
      var binding = new Binding(proof.rules(), proof.scope(), proof.mirrorGeneration(), proof.authority(),
          proof.request(), proof.context(), proof.discovered(), proof.published(), proof.candidateEvidenceHash(),
          proof.result(), proof.expiresAt(), proof.pinHash(), new CsvBinding(term, member, basis));
      var receipt = readOnly ? existingTerm(binding,active) : reconcile(binding, proof.authority(), active);
      var ref = reference(member);
      members.add(new AssessedTerm(term.iri(), member == null ? term.type() : member.artifactType(), term.role(),
          ref, receipt.assessRef(), receipt.bindingHash()));
      if (target.equals(term.iri())) {
        terminal = receipt;
        published = ref;
      }
    }
    if (terminal == null) throw stale();
    var answer = new Assessment(terminal.verdict(), terminal.assessRef(), terminal.bindingHash(), terminal.expiresAt(),
        terminal.evidence(), terminal.gaps(), terminal.reasonCodes(), List.copyOf(members), new Availability(published), reuse);
    return bounded(answer);
  }

  Assessment bounded(Assessment answer) {
    var reuse = answer.reuse();
    if (reuse != null && encode(answer).getBytes(StandardCharsets.UTF_8).length > MAX_REUSE_BYTES)
      return Assessment.reassess(RowModelCatalog.Release.attest(reuse.previousProof(), reuse.origin(),
          reuse.destination(), "SIZE_LIMIT"));
    return answer;
  }

  // Match the entire recomputed binding, including the original expiry. Never reserve or refresh a receipt.
  private Assessment existingTerm(Binding binding,Supplier<AuthorityGeneration> active) {
    var expires=Instant.parse(binding.expiresAt());
    fenceAtCommit(binding.authority(),active,expires);
    var result=binding.result();
    return db.sql("""
        select assess_ref,binding_hash from ouf_sem.discovery_assessment
        where scope_ref=:scope and analysis_id=:analysis and verdict='FIT' and expires_at=:expires
          and binding=cast(:binding as jsonb)
          and binding_hash=encode(public.digest(convert_to(binding::text,'UTF8'),'sha256'),'hex') for share
        """).param("scope",binding.scope()).param("analysis",binding.request().analysisId())
        .param("expires",expires.atOffset(ZoneOffset.UTC)).param("binding",encode(binding))
        .query((rs,n)->new Assessment(result.verdict(),rs.getObject(1,UUID.class),rs.getString(2),expires,
            result.evidence(),result.gaps(),result.reasons())).optional().orElseThrow(SecurityException::new);
  }

  private Assessment reconcile(Binding binding, AuthorityGeneration generation, Supplier<AuthorityGeneration> active) {
    var request = binding.request();
    var result = binding.result();
    var identity = new ArrayList<Object>(List.of(binding.scope(), request.analysisId(),
        request.expectedRevision(), request.target().ordinal(), request.candidate()));
    if (binding.context().targetProfile().nonNullCount()==null)
      identity.add(List.of("PROFILE_VERIFIED",binding.context().profile().profileDigest()));
    // Every typed column has reader rules, with or without a union or the column rules.
    boolean reader = request.target().transform().typed();
    if (reader) {
      if (db.sql("""
          insert into ouf_sem.csv_reader_practice as p(pin_hash,scope_ref,batch_id,expected_revision)
          values (:pin,:scope,:batch,:revision) on conflict (pin_hash) do update set batch_id=p.batch_id
          where p.scope_ref=excluded.scope_ref and p.batch_id=excluded.batch_id
            and p.expected_revision=excluded.expected_revision
          """).param("pin", binding.pinHash()).param("scope", binding.scope())
          .param("batch", request.analysisId()).param("revision", request.expectedRevision()).update() != 1) throw stale();
      identity.add(request.target().transform());
      identity.add(request.target().path());
      if (!pins.live()) identity.addAll(List.of(binding.rules(), binding.pinHash()));
    } else if (request.target().path().size() > 1) {
      // Two routes may reach the same term: each is its own question. Keys of a direct property stay as they were.
      identity.add(request.target().path());
    }
    if (pins.live()) {
      identity.add(binding.pinHash());
      // Never collide with an earlier receipt that proved the mirror definition instead.
      if (binding.discovered() != null && binding.published() != null) identity.add(binding.published().revisionId());
      if (binding.csv() != null) {
        identity.add(binding.csv().term().iri());
        identity.add(binding.csv().basis());
      }
      // The pin survives a deprecation and a change of rules, but the outcome does not. Other keys
      // stay as they were: their saved receipts remain valid.
      if (INACTIVE.equals(result.reasons())) identity.addAll(INACTIVE);
      if (!AssessmentRules.VERSION.equals(binding.rules())) identity.add(binding.rules());
    }
    String key = RowModelJson.hash(RowModelJson.JSON.valueToTree(identity));
    if (reader) {
      // The practice fixes the revision, so the caller cannot ask again under a new one. Each receipt that
      // expired, or whose policy or mirror changed, stays as evidence and names its successor, the same for
      // every concurrent caller.
      for (var previous = superseded(key, binding); previous.isPresent(); previous = superseded(key, binding))
        key = RowModelJson.hash(RowModelJson.JSON.valueToTree(List.of(key, previous.get())));
    }
    // A correction can change the evidence even within the same rules contract.
    // Reserve the original question first. Only an identical set of inputs may
    // acquire another derived answer. A -> B -> A reuses A, including its TTL.
    String primary = key;
    var receipt = reserve(primary, binding).orElseGet(() -> {
      var variant = RowModelJson.hash(RowModelJson.JSON.valueToTree(List.of(primary, binding.rules(), result)));
      return reserve(variant, binding).orElseThrow(() -> new GovernanceService.Conflict("IDEMPOTENCY_KEY_REUSE"));
    });
    fenceAtCommit(generation, active, receipt.expiresAt());
    return receipt;
  }

  private Optional<Assessment> reserve(String key, Binding binding) {
    var request = binding.request();
    var result = binding.result();
    String payload = encode(binding);
    db.sql("""
        insert into ouf_sem.discovery_assessment
          (assess_ref,scope_ref,analysis_id,verdict,binding,binding_hash,expires_at,logical_key)
        select :id,:scope,:analysis,:verdict,b,encode(public.digest(convert_to(b::text,'UTF8'),'sha256'),'hex'),:expires,:key
        from (select cast(:payload as jsonb) b) src where true
        on conflict (logical_key) do nothing
        """).param("id", UUID.randomUUID()).param("scope", binding.scope()).param("analysis", request.analysisId())
        .param("verdict", result.verdict().name()).param("payload", payload).param("key", key)
        .param("expires", OffsetDateTime.parse(binding.expiresAt())).update();
    // A competing insert is visible in the next READ COMMITTED statement. Never renew the TTL.
    return db.sql("""
        select assess_ref,binding_hash,expires_at,
          (binding-'expiresAt')=(cast(:payload as jsonb)-'expiresAt') as exact
        from ouf_sem.discovery_assessment
        where logical_key=:key and scope_ref=:scope and analysis_id=:analysis
          and (binding-'expiresAt'-'rules'-'result')=(cast(:payload as jsonb)-'expiresAt'-'rules'-'result')
        """).param("key", key).param("scope", binding.scope()).param("analysis", request.analysisId())
        .param("payload", payload).query(rs -> {
          if (!rs.next()) throw new GovernanceService.Conflict("IDEMPOTENCY_KEY_REUSE");
          if (!rs.getBoolean("exact")) return Optional.empty();
          return Optional.of(new Assessment(result.verdict(), rs.getObject(1, UUID.class), rs.getString(2),
              rs.getObject(3, OffsetDateTime.class).toInstant(), result.evidence(), result.gaps(), result.reasons()));
        });
  }

  private Optional<UUID> superseded(String key, Binding current) {
    return db.sql("""
        select assess_ref from ouf_sem.discovery_assessment where logical_key=:key
          and (expires_at<=clock_timestamp() or binding->'authority'<>cast(:authority as jsonb)
            or binding->>'mirrorGeneration'<>:mirror)
        """).param("key", key).param("authority", encode(current.authority()))
        .param("mirror", current.mirrorGeneration()).query(UUID.class).optional();
  }

  private void fenceRelease(String tenant, RowModelPins.Selection selected) {
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void beforeCommit(boolean readOnly) {
        if (!selected.view().equals(pins.current(tenant))) throw stale();
        pins.requireHead(selected.pinHash());
      }
    });
  }

  RowModelPins.Selection adoptionPin(UUID ref, String analysis, String scope, String tenant) {
    if (pins == null) return null;
    var binding = db.sql("""
        select binding::text from ouf_sem.discovery_assessment where assess_ref=:ref and scope_ref=:scope and analysis_id=:analysis
        """).param("ref", ref).param("scope", scope).param("analysis", analysis).query(String.class).optional()
        .map(this::decode).orElseThrow(() -> new NoSuchElementException("SEM_ASSESS_RECEIPT_NOT_FOUND"));
    if (binding.pinHash() == null) throw stale();
    var selected = pins.discovery(tenant, binding.context().profile(), binding.context().catalogHash());
    if (!binding.pinHash().equals(selected.pinHash())) throw stale();
    return selected;
  }

  String receiptAnalysis(UUID ref, String scope) {
    return db.sql("select analysis_id from ouf_sem.discovery_assessment where assess_ref=:ref and scope_ref=:scope")
        .param("ref", ref).param("scope", scope).query(String.class).optional()
        .orElseThrow(() -> new NoSuchElementException("SEM_ASSESS_RECEIPT_NOT_FOUND"));
  }

  void requireCurrentPublication(UUID revision, UUID publicationSet) {
    try {
      if (!publication(revision, true, publicationSet).publicationSetId().equals(publicationSet)) throw stale();
    } catch (NoSuchElementException unavailable) {
      throw stale();
    }
  }

  private Receipt receipt(UUID ref, String analysisId, String scope) {
    return db.sql("""
        select binding::text, binding_hash, expires_at
        from ouf_sem.discovery_assessment where binding_hash=encode(public.digest(convert_to(binding::text,'UTF8'),'sha256'),'hex')
          and assess_ref=:ref and scope_ref=:scope and analysis_id=:analysis
        """).param("ref", ref).param("scope", scope).param("analysis", analysisId)
        .query((rs, n) -> new Receipt(decode(rs.getString(1)), ref, rs.getString(2),
            rs.getObject(3, OffsetDateTime.class).toInstant())).optional()
        .orElseThrow(() -> new NoSuchElementException("SEM_ASSESS_RECEIPT_NOT_FOUND"));
  }

  Receipt requireFit(UUID ref, String analysisId, String scope, CurrentContext current,
      String tenant, RowModelPins.Selection selected,
      AuthorityGeneration generation, Supplier<AuthorityGeneration> active) {
    var receipt = receipt(ref, analysisId, scope);
    var binding = receipt.binding();
    var context = binding.context();
    checkLive(binding.authority(), active, receipt.expiresAt());
    if (!binding.scope().equals(scope) || !binding.request().analysisId().equals(analysisId) ||
        !binding.expiresAt().equals(receipt.expiresAt().toString()) ||
        !binding.authority().equals(generation) || !context.profile().profileDigest().equals(current.profileDigest()) ||
        !context.catalogHash().equals(current.catalogHash()) || !context.rowClassRef().equals(current.rowClassRef())) throw stale();
    if (binding.rules() == null || !Set.of(AssessmentRules.VERSION, AssessmentRules.UNION_VERSION, AssessmentRules.AUTOMATIC_VERSION,
            AssessmentRules.CODELIST_VERSION, CsvReaderProofs.RULES, AssessmentRules.COLUMN_VERSION,
            CsvReaderProofs.UNION_RULES, AssessmentRules.COLUMN_UNION_VERSION,
            AssessmentRules.TEXT_URI_VERSION, AssessmentRules.COLUMN_TEXT_URI_VERSION)
            .contains(binding.rules())) throw new GovernanceService.Conflict(STALE, "ASSESS_RULES_UNSUPPORTED");
    if (AssessmentRules.automaticRules(binding.rules())
        && (selected == null || !selected.ontology().automatic())) throw stale();
    if (AssessmentRules.CODELIST_VERSION.equals(binding.rules())
        && (selected == null || selected.codelists() == null || !binding.result().conditional())) throw stale();
    boolean column = AssessmentRules.columnRules(binding.rules());
    if (column && (selected == null || !selected.ontology().columnRules())) throw stale();
    if (column && binding.result().conditional() && selected.codelists()==null) throw stale();
    if (selected!=null && selected.csv()!=null)
      selected.csv().check(binding.request().target(),context.targetProfile(),context.rowClassRef());
    else if (context.targetProfile().nonNullCount()==null) throw stale();
    if (binding.request().target().transform().typed()) {
      if (selected == null || selected.proofs() == null) throw stale();
      selected.proofs().check(binding.request().target(), context.targetProfile());
    }
    if (!Objects.equals(binding.pinHash(), selected == null ? null : selected.pinHash())) throw stale();
    if (selected != null) fenceRelease(tenant, selected);
    String mirrorGeneration;
    try { mirrorGeneration = (selected == null ? ontology : selected.ontology()).generation(); }
    catch (GovernanceService.Conflict unavailable) { throw stale(); }
    if (!binding.mirrorGeneration().equals(mirrorGeneration))
      throw new GovernanceService.Conflict(STALE, "MIRROR_GENERATION_CHANGED");
    if (binding.result().verdict() != Verdict.FIT) throw new GovernanceService.Conflict("SEM_ASSESS_FIT_REQUIRED");

    var candidate = binding.request().candidate();
    String currentEvidenceHash;
    try {
      if (candidate.termRef() == null) {
        var currentCandidate = candidate(candidate, scope, CandidateLock.UPDATE);
        if (!currentCandidate.expiresAt().isAfter(now())) throw stale();
        var evidence=currentCandidate.evidence();
        ExternalCandidateEvidence external=null;
        if(!OntopiaMirrorProvider.ID.equals(evidence.provider())){
          external=external(candidate,scope,evidence,true);
          if(external==null || selected==null || binding.csv()==null || !evidence.equals(binding.discovered())
              || binding.result().evidence().stream().noneMatch(e->"EXTERNAL_RELEASE_VERIFIED".equals(e.code())
                  && evidence.provider().equals(e.details().get("providerId"))))throw stale();
          var currentMember=member(evidence.iri(),selected.view().catalog().publicationSetId());
          if(!Objects.equals(currentMember,binding.published())
              || currentMember!=null && !sameExternalRevision(currentMember,candidate,evidence))throw stale();
        }
        currentEvidenceHash = evidenceHash(evidence,external);
      } else {
        currentEvidenceHash = hash(encode(publication(candidate.termRef(), true,
            selected == null ? null : selected.view().catalog().publicationSetId())));
      }
    } catch (NoSuchElementException e) {
      throw stale();
    }
    if (!binding.candidateEvidenceHash().equals(currentEvidenceHash)) throw stale();
    if (selected != null && pins.live() != (binding.csv() != null)) throw stale();
    if (binding.csv() != null) {
      if (selected == null || !publishedLinksHold(selected, binding.request().target().path())) throw stale();
      var resolved = binding.csv().publication();
      // Every receipt of the column also depends on the published terminal that proved it.
      for (var used : new Publication[] {resolved, binding.published()}) if (used != null) {
        try {
          if (!used.equals(publication(used.revisionId(), true, selected.view().catalog().publicationSetId())))
            throw stale();
        } catch (NoSuchElementException missing) { throw stale(); }
      }
    }
    return receipt;
  }

  void fenceAtCommit(AuthorityGeneration expected, Supplier<AuthorityGeneration> active, Instant expiresAt) {
    checkLive(expected, active, expiresAt);
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void beforeCommit(boolean readOnly) { checkLive(expected, active, expiresAt); }
    });
  }

  private static GovernanceService.Conflict expired() {
    return new GovernanceService.Conflict(STALE, "ASSESS_RECEIPT_EXPIRED");
  }

  private void checkLive(AuthorityGeneration expected, Supplier<AuthorityGeneration> active, Instant expiresAt) {
    if (!expiresAt.isAfter(now())) throw expired();
    if (!currentAuthority(expected,active)) throw new GovernanceService.Conflict(STALE, "ASSESS_AUTHORITY_CHANGED");
  }

  public static boolean currentAuthority(AuthorityGeneration expected, Supplier<AuthorityGeneration> active) {
    try {
      return expected.equals(active.get());
    } catch (SecurityException unavailable) {
      return false;
    }
  }

  private enum CandidateLock { NONE, SHARE, UPDATE }

  private CandidateRow candidate(CandidateRef candidate, String scope, CandidateLock lock) {
    String sql = """
        select c.canonical_uri,c.artifact_type,c.provider_id,c.source_location,c.media_type,
               c.content_hash,c.ontology_sha256,c.expires_at
        from ouf_sem.discovery_request j join ouf_sem.discovery_candidate c using(request_id)
        where j.request_id=:request and c.candidate_id=:candidate and j.created_by_subject=:scope and j.state='SUCCEEDED'
          and j.requested_artifact_type=c.artifact_type
          and c.content_hash=encode(sha256(c.content_bytes),'hex')
        """ + switch(lock){
          case NONE -> "";
          case SHARE -> " for share of c,j";
          case UPDATE -> " for update of c,j";
        };
    return db.sql(sql).param("request", candidate.requestId()).param("candidate", candidate.candidateId()).param("scope", scope)
        .query((rs, n) -> new CandidateRow(new CandidateEvidence(rs.getString(1), rs.getString(2), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)), rs.getObject(8, OffsetDateTime.class).toInstant()))
        .optional().orElseThrow(() -> new NoSuchElementException("SEMANTIC_CANDIDATE_NOT_FOUND"));
  }

  private String evidenceHash(CandidateEvidence evidence,ExternalCandidateEvidence external){
    return hash(encode(external==null?evidence:List.of(evidence,external.originHash())));
  }

  private ExternalCandidateEvidence external(CandidateRef ref,String scope,CandidateEvidence candidate,boolean reopening){
    // A provisional page, an expired or incomplete search, and secondary declarations
    // are never a source of receipts. Reopening an existing command may see ADOPTED.
    return db.sql("""
        select j.provider_policy::text,c.provenance::text,c.provider_name,c.provider_trust,c.content_bytes,c.ontology_rdf
        from ouf_sem.discovery_request j join ouf_sem.discovery_candidate c using(request_id)
        join ouf_sem.audit_event e on e.event_id=j.request_id and e.event_type='DISCOVERY_COMPLETED'
          and e.resource_type='DISCOVERY_REQUEST' and e.resource_id=j.request_id::text and e.subject_ref=j.created_by_subject
        where j.request_id=:request and c.candidate_id=:candidate and j.created_by_subject=:scope
          and j.state='SUCCEEDED' and j.recovery_state='ACTIVE' and j.completed_at is not null
          and (:reopening or c.adopted_artifact_id is null) and c.expires_at>clock_timestamp()
          and c.gaps='[]'::jsonb and c.provenance is not null
          and jsonb_exists(e.detail_json->'sourceProviderIds',c.provider_id)
          and coalesce(j.provider_policy->'catalogWaits','{}'::jsonb)='{}'::jsonb
          and not jsonb_exists(j.provider_policy,'continuationRequestId')
          and not jsonb_exists(j.provider_policy,'localOnlyReason')
          and not jsonb_exists(j.provider_policy,'noCandidateReason')
        for share of c,j
        """).param("request",ref.requestId()).param("candidate",ref.candidateId()).param("scope",scope)
        .param("reopening",reopening).query((rs,n)->ExternalCandidateEvidence.read(sources,candidate,
            readTree(rs.getString(1)),readTree(rs.getString(2)),rs.getString(3),rs.getString(4),
            rs.getBytes(5),rs.getBytes(6))).optional().orElse(null);
  }

  private boolean sameExternalRevision(Publication publication,CandidateRef ref,CandidateEvidence candidate){
    if(!candidate.contentHash().equals(publication.rdfHash()) || !candidate.type().equals(publication.artifactType()))
      return false;
    return db.sql("""
        select exists(select from ouf_sem.revision_adoption b
          join ouf_sem.immutable_semantic_snapshot s using(snapshot_id)
          join ouf_sem.external_semantic_origin o using(origin_id)
          join ouf_sem.discovery_candidate c on c.provider_id=o.provider_id and c.provider_name=o.provider_name
            and c.provider_trust=o.provider_trust and c.canonical_uri=o.canonical_uri
            and c.source_location=coalesce(s.adoption_source->>'sourceLocation',o.source_url)
            and c.media_type=s.media_type and c.content_hash=s.content_hash and c.content_bytes=s.content_bytes
            and c.ontology_sha256 is not distinct from s.ontology_sha256
            and c.ontology_rdf is not distinct from s.ontology_rdf
          where b.revision_id=:revision and o.artifact_id=:artifact and c.candidate_id=:candidate)
        """).param("revision",publication.revisionId()).param("artifact",publication.artifactId())
        .param("candidate",ref.candidateId()).query(Boolean.class).single();
  }

  private static boolean matchesMirror(CandidateEvidence candidate, Term term) {
    return term != null && OntopiaMirrorProvider.ID.equals(candidate.provider()) && term.type().equals(candidate.type()) &&
        "application/n-triples".equals(candidate.mediaType()) &&
        term.release().sourceRef().equals(candidate.sourceRef()) && term.release().contentHash().equals(candidate.contentHash()) &&
        term.release().companionHash().equals(candidate.companionHash());
  }

  private Publication publication(UUID revision, boolean lock, UUID publicationSet) {
    String sql = """
        select a.artifact_id,r.revision_id,a.semantic_id,r.semantic_version,a.artifact_type,r.content_hash,
               m.publication_set_id,s.content_hash rdf_hash,r.row_version
        from ouf_sem.artifact_revision r
        join ouf_sem.semantic_artifact a using (artifact_id)
        join ouf_sem.artifact_active_revision ar on ar.artifact_id=a.artifact_id and ar.revision_id=r.revision_id
        join ouf_sem.semantic_publication_member m on m.revision_id=r.revision_id and m.semantic_id=a.semantic_id
        join ouf_sem.semantic_publication_set p using (publication_set_id)
        left join ouf_sem.revision_rdf_snapshot s on s.revision_id=r.revision_id
        where (cast(:publicationSet as uuid) is null or m.publication_set_id=cast(:publicationSet as uuid))
          and r.revision_id=:revision and r.lifecycle_status='ACTIVE' and p.status='PUBLISHED' and a.retired_at is null
          and exists(select 1 from ouf_sem.audit_event e where e.event_type='SEMANTIC_PUBLISHED'
            and e.resource_type='REVISION' and e.resource_id=r.revision_id::text
            and (e.detail_json->>'publicationSetId'=m.publication_set_id::text
              or (cast(:publicationSet as uuid) is not null and exists (
                select 1 from ouf_sem.semantic_publication_member original
                join ouf_sem.semantic_publication_set source using(publication_set_id)
                where original.revision_id=r.revision_id and original.semantic_id=a.semantic_id
                  and source.status='PUBLISHED' and source.publication_no<=p.publication_no
                  and original.publication_set_id::text=e.detail_json->>'publicationSetId'))))
        """ + (lock ? " for share of r,ar" : "");
    var rows = db.sql(sql).param("revision", revision).param("publicationSet", publicationSet).query((rs, n) -> new Publication(rs.getObject(1, UUID.class),
        rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getString(5),
        rs.getObject(7, UUID.class), rs.getString(6), rs.getString("rdf_hash"), rs.getLong(9))).list();
    if (rows.size() != 1) throw new NoSuchElementException("SEM_ASSESS_PUBLISHED_TERM_NOT_FOUND");
    return rows.getFirst();
  }

  private static boolean inCatalog(Publication publication, AssessContext context) {
    var proof = context.catalogMembership();
    if (proof == null) return false;
    var hex = HexFormat.of();
    MessageDigest sha256;
    try { sha256 = MessageDigest.getInstance("SHA-256"); }
    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    sha256.update((byte) 0);
    sha256.update(publication.revisionId().toString().getBytes(StandardCharsets.US_ASCII));
    byte[] root = sha256.digest(publication.publicationSetId().toString().getBytes(StandardCharsets.US_ASCII));
    for (String siblingHash : proof.siblings()) {
      byte[] sibling = hex.parseHex(siblingHash);
      boolean rootFirst = Arrays.compareUnsigned(root, sibling) <= 0;
      sha256.update((byte) 1);
      sha256.update(rootFirst ? root : sibling);
      root = sha256.digest(rootFirst ? sibling : root);
    }
    return hex.formatHex(root).equals(context.catalogHash());
  }

  private Term publishedTerm(Publication publication) {
    String type = publication.artifactType();
    var release = new Release(publication.publicationSetId().toString(), publication.revisionId().toString(),
        publication.rdfHash() == null ? publication.contentHash() : publication.rdfHash(), null);
    if (!Set.of("PROPERTY", "RELATIONSHIP").contains(type))
      return new Term(publication.semanticId(), type, Set.of(), ClassExpressions.NONE, ClassExpressions.NONE, release);
    Model model;
    if (publication.rdfHash() != null) {
      var snapshot = db.sql("""
          select content_bytes,media_type from ouf_sem.revision_rdf_snapshot
          where revision_id=:revision and content_hash=:hash
          """).param("revision", publication.revisionId()).param("hash", publication.rdfHash()).query().singleRow();
      model = new PublishedRdfSnapshot().verifiedModel((byte[]) snapshot.get("content_bytes"),
          (String) snapshot.get("media_type"), publication.rdfHash());
    } else {
      String definition = db.sql("select definition_json::text from ouf_sem.artifact_revision where revision_id=:revision")
          .param("revision", publication.revisionId()).query(String.class).single();
      model = rdf.nativeView(publication.semanticId(), type, null, null, readTree(definition));
    }
    try { return TableOntology.assertedTerm(model, publication.semanticId(), type, release); }
    finally { model.close(); }
  }

  private Instant now() {
    return db.sql("select clock_timestamp()").query((rs,n) -> rs.getObject(1, OffsetDateTime.class).toInstant()).single();
  }

  private String hash(String payload) {
    return db.sql("select encode(public.digest(convert_to(cast(:payload as jsonb)::text,'UTF8'),'sha256'),'hex')")
        .param("payload", payload).query(String.class).single();
  }
  private String encode(Object value) {
    try { return json.writeValueAsString(value); }
    catch (JsonProcessingException e) { throw new IllegalStateException("SEM_ASSESS_SERIALIZATION_FAILED", e); }
  }
  private com.fasterxml.jackson.databind.JsonNode readTree(String value) {
    try { return json.readTree(value); }
    catch (JsonProcessingException e) { throw new IllegalStateException("SEM_ASSESS_EVIDENCE_INVALID", e); }
  }
  private Binding decode(String value) {
    try { return json.readValue(value, Binding.class); }
    catch (JsonProcessingException e) { throw new IllegalStateException("SEM_ASSESS_EVIDENCE_INVALID", e); }
  }
  private static GovernanceService.Conflict stale() { return new GovernanceService.Conflict(STALE); }
}
