package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.icu.lang.UCharacter;
import com.ibm.icu.text.Normalizer2;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.function.Predicate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PublishedBatchSearch {
  public static final String CONTRACT = "ouf.semantic.published-batch.v1";
  public enum ArtifactType { PROPERTY, CLASS, DATATYPE }
  public record Filter(ArtifactType type, String namespace, String domain, String range) {
    boolean hasContext() { return namespace != null || domain != null || range != null; }
    // PostgreSQL identifiers cannot contain NUL. Such opaque filters have no possible match.
    boolean representable() {
      return java.util.stream.Stream.of(namespace, domain, range).filter(Objects::nonNull)
          .noneMatch(value -> value.indexOf(0) >= 0);
    }
  }
  public record Intent(String id, String term, List<String> languages, Filter filter) {}
  public record Hit(String semanticId, String semanticVersion, UUID revisionId, UUID publicationSetId,
                    int score, List<String> reasons) {}
  public enum State { MATCH, AMBIGUOUS, NONE }
  public record Result(String intentId, State state, boolean hasMore, List<Hit> hits) {}
  public record Response(String contract, List<Result> results) {}

  private static final java.util.regex.Pattern LANGUAGE =
      java.util.regex.Pattern.compile("[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8}){0,3}");
  public static boolean isLanguage(String value) {
    return value != null && LANGUAGE.matcher(value).matches();
  }

  private static final Normalizer2 NFC = Normalizer2.getNFCInstance();
  public static String normalize(String value) {
    String folded = NFC.normalize(UCharacter.foldCase(NFC.normalize(value), true));
    var out = new StringBuilder();
    boolean space = false;
    for (int pos = 0; pos < folded.length();) {
      int cp = folded.codePointAt(pos);
      pos += Character.charCount(cp);
      if (UCharacter.isUWhiteSpace(cp)) {
        space = !out.isEmpty();
      } else {
        if (space) out.append(' ');
        out.appendCodePoint(cp);
        space = false;
      }
    }
    return out.toString();
  }

  static final String SQL = sql(false, false);
  private static final String PINNED = sql(true, false);
  private static final String LIVE = sql(false, true);
  private static final String LIVE_PINNED = sql(true, true);
  private static String sql(boolean pinned, boolean live) {
    String joins = SemanticReadService.searchJoins(pinned);
    if (live) joins += PublishedReferences.JOIN;
    return """
      select f.idx, pin.*, evidence.score, evidence.preference
      from jsonb_array_elements(cast(? as jsonb)) with ordinality f(data,idx)
      cross join lateral (select convert_to(f.data->>'term','UTF8') as term, f.data->'filter' as filter) q
      cross join lateral (
        select distinct on (t.revision_id) t.revision_id,
               case when k.kind='LOCAL' then 95 when t.term=q.term then 100 else 60 end as score,
               l.preference
        from jsonb_array_elements_text(f.data->'languages') with ordinality l(language,preference)
        -- 0xff sorts after every valid UTF-8 suffix. LOCAL uses a closed singleton range.
        cross join lateral (values ('LABEL',q.term || decode('ff','hex')), ('LOCAL',q.term)) k(kind,upper_bound)
        cross join lateral (
          select revision_id, term from ouf_sem.revision_batch_term
          where artifact_type=q.filter->>'type' and language=l.language and kind=k.kind
            and term between q.term and k.upper_bound
          offset 0
        ) t
        order by t.revision_id,score desc,l.preference
      ) evidence
      cross join lateral (
        select a.artifact_id,a.semantic_id,r.semantic_version,r.revision_id,p.publication_set_id%s
        %s
        where r.revision_id=evidence.revision_id and r.lifecycle_status='ACTIVE' and %s
          and a.artifact_type=q.filter->>'type'
          and (q.filter->>'namespace' is null or a.namespace=q.filter->>'namespace')
          %s
        offset 0
      ) pin
      """.formatted(live ? ",a.artifact_type,r.definition_json definition"+PublishedReferences.FIELDS : "",
          joins, SemanticReadService.CURRENT_PUBLISHED, live ? "" : """
          and (q.filter->>'domain' is null or %s)
          and (q.filter->>'range' is null or %s)
          """.formatted(SemanticReadService.referenceFilter("DOMAIN","q.filter->>'domain'"),
              SemanticReadService.referenceFilter("RANGE","q.filter->>'range'")));
  }

  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final boolean live;
  private final TableOntology discovery;
  private final RowModelCatalog catalog;
  public PublishedBatchSearch(JdbcTemplate db, ObjectMapper json) {
    this(db, json, false, Optional.empty(), Optional.empty());
  }
  @org.springframework.beans.factory.annotation.Autowired
  PublishedBatchSearch(JdbcTemplate db, ObjectMapper json,
      @org.springframework.beans.factory.annotation.Value("${ouf.semantic.row-model.live-catalog:false}") boolean live,
      Optional<TableOntology> discovery, Optional<RowModelCatalog> catalog) {
    this.live = live;
    this.discovery = discovery.orElse(null);
    this.catalog = catalog.orElse(null);
    this.db = db;
    this.json = json;
  }

  @Transactional(readOnly=true)
  public Response search(List<Intent> intents, int limit, Predicate<UUID> visible) {
    return search(intents, limit, visible, null);
  }

  @Transactional(readOnly=true)
  public Response search(List<Intent> intents, int limit, Predicate<UUID> visible, UUID publicationSet) {
    var ordered = intents.stream().map(intent -> new Ranking(intent, limit)).toList();
    // PostgreSQL text cannot contain NUL, so these intents can only return NONE.
    var byIndex = ordered.stream().filter(r -> r.intent.filter().representable()
        && r.intent.term().indexOf(0) < 0).toList();
    boolean expand = live && byIndex.stream().map(r -> r.intent.filter()).anyMatch(f -> f.domain()!=null || f.range()!=null);
    var refs = expand ? new PublishedReferences(catalog, discovery, publicationSet, json) : null;
    try {
      String arguments = json.writeValueAsString(byIndex.stream().map(r -> r.intent).toList());
      db.query(connection -> {
        var sql = publicationSet == null ? (expand ? LIVE : SQL) : (expand ? LIVE_PINNED : PINNED);
        var query = connection.prepareStatement(sql);
        query.setString(1, arguments);
        if (publicationSet != null) query.setObject(2, publicationSet);
        query.setFetchSize(expand ? 16 : 128);
        return query;
      }, (RowCallbackHandler) row -> {
        if (visible.test(row.getObject("artifact_id", UUID.class)))
          byIndex.get(row.getInt("idx") - 1).consider(row, refs);
      });
    } catch (JsonProcessingException impossible) {
      throw new IllegalStateException(impossible);
    }
    if (expand) refs.checkCurrent();
    return new Response(CONTRACT, ordered.stream().map(Ranking::result).toList());
  }

  private record Ranked(Hit hit, int language, int domainDistance, int rangeDistance, byte[] sortKey) {}
  private static final Comparator<Ranked> ORDER = Comparator
      .comparingInt((Ranked r) -> r.hit.score()).reversed()
      .thenComparingInt(Ranked::domainDistance)
      .thenComparingInt(Ranked::rangeDistance)
      .thenComparingInt(Ranked::language)
      .thenComparing(Ranked::sortKey, Arrays::compareUnsigned)
      .thenComparing(r -> r.hit.revisionId().toString());

  private static final class Ranking {
    final Intent intent;
    final int limit;
    final List<Ranked> best = new ArrayList<>();
    String strong;
    boolean ambiguous;
    boolean more;
    Ranking(Intent intent, int limit) { this.intent = intent; this.limit = limit; }

    void consider(ResultSet row, PublishedReferences refs) throws SQLException {
      // CURRENT_PUBLISHED and the unique publication member select the revision before ranking.
      // V1 also accepts opaque semantic IDs. Invalid evidence never counts towards ambiguity.
      String id = row.getString("semantic_id"), version = row.getString("semantic_version");
      var revision = row.getObject("revision_id",UUID.class);
      if (!boundedText(id,2048) || id.isBlank() || !CatalogTerm.validVersion(revision,version)) {
        CatalogTerm.exclude(revision,"SEM_TERM_IDENTITY_INVALID");
        return;
      }
      var filter = intent.filter();
      AssessmentRules.Match match;
      try {
        match = refs == null ? AssessmentRules.Match.UNFILTERED : refs.match(row,filter.domain(),filter.range());
      } catch (RuntimeException failure) {
        CatalogTerm.malformed(revision,failure);
        return;
      }
      if (match == null) return;
      int score = row.getInt("score"), language = row.getInt("preference");
      if (score >= 95) {
        if (strong == null) strong = id;
        else if (!strong.equals(id)) ambiguous = true;
      }
      String evidence = switch (score) {
        case 100 -> "EXACT_LABEL";
        case 95 -> "EXACT_LOCAL_NAME";
        default -> "LABEL_PREFIX";
      };
      var reasons = intent.filter().hasContext() ? List.of(evidence,"PREFERRED_LANGUAGE","CONTEXT_MATCH")
          : List.of(evidence,"PREFERRED_LANGUAGE");
      var hit = new Hit(id, version, revision,
          row.getObject("publication_set_id",UUID.class), score, reasons);
      var ranked = new Ranked(hit,language,match.domain(),match.range(),id.getBytes(StandardCharsets.UTF_8));
      for (int i=0; i<best.size(); i++) {
        var prior = best.get(i);
        if (!id.equals(prior.hit.semanticId())) continue;
        if (ORDER.compare(prior,ranked)<=0) return;
        best.remove(i);
        break;
      }
      int position = Collections.binarySearch(best, ranked, ORDER);
      best.add(-position - 1, ranked);
      if (best.size() > limit) { best.removeLast(); more = true; }
    }

    Result result() {
      var state = best.isEmpty() ? State.NONE : strong != null && !ambiguous ? State.MATCH : State.AMBIGUOUS;
      return new Result(intent.id(),state,more,best.stream().map(Ranked::hit).toList());
    }
  }

  public static boolean boundedText(String text,int max) {
    return text != null && !text.isEmpty() && text.codePointCount(0,text.length()) <= max
        && StandardCharsets.UTF_8.newEncoder().canEncode(text);
  }
}
