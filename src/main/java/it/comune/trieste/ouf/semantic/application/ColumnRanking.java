package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ColumnIndex.*;
import static it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import it.comune.trieste.ouf.semantic.application.ColumnLexicon.*;
import it.comune.trieste.ouf.semantic.application.TableDiscovery.DataType;
import java.util.*;

/** D187-v1. Only the traversal is shared between intents. No decision or receipt is issued. */
final class ColumnRanking {
  private static final double THRESHOLD = .55;
  private static final int WINDOW = 1500; // .15 on the published score scale
  private static final int MAX_EVALUATIONS = 24000;
  private static final Comparator<Hit> ORDER = Comparator.comparingInt(Hit::score).reversed()
      .thenComparingInt(h -> h.path().size()).thenComparing(h -> String.join("\0",h.path()));
  /** The classes left behind, each also as the link that left it declares it. A closed path has no texts and goes no further. */
  private record Path(Node node, List<Edge> steps, int extra, Set<String> left, boolean closed) {
    Set<String> here(String root) { return steps.isEmpty() ? Set.of(root) : steps.getLast().targets(); }

    Set<String> leaving(Edge edge, Set<String> here) {
      var classes = new HashSet<>(left);
      classes.addAll(here);
      for (var group : edge.link().domains()) for (var c : group) if (node.kin().contains(c)) classes.add(c);
      return classes;
    }
  }
  private record Fit(boolean compatible, String reader, boolean address) {}
  private record Candidate(Leaf leaf, Match match, Fit fit, Role role, Role declared, double penalty) {
    boolean offered(boolean named) {
      if (!named && leaf.distance()>=Integer.MAX_VALUE-1) return false;
      return match.touched() || named && leaf.identification()!=null;
    }
  }
  /** The share of the title that a text explains decides how much of its worth remains. */
  private record Worth(double direct, double identity, double silent, double penalty) {
    double bound() { return Math.max(direct,identity-silent)-penalty; }
    double score(double coverage) { return Math.max(coverage*direct,coverage*identity-silent)-penalty; }
  }
  private final Intent intent;
  private final ColumnIndex index;
  private final Title title;
  /** What the shape of the values suggests: words are the name of an object, numbers are its code. */
  private final Role preferred;
  private final Node root;
  private final Map<Node,List<Candidate>> candidates = new IdentityHashMap<>();
  private final Map<Term,Match> matches = new IdentityHashMap<>(), own = new IdentityHashMap<>();
  // Texts and vocabularies are ranked apart. Neither may push the other kind out of the proposals.
  private final List<Hit> texts = new ArrayList<>(), vocabularies = new ArrayList<>();
  /** For a title that asks for a code or a name, the best one of the row itself that is read as it is written. The key
   * of a row can be nothing else, so objects further away, however well they fit, never push it out of the proposals. */
  private Hit rowText;
  /** The code or the name that comes after the other one of the same object. */
  private final Map<List<String>,List<String>> follows = new HashMap<>();
  private int evaluations;
  private boolean truncated;

  private final boolean includeTermDetails;

  private ColumnRanking(ColumnIndex index, Node root, Intent intent, boolean includeTermDetails) {
    this.includeTermDetails = includeTermDetails;
    this.index = index;
    this.root = root;
    this.intent = intent;
    title = index.lexicon.new Title(intent.title());
    preferred = switch (intent.shape()) {
      case TEXT -> Role.NAME;
      case INTEGER, CODE -> Role.IDENTIFIER;
      case DATE, UNCERTAIN -> null;
    };
  }

