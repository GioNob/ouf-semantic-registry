package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.text.Normalizer;
import java.util.Set;

final class DiscoveryStopWords {
  static final Set<String> WORDS = Set.of(
      "a","ad","ai","agli","al","all","alla","alle","allo","anche","che","con","d","da","dai","dagli",
      "dal","dall","dalla","dalle","dallo","dei","degli","del","dell","della","delle","dello","di",
      "e","ed","fra","gli","i","il","l","la","le","lo","nei","negli","nel","nell","nella","nelle","nello",
      "o","od","per","su","sul","sull","sulla","sulle","sullo","tra","un","una","uno",
      "an","and","are","as","at","be","by","for","from","in","is","it","of","on","or","s",
      "that","the","this","to","was","were","with");
  private static final Set<String> METALANGUAGE = Set.of(
      "classe","classi","class","classes","proprietà","proprieta","property","properties",
      "concetto","concetti","concept","concepts","ontologia","ontologie","ontology","ontologies",
      "ontopia","vocabolario","vocabolari","vocabulary","vocabularies","rappresentare","represent",
      "modellare","model","schema","schemas");

  static boolean ignored(String word) {
    return WORDS.contains(word) || metalinguistic(word);
  }

  static boolean metalinguistic(String word) {
    return METALANGUAGE.contains(Normalizer.normalize(word,Normalizer.Form.NFC));
  }

  private DiscoveryStopWords() {}
}
