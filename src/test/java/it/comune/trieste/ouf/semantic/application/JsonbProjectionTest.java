package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/** Audit untyped JDBC reads at the source, including rows serialized to byte[] before MVC. */
class JsonbProjectionTest {
  @Test void noUnauditedDriverValues() throws Exception {
    var compiler = ToolProvider.getSystemJavaCompiler();
    var reads = new TreeMap<String,List<String>>();
    var json = jsonbColumns();
    try (var files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
         var paths = Files.walk(Path.of("src/main/java"))) {
      var sources = files.getJavaFileObjectsFromPaths(paths.filter(p -> p.toString().endsWith(".java")).toList());
      var task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null, sources);
      for (var unit : task.parse()) {
        String owner = Path.of(unit.getSourceFile().toUri()).getFileName().toString().replace(".java", "");
        new TreePathScanner<Void, String>() {
          @Override public Void visitMethod(MethodTree method, String ignored) {
            return super.visitMethod(method, method.getName().toString());
          }

          @Override public Void visitMethodInvocation(MethodInvocationTree call, String method) {
            if (call.getMethodSelect() instanceof MemberSelectTree select && raw(select, call.getArguments())) {
              var parent = getCurrentPath().getParentPath().getLeaf();
              if (!(parent instanceof MethodInvocationTree wrapper
                  && wrapper.getMethodSelect().toString().equals("JsonbRows.decode")
                  && wrapper.getArguments().contains(call))) {
                var fields = json.matcher(call.toString()).results()
                    .map(m -> m.group().toLowerCase(Locale.ROOT).replaceFirst("^select\\s+", "")).toList();
                String signature = method + (fields.isEmpty() ? "" : "[" + String.join(",", fields) + "]");
                reads.computeIfAbsent(owner, k -> new ArrayList<>()).add(signature);
              }
            }
            return super.visitMethodInvocation(call, method);
          }
        }.scan(unit, owner);
      }
    }
    var expected = new TreeMap<String,List<String>>();
    AUDITED.lines().forEach(line -> {
      var parts = List.of(line.split(" "));
      expected.put(parts.getFirst(), parts.subList(1, parts.size()).stream().sorted().toList());
    });
    reads.values().forEach(Collections::sort);
    assertThat(reads).containsExactlyInAnyOrderEntriesOf(expected);
  }

  private static boolean raw(MemberSelectTree select, List<? extends ExpressionTree> args) {
    return switch (select.getIdentifier().toString()) {
      case "singleRow", "listOfRows", "optionalRow", "queryForMap", "listOfValues", "singleValue", "optionalValue", "singleColumn", "optionalColumn", "listOfColumns" -> true;
      case "queryForList" -> args.stream().noneMatch(a -> Set.of("String.class", "Long.class", "byte[].class").contains(a.toString()));
      case "query", "queryForObject" -> args.stream().anyMatch(a -> Set.of("Object.class", "Map.class", "PGobject.class").contains(a.toString()));
      case "getObject" -> args.size() == 1;
      default -> false;
    };
  }

  // Match DDL from Flyway rather than maintaining a second list of column names.
  private static Pattern jsonbColumns() throws Exception {
    var ddl = Pattern.compile("(?is)\\b(?:create|alter)\\s+table\\s+[^;]+");
    var column = Pattern.compile("(?i)\\b(\\w+)\\s+jsonb\\b");
    var names = new TreeSet<String>();
    try (var files = Files.list(Path.of("src/main/resources/db/migration"))) {
      for (var file : files.filter(p -> p.toString().endsWith(".sql")).toList()) {
        var tables = ddl.matcher(Files.readString(file));
        while (tables.find()) {
          var fields = column.matcher(tables.group());
          while (fields.find()) names.add(fields.group(1));
        }
      }
    }
    assertThat(names).contains("replacement_refs", "match_reasons", "definition_json");
    return Pattern.compile("(?i)\\b(?:" + String.join("|", names)
        + ")\\b(?:::text|->>|->|#>>)?|(?:select\\s+|\\.)\\*");
  }

  // Closed inventory of remaining untyped calls. Each token is one call (including
  // duplicates), with jsonb references, casts and wildcards from its query in brackets.
  // These select scalars, explicitly parsed text, or private job/lock state. A new
  // untyped read, even with indirect SQL, must pass through JsonbRows.decode.
  private static final String AUDITED = """
      ArtifactService create create get[*]
      CandidateAdoptionService adopt reference reference[detail_json->>,definition_json,definition_json->]
      ChangeGovernanceService getNotice
      DiscoveryAssessmentService publishedTerm
      DiscoveryFrame progress progress
      DiscoveryJobService existing[provider_policy::text] providerStatus request status[detail_json->>,detail_json->,provider_policy->>,provider_policy->]
      DiscoveryRecovery admission claim[provider_policy,provider_policy,provider_policy,.*] expireLocked expireOne lockScope next[.*,provider_policy,provider_policy,provider_policy,provider_policy->>,provider_policy,provider_policy,provider_policy->,provider_policy,provider_policy->] retireOne[.*] terminalOne[.*]
      DiscoveryService adopt executeOne
      GovernanceService card card card card[label_json::text,label_json,description_json::text,description_json,definition_json::text,definition_json] decide
      JobDiscoveryTraffic acquire
      ProposalCommandService execute[result_json::text] lockDraft[label_json::text,description_json::text,definition_json::text] receipt[result_json::text,result_json->>,result_json] review
      ProposalObservation current[label_json::text,description_json::text,definition_json::text]
      ReferenceBatchService compact
      ReviewBatchCard project project project
      ReviewBatchGovernance card card card decide[label_json::text,description_json::text,definition_json::text] decide[*] decide[*] isBatch response response[submitted_content->>,submitted_content->>]
      ReviewBatchObservation items items items items items items read
      ReviewBatchService collect[label_json::text,description_json::text,definition_json::text] collect submit submit[*] submit
      SemanticReadService resolve resolve resolve search
      ValidationService validation
      """;
}
