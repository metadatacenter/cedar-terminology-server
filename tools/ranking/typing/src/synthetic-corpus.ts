/**
 * Deterministic, schema-faithful synthetic terminology corpus and query engine.
 *
 * Matches the wire contracts of:
 * - POST /search (SearchResponse.java + response-validation.ts)
 * - GET /search/hierarchy (validHierarchy in response-validation.ts)
 * - POST /properties/search (validPropertySearch in response-validation.ts)
 * - POST /bioportal/integrated-search (integrated-search.ts)
 * - TermIdentifiers.java exact identifier rules (commit 7e059cf9)
 *
 * Uses purely synthetic data (no real catalogs, snapshots, archives, or network).
 */

export const CL_LATEST_VERSION = 'a111111111111111111111111111111111111111111111111111111111111111';
/** Public historical CL pin hash used in cedar-terminology-server/tools/ranking/completion-cases.json */
export const CL_PINNED_VERSION = 'b7f8737b79453d6e5736901ff74362e6b0918e27ad285a2fb1d07669dec9979b';
export const CL_OLDER_VERSION = 'a222222222222222222222222222222222222222222222222222222222222222';

export const GO_LATEST_VERSION = 'b111111111111111111111111111111111111111111111111111111111111111';
export const NCIT_LATEST_VERSION = 'c111111111111111111111111111111111111111111111111111111111111111';
export const UBERON_LATEST_VERSION = 'd111111111111111111111111111111111111111111111111111111111111111';
export const BTO_LATEST_VERSION = 'e111111111111111111111111111111111111111111111111111111111111111';
export const DOID_LATEST_VERSION = 'f111111111111111111111111111111111111111111111111111111111111111';
export const AGROVOC_LATEST_VERSION = '9111111111111111111111111111111111111111111111111111111111111111';
export const CEDARVS_LATEST_VERSION = '8111111111111111111111111111111111111111111111111111111111111111';

export const OBO_BASE = 'http://purl.obolibrary.org/obo/';

export interface SyntheticVersion {
  readonly id: string;
  readonly effectiveDate: string;
  readonly declaredVersion: string;
}

export interface SyntheticSource {
  readonly sourceSystem: string;
  readonly sourceAcronym: string;
  readonly sourceName: string;
  readonly sourceIri: string;
  readonly authority: string;
  readonly authorityLabel: string;
  readonly termCount: number;
  readonly versions: readonly SyntheticVersion[];
}

export interface SyntheticLabel {
  readonly label: string;
  readonly language?: string;
}

export interface SyntheticTermRef {
  readonly termIri: string;
  readonly termLabel: string;
}

export interface SyntheticConcept {
  readonly sourceSystem: string;
  readonly sourceAcronym: string;
  readonly termIri: string;
  readonly termLabel: string;
  readonly definition?: string;
  readonly obsolete?: boolean;
  readonly imported?: boolean;
  readonly hasChildren: boolean;
  readonly descendantCount: number;
  readonly path?: readonly SyntheticTermRef[];
  readonly examples?: readonly SyntheticTermRef[];
  readonly synonyms?: readonly SyntheticLabel[];
  readonly children?: readonly {
    readonly termIri: string;
    readonly termLabel: string;
    readonly hasChildren: boolean;
    readonly descendantCount: number;
  }[];
  /** If set, concept is only present in these version IDs (absent in other releases). */
  readonly onlyVersions?: readonly string[];
  /** Optional per-version overrides (e.g., descendantCount/parent differences across pinned releases). */
  readonly versionOverrides?: Readonly<
    Record<
      string,
      {
        readonly descendantCount?: number;
        readonly path?: readonly SyntheticTermRef[];
        readonly termLabel?: string;
      }
    >
  >;
  /** Ranking priority within same-label groups (lower = ranked earlier). */
  readonly rankOrder: number;
}

export interface SearchRequestBody {
  readonly query: string;
  readonly types?: readonly string[];
  readonly sources?: readonly {
    readonly sourceSystem?: string;
    readonly sourceAcronym: string;
    readonly version?: { readonly id: string } | 'latest';
  }[];
  readonly lang?: string;
  readonly limit?: number;
  readonly offset?: number;
  readonly includeVersions?: boolean;
  readonly ontologyOrder?: 'relevance' | 'matches';
}

