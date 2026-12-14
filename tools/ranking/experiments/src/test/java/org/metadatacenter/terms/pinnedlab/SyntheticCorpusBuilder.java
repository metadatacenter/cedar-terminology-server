package org.metadatacenter.terms.pinnedlab;

import org.metadatacenter.terms.store.CatalogStore;
import org.metadatacenter.terms.store.SnapshotStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Deterministic synthetic ontology snapshot and catalog generator using CEDAR's real
 * {@link SnapshotStore} and {@link CatalogStore} schemas. No live data or external files are read.
 */
public final class SyntheticCorpusBuilder {

  public static final String OBO_BASE = "http://purl.obolibrary.org/obo/SYNONT_";
  public static final String THESAURUS_BASE = "http://example.org/xml/owl/EVS/Thesaurus.owl#C";

  public record SnapshotSpec(
      String name,
      int conceptCount,
      long seed,
      String iriBase,
      boolean preferredOnly,
      boolean includeEdgeCases,
      boolean dropLabelTable
  ) {}

  public record BuiltSnapshot(
      SnapshotSpec spec,
      Path file,
      String versionId,
      long conceptCount,
      int labelCount,
      long fileBytes
  ) {}

  public record TwoReleaseCatalog(
      Path rootDir,
      Path catalogFile,
      String acronym,
      String v1Id,
      Path v1File,
      String v2Id,
      Path v2File,
      String altAuthorityAcronym,
      String altVersionId,
      Path altFile
  ) {}

  // Biomedical vocabulary pools chosen to mimic realistic OBO/NCIT/MESH character & word distributions.
  private static final String[] ADJECTIVES = {
      "acute", "chronic", "primary", "secondary", "malignant", "benign", "cellular", "vascular",
      "epithelial", "cardiac", "pulmonary", "hepatic", "renal", "neural", "dermal", "lymphoid",
      "myeloid", "stromal", "endothelial", "metabolic", "hereditary", "congenital", "autoimmune",
      "inflammatory", "infectious", "ischemic", "neoplastic", "invasive", "focal", "diffuse",
      "proximal", "distal", "anterior", "posterior", "superior", "inferior", "bilateral", "central",
      "peripheral", "systemic", "alveolar", "bronchial", "cortical", "medullary", "synovial",
      "articular", "muscular", "skeletal", "cutaneous", "mucosal", "serous", "fibrous", "adipose",
      "hematopoietic", "embryonic", "fetal", "neonatal", "pediatric", "adult", "juvenile", "senile",
      "atypical", "classic", "variant", "mixed", "pure", "complex", "simple", "recurrent", "refractory",
      "quiescent", "reactive", "toxic", "viral", "bacterial", "fungal", "parasitic", "zoonotic"
  };

  private static final String[] NOUNS = {
      "cell", "tissue", "organ", "gland", "vessel", "artery", "vein", "nerve", "muscle", "bone",
      "cartilage", "ligament", "tendon", "membrane", "epithelium", "endothelium", "duct", "lobe",
      "node", "follicle", "sinus", "cavity", "tract", "system", "pathway", "receptor", "enzyme",
      "protein", "peptide", "gene", "allele", "locus", "chromosome", "ribosome", "mitochondrion",
      "nucleus", "cytoplasm", "vesicle", "granule", "matrix", "fiber", "filament", "tubule",
      "disease", "disorder", "syndrome", "carcinoma", "sarcoma", "lymphoma", "leukemia", "melanoma",
      "adenoma", "glioma", "fibroma", "asthma", "diabetes", "anemia", "edema", "ulcer", "lesion",
      "cyst", "polyp", "nodule", "plaque", "thrombus", "embolus", "infarct", "hemorrhage", "necrosis",
      "assay", "measurement", "marker", "biomarker", "panel", "specimen", "biopsy", "culture",
      "extract", "solution", "buffer", "reagent", "compound", "acid", "ester", "oxide", "salt",
      "ion", "isotope", "radical", "polymer", "lipid", "steroid", "hormone", "cytokine", "antibody"
  };

  private static final String[] SHORT_MODIFIERS = {
      "A", "B", "C", "D", "E", "G", "H", "I", "K", "L", "M", "N", "O", "P", "Q", "R", "S", "T", "V", "X", "Z",
      "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "12", "21", "99",
      "I", "II", "IV", "CD", "IL", "Ig", "pH", "p5", "Ca", "Fe", "Na", "Zn", "Mg", "Cu", "Co",
      "in", "of", "by", "to", "on", "at", "or", "ce", "ab", "cd-4", "il-2", "b-12", "t-1", "co-2"
  };

