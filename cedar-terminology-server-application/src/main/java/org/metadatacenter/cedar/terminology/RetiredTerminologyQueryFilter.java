package org.metadatacenter.cedar.terminology;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import org.metadatacenter.util.http.CedarResponse;
import java.util.Map;

/** Refuse retired query names instead of silently dropping a source, release or identifier. */
@PreMatching
public class RetiredTerminologyQueryFilter implements ContainerRequestFilter {
  @Override public void filter(ContainerRequestContext request) {
    String path = request.getUriInfo().getPath();
    if (!request.getMethod().equals("GET") || !(path.equals("search/hierarchy")
        || path.equals("properties") || path.startsWith("properties/"))) return;
    var query = request.getUriInfo().getQueryParameters();
    for (var name : Map.of("sourceAcronym", "source_acronym", "versionId", "version_id",
        "termIri", "term_iri", "propertyIri", "property_iri").entrySet()) {
      if (query.containsKey(name.getKey())) {
        request.abortWith(CedarResponse.badRequest()
            .message("Use " + name.getValue() + "; " + name.getKey() + " is no longer supported.").build());
        return;
      }
    }
  }
}