export const SYNTHETIC_SOURCES: readonly SyntheticSource[] = [
  {
    sourceSystem: 'bioportal',
    sourceAcronym: 'CL',
    sourceName: 'Cell Ontology',
    sourceIri: 'http://purl.obolibrary.org/obo/cl',
    authority: 'obofoundry',
    authorityLabel: 'OBO Foundry',
    termCount: 14820,
    versions: [
      { id: CL_LATEST_VERSION, effectiveDate: '2026-06-30', declaredVersion: '2026-06-30' },
      { id: CL_PINNED_VERSION, effectiveDate: '2025-11-15', declaredVersion: '2025-11-15' },
      { id: CL_OLDER_VERSION, effectiveDate: '2024-05-01', declaredVersion: '2024-05-01' },
    ],
  },
  {
    sourceSystem: 'bioportal',
    sourceAcronym: 'GO',
    sourceName: 'Gene Ontology',
    sourceIri: 'http://purl.obolibrary.org/obo/go',
    authority: 'obofoundry',
    authorityLabel: 'OBO Foundry',
    termCount: 47210,
    versions: [
      { id: GO_LATEST_VERSION, effectiveDate: '2026-06-01', declaredVersion: '2026-06-01' },
      {
        id: 'b222222222222222222222222222222222222222222222222222222222222222',
        effectiveDate: '2025-06-01',
        declaredVersion: '2025-06-01',
      },
    ],
  },
  {
    sourceSystem: 'bioportal',
    sourceAcronym: 'NCIT',
    sourceName: 'National Cancer Institute Thesaurus',
    sourceIri: 'http://purl.obolibrary.org/obo/ncit',
    authority: 'bioportal',
    authorityLabel: 'BioPortal',
    termCount: 191400,
    versions: [
      { id: NCIT_LATEST_VERSION, effectiveDate: '2026-07-27', declaredVersion: '26.07d' },
      {
        id: 'c222222222222222222222222222222222222222222222222222222222222222',
        effectiveDate: '2025-04-28',
        declaredVersion: '25.04d',
      },
    ],
  },
  {
    sourceSystem: 'bioportal',
    sourceAcronym: 'UBERON',
    sourceName: 'Uber-anatomy ontology',
    sourceIri: 'http://purl.obolibrary.org/obo/uberon',
    authority: 'obofoundry',
    authorityLabel: 'OBO Foundry',
    termCount: 25600,
    versions: [
      { id: UBERON_LATEST_VERSION, effectiveDate: '2026-05-15', declaredVersion: '2026-05-15' },
      {
        id: 'd222222222222222222222222222222222222222222222222222222222222222',
        effectiveDate: '2025-05-15',
        declaredVersion: '2025-05-15',
      },
    ],
  },
  {
    sourceSystem: 'bioportal',
    sourceAcronym: 'BTO',
    sourceName: 'BRENDA Tissue Ontology',
    sourceIri: 'http://purl.obolibrary.org/obo/bto',
    authority: 'bioportal',
    authorityLabel: 'BioPortal',
    termCount: 6510,
    versions: [{ id: BTO_LATEST_VERSION, effectiveDate: '2026-01-10', declaredVersion: '2026-01-10' }],
  },
  {
    sourceSystem: 'bioportal',
    sourceAcronym: 'DOID',
    sourceName: 'Human Disease Ontology',
    sourceIri: 'http://purl.obolibrary.org/obo/doid',
    authority: 'obofoundry',
    authorityLabel: 'OBO Foundry',
    termCount: 18055,
    versions: [
      { id: DOID_LATEST_VERSION, effectiveDate: '2026-06-30', declaredVersion: '2026-06-30' },
      {
        id: 'f222222222222222222222222222222222222222222222222222222222222222',
        effectiveDate: '2025-12-23',
        declaredVersion: '2025-12-23',
      },
    ],
  },
  {
    sourceSystem: 'agroportal',
    sourceAcronym: 'AGROVOC',
    sourceName: 'AGROVOC Multilingual Thesaurus',
    sourceIri: 'http://aims.fao.org/aos/agrovoc',
    authority: 'agroportal',
    authorityLabel: 'AgroPortal',
    termCount: 41200,
    versions: [{ id: AGROVOC_LATEST_VERSION, effectiveDate: '2026-04-01', declaredVersion: '2026-04' }],
  },
  {
    sourceSystem: 'bioportal',
    sourceAcronym: 'CEDARVS',
    sourceName: 'CEDAR Synthetic Value Sets',
    sourceIri: 'https://metadatacenter.org/terminology/value-sets/cedarvs',
    authority: 'bioportal',
    authorityLabel: 'BioPortal',
    termCount: 120,
    versions: [{ id: CEDARVS_LATEST_VERSION, effectiveDate: '2026-06-01', declaredVersion: '2026-06-01' }],
  },
];

const SOURCE_BY_KEY = new Map(
  SYNTHETIC_SOURCES.map((s) => [`${s.sourceSystem.toLowerCase()}\u0000${s.sourceAcronym}`, s]),
);
const SOURCE_BY_ACRONYM = new Map(SYNTHETIC_SOURCES.map((s) => [s.sourceAcronym, s]));