  static Response search(ColumnIndex index, Request request, int maxPaths) {
    Node root = index.nodes.get(Set.of(request.rowClassRef()));
    if (root == null) throw invalid();
    var all = request.intents().stream().map(i -> new ColumnRanking(index,root,i,request.includeTermDetails())).toList();
    var rankings = all.stream().filter(r -> r.intent.type() != DataType.GEOMETRY).toList();
    var paths = new ArrayList<Path>();
    var possible = new IdentityHashMap<Node,List<Edge>>();
    var direct = new Path(root,List.of(),0,Set.of(),false);
    for (var ranking : all) if (ranking.intent.type() == DataType.GEOMETRY) ranking.geometry(direct);
    if (!rankings.isEmpty()) paths.add(direct);
    boolean complete = true;
    // Breadth first, lexical edge order. A path never comes back to a class: the way back through an inverse
    // only finds the object it left, and a receipt that names a class twice cannot be read.
    for (int i=0; i<paths.size(); i++) {
      var path = paths.get(i);
      for (var ranking : rankings) if (!ranking.truncated) ranking.consider(path);
      if (!complete || path.closed || path.steps.size() == request.maxDepth()) continue;
      var here = path.here(request.rowClassRef());
      // At depth >= 2 an unnamed destination costs at least .60. Even a perfect
      // lexical match cannot reach .55. Keep every prefix for longer paths.
      var edges = path.steps.size()>=1 && path.steps.size()+1==request.maxDepth()
          ? possible.computeIfAbsent(path.node,n -> n.edges().stream()
              .filter(e -> rankings.stream().anyMatch(r -> r.named(e))).toList())
          : path.node.edges();
      for (var edge : edges) {
        if (!Collections.disjoint(edge.targets(),path.left)) continue;
        // Nor does it take the same link twice: a receipt that repeats a term cannot be read either.
        if (path.steps.stream().anyMatch(s -> s.link().iri().equals(edge.link().iri()))) continue;
        // From an object to another of its class only the vocabulary is an answer: its receipt ends at the link.
        boolean closed = !Collections.disjoint(edge.targets(),here);
        if (closed && !edge.link().vocabulary()) continue;
        int extra = Math.min(3,path.extra+edge.extra());
        if (path.steps.size()+1==request.maxDepth() && !path.steps.isEmpty()) {
          boolean possibleHit = false;
          for (var ranking : rankings) {
            if (!ranking.truncated && ranking.promising(1-.04*request.maxDepth()-.08*extra)
                && ranking.named(edge)) { possibleHit = true; break; }
          }
          if (!possibleHit) continue;
        }
        if (paths.size() == maxPaths) { complete = false; break; }
        var steps = new ArrayList<>(path.steps);
        steps.add(edge);
        paths.add(new Path(index.nodes.get(edge.targets()),List.copyOf(steps),extra,path.leaving(edge,here),closed));
      }
    }
    var results = new ArrayList<Result>();
    for (var ranking : all) {
      boolean searched = complete || ranking.intent.type() == DataType.GEOMETRY;
      results.add(ranking.result(searched && !ranking.truncated,request.limitPerIntent()));
    }
    boolean geometry = all.size() != rankings.size();
    return new Response(CONTRACT,geometry ? GEOMETRY_VERSION : VERSION,request.publicationSetId(),List.copyOf(results));
  }

  private Result result(boolean complete,int limit) {
    int best = vocabularies.isEmpty() ? 0 : vocabularies.getFirst().score();
    if (!texts.isEmpty()) best = Math.max(best,texts.getFirst().score());
    int first = best;
    // A vocabulary slightly above the texts of its own link must not shorten their window.
    var all = shaped(java.util.stream.Stream.concat(vocabularies.stream().filter(h -> h.score() >= first-WINDOW),
        texts.stream().filter(h -> h.score() >= texts.getFirst().score()-WINDOW)).sorted(ORDER).toList());
    if (rowText!=null && !all.contains(rowText)) all.add(rowText);
    // The values decide between the two kinds, so the best of each stays among the proposals.
    var kept = new LinkedHashSet<Hit>();
    all.stream().limit(1).forEach(kept::add);
    for (var kind : List.of(vocabularies,texts)) all.stream().filter(kind::contains).findFirst().ifPresent(kept::add);
    if (rowText!=null) kept.add(rowText);
    kept.addAll(all);
    var shown = new HashSet<>(kept.stream().limit(limit).toList());
    var chosen = new ArrayList<>(all.stream().filter(shown::contains).toList());
    // The published order is that of the scores: one point apart is enough.
    for (int i=1; i<chosen.size(); i++) {
      Hit before = chosen.get(i-1), hit = chosen.get(i);
      if (hit.score() > before.score()) hit = scored(hit,before.score());
      if (ORDER.compare(before,hit) > 0) hit = scored(hit,before.score()-1);
      chosen.set(i,hit);
    }
    chosen.replaceAll(new Differences(index.terms,intent.languages(),List.copyOf(chosen))::shown);
    String state = !complete ? "INCOMPLETE" : chosen.isEmpty() ? "NONE" : "PROPOSALS";
    return new Result(intent.id(),state,all.size()>limit,complete,List.copyOf(chosen));
  }

