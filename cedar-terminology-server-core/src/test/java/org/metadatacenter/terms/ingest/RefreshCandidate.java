package org.metadatacenter.terms.ingest;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Stands in for the ingest module's worker in CandidateRunner tests. The core module does not depend
 * on the ingest module, so this class is the only one by that name on the core test classpath. The
 * acronym argument selects the answer; arguments follow CandidateRunner's command line.
 */
public final class RefreshCandidate {
  static final String HASH = "c".repeat(64);
  static final String APPROVAL = "d".repeat(64);

  private RefreshCandidate() {}

  public static void main(String[] args) throws Exception {
    Path root = Path.of(args[1]);
    String acronym = args[2];
    String provider = args[4];
    String operation = args[6];
    if (operation.equals("activate")) {
      Files.writeString(Path.of(args[0]).resolveSibling("activated"), args[7] + "\t" + args[8]);
      return;
    }
    if (provider.equals("bioportal") && System.getenv("CEDAR_BIOPORTAL_API_KEY") == null) System.exit(4);
    if (!provider.equals("bioportal") && System.getenv("CEDAR_BIOPORTAL_API_KEY") != null) System.exit(5);
    switch (acronym) {
      // The real worker prints version, status, detail and approval, and names the candidate by its approval.
      case "READY" -> answer(root, APPROVAL, "Ready", "", APPROVAL);
      case "REVIEW" -> answer(root, "e".repeat(64), "Review", "Labels changed", "");
      case "SAME" -> System.out.println(String.join("\t", HASH, "Current", "Unchanged", ""));
      case "ODD" -> System.out.println(String.join("\t", HASH, "Pending", "Queued", ""));
      case "SHORT" -> System.out.println("not a worker answer");
      default -> System.exit(3);
    }
  }

  private static void answer(Path root, String candidate, String status, String detail, String approval)
      throws Exception {
    Files.createDirectory(root.resolve(candidate));
    System.out.println(String.join("\t", HASH, status, detail, approval));
  }
}