function buildSyntheticConcepts(): readonly SyntheticConcept[] {
  const core: SyntheticConcept[] = [
    // --- "cell" exact label across multiple sources + twin inside NCIT ---
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000000`,
      termLabel: 'cell',
      definition: 'A material entity of anatomical origin that has as its parts a maximally connected cell compartment.',
      hasChildren: true,
      descendantCount: 2850,
      path: [{ termIri: `${OBO_BASE}CARO_0000003`, termLabel: 'anatomical structure' }],
      examples: [
        { termIri: `${OBO_BASE}CL_0000066`, termLabel: 'epithelial cell' },
        { termIri: `${OBO_BASE}CL_0000540`, termLabel: 'neuron' },
      ],
      synonyms: [
        { label: 'cellule', language: 'fr' },
        { label: 'Zelle', language: 'de' },
        { label: 'sejt', language: 'hu' },
      ],
      children: [
        { termIri: `${OBO_BASE}CL_0000066`, termLabel: 'epithelial cell', hasChildren: true, descendantCount: 438 },
        { termIri: `${OBO_BASE}CL_0000084`, termLabel: 'T cell', hasChildren: true, descendantCount: 185 },
        { termIri: `${OBO_BASE}CL_0000540`, termLabel: 'neuron', hasChildren: true, descendantCount: 320 },
      ],
      versionOverrides: {
        [CL_PINNED_VERSION]: { descendantCount: 2710 },
        [CL_OLDER_VERSION]: { descendantCount: 2540 },
      },
      rankOrder: 10,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0005623`,
      termLabel: 'cell',
      definition: 'The basic structural and functional unit of all organisms.',
      hasChildren: true,
      descendantCount: 120,
      path: [{ termIri: `${OBO_BASE}GO_0005575`, termLabel: 'cellular component' }],
      examples: [{ termIri: `${OBO_BASE}GO_0005634`, termLabel: 'nucleus' }],
      children: [{ termIri: `${OBO_BASE}GO_0005634`, termLabel: 'nucleus', hasChildren: true, descendantCount: 410 }],
      rankOrder: 20,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'NCIT',
      termIri: `${OBO_BASE}NCIT_C12508`,
      termLabel: 'cell',
      definition: 'The smallest units of living structure capable of independent existence.',
      hasChildren: true,
      descendantCount: 640,
      path: [{ termIri: `${OBO_BASE}NCIT_C12219`, termLabel: 'Anatomic Structure' }],
      examples: [{ termIri: `${OBO_BASE}NCIT_C12578`, termLabel: 'epithelial cell' }],
      children: [
        { termIri: `${OBO_BASE}NCIT_C12578`, termLabel: 'epithelial cell', hasChildren: true, descendantCount: 120 },
      ],
      rankOrder: 30,
    },
    {
      // Same-label twin inside NCIT under a different parent (disambiguation test)
      sourceSystem: 'bioportal',
      sourceAcronym: 'NCIT',
      termIri: `${OBO_BASE}NCIT_C48694`,
      termLabel: 'cell',
      definition: 'A discrete compartment or unit within an instrument or device.',
      hasChildren: false,
      descendantCount: 0,
      path: [{ termIri: `${OBO_BASE}NCIT_C49755`, termLabel: 'Device Component' }],
      rankOrder: 35,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'BTO',
      termIri: `${OBO_BASE}BTO_0000214`,
      termLabel: 'cell',
      definition: 'A microscopic structural unit of biological tissue.',
      hasChildren: true,
      descendantCount: 310,
      path: [{ termIri: `${OBO_BASE}BTO_0000000`, termLabel: 'tissues, cell types and enzyme sources' }],
      rankOrder: 40,
    },

    // --- "epithelial cell" (CL:0000066) exact ID + same-label ambiguity + imported provenance ---
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000066`,
      termLabel: 'epithelial cell',
      definition: 'A cell that is usually found in a two-dimensional sheet with a free surface.',
      hasChildren: true,
      descendantCount: 438,
      path: [
        { termIri: `${OBO_BASE}CL_0000000`, termLabel: 'cell' },
        { termIri: `${OBO_BASE}CL_0000548`, termLabel: 'animal cell' },
      ],
      examples: [
        { termIri: `${OBO_BASE}CL_0000082`, termLabel: 'epithelial cell of lung' },
        { termIri: `${OBO_BASE}CL_0000083`, termLabel: 'epithelial cell of pancreas' },
      ],
      synonyms: [
        { label: 'epitheliocyte', language: 'en' },
        { label: 'cellule épithéliale', language: 'fr' },
        { label: 'hámsejt', language: 'hu' },
      ],
      children: [
        {
          termIri: `${OBO_BASE}CL_0000082`,
          termLabel: 'epithelial cell of lung',
          hasChildren: true,
          descendantCount: 24,
        },
        {
          termIri: `${OBO_BASE}CL_0000083`,
          termLabel: 'epithelial cell of pancreas',
          hasChildren: false,
          descendantCount: 0,
        },
      ],
      versionOverrides: {
        [CL_PINNED_VERSION]: {
          descendantCount: 410,
          path: [
            { termIri: `${OBO_BASE}CL_0000000`, termLabel: 'cell' },
            { termIri: `${OBO_BASE}CL_0000003`, termLabel: 'native cell' },
          ],
        },
        [CL_OLDER_VERSION]: { descendantCount: 382 },
      },
      rankOrder: 10,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'NCIT',
      termIri: `${OBO_BASE}NCIT_C12578`,
      termLabel: 'epithelial cell',
      definition: 'Cells that line the inner and outer surfaces of the body.',
      hasChildren: true,
      descendantCount: 120,
      path: [{ termIri: `${OBO_BASE}NCIT_C12508`, termLabel: 'cell' }],
      examples: [{ termIri: `${OBO_BASE}NCIT_C12579`, termLabel: 'squamous epithelial cell' }],
      synonyms: [{ label: 'epitheliocyte', language: 'en' }],
      children: [
        {
          termIri: `${OBO_BASE}NCIT_C12579`,
          termLabel: 'squamous epithelial cell',
          hasChildren: false,
          descendantCount: 0,
        },
      ],
      rankOrder: 20,
    },
    {
      // Imported copy of CL_0000066 inside UBERON: tests multi-source exact IRI merge + imported provenance
      sourceSystem: 'bioportal',
      sourceAcronym: 'UBERON',
      termIri: `${OBO_BASE}CL_0000066`,
      termLabel: 'epithelial cell',
      definition: 'Imported CL epithelial cell class referenced by anatomical epithelium structures.',
      imported: true,
      hasChildren: true,
      descendantCount: 18,
      path: [{ termIri: `${OBO_BASE}UBERON_0000483`, termLabel: 'epithelium' }],
      children: [
        {
          termIri: `${OBO_BASE}UBERON_0001901`,
          termLabel: 'simple squamous epithelial cell',
          hasChildren: false,
          descendantCount: 0,
        },
      ],
      rankOrder: 30,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'BTO',
      termIri: `${OBO_BASE}BTO_0000414`,
      termLabel: 'epithelial cell',
      definition: 'Cell forming a continuous epithelial layer.',
      hasChildren: true,
      descendantCount: 45,
      path: [{ termIri: `${OBO_BASE}BTO_0000416`, termLabel: 'epithelium' }],
      rankOrder: 40,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000082`,
      termLabel: 'epithelial cell of lung',
      definition: 'An epithelial cell that is part of a lung.',
      hasChildren: true,
      descendantCount: 24,
      path: [{ termIri: `${OBO_BASE}CL_0000066`, termLabel: 'epithelial cell' }],
      children: [
        {
          termIri: `${OBO_BASE}CL_0002062`,
          termLabel: 'type I pneumocyte',
          hasChildren: false,
          descendantCount: 0,
        },
      ],
      rankOrder: 15,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000083`,
      termLabel: 'epithelial cell of pancreas',
      definition: 'An epithelial cell that is part of a pancreas.',
      hasChildren: false,
      descendantCount: 0,
      path: [{ termIri: `${OBO_BASE}CL_0000066`, termLabel: 'epithelial cell' }],
      rankOrder: 16,
    },

    // --- Other key CL / GO / UBERON / DOID / AGROVOC concepts ---
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000084`,
      termLabel: 'T cell',
      definition: 'A type of lymphocyte whose defining characteristic is the expression of a T cell receptor complex.',
      hasChildren: true,
      descendantCount: 185,
      path: [{ termIri: `${OBO_BASE}CL_0000542`, termLabel: 'lymphocyte' }],
      synonyms: [{ label: 'T lymphocyte', language: 'en' }],
      children: [
        { termIri: `${OBO_BASE}CL_0000624`, termLabel: 'CD4-positive T cell', hasChildren: false, descendantCount: 0 },
      ],
      versionOverrides: { [CL_PINNED_VERSION]: { descendantCount: 172 } },
      rankOrder: 11,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000540`,
      termLabel: 'neuron',
      definition: 'The basic cellular unit of nervous tissue.',
      hasChildren: true,
      descendantCount: 320,
      path: [{ termIri: `${OBO_BASE}CL_0002319`, termLabel: 'neural cell' }],
      synonyms: [{ label: 'nerve cell', language: 'en' }],
      children: [
        { termIri: `${OBO_BASE}CL_0000100`, termLabel: 'motor neuron', hasChildren: true, descendantCount: 40 },
      ],
      versionOverrides: { [CL_PINNED_VERSION]: { descendantCount: 305 } },
      rankOrder: 12,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0009999`,
      termLabel: 'synthetic latest-only cell',
      definition: 'Synthetic concept present only in the latest CL release to test pinned-release absence.',
      hasChildren: false,
      descendantCount: 0,
      path: [{ termIri: `${OBO_BASE}CL_0000000`, termLabel: 'cell' }],
      onlyVersions: [CL_LATEST_VERSION],
      rankOrder: 19,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0005634`,
      termLabel: 'nucleus',
      definition: 'A membrane-bounded organelle of eukaryotic cells in which chromosomes are housed.',
      hasChildren: true,
      descendantCount: 410,
      path: [{ termIri: `${OBO_BASE}GO_0043231`, termLabel: 'intracellular membrane-bounded organelle' }],
      synonyms: [{ label: 'cell nucleus', language: 'en' }],
      rankOrder: 10,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'UBERON',
      termIri: `${OBO_BASE}UBERON_0000948`,
      termLabel: 'heart',
      definition: 'A myogenic muscular circulatory organ found in the vertebrate cardiovascular system.',
      hasChildren: true,
      descendantCount: 150,
      path: [{ termIri: `${OBO_BASE}UBERON_0000062`, termLabel: 'organ' }],
      rankOrder: 10,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'DOID',
      termIri: `${OBO_BASE}DOID_1909`,
      termLabel: 'melanoma',
      definition: 'A cell type cancer that has material basis in abnormally proliferating melanocytes.',
      hasChildren: true,
      descendantCount: 42,
      path: [{ termIri: `${OBO_BASE}DOID_0050687`, termLabel: 'cell type cancer' }],
      synonyms: [
        { label: 'mélanome malin', language: 'fr' },
        { label: 'Melanom', language: 'de' },
      ],
      children: [
        { termIri: `${OBO_BASE}DOID_6689`, termLabel: 'amelanotic melanoma', hasChildren: false, descendantCount: 0 },
      ],
      rankOrder: 10,
    },
    {
      sourceSystem: 'agroportal',
      sourceAcronym: 'AGROVOC',
      termIri: 'http://aims.fao.org/aos/agrovoc/c_1437',
      termLabel: 'cellular agriculture',
      definition: 'Production of agricultural products from cell cultures.',
      hasChildren: true,
      descendantCount: 14,
      path: [{ termIri: 'http://aims.fao.org/aos/agrovoc/c_203', termLabel: 'agriculture' }],
      synonyms: [{ label: 'agriculture cellulaire', language: 'fr' }],
      rankOrder: 45,
    },

    // --- Core "cellular" / "cellu" concepts with multi-source ambiguity ---
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0009987`,
      termLabel: 'cellular process',
      definition: 'Any process that is carried out at the cellular level.',
      hasChildren: true,
      descendantCount: 18240,
      path: [{ termIri: `${OBO_BASE}GO_0008150`, termLabel: 'biological_process' }],
      children: [
        { termIri: `${OBO_BASE}GO_0045333`, termLabel: 'cellular respiration', hasChildren: true, descendantCount: 180 },
        { termIri: `${OBO_BASE}GO_0090398`, termLabel: 'cellular senescence', hasChildren: true, descendantCount: 42 },
      ],
      rankOrder: 10,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'NCIT',
      termIri: `${OBO_BASE}NCIT_C20480`,
      termLabel: 'cellular process',
      definition: 'Biochemical and biophysical activities occurring within a cell.',
      hasChildren: true,
      descendantCount: 310,
      path: [{ termIri: `${OBO_BASE}NCIT_C17828`, termLabel: 'Biological Process' }],
      rankOrder: 25,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0005575`,
      termLabel: 'cellular component',
      definition: 'A location, relative to cellular compartments and structures, occupied by a macromolecular machine.',
      hasChildren: true,
      descendantCount: 4210,
      path: [{ termIri: `${OBO_BASE}GO_0003674`, termLabel: 'gene ontology root' }],
      rankOrder: 12,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'NCIT',
      termIri: `${OBO_BASE}NCIT_C12509`,
      termLabel: 'cellular component',
      definition: 'A subcellular anatomical structure.',
      hasChildren: true,
      descendantCount: 85,
      path: [{ termIri: `${OBO_BASE}NCIT_C12508`, termLabel: 'cell' }],
      rankOrder: 26,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0051716`,
      termLabel: 'cellular response to stimulus',
      definition: 'Any process that results in a change in state or activity of a cell as a result of a stimulus.',
      hasChildren: true,
      descendantCount: 3100,
      path: [{ termIri: `${OBO_BASE}GO_0009987`, termLabel: 'cellular process' }],
      rankOrder: 14,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0045333`,
      termLabel: 'cellular respiration',
      definition: 'The enzymatic release of energy from organic compounds inside cells.',
      hasChildren: true,
      descendantCount: 180,
      path: [{ termIri: `${OBO_BASE}GO_0009987`, termLabel: 'cellular process' }],
      rankOrder: 16,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0090398`,
      termLabel: 'cellular senescence',
      definition: 'A cell aging process stimulated in response to cellular stress.',
      hasChildren: true,
      descendantCount: 42,
      path: [{ termIri: `${OBO_BASE}GO_0009987`, termLabel: 'cellular process' }],
      rankOrder: 18,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0019725`,
      termLabel: 'cellular homeostasis',
      definition: 'Any process involved in the maintenance of an internal steady state at the level of the cell.',
      hasChildren: true,
      descendantCount: 95,
      path: [{ termIri: `${OBO_BASE}GO_0009987`, termLabel: 'cellular process' }],
      rankOrder: 19,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0051641`,
      termLabel: 'cellular localization',
      definition: 'A cellular localization process whereby a substance is transported to a location within a cell.',
      hasChildren: true,
      descendantCount: 210,
      path: [{ termIri: `${OBO_BASE}GO_0009987`, termLabel: 'cellular process' }],
      rankOrder: 20,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0044237`,
      termLabel: 'cellular metabolic process',
      definition: 'The chemical reactions and pathways by which individual cells transform chemical substances.',
      hasChildren: true,
      descendantCount: 5400,
      path: [{ termIri: `${OBO_BASE}GO_0009987`, termLabel: 'cellular process' }],
      rankOrder: 21,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000003`,
      termLabel: 'native cell',
      definition: 'A cell that is found in a natural setting.',
      hasChildren: true,
      descendantCount: 2200,
      path: [{ termIri: `${OBO_BASE}CL_0000000`, termLabel: 'cell' }],
      rankOrder: 22,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'GO',
      termIri: `${OBO_BASE}GO_0030154`,
      termLabel: 'cell differentiation',
      definition: 'The cellular developmental process in which a relatively unspecialized cell acquires specialized features.',
      hasChildren: true,
      descendantCount: 890,
      path: [{ termIri: `${OBO_BASE}GO_0009987`, termLabel: 'cellular process' }],
      rankOrder: 23,
    },
    {
      sourceSystem: 'bioportal',
      sourceAcronym: 'CL',
      termIri: `${OBO_BASE}CL_0000548`,
      termLabel: 'animal cell',
      definition: 'A native cell that is part of an animal.',
      hasChildren: true,
      descendantCount: 1900,
      path: [{ termIri: `${OBO_BASE}CL_0000003`, termLabel: 'native cell' }],
      rankOrder: 24,
    },
  ];

  // Add 30 deterministic synthetic "cellular ..." terms so "cell", "cellu", and "cellular"
  // reliably span > 1 page (pageSize=25) and exercise pagination cleanly.
  const extraTopics = [
    'cellular adhesion',
    'cellular architecture',
    'cellular assembly',
    'cellular autophagy',
    'cellular barrier',
    'cellular bioenergetics',
    'cellular budding',
    'cellular calcification',
    'cellular chemotaxis',
    'cellular clearance',
    'cellular cohesion',
    'cellular compartmentation',
    'cellular contractility',
    'cellular cross-talk',
    'cellular cycle regulation',
    'cellular detoxification',
    'cellular division plane',
    'cellular endocytosis',
    'cellular exocytosis',
    'cellular fusion',
    'cellular glycolysis',
    'cellular hydration',
    'cellular immunity',
    'cellular junction',
    'cellular motility',
    'cellular polarity',
    'cellular proliferation',
    'cellular signaling',
    'cellular stress response',
    'cellular transport',
  ];

  for (let i = 0; i < extraTopics.length; i++) {
    const topic = extraTopics[i]!;
    const code = String(90001 + i).padStart(7, '0');
    const acronym = i % 3 === 0 ? 'GO' : i % 3 === 1 ? 'CL' : 'NCIT';
    const iri = `${OBO_BASE}${acronym}_${code}`;
    core.push({
      sourceSystem: 'bioportal',
      sourceAcronym: acronym,
      termIri: iri,
      termLabel: topic,
      definition: `Synthetic benchmark concept for ${topic}.`,
      hasChildren: i % 2 === 0,
      descendantCount: i % 2 === 0 ? 10 + i : 0,
      path: [
        {
          termIri: acronym === 'GO' ? `${OBO_BASE}GO_0009987` : `${OBO_BASE}${acronym}_0000000`,
          termLabel: acronym === 'GO' ? 'cellular process' : 'cell',
        },
      ],
      rankOrder: 100 + i,
    });
  }

  return core;
}