  private ArrayList<Hit> shaped(List<Hit> hits) {
    var shaped = new ArrayList<>(hits);
    for (var hit : hits) {
      var before = follows.get(hit.path());
      int place = shaped.indexOf(hit);
      for (int i=place+1; i<shaped.size(); i++)
        if (shaped.get(i).path().equals(before)) { shaped.add(place,shaped.remove(i)); break; }
    }
    return shaped;
  }

  private static Hit scored(Hit hit, int score) {
    return new Hit(hit.semanticId(),hit.semanticVersion(),hit.revisionId(),hit.path(),hit.label(),score,
        hit.reasons(),hit.reader(),hit.unit(),hit.vocabularyRef());
  }

  private static DataType expected(String range) {
    return switch (range) {
      case CsvReaderProofs.XSD+"int", CsvReaderProofs.XSD+"nonNegativeInteger",
           CsvReaderProofs.XSD+"long", CsvReaderProofs.XSD+"short" -> DataType.INTEGER;
      case CsvReaderProofs.XSD+"float", CsvReaderProofs.XSD+"double" -> DataType.DECIMAL;
      default -> AssessmentRules.literalType(range);
    };
  }

  private Fit fit(Term p) {
    var actual = switch (intent.shape()) {
      case INTEGER -> DataType.INTEGER;
      case CODE -> DataType.STRING;
      case DATE -> DataType.DATE;
      case UNCERTAIN, TEXT -> intent.type()==DataType.STRING ? DataType.UNKNOWN : intent.type();
    };
    var match = fit(p,actual);
    // Choose one representation for the entire conjunction, never one per clause.
    if (match==null && intent.type()==DataType.STRING && (actual==DataType.INTEGER || actual==DataType.DATE))
      return fit(p,DataType.STRING);
    return match;
  }

  private Fit fit(Term p, DataType actual) {
    boolean proven = actual!=DataType.UNKNOWN && p.kind()==Kind.LITERAL;
    if (proven) for (var alternatives : p.ranges()) {
      boolean compatible = false, unknown = false;
      for (String range : alternatives) {
        var type = expected(range);
        if (type==DataType.UNKNOWN) unknown = true;
        else if (AssessmentRules.acceptsLiteral(actual,type)
            && !(range.equals(CsvReaderProofs.XSD+"int") && intent.outsideInt())) compatible = true;
      }
      if (!compatible && !unknown) return null;
      proven &= compatible;
    }
    String reader = "IDENTITY";
    if (proven && actual!=DataType.STRING && intent.type()==DataType.STRING) {
      String id = intent.reader();
      String member = CsvReaderProofs.member(id,p.ranges());
      if (member!=null && !(member.equals(CsvReaderProofs.XSD+"int") && intent.outsideInt())) reader = id;
      // The assessment would read text here, so a union promises nothing without its reader.
      else if (p.ranges().stream().anyMatch(alternatives -> alternatives.size()>1)) proven = false;
    }
    // Accepted, but as any text would be: the values say nothing in favour of an address.
    boolean address = intent.type()==DataType.STRING && "IDENTITY".equals(reader) && p.ranges().stream().anyMatch(r ->
        AssessmentRules.textAsUri(DataType.STRING,r) && r.stream().noneMatch(x ->
            AssessmentRules.expectedLiteral(DataType.STRING,x,true)==DataType.STRING));
    return new Fit(proven,reader,address);
  }

  private List<Candidate> candidates(Node node) {
    var help = new HashSet<>(root.words());
    help.addAll(node.words());
    var result = new ArrayList<Candidate>();
    var specifics = EnumSet.noneOf(Role.class);
    for (Leaf leaf : node.leaves()) {
      var p = leaf.property();
      if (index.lexicon.generics.role(p.iri()) != null) continue;
      var fit = fit(p);
      if (fit==null) continue;
      var role = index.lexicon.role(p.iri());
      if (leaf.identification()!=null) {
        if (role==null) specifics.addAll(EnumSet.allOf(Role.class));
        else specifics.add(role);
      }
      var match = title.best(p.forms(),help);
      if (match.touched() || leaf.identification()!=null)
        result.add(new Candidate(leaf,match,fit,role,index.lexicon.declared(p.iri()),0));
    }
    for (Leaf leaf : node.leaves()) {
      var p = leaf.property();
      Role role = index.lexicon.generics.role(p.iri());
      if (role==null) continue;
      var fit = fit(p);
      if (fit!=null) result.add(new Candidate(leaf,title.best(p.forms(),help),fit,role,role,specifics.contains(role) ? .20 : .02));
    }
    // Generic leaves are scored in a second pass but ties use the entire IRI sequence.
    result.sort(Comparator.comparing(c -> c.leaf.property().iri()));
    return result;
  }

