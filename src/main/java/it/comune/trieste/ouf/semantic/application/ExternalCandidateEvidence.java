package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.Term;
import it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService.CandidateEvidence;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import java.util.*;
import org.apache.jena.vocabulary.*;

/** The primary assertion selected at discovery. No inference, dereferencing or mirror substitution. */
record ExternalCandidateEvidence(Term term,String originHash) {
  static final int LABEL_LIMIT=90;
  record Display(String label,String definition,String providerName) {}

  // Only the primary, digest-checked subject may supply human-facing text.
  static Display display(CandidateEvidence candidate,byte[] content,String providerName) {
    var model=new PublishedRdfSnapshot().verifiedModel(content,candidate.mediaType(),candidate.contentHash());
    try {
      var subject=model.getResource(candidate.iri());
      var label=it.comune.trieste.ouf.semantic.domain.ItalianTermLabel.select(subject,candidate.type());
      var descriptions=CandidateAdoptionService.descriptions(subject);
      if(label==null)label=subject.listProperties(RDFS.label).toList().stream()
          .map(org.apache.jena.rdf.model.Statement::getObject).filter(n->n.isLiteral())
          .map(n->n.asLiteral()).filter(l->l.getLanguage().isEmpty() || "en".equalsIgnoreCase(l.getLanguage()))
          .map(l->l.getLexicalForm().strip()).filter(s->!s.isBlank()).sorted().findFirst().orElse(null);
      return new Display(text(label,LABEL_LIMIT),text(descriptions.getOrDefault("it",
          descriptions.getOrDefault("en",descriptions.get("und"))),300),text(providerName,128));
    } finally { model.close(); }
  }

  private static String text(String value,int limit) {
    if(value==null || value.isBlank() || value.codePointCount(0,value.length())>limit
        || value.codePoints().anyMatch(c->Character.isISOControl(c) || Character.getType(c)==Character.FORMAT
            || Character.getType(c)==Character.SURROGATE))throw new SecurityException();
    return value;
  }
  static ExternalCandidateEvidence read(DiscoveryService sources,CandidateEvidence candidate,
      JsonNode policy,JsonNode provenance,String name,String trust,byte[] content,byte[] ontology){
    if(sources==null || !sources.configurationDigest().equals(policy.path("frameDigest").textValue())
        || !policy.path("frameGeneration").isIntegralNumber()
        || sources.requireActiveFrame()!=policy.path("frameGeneration").longValue()
        || !policy.path("admittedProviderIds").isArray()
        || java.util.stream.StreamSupport.stream(policy.path("admittedProviderIds").spliterator(),false)
            .noneMatch(id->candidate.provider().equals(id.textValue()))
        || !sources.admitsExternal(candidate.provider(),name,trust,candidate.iri()))return null;
    var doc=policy.path("discoveryContext");
    if(context(policy)==null)return null;
    var term=verify(candidate,content,ontology,provenance,name,trust);
    if(term==null)return null;
    var basis=List.of(doc,policy.get("frameDigest"),policy.get("frameGeneration"),provenance);
    return new ExternalCandidateEvidence(term,RowModelJson.hash(RowModelJson.JSON.valueToTree(basis)));
  }

  static Context context(JsonNode policy){
    var doc=policy.path("discoveryContext");
    if(!doc.isObject() || !RowModelJson.hash(doc).equals(policy.path("residualHash").textValue()))return null;
    Context context=RowModelJson.JSON.convertValue(doc,Context.class);
    if(context==null || context.origin()==null || !RowModelJson.canonical(doc).equals(RowModelJson.canonical(RowModelJson.JSON.valueToTree(context)))
        || !it.comune.trieste.ouf.semantic.adapters.discovery.MeaningTerms.eligible(context,3))return null;
    return context;
  }

  static Term verify(CandidateEvidence candidate,byte[] content,byte[] ontology,JsonNode provenance,
      String name,String trust){
    if(!"PROPERTY".equals(candidate.type()) || !candidate.iri().equals(candidate.sourceRef())
        || DiscoverySourcePolicy.mirrorId(candidate.provider()) || name==null || trust==null
        || !provenance.isArray() || (ontology==null)!=(candidate.companionHash()==null))return null;
    var primary=Map.of("providerId",candidate.provider(),"providerName",name,"providerTrust",trust,
        "sourceLocation",candidate.sourceRef(),"rdfSha256",candidate.contentHash());
    if(!provenance.path(0).equals(RowModelJson.JSON.valueToTree(primary)))return null;
    var model=new PublishedRdfSnapshot().verifiedModel(content,candidate.mediaType(),candidate.contentHash());
    try {
      var subject=model.getResource(candidate.iri());
      if(model.listSubjects().filterDrop(subject::equals).hasNext()
          || !subject.hasProperty(RDF.type,OWL.DatatypeProperty) || subject.hasProperty(RDF.type,OWL.ObjectProperty)
          || subject.hasProperty(RDF.type,OWL.Class) || subject.hasProperty(RDF.type,RDFS.Class))return null;
      var release=new TableOntology.Release("external:"+candidate.provider()+":"+candidate.contentHash(),
          candidate.sourceRef(),candidate.contentHash(),candidate.companionHash());
      // Read constraints before joining optional ontology metadata. It cannot supply missing assertions.
      var term=TableOntology.assertedTerm(model,candidate.iri(),candidate.type(),release);
      if(!TableOntology.Vocabularies.ANY.equals(term.vocabularies())
          || CandidateAdoptionService.metadata(subject,ontology,candidate.companionHash()).publisher()==null)return null;
      return term;
    }finally{model.close();}
  }
}