export const SYNTHETIC_CONCEPTS: readonly SyntheticConcept[] = buildSyntheticConcepts();

const OBO_COMPACT_RE = /^([A-Za-z][A-Za-z0-9]*)[:_]([0-9]+)$/;
const SCHEME_IRI_RE = /^[A-Za-z][A-Za-z0-9+.-]*:\S+$/;

/**
 * Exact Java parity with org.metadatacenter.terms.store.TermIdentifiers.exactIris (commit 7e059cf9).
 * Preserves case, escaping and leading zeroes; no suffix scan or namespace guessing.
 */
export function exactIris(query: string): readonly string[] {
  if (!query || (!query.includes(':') && !query.includes('_'))) return [];
  const compact = OBO_COMPACT_RE.exec(query);
  if (compact) {
    return [query, `${OBO_BASE}${compact[1]}_${compact[2]}`];
  }
  return SCHEME_IRI_RE.test(query) ? [query] : [];
}

function foldAsciiDiacritics(value: string): string {
  return value
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase();
}

function tokensOf(value: string): string[] {
  return foldAsciiDiacritics(value)
    .split(/[^a-z0-9]+/)
    .filter((t) => t.length > 0);
}

function matchesTokensPrefix(candidateText: string, queryTokens: readonly string[]): boolean {
  if (queryTokens.length === 0) return false;
  const candTokens = tokensOf(candidateText);
  return queryTokens.every((qt) => candTokens.some((ct) => ct.startsWith(qt)));
}