  private Match match(Term term) {
    return matches.computeIfAbsent(term,t -> title.best(t.forms(),Set.of()));
  }

  /** A title does not repeat what the row is: on a row "station", "type" alone means the type of station. */
  private Match match(Term term, boolean first) {
    return first ? own.computeIfAbsent(term,t -> title.best(t.forms(),root.words())) : match(term);
  }

  private static void merge(Map<Integer,Double> into, Match match) {
    match.used().forEach((i,m) -> into.merge(i,m,Math::max));
  }

  private boolean named(Edge edge) {
    if (match(edge.link()).fraction()>=.4) return true;
    for (var c : index.nodes.get(edge.targets()).classes()) if (match(c).fraction()>=.4) return true;
    return false;
  }

  private boolean promising(double score) { return competitive(texts,score) || competitive(vocabularies,score); }

  // We need at most five hits of a kind and the witness for hasMore. Breadth-first
  // traversal visits equal-score ties in their final (length, IRI) order.
  private static boolean competitive(List<Hit> hits, double score) {
    if (score < THRESHOLD) return false;
    long points = Math.round(score*10000);
    if (!hits.isEmpty() && points < hits.getFirst().score()-WINDOW) return false;
    return hits.size()<6 || points > hits.get(5).score();
  }

  private static void keep(List<Hit> hits, Hit hit) {
    hits.add(hit);
    hits.sort(ORDER);
    if (hits.size()>6) hits.removeLast();
  }

  /** The same destination reached from the row without the first links, when the title says nothing of them. */
  private boolean detour(Path path) {
    for (int i=0; i+1<path.steps.size(); i++) {
      var step = path.steps.get(i);
      if (match(step.link()).touched()) return false;
      for (var c : index.nodes.get(step.targets()).classes()) if (match(c).touched()) return false;
      if (root.edges().contains(path.steps.get(i+1))) return true;
    }
    return false;
  }

  /** The destination itself, when an active vocabulary lists its instances. Codes and names identify the entries:
   * a title that asks for them asks for the entry. A link the title barely names is worth no more than its best
   * text, and equal scores put the shorter path first. Only the values can tell whether the column uses that vocabulary. */
  private void consider(Path path, Map<Integer,Double> used, double fraction, double cost, List<String> reasons) {
    if (intent.type()!=DataType.STRING || intent.shape()==Shape.DATE || !competitive(vocabularies,1-cost)) return;
    if (++evaluations > MAX_EVALUATIONS) { truncated=true; return; }
    boolean named = fraction>=.4;
    double identity = named ? .3+.7*fraction : 0;
    double best = title.coverage(used,null)*identity;
    for (var candidate : candidates.computeIfAbsent(path.node,this::candidates)) if (candidate.role!=null) {
      var explained = new HashMap<>(used);
      merge(explained,candidate.match);
      double direct = candidate.match.touched() ? .3+.7*candidate.match.fraction() : 0;
      best = Math.max(best,title.coverage(explained,candidate.role)*Math.max(identity,direct)
          -(named ? 0 : candidate.penalty));
    }
    if (competitive(vocabularies,best-cost))
      keep(vocabularies,hit(path,path.steps.getLast().link(),false,best-cost,reasons,"IDENTITY"));
  }

  private Worth worth(Candidate candidate, boolean named, boolean row, double fraction, double cost) {
    var leaf = candidate.leaf;
    double penalty = cost + candidate.penalty;
    if (candidate.role!=null && intent.shape()!=Shape.UNCERTAIN && intent.shape()!=Shape.TEXT
        && !(candidate.role==Role.IDENTIFIER && preferred==Role.IDENTIFIER)) penalty += .12;
    return new Worth(candidate.match.touched() ? .3+.7*candidate.match.fraction() : 0,
        named && leaf.identification()!=null ? .3+.7*(row ? 1 : fraction) : 0,
        candidate.penalty>0 ? 0 : .20*candidate.match.silent()+.03*leaf.distance(),penalty);
  }

  private double coverage(Candidate candidate, Map<Integer,Double> used) {
    var explained = new HashMap<>(used);
    merge(explained,candidate.match);
    return title.coverage(explained,candidate.role);
  }