  private static final String[] QUALIFIERS = {
      "type", "stage", "grade", "class", "form", "subtype", "variant", "lineage", "region", "zone",
      "layer", "segment", "branch", "root", "stem", "body", "head", "tail", "wall", "apex", "base",
      "surface", "margin", "border", "junction", "complex", "unit", "domain", "motif", "site", "chain"
  };

  private static final String[] FRENCH_SYNONYMS = {
      "cellule", "célula", "réseau", "maladie", "tissu", "coeur", "poumon", "foie", "rein", "sang",
      "état", "étude", "élément", "épithélial", "œdème", "système", "voie", "gène", "protéine"
  };

  private static final String[] UNICODE_TOKENS = {
      "α", "β", "γ", "δ", "μg", "μm", "σημείο", "κύτταρο", "細胞", "組織", "疾患", "日本語",
      "über", "größer", "straße", "É", "é", "Étoile", "étoile", "🧬", "🧬a", "a🧬", "𝟙", "𝕏"
  };

  private static final String[] SYN_PROPS = {
      "skos:altLabel", "oboInOwl:hasExactSynonym", "oboInOwl:hasRelatedSynonym",
      "oboInOwl:hasNarrowSynonym", "oboInOwl:hasBroadSynonym", "skos:hiddenLabel"
  };

  private SyntheticCorpusBuilder() {}