function scoreNameMatch(label: string, query: string): number {
  const fl = foldAsciiDiacritics(label);
  const fq = foldAsciiDiacritics(query);
  if (fl === fq) return 0;
  if (fl.startsWith(fq)) return 1;
  return 2;
}

function resolveVersionForSource(
  source: SyntheticSource,
  requestedVersion?: { readonly id: string } | 'latest',
): { readonly ok: true; readonly version: SyntheticVersion } | { readonly ok: false; readonly reason: string } {
  if (!requestedVersion || requestedVersion === 'latest') {
    return { ok: true, version: source.versions[0]! };
  }
  const found = source.versions.find((v) => v.id === requestedVersion.id);
  if (!found) {
    return { ok: false, reason: 'versionNotHeld' };
  }
  return { ok: true, version: found };
}

function buildSourceBlock(
  source: SyntheticSource,
  version: SyntheticVersion,
  includeVersions: boolean,
): Record<string, unknown> {
  return {
    sourceSystem: source.sourceSystem,
    sourceAcronym: source.sourceAcronym,
    sourceName: source.sourceName,
    sourceIri: source.sourceIri,
    served: 'local',
    authority: source.authority,
    authorityLabel: source.authorityLabel,
    pinnable: true,
    version: {
      id: version.id,
      effectiveDate: version.effectiveDate,
      declaredVersion: version.declaredVersion,
    },
    versionCount: source.versions.length,
    ...(includeVersions ? { versions: source.versions } : {}),
  };
}

function unavailableSourceBlock(
  sourceSystem: string,
  sourceAcronym: string,
  reason: string,
  requestedVersion?: { readonly id: string },
): Record<string, unknown> {
  return {
    sourceSystem,
    sourceAcronym,
    served: 'unavailable',
    pinnable: false,
    reason,
    ...(requestedVersion ? { requestedVersion } : {}),
  };
}

interface MatchedCandidate {
  readonly concept: SyntheticConcept;
  readonly version: SyntheticVersion;
  readonly matchType: 'identifier' | 'termLabel' | 'synonym';
  readonly matchedLabels?: readonly SyntheticLabel[];
  readonly tierScore: number; // 0 = identifier, 1 = exact termLabel, 2 = prefix termLabel, 3 = other termLabel, 4 = synonym
}