  // A GIS declaration refers to the row itself, even if its title looks like a code.
  private void geometry(Path path) {
    for (var leaf : root.leaves()) {
      var term = leaf.property();
      if (index.lexicon.generics.role(term.iri()) != null || index.lexicon.declared(term.iri()) != null
          || !RowGeometry.compatible(term.ranges())) continue;
      if (++evaluations > MAX_EVALUATIONS) { truncated = true; return; }
      var match = match(term);
      var reasons = match.touched() ? List.of("PROPERTY_LABEL","TYPE_COMPATIBLE") : List.of("TYPE_COMPATIBLE");
      keep(texts,hit(path,term,true,.8 + .2 * match.fraction(),reasons,RowGeometry.READER));
    }
  }

  private void consider(Path path) {
    if (path.steps.size()>=2 && !named(path.steps.getLast())) return;
    if (detour(path)) return;
    if (!promising(1-.04*path.steps.size()-.08*path.extra)) return;
    boolean row = path.steps.isEmpty();
    var used = new HashMap<Integer,Double>();
    boolean link = false, category = false, abbreviated = false;
    double fraction = 0;
    for (var step : path.steps) {
      var m = match(step.link(),step==path.steps.getFirst());
      if (m.touched()) {
        link = true;
        merge(used,m);
        abbreviated |= m.abbreviated();
        if (step==path.steps.getLast()) fraction = Math.max(fraction,m.fraction());
      }
    }
    for (int i=0; i<=path.steps.size(); i++) {
      var node = i==0 ? root : index.nodes.get(path.steps.get(i-1).targets());
      for (var term : node.classes()) {
        var m = match(term,i==1);
        if (!m.touched()) continue;
        category = true;
        merge(used,m);
        abbreviated |= m.abbreviated();
        if (node==path.node) fraction = Math.max(fraction,m.fraction());
      }
    }
    boolean named = row || fraction >= .4;
    int depth = path.steps.size();
    double cost = (named ? .04*depth : .12*(4*depth-3)) + .08*path.extra;
    if (cost > 1-THRESHOLD) return;
    if (!row && fraction > 0 && path.steps.getLast().link().vocabulary()) {
      var reasons = new ArrayList<String>();
      if (link) reasons.add("LINK_LABEL");
      if (category) reasons.add("CLASS_LABEL");
      if (abbreviated) reasons.add("ABBREVIATION");
      if (intent.shape()==Shape.CODE) reasons.add("CODE_SHAPE");
      consider(path,used,fraction,cost,reasons);
      if (truncated) return;
    }
    if (path.closed) return;
    var here = candidates.computeIfAbsent(path.node,this::candidates);
    // The declared code and name of the same object: the shape of the values decides which comes first, unless
    // the title says more of the other one. The first takes the place of the second, which follows it.
    Candidate first = null;
    double level = 0, most = 0;
    for (var c : here) if (preferred!=null && c.declared==preferred && c.offered(named)) {
      double score = worth(c,named,row,fraction,cost).score(coverage(c,used));
      if (score>=THRESHOLD && (first==null || score>level)) { first = c; level = score; }
    }
    if (first!=null) most = coverage(first,used);
    for (var c : here) if (first!=null && c.declared!=null && c.declared!=preferred && c.offered(named)) {
      double coverage = coverage(c,used);
      if (coverage>most) continue;
      level = Math.max(level,worth(c,named,row,fraction,cost).score(coverage));
      follows.put(iris(path,c.leaf.property()),iris(path,first.leaf.property()));
    }
    for (var candidate : here) {
      var leaf = candidate.leaf;
      var p = leaf.property();
      if (!candidate.offered(named)) continue;
      var worth = worth(candidate,named,row,fraction,cost);
      double raised = candidate==first ? level : 0;
      boolean key = row && title.asks(candidate.role, used) && candidate.fit.reader.equals("IDENTITY");
      double least = rowText==null ? THRESHOLD : rowText.score()/10000d;
      double bound = Math.max(raised,worth.bound());
      if (!competitive(texts,bound) && !(key && bound>=least)) continue;
      if (++evaluations > MAX_EVALUATIONS) { truncated=true; return; }
      double score = Math.max(raised,worth.score(coverage(candidate,used)));
      boolean wins = competitive(texts,score);
      if (!wins && !(key && score>=least)) continue;
      var reasons = new ArrayList<String>();
      if (candidate.match.touched()) reasons.add("PROPERTY_LABEL");
      if (link) reasons.add("LINK_LABEL");
      if (category) reasons.add("CLASS_LABEL");
      if (leaf.identification()!=null && named) reasons.add(leaf.identification());
      if (abbreviated || candidate.match.abbreviated()) reasons.add("ABBREVIATION");
      if (intent.shape()==Shape.CODE) reasons.add("CODE_SHAPE");
      if (candidate.fit.address && reasons.size()<6) reasons.add("TEXT_SHAPE");
      if (candidate.fit.compatible && reasons.size()<6) reasons.add("TYPE_COMPATIBLE");
      var hit = hit(path,p,true,score,reasons,candidate.fit.reader);
      if (wins) keep(texts,hit);
      if (key && (rowText==null || ORDER.compare(hit,rowText)<0)) rowText = hit;
    }
  }