  /**
   * Builds a deterministic synthetic snapshot at {@code outputFile} using real {@link SnapshotStore}
   * schema tables and direct bulk batch inserts for bounded build speed.
   */
  public static BuiltSnapshot buildSnapshot(Path outputFile, SnapshotSpec spec) throws SQLException, IOException {
    Files.createDirectories(outputFile.toAbsolutePath().getParent());
    Files.deleteIfExists(outputFile);

    try (SnapshotStore init = SnapshotStore.openFile(outputFile.toString())) {
      init.initSchema();
    }

    Random rng = new Random(spec.seed());
    int n = spec.conceptCount();
    int edgeCaseCount = spec.includeEdgeCases() ? 55 : 0;
    int generatedCount = Math.max(0, n - edgeCaseCount);

    try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + outputFile)) {
      try (Statement st = db.createStatement()) {
        st.execute("PRAGMA synchronous = OFF");
        st.execute("PRAGMA journal_mode = MEMORY");
        st.execute("PRAGMA temp_store = MEMORY");
      }
      db.setAutoCommit(false);

      List<String> iris = new ArrayList<>(n);
      List<String> labels = new ArrayList<>(n);

      try (PreparedStatement insConcept = db.prepareStatement(
               "INSERT OR IGNORE INTO concept (id, iri, pref_label, obsolete, replaced_by) VALUES (?, ?, ?, ?, ?)");
           PreparedStatement insLabel = db.prepareStatement(
               "INSERT OR IGNORE INTO label (concept_id, property, lang, value) VALUES (?, ?, ?, ?)");
           PreparedStatement insDef = db.prepareStatement(
               "INSERT OR IGNORE INTO definition (concept_id, property, lang, value) VALUES (?, ?, ?, ?)");
           PreparedStatement insEdge = db.prepareStatement(
               "INSERT OR IGNORE INTO edge (child_id, parent_id, source_pred) VALUES (?, ?, ?)")) {

        int nextId = 1;

        // 1. Add deterministic edge-case concepts first (when requested) so every fixture exercises them.
        if (spec.includeEdgeCases()) {
          nextId = insertEdgeCaseConcepts(spec, insConcept, insLabel, insDef, insEdge, iris, labels, nextId);
        }

        // 2. Generate scalable realistic concepts with hierarchical DAG structure.
        // Layout: roots (first ~1% or min 8), upper branches (~19%), leaves (~80%).
        int genStartId = nextId;
        int rootPool = Math.max(8, Math.min(64, generatedCount / 100));
        int branchPool = Math.max(rootPool + 1, generatedCount / 5);

        for (int i = 0; i < generatedCount; i++) {
          int id = nextId++;
          String iri = spec.iriBase() + String.format("%07d", i + 1);
          boolean obsolete = (i >= rootPool) && (rng.nextInt(20) == 0); // ~5% obsolete
          String replacedBy = obsolete && i > rootPool ? spec.iriBase() + String.format("%07d", rng.nextInt(rootPool) + 1) : null;

          String prefLabel = generateLabel(rng, i);
          iris.add(iri);
          labels.add(prefLabel);

          insConcept.setInt(1, id);
          insConcept.setString(2, iri);
          insConcept.setString(3, prefLabel);
          insConcept.setInt(4, obsolete ? 1 : 0);
          insConcept.setString(5, replacedBy);
          insConcept.addBatch();

          if (!spec.dropLabelTable()) {
            // Always capture pref_label as rdfs:label
            if (prefLabel != null && !prefLabel.isEmpty()) {
              insLabel.setInt(1, id);
              insLabel.setString(2, "rdfs:label");
              insLabel.setString(3, "en");
              insLabel.setString(4, prefLabel);
              insLabel.addBatch();
            }
            if (!spec.preferredOnly()) {
              int synCount = 1 + rng.nextInt(2); // 1 or 2 additional labels/synonyms per concept
              for (int s = 0; s < synCount; s++) {
                String synProp = SYN_PROPS[rng.nextInt(SYN_PROPS.length)];
                String lang;
                String synVal;
                int kindRoll = rng.nextInt(100);
                if (kindRoll < 6) {
                  lang = "fr";
                  synVal = FRENCH_SYNONYMS[rng.nextInt(FRENCH_SYNONYMS.length)] + " "
                      + ADJECTIVES[rng.nextInt(ADJECTIVES.length)];
                } else if (kindRoll < 9) {
                  lang = "";
                  synVal = UNICODE_TOKENS[rng.nextInt(UNICODE_TOKENS.length)] + " "
                      + NOUNS[rng.nextInt(NOUNS.length)];
                } else if (kindRoll < 14) {
                  lang = "en";
                  synVal = SHORT_MODIFIERS[rng.nextInt(SHORT_MODIFIERS.length)] + " "
                      + NOUNS[rng.nextInt(NOUNS.length)];
                } else {
                  lang = "en";
                  synVal = generateSynonym(rng, i, s);
                }
                insLabel.setInt(1, id);
                insLabel.setString(2, synProp);
                insLabel.setString(3, lang);
                insLabel.setString(4, synVal);
                insLabel.addBatch();
              }
            }
          }

          if (i % 4 == 0) {
            insDef.setInt(1, id);
            insDef.setString(2, "IAO:0000115");
            insDef.setString(3, "en");
            insDef.setString(4, "Synthetic definition for " + (prefLabel == null ? iri : prefLabel) + " (#" + i + ").");
            insDef.addBatch();
          }

          // Hierarchy edges: bounded depth 1..4 so transitive closure stays compact and fast to materialize.
          if (i >= rootPool) {
            int parentOffset;
            if (i < branchPool) {
              // Level 1 or 2 branch under a root or earlier shallow branch
              if (i < rootPool + (branchPool - rootPool) / 3) {
                parentOffset = rng.nextInt(rootPool);
              } else {
                int upperMax = Math.min(i, rootPool + (branchPool - rootPool) / 3);
                parentOffset = rootPool + rng.nextInt(Math.max(1, upperMax - rootPool));
              }
            } else {
              // Leaf under a branch node
              parentOffset = rng.nextInt(branchPool);
            }
            insEdge.setInt(1, id);
            insEdge.setInt(2, genStartId + parentOffset);
            insEdge.setString(3, "rdfs:subClassOf");
            insEdge.addBatch();

            // ~3% multi-parent DAG edges
            if (branchPool > rootPool + 2 && rng.nextInt(33) == 0) {
              int secondParent = rng.nextInt(Math.min(i, branchPool));
              if (secondParent != parentOffset) {
                insEdge.setInt(1, id);
                insEdge.setInt(2, genStartId + secondParent);
                insEdge.setString(3, "rdfs:subClassOf");
                insEdge.addBatch();
              }
            }
          }

          if ((i & 4095) == 4095) {
            insConcept.executeBatch();
            insLabel.executeBatch();
            insDef.executeBatch();
            insEdge.executeBatch();
          }
        }

        insConcept.executeBatch();
        insLabel.executeBatch();
        insDef.executeBatch();
        insEdge.executeBatch();
      }

      if (spec.dropLabelTable()) {
        try (Statement st = db.createStatement()) {
          st.executeUpdate("DROP TABLE IF EXISTS label");
        }
      }
      db.commit();
    }

    String versionId;
    long conceptCount;
    int labelCount;
    try (SnapshotStore store = SnapshotStore.openFile(outputFile.toString())) {
      store.materialize();
      versionId = store.normalizedContentHash(true);
      conceptCount = store.conceptCount();
      labelCount = spec.dropLabelTable() ? 0 : store.labelCount();
    }
    return new BuiltSnapshot(spec, outputFile, versionId, conceptCount, labelCount, Files.size(outputFile));
  }

  private static int insertEdgeCaseConcepts(
      SnapshotSpec spec,
      PreparedStatement insConcept,
      PreparedStatement insLabel,
      PreparedStatement insDef,
      PreparedStatement insEdge,
      List<String> iris,
      List<String> labels,
      int startId
  ) throws SQLException {
    int id = startId;
    // Helper arrays of deterministic edge-case concepts
    record Row(String iri, String label, boolean obs, String rep, String[][] extraLabels, String def) {}

    String base = spec.iriBase();
    List<Row> rows = List.of(
        // 1..5: Exact identifier & CURIE precedence + decoy label
        new Row("http://purl.obolibrary.org/obo/CL_0000066", "Epithelial cell", false, null,
            new String[][]{{"oboInOwl:hasExactSynonym", "en", "epitheliocyte"}, {"rdfs:label", "fr", "cellule épithéliale"}},
            "A cell that is usually found in a two-dimensional sheet."),
        new Row(base + "DECOY_CL", "CL:0000066", false, null, new String[][]{}, "Decoy with CURIE as prefLabel"),
        new Row("http://purl.obolibrary.org/obo/UBERON_0000948", "heart", false, null,
            new String[][]{{"oboInOwl:hasExactSynonym", "en", "cardium"}, {"rdfs:label", "fr", "cœur"}},
            "A myogenic muscular circulatory organ."),
        new Row("http://example.org/short/ab", "Zebra tissue", false, null,
            new String[][]{{"skos:altLabel", "en", "striped tissue"}}, null),
        new Row("http://example.org/short#c1", "Unrelated term", false, null,
            new String[][]{{"skos:altLabel", "en", "c1 alias"}}, null),

        // 6..10: Raw IRI special characters (+, %2B, %25, %2F, fragment slashes)
        new Row("http://example.org/raw/term+", "Plus term", false, null, new String[][]{}, null),
        new Row("http://example.org/raw/term%2B", "Encoded plus term", false, null, new String[][]{}, null),
        new Row("http://example.org/raw/term%25", "Percent term", false, null, new String[][]{}, null),
        new Row("http://example.org/raw/a#part/with/slashes", "Slash fragment term", false, null, new String[][]{}, null),
        new Row("http://example.org/short/a", "Single letter IRI target", false, null, new String[][]{}, null),

        // 11..18: Duplicate names, tied ranks, obsolete vs live, branches vs leaves
        new Row(base + "DUP_A_1", "A", false, null, new String[][]{}, "First live A"),
        new Row(base + "DUP_A_2", "A", false, null, new String[][]{}, null),
        new Row(base + "DUP_A_3", "A", true, base + "DUP_A_1", new String[][]{}, "Obsolete A"),
        new Row(base + "DUP_A_4", "a", false, null, new String[][]{}, "Lowercase a"),
        new Row(base + "DUP_CELL_1", "Cell", false, null, new String[][]{{"skos:altLabel", "en", "ce"}}, "Live branch Cell"),
        new Row(base + "DUP_CELL_2", "Cell", false, null, new String[][]{}, "Live leaf Cell"),
        new Row(base + "DUP_CELL_3", "Cell", true, base + "DUP_CELL_1", new String[][]{}, "Obsolete Cell"),
        new Row(base + "DUP_AB_1", "ab", false, null, new String[][]{}, "Exact ab"),

        // 19..24: Ranking hierarchy for short & medium queries (Asthma-like + 1-2 char tiers)
        new Row(base + "RANK_EXACT", "ce", false, null, new String[][]{}, null),
        new Row(base + "RANK_SYN_EXACT", "Zirconium", false, null,
            new String[][]{{"oboInOwl:hasExactSynonym", "en", "ce"}}, null),
        new Row(base + "RANK_WHOLE_WORD", "Vitamin ce complex", false, null, new String[][]{}, null),
        new Row(base + "RANK_PREFIX", "Central duct", false, null, new String[][]{}, null),
        new Row(base + "RANK_WORD_PREFIX", "Blood cellularity", false, null, new String[][]{}, null),
        new Row(base + "RANK_SUBSTR", "Placental membrane", false, null, new String[][]{}, null),

        // 25..31: SQL wildcards, GLOB metacharacters, separators, punctuation-split short tokens
        new Row(base + "WILD_PCT", "50% ethanol solution", false, null,
            new String[][]{{"skos:altLabel", "en", "50%"}}, null),
        new Row(base + "WILD_NOPCT", "50 ethanol solution", false, null, new String[][]{}, null),
        new Row(base + "WILD_UNDER", "x_cell factor", false, null,
            new String[][]{{"skos:altLabel", "en", "a_b"}}, null),
        new Row(base + "WILD_BSLASH", "a\\b path", false, null, new String[][]{}, null),
        new Row(base + "WILD_GLOB", "ab*cd [a] test?", false, null, new String[][]{}, null),
        new Row(base + "PUNCT_CD4", "CD-4 positive T-1 cell", false, null,
            new String[][]{{"skos:altLabel", "en", "cd 4"}, {"skos:altLabel", "en", "il-2"}}, null),
        new Row(base + "PUNCT_DASH", "--- separator ---", false, null, new String[][]{}, null),

        // 32..40: Non-ASCII, multilingual, case-folding edge cases, supplementary code points
        new Row(base + "UNI_FR_LOWER", "réseau de santé", false, null,
            new String[][]{{"rdfs:label", "en", "Health Network"}, {"skos:altLabel", "es", "célula"}}, null),
        new Row(base + "UNI_FR_UPPER_E", "É", false, null, new String[][]{}, null),
        new Row(base + "UNI_FR_LOWER_E", "é", false, null, new String[][]{}, null),
        new Row(base + "UNI_FR_MIXED", "Étoile A", false, null,
            new String[][]{{"skos:altLabel", "fr", "étoile a"}}, null),
        new Row(base + "UNI_GREEK", "σημείο α-1", false, null,
            new String[][]{{"skos:altLabel", "el", "β2 receptor"}, {"skos:altLabel", "en", "μg dose"}}, null),
        new Row(base + "UNI_DE", "über größere Straße", false, null, new String[][]{}, null),
        new Row(base + "UNI_CJK", "細胞分化", false, null,
            new String[][]{{"rdfs:label", "ja", "日本語ラベル"}}, null),
        new Row(base + "UNI_SMP_1", "🧬 gene marker", false, null,
            new String[][]{{"skos:altLabel", "en", "🧬a"}, {"skos:altLabel", "en", "a🧬"}}, null),
        new Row(base + "UNI_SMP_2", "𝟙 metric 𝕏", false, null, new String[][]{}, null),

        // 41..45: Whitespace, multiline, NUL byte, unlabeled concepts
        new Row(base + "WS_SPACES", "  a  padded", false, null, new String[][]{}, null),
        new Row(base + "WS_TRIPLE", "triple   space", false, null, new String[][]{}, null),
        new Row(base + "WS_NEWLINE", "line1\na\tline2", false, null, new String[][]{}, null),
        new Row(base + "UNLABELED_SYN", null, false, null,
            new String[][]{{"skos:altLabel", "en", "unlabeled ce"}, {"skos:altLabel", "en", "lobule"}}, null),
        new Row(base + "UNLABELED_BARE", null, false, null, new String[][]{}, null),

        // 46..55: Structured branch & depth & genus & cycle test subgraph
        new Row(base + "BRANCH_ROOT", "Disease", false, null,
            new String[][]{{"skos:altLabel", "en", "the disease"}}, "Root disease branch"),
        new Row(base + "BRANCH_L1", "Organ disease", false, null, new String[][]{}, null),
        new Row(base + "BRANCH_L2", "Adrenal disease", false, null, new String[][]{}, null),
        new Row(base + "BRANCH_L3", "Adrenal cortex disease", false, null, new String[][]{}, null),
        new Row(base + "BRANCH_ALT_L1", "Rare qx disorder", false, null, new String[][]{}, null),
        new Row(base + "CYCLE_A", "Cycle alpha", false, null, new String[][]{}, null),
        new Row(base + "CYCLE_B", "Cycle beta", false, null, new String[][]{}, null),
        new Row(base + "SPLIT_MULTI", "long", false, null,
            new String[][]{{"skos:altLabel", "en", "name"}, {"skos:altLabel", "en", "a\0z"}}, null),
        new Row(base + "NUL_PREF", "a\0hidden", false, null, new String[][]{}, null),
        new Row(base + "THE_LABEL", "The epithelium", false, null,
            new String[][]{{"skos:altLabel", "en", "http protocol"}, {"skos:altLabel", "en", "obo term"}}, null)
    );

    int baseOffset = id;
    for (Row r : rows) {
      int curId = id++;
      iris.add(r.iri());
      labels.add(r.label());
      insConcept.setInt(1, curId);
      insConcept.setString(2, r.iri());
      insConcept.setString(3, r.label());
      insConcept.setInt(4, r.obs() ? 1 : 0);
      insConcept.setString(5, r.rep());
      insConcept.addBatch();

      if (!spec.dropLabelTable()) {
        if (r.label() != null && !r.label().isEmpty()) {
          insLabel.setInt(1, curId);
          insLabel.setString(2, "rdfs:label");
          insLabel.setString(3, "en");
          insLabel.setString(4, r.label());
          insLabel.addBatch();
        }
        if (!spec.preferredOnly()) {
          for (String[] extra : r.extraLabels()) {
            insLabel.setInt(1, curId);
            insLabel.setString(2, extra[0]);
            insLabel.setString(3, extra[1]);
            insLabel.setString(4, extra[2]);
            insLabel.addBatch();
          }
        }
      }
      if (r.def() != null) {
        insDef.setInt(1, curId);
        insDef.setString(2, "IAO:0000115");
        insDef.setString(3, "en");
        insDef.setString(4, r.def());
        insDef.addBatch();
      }
    }

    // Wire edges on the edge-case subgraph (indices 0-based within `rows`):
    // CL_0000066 (0) is a branch with child RANK_WORD_PREFIX (22)
    addEdgeBatch(insEdge, baseOffset + 22, baseOffset + 0, "rdfs:subClassOf");
    // DUP_A_1 (10) is a branch (child DUP_A_4 (13)); DUP_A_2 (11) is a leaf; DUP_A_3 (12) is obsolete branch (child DUP_AB_1 (17))
    addEdgeBatch(insEdge, baseOffset + 13, baseOffset + 10, "rdfs:subClassOf");
    addEdgeBatch(insEdge, baseOffset + 17, baseOffset + 12, "rdfs:subClassOf");
    // DUP_CELL_1 (14) is a branch (child RANK_PREFIX (21))
    addEdgeBatch(insEdge, baseOffset + 21, baseOffset + 14, "rdfs:subClassOf");
    // BRANCH_ROOT (45) -> BRANCH_L1 (46) -> BRANCH_L2 (47) -> BRANCH_L3 (48)
    addEdgeBatch(insEdge, baseOffset + 46, baseOffset + 45, "rdfs:subClassOf");
    addEdgeBatch(insEdge, baseOffset + 47, baseOffset + 46, "rdfs:subClassOf");
    addEdgeBatch(insEdge, baseOffset + 48, baseOffset + 47, "rdfs:subClassOf");
    // Implied genus edge: BRANCH_L2 (47) -> BRANCH_ROOT (45) with equivalentClass:genus (must NOT shortcut depth 1!)
    addEdgeBatch(insEdge, baseOffset + 47, baseOffset + 45, SnapshotStore.GENUS_PREDICATE);
    // BRANCH_ALT_L1 (49) -> BRANCH_ROOT (45)
    addEdgeBatch(insEdge, baseOffset + 49, baseOffset + 45, "rdfs:subClassOf");
    // Cycle: CYCLE_A (50) <-> CYCLE_B (51)
    addEdgeBatch(insEdge, baseOffset + 51, baseOffset + 50, "skos:broader");
    addEdgeBatch(insEdge, baseOffset + 50, baseOffset + 51, "skos:broader");

    insConcept.executeBatch();
    insLabel.executeBatch();
    insDef.executeBatch();
    insEdge.executeBatch();
    return id;
  }

  private static void addEdgeBatch(PreparedStatement insEdge, int childId, int parentId, String pred) throws SQLException {
    insEdge.setInt(1, childId);
    insEdge.setInt(2, parentId);
    insEdge.setString(3, pred);
    insEdge.addBatch();
  }

  private static String generateLabel(Random rng, int index) {
    int pattern = rng.nextInt(100);
    if (pattern < 2) {
      // Very short 1–2 char or code label
      return SHORT_MODIFIERS[rng.nextInt(SHORT_MODIFIERS.length)];
    } else if (pattern < 12) {
      // Short modifier + noun ("CD 4 cell", "IL-2 receptor", "A tissue")
      return capitalize(SHORT_MODIFIERS[rng.nextInt(SHORT_MODIFIERS.length)]) + " "
          + NOUNS[rng.nextInt(NOUNS.length)] + (rng.nextInt(4) == 0 ? " " + (index % 97) : "");
    } else if (pattern < 55) {
      // Adjective + noun ("Cardiac muscle", "Epithelial cell")
      return capitalize(ADJECTIVES[rng.nextInt(ADJECTIVES.length)]) + " "
          + NOUNS[rng.nextInt(NOUNS.length)];
    } else if (pattern < 85) {
      // Adjective + noun + qualifier ("Primary hepatic carcinoma type 3")
      return capitalize(ADJECTIVES[rng.nextInt(ADJECTIVES.length)]) + " "
          + NOUNS[rng.nextInt(NOUNS.length)] + " "
          + QUALIFIERS[rng.nextInt(QUALIFIERS.length)]
          + (rng.nextInt(3) == 0 ? " " + SHORT_MODIFIERS[rng.nextInt(SHORT_MODIFIERS.length)] : "");
    } else if (pattern < 95) {
      // Comma-separated MESH style ("Asthma, bronchial")
      return capitalize(NOUNS[rng.nextInt(NOUNS.length)]) + ", "
          + ADJECTIVES[rng.nextInt(ADJECTIVES.length)];
    } else {
      // Rare / high-selectivity or compound code ("Qx-42 variant", "Zymogen factor")
      return capitalize(ADJECTIVES[rng.nextInt(ADJECTIVES.length)]) + "-"
          + SHORT_MODIFIERS[rng.nextInt(SHORT_MODIFIERS.length)] + " "
          + NOUNS[rng.nextInt(NOUNS.length)] + " " + (index % 997);
    }
  }

  private static String generateSynonym(Random rng, int index, int s) {
    int kind = (index + s) % 4;
    return switch (kind) {
      case 0 -> ADJECTIVES[rng.nextInt(ADJECTIVES.length)] + " " + NOUNS[rng.nextInt(NOUNS.length)] + " synonym";
      case 1 -> NOUNS[rng.nextInt(NOUNS.length)] + " of " + ADJECTIVES[rng.nextInt(ADJECTIVES.length)] + " "
          + QUALIFIERS[rng.nextInt(QUALIFIERS.length)];
      case 2 -> SHORT_MODIFIERS[rng.nextInt(SHORT_MODIFIERS.length)] + "-" + NOUNS[rng.nextInt(NOUNS.length)];
      default -> capitalize(NOUNS[rng.nextInt(NOUNS.length)]) + " (" + ADJECTIVES[rng.nextInt(ADJECTIVES.length)] + ")";
    };
  }

  private static String capitalize(String s) {
    if (s.isEmpty()) return s;
    char c = s.charAt(0);
    if (c >= 'a' && c <= 'z') return (char) (c - 32) + s.substring(1);
    return s;
  }

  /**
   * Builds a synthetic catalog with two distinct releases ({@code v1} and {@code v2}, where {@code v2}
   * is {@code latest}) under one acronym ({@code SYNMED}) with differing concepts, labels, synonyms,
   * obsolescence, and hierarchy edges, plus a second source under an alternative authority ({@code agroportal})
   * to test cross-release and cross-authority isolation.
   */
  public static TwoReleaseCatalog buildTwoReleaseCatalog(Path rootDir, int baseSize, long seed)
      throws SQLException, IOException {
    Files.createDirectories(rootDir.resolve("snapshots/SYNMED"));
    Files.createDirectories(rootDir.resolve("snapshots/AGROSYN"));

    Path v1Path = rootDir.resolve("snapshots/SYNMED/synmed-v1.sqlite");
    Path v2Path = rootDir.resolve("snapshots/SYNMED/synmed-v2.sqlite");
    Path altPath = rootDir.resolve("snapshots/AGROSYN/agrosyn-v1.sqlite");
    Path catalogPath = rootDir.resolve("catalog.sqlite");
    Files.deleteIfExists(catalogPath);

    // Build base v1 and v2 with different seeds/mutations so shared IRIs have changed labels and edges!
    BuiltSnapshot b1 = buildSnapshot(v1Path,
        new SnapshotSpec("SYNMED_v1", baseSize, seed, OBO_BASE, false, true, false));
    BuiltSnapshot b2 = buildSnapshot(v2Path,
        new SnapshotSpec("SYNMED_v2", baseSize + 50, seed + 1, OBO_BASE, false, true, false));

    // Apply explicit targeted cross-release divergences on shared IRIs so v1 != v2 on short queries & branches!
    String v1Id;
    try (SnapshotStore s1 = SnapshotStore.openFile(v1Path.toString())) {
      s1.addConcept("http://purl.obolibrary.org/obo/SYNMED_1001", "ab alpha v1");
      s1.addConcept("http://purl.obolibrary.org/obo/SYNMED_1002", "ab child v1");
      s1.addConcept("http://purl.obolibrary.org/obo/SYNMED_ONLY_V1", "qx legacy v1");
      s1.addConcept("http://purl.obolibrary.org/obo/SYNMED_SHARED", "Shared term v1");
      s1.addEdge("http://purl.obolibrary.org/obo/SYNMED_1002", "http://purl.obolibrary.org/obo/SYNMED_1001", "rdfs:subClassOf");
      s1.addLabels(List.of(
          new SnapshotStore.LabelRow("http://purl.obolibrary.org/obo/SYNMED_SHARED", "skos:altLabel", "en", "v1 alias zq"),
          new SnapshotStore.LabelRow("http://purl.obolibrary.org/obo/SYNMED_1001", "rdfs:label", "fr", "ab français v1")));
      s1.materialize();
      v1Id = s1.normalizedContentHash(true);
    }

    String v2Id;
    try (SnapshotStore s2 = SnapshotStore.openFile(v2Path.toString())) {
      // In v2: SYNMED_1001 is renamed and loses its child (becomes a leaf!); SYNMED_1002 becomes a branch!
      s2.addConcept("http://purl.obolibrary.org/obo/SYNMED_1001", "renamed gamma v2", true, "http://purl.obolibrary.org/obo/SYNMED_1002");
      s2.addConcept("http://purl.obolibrary.org/obo/SYNMED_1002", "ab beta v2");
      s2.addConcept("http://purl.obolibrary.org/obo/SYNMED_1003", "ab grandchild v2");
      s2.addConcept("http://purl.obolibrary.org/obo/SYNMED_ONLY_V2", "qx modern v2");
      s2.addConcept("http://purl.obolibrary.org/obo/SYNMED_SHARED", "Shared term v2");
      s2.addEdge("http://purl.obolibrary.org/obo/SYNMED_1003", "http://purl.obolibrary.org/obo/SYNMED_1002", "rdfs:subClassOf");
      s2.addLabels(List.of(
          new SnapshotStore.LabelRow("http://purl.obolibrary.org/obo/SYNMED_SHARED", "skos:altLabel", "en", "v2 alias qw"),
          new SnapshotStore.LabelRow("http://purl.obolibrary.org/obo/SYNMED_1002", "rdfs:label", "fr", "ab français v2")));
      s2.materialize();
      v2Id = s2.normalizedContentHash(true);
    }

    BuiltSnapshot alt = buildSnapshot(altPath,
        new SnapshotSpec("AGROSYN_v1", Math.max(200, baseSize / 4), seed + 99,
            "http://example.org/agro/AGRO_", false, false, false));

    try (CatalogStore catalog = CatalogStore.openFile(catalogPath.toString())) {
      catalog.initSchema();
      catalog.upsertOntology(new CatalogStore.OntologyInfo("SYNMED", "Synthetic Medical Ontology",
          "http://purl.obolibrary.org/obo/synmed", "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(v1Id, "SYNMED", "2024-01-01", "2024-01-01",
          "2024-01-02T00:00:00Z", "OWL", "subsumption", (int) b1.conceptCount() + 4, 0,
          "snapshots/SYNMED/synmed-v1.sqlite", "raw-v1", "open"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(v2Id, "SYNMED", "2025-06-01", "2025-06-01",
          "2025-06-02T00:00:00Z", "OWL", "subsumption", (int) b2.conceptCount() + 5, 0,
          "snapshots/SYNMED/synmed-v2.sqlite", "raw-v2", "open"));
      catalog.setSnapshotBackend(v1Id, "SYNMED", "bioportal");
      catalog.setSnapshotBackend(v2Id, "SYNMED", "bioportal");
      catalog.setTag("SYNMED", CatalogStore.TAG_LATEST, v2Id);
      catalog.setOntologyIri("SYNMED", "http://purl.obolibrary.org/obo/synmed", OBO_BASE);

      catalog.upsertOntology(new CatalogStore.OntologyInfo("AGROSYN", "Synthetic Agro Ontology",
          "http://example.org/agro", "OWL"));
      catalog.addSnapshot(new CatalogStore.SnapshotInfo(alt.versionId(), "AGROSYN", "1.0", "2025-01-01",
          "2025-01-02T00:00:00Z", "OWL", "subsumption", (int) alt.conceptCount(), 0,
          "snapshots/AGROSYN/agrosyn-v1.sqlite", "raw-agro", "open"));
      catalog.setSnapshotBackend(alt.versionId(), "AGROSYN", "agroportal");
      catalog.setTag("AGROSYN", CatalogStore.TAG_LATEST, alt.versionId());
    }

    return new TwoReleaseCatalog(rootDir, catalogPath, "SYNMED", v1Id, v1Path, v2Id, v2Path,
        "AGROSYN", alt.versionId(), altPath);
  }
}