function applyVersionOverrides(concept: SyntheticConcept, versionId: string): SyntheticConcept {
  const override = concept.versionOverrides?.[versionId];
  if (!override) return concept;
  return {
    ...concept,
    descendantCount: override.descendantCount ?? concept.descendantCount,
    path: override.path ?? concept.path,
    termLabel: override.termLabel ?? concept.termLabel,
  };
}

/**
 * Executes a schema-faithful POST /search query over the synthetic corpus.
 */
export function executeSyntheticSearch(body: SearchRequestBody): { readonly status: number; readonly json: unknown } {
  const query = (body.query ?? '').trim();
  const requestedTypes = body.types && body.types.length > 0 ? [...body.types] : ['ontology', 'branch', 'class', 'valueSet'];
  const limit = Math.max(1, Math.min(500, body.limit ?? 25));
  const offset = Math.max(0, body.offset ?? 0);
  const includeVersions = body.includeVersions === true;
  const requestedSources = body.sources ?? [];
  const isScoped = requestedSources.length > 0;

  if (!query) {
    return { status: 400, json: { message: 'Query must not be blank.' } };
  }
  if (!isScoped && query.length < 2) {
    return { status: 400, json: { message: 'Corpus-wide search needs at least two characters.' } };
  }

  // Resolve eligible sources + versions (preserving unavailable sources accurately)
  const activeSources = new Map<string, { readonly source: SyntheticSource; readonly version: SyntheticVersion }>();
  const sourceBlocks = new Map<string, Record<string, unknown>>();

  if (isScoped) {
    for (const sel of requestedSources) {
      const sys = (sel.sourceSystem || 'bioportal').toLowerCase();
      const src =
        SOURCE_BY_KEY.get(`${sys}\u0000${sel.sourceAcronym}`) ??
        (!sel.sourceSystem ? SOURCE_BY_ACRONYM.get(sel.sourceAcronym) : undefined);
      if (!src) {
        sourceBlocks.set(
          `${sys}\u0000${sel.sourceAcronym}`,
          unavailableSourceBlock(sys, sel.sourceAcronym, 'sourceUnknown'),
        );
        continue;
      }
      const resolved = resolveVersionForSource(src, sel.version);
      if (!resolved.ok) {
        sourceBlocks.set(
          `${src.sourceSystem}\u0000${src.sourceAcronym}`,
          unavailableSourceBlock(
            src.sourceSystem,
            src.sourceAcronym,
            resolved.reason,
            typeof sel.version === 'object' ? sel.version : undefined,
          ),
        );
        continue;
      }
      const key = `${src.sourceSystem}\u0000${src.sourceAcronym}`;
      activeSources.set(key, { source: src, version: resolved.version });
      sourceBlocks.set(key, buildSourceBlock(src, resolved.version, includeVersions));
    }
  } else {
    for (const src of SYNTHETIC_SOURCES) {
      const key = `${src.sourceSystem}\u0000${src.sourceAcronym}`;
      activeSources.set(key, { source: src, version: src.versions[0]! });
    }
  }

  // Exact identifier candidates (TermIdentifiers.java rules)
  const idTargets = new Set(exactIris(query));
  const queryTokens = tokensOf(query);
  const foldedQuery = foldAsciiDiacritics(query);

  // Match concepts within activeSources (deduplicated per source + termIri; exact ID wins over name match)
  const matched: MatchedCandidate[] = [];
  for (const rawConcept of SYNTHETIC_CONCEPTS) {
    const sKey = `${rawConcept.sourceSystem}\u0000${rawConcept.sourceAcronym}`;
    const entry = activeSources.get(sKey);
    if (!entry) continue;
    if (rawConcept.onlyVersions && !rawConcept.onlyVersions.includes(entry.version.id)) continue;

    const concept = applyVersionOverrides(rawConcept, entry.version.id);
    const isExactId = idTargets.has(concept.termIri);

    if (isExactId) {
      matched.push({
        concept,
        version: entry.version,
        matchType: 'identifier',
        tierScore: 0,
      });
      continue;
    }

    // Never match partial OBO codes like "CL:00000" as identifier; only match genuine name/synonym tokens
    const looksLikePartialId = /^[A-Za-z][A-Za-z0-9]*:[0-9]*$/.test(query);
    if (looksLikePartialId) continue;

    if (matchesTokensPrefix(concept.termLabel, queryTokens)) {
      const nameRank = scoreNameMatch(concept.termLabel, query);
      matched.push({
        concept,
        version: entry.version,
        matchType: 'termLabel',
        tierScore: 1 + nameRank,
      });
      continue;
    }

    const matchedSynonyms = (concept.synonyms ?? []).filter((syn) => matchesTokensPrefix(syn.label, queryTokens));
    if (matchedSynonyms.length > 0) {
      matched.push({
        concept,
        version: entry.version,
        matchType: 'synonym',
        matchedLabels: matchedSynonyms.slice(0, 2),
        tierScore: 4,
      });
    }
  }

  // Order groups deterministically: identifier matches first, then exact label, prefix, synonym, then rankOrder
  matched.sort((a, b) => {
    if (a.tierScore !== b.tierScore) return a.tierScore - b.tierScore;
    if (a.concept.rankOrder !== b.concept.rankOrder) return a.concept.rankOrder - b.concept.rankOrder;
    const labelCmp = a.concept.termLabel.toLowerCase().localeCompare(b.concept.termLabel.toLowerCase());
    if (labelCmp !== 0) return labelCmp;
    return a.concept.termIri.localeCompare(b.concept.termIri);
  });

  // Group by folded label (mirroring SearchIndexStore's label-grouped paging)
  const groupCandidates = (list: readonly MatchedCandidate[]) => {
    const groups = new Map<string, MatchedCandidate[]>();
    for (const item of list) {
      const gKey = item.concept.termLabel.toLowerCase();
      const bucket = groups.get(gKey);
      if (bucket) bucket.push(item);
      else groups.set(gKey, [item]);
    }
    return [...groups.values()];
  };

  const results: Record<string, unknown> = {};
  const includeSourceForHit = (srcSystem: string, srcAcronym: string): void => {
    const key = `${srcSystem}\u0000${srcAcronym}`;
    if (!sourceBlocks.has(key)) {
      const entry = activeSources.get(key);
      if (entry) {
        sourceBlocks.set(key, buildSourceBlock(entry.source, entry.version, includeVersions));
      }
    }
  };

  // Realism: broad unscoped "cell" reports capped 10000+ badges just like TERMINOLOGY-ROADMAP.md
  const isBroadCappedCorpus = !isScoped && (foldedQuery === 'cell' || foldedQuery === 'cel');

  if (requestedTypes.includes('class')) {
    const groups = groupCandidates(matched);
    const pageGroups = groups.slice(offset, offset + limit);
    const collection = pageGroups.flatMap((g) =>
      g.map((m) => {
        includeSourceForHit(m.concept.sourceSystem, m.concept.sourceAcronym);
        return {
          type: 'class',
          sourceSystem: m.concept.sourceSystem,
          sourceAcronym: m.concept.sourceAcronym,
          termIri: m.concept.termIri,
          termType: 'class',
          termLabel: m.concept.termLabel,
          matchType: m.matchType,
          ...(m.matchedLabels ? { matchedLabels: m.matchedLabels } : {}),
          obsolete: m.concept.obsolete ?? false,
          hasChildren: m.concept.hasChildren,
          descendantCount: m.concept.descendantCount,
          ...(m.concept.path ? { path: m.concept.path } : {}),
          ...(m.concept.synonyms ? { names: m.concept.synonyms } : {}),
          ...(m.concept.definition ? { definition: m.concept.definition } : {}),
          ...(m.concept.imported ? { imported: true } : {}),
        };
      }),
    );

    results['class'] = {
      totalCount: isBroadCappedCorpus ? 10000 : matched.length,
      countCapped: isBroadCappedCorpus,
      distinctLabelCount: isBroadCappedCorpus ? 10000 : groups.length,
      distinctLabelCountCapped: isBroadCappedCorpus,
      collection,
      request: { limit, offset },
      currentOffset: offset,
    };
  }

  if (requestedTypes.includes('branch')) {
    // Leaves are never returned as branches (exact contract from identifier_coverage.py & SearchIndexStore)
    const branchMatches = matched.filter((m) => m.concept.hasChildren && m.concept.descendantCount > 0);
    const groups = groupCandidates(branchMatches);
    const pageGroups = groups.slice(offset, offset + limit);
    const collection = pageGroups.flatMap((g) =>
      g.map((m) => {
        includeSourceForHit(m.concept.sourceSystem, m.concept.sourceAcronym);
        return {
          type: 'branch',
          sourceSystem: m.concept.sourceSystem,
          sourceAcronym: m.concept.sourceAcronym,
          termBaseIri: m.concept.termIri,
          termBaseLabel: m.concept.termLabel,
          descendantCount: m.concept.descendantCount,
          matchType: m.matchType,
          ...(m.matchedLabels ? { matchedLabels: m.matchedLabels } : {}),
          obsolete: m.concept.obsolete ?? false,
          ...(m.concept.path ? { path: m.concept.path } : {}),
          ...(m.concept.examples ? { examples: m.concept.examples } : {}),
          ...(m.concept.synonyms ? { names: m.concept.synonyms } : {}),
          ...(m.concept.imported ? { imported: true } : {}),
        };
      }),
    );

    results['branch'] = {
      totalCount: isBroadCappedCorpus ? 10000 : branchMatches.length,
      countCapped: isBroadCappedCorpus,
      distinctLabelCount: isBroadCappedCorpus ? 10000 : groups.length,
      distinctLabelCountCapped: isBroadCappedCorpus,
      collection,
      request: { limit, offset },
      currentOffset: offset,
    };
  }

  if (requestedTypes.includes('ontology')) {
    const countsBySource = new Map<string, number>();
    for (const m of matched) {
      const k = `${m.concept.sourceSystem}\u0000${m.concept.sourceAcronym}`;
      countsBySource.set(k, (countsBySource.get(k) ?? 0) + 1);
    }
    const ontHits: {
      readonly source: SyntheticSource;
      readonly matchType: 'sourceAcronym' | 'sourceName' | 'terms';
      readonly matchCount: number;
    }[] = [];

    for (const [k, entry] of activeSources) {
      const count = countsBySource.get(k) ?? 0;
      const byAcronym = entry.source.sourceAcronym.toLowerCase() === foldedQuery;
      const byName = matchesTokensPrefix(entry.source.sourceName, queryTokens);
      if (byAcronym || byName || count > 0) {
        ontHits.push({
          source: entry.source,
          matchType: byAcronym ? 'sourceAcronym' : byName ? 'sourceName' : 'terms',
          matchCount: count,
        });
      }
    }

    if (body.ontologyOrder === 'matches') {
      ontHits.sort((a, b) => b.matchCount - a.matchCount || a.source.sourceAcronym.localeCompare(b.source.sourceAcronym));
    } else {
      const tier = (t: string) => (t === 'sourceAcronym' ? 0 : t === 'sourceName' ? 1 : 2);
      ontHits.sort(
        (a, b) =>
          tier(a.matchType) - tier(b.matchType) ||
          b.matchCount - a.matchCount ||
          a.source.sourceAcronym.localeCompare(b.source.sourceAcronym),
      );
    }

    const sliced = ontHits.slice(offset, offset + limit);
    const collection = sliced.map((h) => {
      includeSourceForHit(h.source.sourceSystem, h.source.sourceAcronym);
      return {
        type: 'ontology',
        sourceSystem: h.source.sourceSystem,
        sourceAcronym: h.source.sourceAcronym,
        termCount: h.source.termCount,
        matchType: h.matchType,
        matchCount: h.matchCount,
      };
    });

    results['ontology'] = {
      totalCount: ontHits.length,
      countCapped: false,
      collection,
      request: { limit, offset },
      currentOffset: offset,
    };
  }

  if (requestedTypes.includes('valueSet')) {
    const vsActive = activeSources.has('bioportal\u0000CEDARVS');
    const vsMatches =
      vsActive && (foldedQuery.includes('cell') || foldedQuery.includes('epith') || idTargets.has(`${OBO_BASE}CL_0000066`))
        ? [
            {
              type: 'valueSet',
              sourceSystem: 'bioportal',
              sourceAcronym: 'CEDARVS',
              termBaseIri: 'https://metadatacenter.org/terminology/value-sets/cedarvs/cell-types',
              termBaseLabel: 'Synthetic Cell Type Panel',
              termCount: 12,
              matchType: 'member',
              matchedTerms: [{ termIri: `${OBO_BASE}CL_0000066`, termLabel: 'epithelial cell' }],
            },
          ]
        : [];
    if (vsMatches.length > 0) includeSourceForHit('bioportal', 'CEDARVS');
    const sliced = vsMatches.slice(offset, offset + limit);
    results['valueSet'] = {
      totalCount: vsMatches.length,
      countCapped: false,
      collection: sliced,
      request: { limit, offset },
      currentOffset: offset,
    };
  }

  return {
    status: 200,
    json: {
      query,
      sources: [...sourceBlocks.values()],
      results,
    },
  };
}