  private static List<Term> steps(Path path, Term leaf) {
    var steps = new ArrayList<Term>();
    for (var step : path.steps) steps.add(step.link());
    if (leaf!=null) steps.add(leaf);
    return steps;
  }

  private static List<String> iris(Path path, Term leaf) { return steps(path,leaf).stream().map(Term::iri).toList(); }

  private Hit hit(Path path, Term p, boolean leaf, double score, List<String> reasons, String reader) {
    var steps = steps(path,leaf ? p : null);
    String label = String.join(" → ",steps.stream().map(t -> t.label(intent.languages())).toList())
        .replaceAll("[\\p{Cc}\\s]+"," ").strip();
    return new Hit(p.iri(),p.version(),p.revision(),steps.stream().map(Term::iri).toList(),clip(label,90),
        (int)Math.round(score*10000),List.copyOf(reasons),reader,
        includeTermDetails ? p.meaning().unit() : null,includeTermDetails ? p.meaning().vocabularyRef() : null);
  }

  private static String clip(String text, int size) {
    return text.codePointCount(0,text.length()) <= size ? text : text.substring(0,text.offsetByCodePoints(0,size-1))+"…";
  }

  /** Proposals of one column that read the same also show the first thing their ontologies declare differently. */
  private record Differences(Map<String,Term> terms, List<String> languages, List<Hit> hits) {
    Hit shown(Hit hit) {
      var others = hits.stream().filter(h -> h!=hit && h.label().equals(hit.label())).toList();
      if (others.isEmpty()) return hit;
      String difference = clip(difference(hit,others),44);
      return new Hit(hit.semanticId(),hit.semanticVersion(),hit.revisionId(),hit.path(),
          clip(hit.label(),87-difference.codePointCount(0,difference.length()))+" ("+difference+")",
          hit.score(),hit.reasons(),hit.reader(),hit.unit(),hit.vocabularyRef());
    }

    private String difference(Hit hit, List<Hit> others) {
      List<java.util.function.Function<Term,String>> aspects = List.of(
          t -> String.join(", ",new TreeSet<>(t.meaning().names())), t -> t.meaning().comment(),
          t -> names(t.ranges()), t -> names(t.domains()));
      for (var aspect : aspects) for (int i=hit.path().size()-1; i>=0; i--) {
        int at = i;
        String own = aspect.apply(terms.get(hit.path().get(i)));
        var theirs = others.stream().filter(h -> h.path().size()>at).map(h -> aspect.apply(terms.get(h.path().get(at)))).toList();
        if (theirs.size()<others.size() || theirs.contains(own)) continue;
        String difference = readable(own,theirs);
        if (!difference.isEmpty()) return difference;
      }
      return local(hit.semanticId());
    }

    /** A long text starts from the first word that differs. A technical name is refused by the caller. */
    private static String readable(String own, List<String> theirs) {
      var words = List.of(own.split("\\s+"));
      int same = 0;
      while (same < words.size()-1) {
        String prefix = String.join(" ",words.subList(0,same+1))+" ";
        if (theirs.stream().noneMatch(t -> t.startsWith(prefix))) break;
        same++;
      }
      return (same==0 ? "" : "…")+String.join(" ",words.subList(same,words.size()).stream()
          .filter(w -> !w.contains("://") && !w.toLowerCase(Locale.ROOT).startsWith("urn:")).toList()).replaceAll("\\p{Cc}","").strip();
    }

    private String names(List<Set<String>> declared) {
      return String.join(", ",declared.stream().flatMap(Set::stream).distinct().sorted()
          .map(iri -> terms.containsKey(iri) ? terms.get(iri).label(languages) : local(iri)).toList());
    }

    private static String local(String iri) { return iri.replaceFirst(".*[/#:](?=.)",""); }
  }
}
