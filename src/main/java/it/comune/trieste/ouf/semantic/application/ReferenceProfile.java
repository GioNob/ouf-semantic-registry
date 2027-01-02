package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ReferenceDefinitionV1.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.text.Normalizer;
import java.util.*;

/** UDP Mode semantics for checking configured equivalences, without resolving any objects. */
record ReferenceProfile(String id, List<Mode> modes, Map<Integer,Map<String,String>> aliases, Set<Integer> context) {
  private static void require(boolean valid, String reason) {
    if (!valid) throw new Invalid(PROFILE,reason);
  }

  static ReferenceProfile parse(JsonNode p) {
    var id = p.path("id").asText("");
    require(p.size()==5 && p.path("id").isTextual() && id.matches("[a-z][a-z0-9_-]{0,31}") && p.path("precise").isBoolean(),
        "Verifica identificativo, campi e indicatore di precisione del profilo.");
    var modes = new ArrayList<Mode>();
    var raw = p.path("modes");
    require(raw.isArray() && raw.size()>=1 && raw.size()<=16,"Indica da 1 a 16 modi in ordine.");
    for (var mode : raw) {
      try { modes.add(Mode.valueOf(mode.asText(""))); }
      catch (IllegalArgumentException e) { throw new Invalid(PROFILE,"Modo di confronto sconosciuto."); }
    }
    var context = new LinkedHashSet<Integer>();
    require(p.path("context").isArray(),"Indica gli indici di contesto.");
    int last = -1;
    for (var index : p.get("context")) {
      int i = index(index,modes.size());
      require(i>last,"Gli indici di contesto devono essere distinti e crescenti.");
      context.add(i);
      last = i;
    }
    var aliases = new HashMap<Integer,Map<String,String>>();
    require(p.path("aliases").isArray() && p.get("aliases").size()<=256,"Indica al massimo 256 equivalenze.");
    for (var alias : p.get("aliases")) {
      require(alias.size()==3,"Verifica i campi delle equivalenze.");
      int i = index(alias.path("component"),modes.size());
      var map = aliases.computeIfAbsent(i, ignored -> new HashMap<>());
      var from = token(alias.path("from"),modes.get(i));
      var to = token(alias.path("to"),modes.get(i));
      var previous = map.putIfAbsent(from,to);
      require(previous==null || previous.equals(to),"Equivalenze incompatibili per lo stesso componente.");
    }
    for (var map : aliases.values()) {
      var done = new HashSet<String>();
      for (String start : map.keySet()) {
        var path = new HashSet<String>();
        for (String key=start; key!=null && !done.contains(key); key=map.get(key))
          require(path.add(key),"Le equivalenze formano un ciclo.");
        done.addAll(path);
      }
    }
    return new ReferenceProfile(id,modes,aliases,context);
  }

  private static int index(JsonNode n, int size) {
    require(n.isIntegralNumber() && n.canConvertToInt() && n.intValue()>=0 && n.intValue()<size,
        "L'indice deve indicare un componente del profilo.");
    return n.intValue();
  }

  private static String token(JsonNode node, Mode mode) {
    String value = node.textValue();
    require(value!=null && value.codePointCount(0,value.length())<=64 && value.indexOf(0)<0
        && Normalizer.isNormalized(value,Normalizer.Form.NFC),"Equivalenza non valida. Usa testo NFC di 1–64 caratteri.");
    String token = mode.apply(value,Map.of());
    require(!token.isEmpty() && (mode!=Mode.nome || !token.contains(" ")),
        "Ogni equivalenza deve riferirsi a un solo token non vuoto.");
    return token;
  }

  Optional<List<String>> key(List<String> values) {
    if (values.size()!=modes.size()) return Optional.empty();
    var result = new ArrayList<String>();
    for (int i=0;i<values.size();i++) {
      if (values.get(i)==null) return Optional.empty();
      var part = modes.get(i).apply(values.get(i), aliases.getOrDefault(i,Map.of()));
      if (part.isEmpty()) return Optional.empty();
      result.add(part);
    }
    return Optional.of(List.copyOf(result));
  }

  enum Mode {
    identico, normalizzato, nome;

    private static boolean space(int c) {
      return Character.isWhitespace(c) || Character.isSpaceChar(c) || c==0x85;
    }

    private static boolean punctuation(int c) {
      return switch(Character.getType(c)) {
        case Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
            Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
            Character.OTHER_PUNCTUATION -> true;
        default -> false;
      };
    }

    // Same class-zero boundary as UDP, including marks outside the Mn category.
    private static boolean combining(int c) {
      int type = Character.getType(c);
      return (type==Character.NON_SPACING_MARK || type==Character.COMBINING_SPACING_MARK)
          && !Normalizer.isNormalized("\u0345"+Character.toString(c)+"\u0334",Normalizer.Form.NFD);
    }

    String apply(String value, Map<String,String> aliases) {
      int first=0, end=value.length();
      while (first<end && space(value.charAt(first))) first++;
      while (end>first && space(value.charAt(end-1))) end--;
      String trimmed = value.substring(first,end);
      if (this==identico) return aliases.getOrDefault(trimmed,trimmed);
      var text = new StringBuilder();
      Normalizer.normalize(trimmed.toUpperCase(Locale.ROOT),Normalizer.Form.NFD).codePoints().forEach(c -> {
        if (combining(c)) return;
        if (this==nome) text.appendCodePoint(space(c) || punctuation(c) ? ' ' : c);
        else if (!space(c) && ".-/".indexOf(c)<0) text.appendCodePoint(c);
      });
      String canonical = text.toString();
      if (this!=nome) return aliases.getOrDefault(canonical,canonical);
      var words = canonical.strip().split(" +");
      Arrays.setAll(words,i -> aliases.getOrDefault(words[i],words[i]));
      Arrays.sort(words,(a,b) -> Arrays.compare(a.codePoints().toArray(),b.codePoints().toArray()));
      return String.join(" ",words);
    }
  }
}
