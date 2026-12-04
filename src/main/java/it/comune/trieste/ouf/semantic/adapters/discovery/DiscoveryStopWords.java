package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.util.Set;

final class DiscoveryStopWords {
  static final Set<String> WORDS = Set.of(
      "a","ad","ai","agli","al","all","alla","alle","allo","anche","che","con","d","da","dai","dagli",
      "dal","dall","dalla","dalle","dallo","dei","degli","del","dell","della","delle","dello","di",
      "e","ed","fra","gli","i","il","l","la","le","lo","nei","negli","nel","nell","nella","nelle","nello",
      "o","od","per","su","sul","sull","sulla","sulle","sullo","tra","un","una","uno",
      "an","and","are","as","at","be","by","for","from","in","is","it","of","on","or","s",
      "that","the","this","to","was","were","with");

  private DiscoveryStopWords() {}
}