/**
 * Executes a schema-faithful GET /search/hierarchy lookup over the synthetic corpus.
 */
export function executeSyntheticHierarchy(params: URLSearchParams): { readonly status: number; readonly json: unknown } {
  const acronym = params.get('source_acronym') ?? '';
  const termIri = params.get('term_iri') ?? '';
  const versionId = params.get('version_id') ?? undefined;
  const offset = Math.max(0, Number(params.get('offset') ?? '0') || 0);
  const limit = Math.max(1, Math.min(500, Number(params.get('limit') ?? '100') || 100));

  const source = SOURCE_BY_ACRONYM.get(acronym);
  if (!source) {
    return { status: 404, json: { message: `Source ${acronym} is not held locally.` } };
  }
  const version = versionId ? source.versions.find((v) => v.id === versionId) : source.versions[0]!;
  if (!version) {
    return { status: 404, json: { message: `Release ${versionId} is not held for ${acronym}.` } };
  }

  const rawConcept = SYNTHETIC_CONCEPTS.find((c) => c.sourceAcronym === acronym && c.termIri === termIri);
  if (!rawConcept || (rawConcept.onlyVersions && !rawConcept.onlyVersions.includes(version.id))) {
    return {
      status: 404,
      json: { message: `Term ${termIri} is not held in ${acronym} at release ${version.declaredVersion}.` },
    };
  }

  const concept = applyVersionOverrides(rawConcept, version.id);
  const allChildren = concept.children ?? [];
  const children = allChildren.slice(offset, offset + limit);
  return {
    status: 200,
    json: {
      sourceSystem: source.sourceSystem,
      sourceAcronym: source.sourceAcronym,
      source: buildSourceBlock(source, version, false),
      termIri: concept.termIri,
      termLabel: concept.termLabel,
      ...(concept.path ? { path: concept.path } : {}),
      children,
      totalCount: allChildren.length,
      currentOffset: offset,
      descendantCount: concept.descendantCount,
      ...(concept.definition ? { definition: concept.definition } : {}),
      ...(concept.imported ? { imported: true } : {}),
    },
  };
}

