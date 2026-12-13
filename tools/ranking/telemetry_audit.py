"""Read-only picker audit. Emit counts, never search text, concept IDs or sessions."""
import json
from pathlib import Path
import sys
from audit_store import readonly


def audit(db):
    # Avoid exposing arbitrary surface values, including from malformed or old clients.
    cursor = db.execute("""
        SELECT CASE WHEN surface IN ('termFold','branchFold','ontologyTab','narrowingPanel')
                    THEN surface ELSE 'unknown' END AS kind,
               count(*) AS events, count(DISTINCT query) AS queries,
               count(DISTINCT nullif(session_id,'')) AS sessions,
               count(DISTINCT nullif(formula_version,'')) AS formulas,
               count(DISTINCT shown_rank) AS positions,
               sum(narrowed=1) AS restricted,
               sum(shown_rank<0 OR shown_rank>=fold_size OR page_offset<0) AS invalid_position,
               sum(coalesce(session_id,'')='') AS missing_session,
               sum(coalesce(formula_version,'')='') AS missing_formula,
               sum(surface IN ('termFold','branchFold') AND coalesce(term_iri,'')='') AS missing_term,
               sum(length(trim(query))>0) AS contains_query,
               sum(coalesce(term_iri,'')!='') AS contains_iri
        FROM picker_selection GROUP BY kind ORDER BY kind
    """)
    columns = [c[0] for c in cursor.description]
    rows = [dict(zip(columns, row)) for row in cursor]
    unrestricted, unique = db.execute("""
        SELECT coalesce(sum(n),0), count(*) FROM (
          SELECT count(*) AS n FROM picker_selection WHERE narrowed=0
          GROUP BY acronym, period, query, surface,
                   coalesce(nullif(session_id,''),cast(id AS TEXT))
        )
    """).fetchone()
    return dict(surfaces=rows, unrestricted=unrestricted, monthly_count_after_dedup=unique,
                selection_only=True, usable_for_position_correction=False,
                missing=["visible alternatives", "presentation ID", "saved or removed outcome",
                         "catalog revision", "sort mode"])


if __name__ == "__main__":
    print(json.dumps(audit(readonly(Path(sys.argv[1]))), indent=2))
