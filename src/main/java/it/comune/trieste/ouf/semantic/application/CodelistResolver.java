package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.time.*;
import java.util.regex.Pattern;

/** Pure occurrence resolution. The caller supplies dates and pairs from the same occurrence. */
final class CodelistResolver {
  record Outcome(String iri, String reason) {
    boolean ambiguous() {
      return "AMBIGUOUS_CODE".equals(reason) || "NORMALIZATION_COLLISION".equals(reason);
    }
  }
  private record Candidate(String raw, JsonNode concept) {}
  private final Map<String,List<Candidate>> lookup = new HashMap<>();
  private final JsonNode match, validity, normalization;
  private final boolean local;
  private static final Pattern SPACES = Pattern.compile("[\\x09-\\x0d ]+");
  private static final Pattern DIGITS = Pattern.compile("[0-9]+");

  CodelistResolver(JsonNode rule, JsonNode artifact, JsonNode localMap) {
    match = rule.path("match");
    validity = rule.path("validity");
    interval(validity);
    normalization = rule.path("normalization");
    local = "LOCAL_MAP".equals(match.path("criterion").textValue());
    var concepts = index(artifact.path("concepts"), "iri");
    require(artifact.path("complete").asBoolean() && artifact.path("normalizerVersion").asInt() == 1
        && artifact.path("conceptCount").asLong() == concepts.size() && !concepts.isEmpty(), "INDEX_INCOMPLETE");
    String branch = rule.path("branchIri").asText(artifact.path("schemeIri").asText());
    for (var c : concepts.values()) {
      interval(c.path("validity"));
      if (!local && strings(c.path("branches")).contains(branch))
        for (var notation : c.path("notations")) add(notation.asText(), c);
    }
    if (local) {
      require(localMap != null && hash(localMap).equals(match.path("localMapHash").asText())
          && !localMap.path("authority").asText().isBlank(), "LOCAL_MAP_PIN");
      for (String key : List.of("schemeIri","edition","revisionId"))
        require(artifact.path(key).equals(localMap.path(key)), "LOCAL_MAP_PIN");
      for (var entry : localMap.path("entries")) {
        var c = concepts.get(entry.path("concept").textValue());
        require(c != null && strings(c.path("branches")).contains(branch), "LOCAL_MAP_CONCEPT");
        add(entry.path("code").asText(), c);
      }
    }
  }

  private void add(String raw, JsonNode concept) {
    String key = normalize(raw);
    if (key != null) lookup.computeIfAbsent(key, k -> new ArrayList<>()).add(new Candidate(raw, concept));
  }

  private String normalize(String value) {
    String spaces = normalization.path("spaces").asText("PRESERVE");
    if (!spaces.equals("PRESERVE")) {
      int start = 0, end = value.length();
      while (start < end && space(value.charAt(start))) start++;
      while (end > start && space(value.charAt(end - 1))) end--;
      value = value.substring(start, end);
      if (spaces.equals("COLLAPSE_ASCII")) value = SPACES.matcher(value).replaceAll(" ");
    }
    String mode = normalization.path("case").asText("PRESERVE");
    if (!mode.equals("PRESERVE")) {
      var chars = value.toCharArray();
      for (int i = 0; i < chars.length; i++) {
        char c = chars[i];
        if (mode.equals("UPPER_ASCII") && c >= 'a' && c <= 'z') chars[i] -= 32;
        if (mode.equals("LOWER_ASCII") && c >= 'A' && c <= 'Z') chars[i] += 32;
      }
      value = new String(chars);
    }
    String zeros = normalization.path("leadingZeros").asText("PRESERVE");
    if (zeros.equals("PRESERVE")) return value;
    if (!DIGITS.matcher(value).matches()) return null;
    // Use a compact key even for very large declared widths. Never truncate longer codes.
    int first = 0;
    while (first + 1 < value.length() && value.charAt(first) == '0') first++;
    if (zeros.equals("STRIP")) return value.substring(first);
    return Math.max(value.length(), normalization.path("width").asLong()) + ":" + value.substring(first);
  }

  private static boolean space(char c) { return c == 32 || c >= 9 && c <= 13; }

  static void interval(JsonNode v) {
    try {
      LocalDate from = v.hasNonNull("from") ? LocalDate.parse(v.get("from").asText()) : null;
      LocalDate until = v.hasNonNull("until") ? LocalDate.parse(v.get("until").asText()) : null;
      if (v.has("date")) LocalDate.parse(v.get("date").asText());
      require(from == null || until == null || from.isBefore(until), "INVALID_INTERVAL");
    } catch (DateTimeException invalid) { throw new IllegalArgumentException("INVALID_INTERVAL"); }
  }

  private static int period(JsonNode interval, String date) {
    if (interval.hasNonNull("from") && date.compareTo(interval.get("from").asText()) < 0) return -1;
    return interval.hasNonNull("until") && date.compareTo(interval.get("until").asText()) >= 0 ? 1 : 0;
  }

  private static Outcome miss(String reason) { return new Outcome(null, reason); }

  Outcome resolve(JsonNode observation) {
    String date = validity.path("date").asText(observation.path("referenceDate").textValue());
    if (date == null) return miss("REFERENCE_DATE_MISSING");
    try { LocalDate.parse(date); }
    catch (DateTimeException invalid) { return miss("REFERENCE_DATE_INVALID"); }
    if (period(validity, date) != 0) return miss("RULE_OUT_OF_PERIOD");
    String code = normalize(observation.path("original").asText());
    if (code == null) return miss("INVALID_CODE_FORMAT");
    var hits = lookup.get(code);
    if (hits == null) return miss(local ? "LOCAL_MAPPING_MISSING" : "CODE_NOT_FOUND");
    boolean level = false, future = false, current = false;
    String description = observation.path("description").textValue();
    var iris = new HashSet<String>();
    var notations = new HashSet<String>();
    for (var hit : hits) {
      var c = hit.concept();
      if (match.has("level") && !strings(c.path("levels")).contains(match.get("level").asText())) continue;
      level = true;
      int when = period(c.path("validity"), date);
      future |= when < 0;
      if (when != 0) continue;
      current = true;
      if (match.has("descriptionField")) {
        if (description == null) return miss("DESCRIPTION_MISSING");
        boolean agrees = false;
        for (var label : c.path("labels"))
          if (match.get("language").asText().equalsIgnoreCase(label.path("language").asText())
              && description.equals(label.path("text").textValue())) agrees = true;
        if (!agrees) continue;
      }
      iris.add(c.get("iri").asText());
      notations.add(hit.raw());
    }
    if (!level) return miss("LEVEL_MISMATCH");
    if (!current) return miss(future ? "CONCEPT_NOT_YET_VALID" : "CONCEPT_EXPIRED");
    if (iris.isEmpty()) return miss("DESCRIPTION_MISMATCH");
    if (iris.size() == 1) return new Outcome(iris.iterator().next(), null);
    return miss(notations.size() > 1 ? "NORMALIZATION_COLLISION" : "AMBIGUOUS_CODE");
  }
}