/**
 * Executes a schema-faithful POST /properties/search lookup.
 */
export function executeSyntheticPropertySearch(body: {
  readonly query?: string;
  readonly limit?: number;
  readonly offset?: number;
}): { readonly status: number; readonly json: unknown } {
  const limit = Math.max(1, Math.min(500, body.limit ?? 25));
  const offset = Math.max(0, body.offset ?? 0);
  const q = foldAsciiDiacritics((body.query ?? '').trim());
  const all = [
    {
      sourceAcronym: 'CL',
      versionId: CL_LATEST_VERSION,
      property: {
        iri: 'http://purl.obolibrary.org/obo/RO_0001025',
        kind: 'object',
        label: 'located in cellular component',
        obsolete: false,
        hasChildren: false,
      },
    },
  ];
  const matched = q.length > 0 ? all.filter((p) => foldAsciiDiacritics(p.property.label).includes(q)) : [];
  return {
    status: 200,
    json: {
      totalCount: matched.length,
      currentOffset: offset,
      request: { limit, offset },
      items: matched.slice(offset, offset + limit),
    },
  };
}

/**
 * Executes a schema-faithful POST /bioportal/integrated-search lookup (for selectionMode="term" + fieldConstraints).
 */
export function executeSyntheticIntegratedSearch(body: {
  readonly inputText?: string;
  readonly limit?: number;
  readonly offset?: number;
  readonly valueConstraints?: {
    readonly ontologies?: readonly { readonly acronym?: string; readonly version?: { readonly id?: string } }[];
    readonly branches?: readonly { readonly acronym?: string; readonly uri?: string; readonly version?: { readonly id?: string } }[];
    readonly classes?: readonly { readonly source?: string; readonly uri?: string }[];
  };
}): { readonly status: number; readonly json: unknown } {
  const query = (body.inputText ?? '').trim();
  const limit = Math.max(1, Math.min(500, body.limit ?? 25));
  const offset = Math.max(0, body.offset ?? 0);
  const vc = body.valueConstraints ?? {};

  const allowedAcronyms = new Set<string>();
  const allowedPins = new Map<string, string>();
  for (const ont of vc.ontologies ?? []) {
    if (ont.acronym) {
      allowedAcronyms.add(ont.acronym);
      if (ont.version?.id) allowedPins.set(ont.acronym, ont.version.id);
    }
  }
  for (const br of vc.branches ?? []) {
    if (br.acronym) {
      allowedAcronyms.add(br.acronym);
      if (br.version?.id) allowedPins.set(br.acronym, br.version.id);
    }
  }
  for (const cls of vc.classes ?? []) {
    if (cls.source) allowedAcronyms.add(cls.source);
  }

  const sources = [...allowedAcronyms].map((acronym) => ({
    sourceAcronym: acronym,
    ...(allowedPins.has(acronym) ? { version: { id: allowedPins.get(acronym)! } } : {}),
  }));

  const searchRes = executeSyntheticSearch({
    query,
    types: ['class'],
    sources: sources.length > 0 ? sources : undefined,
    limit,
    offset,
  });

  if (searchRes.status !== 200) return searchRes;
  const payload = searchRes.json as {
    results?: { class?: { totalCount: number; countCapped: boolean; collection: readonly Record<string, unknown>[] } };
  };
  const cls = payload.results?.class;
  const hits = cls?.collection ?? [];

  return {
    status: 200,
    json: {
      totalCount: cls?.totalCount ?? 0,
      countCapped: cls?.countCapped ?? false,
      currentOffset: offset,
      request: { limit, offset },
      collection: hits.map((h) => ({
        '@id': h['termIri'],
        prefLabel: h['termLabel'],
        source: `https://data.bioontology.org/ontologies/${h['sourceAcronym']}`,
        type: 'OntologyClass',
        ...(h['definition'] ? { definition: h['definition'] } : {}),
      })),
    },
  };
}
