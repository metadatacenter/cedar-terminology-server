package org.metadatacenter.terms.bioportal.dao;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.client5.http.fluent.Request;
import org.apache.hc.core5.util.Timeout;
import org.metadatacenter.terms.bioportal.customObjects.BpPagedResults;
import org.metadatacenter.terms.bioportal.domainObjects.BpClass;
import org.metadatacenter.terms.bioportal.domainObjects.BpTreeNode;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.util.HttpUtil;
import org.metadatacenter.terms.util.ObjectConverter;
import org.metadatacenter.terms.util.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.core.Response.Status;
import org.metadatacenter.terms.util.BioPortalFailure;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.metadatacenter.cedar.terminology.util.Constants.*;

import static org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER;
import static org.metadatacenter.util.json.JsonMapper.TOLERANT_MAPPER;
import org.jspecify.annotations.Nullable;

public class BpClassDAO
{
  private final String bpApiBase;
  private final int connectTimeout;
  private final int socketTimeout;

  private static final Logger logger = LoggerFactory.getLogger(BpClassDAO.class);

  public BpClassDAO(String bpApiBase, int connectTimeout, int socketTimeout)
  {
    this.bpApiBase = bpApiBase;
    this.connectTimeout = connectTimeout;
    this.socketTimeout = socketTimeout;
  }

  public BpClass find(String id, String ontology, String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + Util.encodePathSegment(ontology) + "/" + BP_CLASSES + Util.encodeIfNeeded(id) + "?include=prefLabel,hasChildren,created,synonym,definition,properties,obsolete";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The class was successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      if (bpResult == null || !bpResult.isObject()) {
        throw new HTTPException(Status.BAD_GATEWAY.getStatusCode());
      }
      return TOLERANT_MAPPER.convertValue(bpResult, BpClass.class);
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public BpPagedResults<BpClass> findAllClassesInOntology(String ontology, int page, int pageSize, String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_CLASSES + "?include=prefLabel,hasChildren,created,synonym,definition"
        + "&page=" + page + "&pagesize=" + pageSize;
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The classes were successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<BpPagedResults<BpClass>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpTreeNode> getTree(String id, String ontology, String apiKey) throws IOException {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_CLASSES + id + "/tree";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The tree was successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return ObjectConverter.toBpTreeNodeList(bpResult);
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public BpPagedResults<BpClass> getChildren(String id, String ontology, int page, int pageSize, String apiKey) throws IOException
  {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_CLASSES + Util.encodeIfNeeded(id) + "/children?"
        + "&page=" + page + "&pagesize=" + pageSize + "&include=prefLabel,hasChildren,created,synonym,definition";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // Success
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<BpPagedResults<BpClass>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public BpPagedResults<BpClass> getDescendants(String id, String ontology, int page, int pageSize, String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_CLASSES + Util.encodeIfNeeded(id) + "/descendants?"
    + "&page=" + page + "&pagesize=" + pageSize + "&include=prefLabel,hasChildren,created,synonym,definition";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The descendants were successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      // BioPortal serves a bare empty array for leaf descendants (for example UBERON heart).
      // Only that empty shape is interchangeable with a page; malformed/nonempty arrays still fail.
      if (bpResult != null && bpResult.isArray() && bpResult.isEmpty()) {
        return new BpPagedResults<>(page, 0, 0, null, null, List.of());
      }
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<BpPagedResults<BpClass>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpClass> getParents(String id, String ontology, String apiKey) throws IOException
  {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_CLASSES
        + Util.encodeIfNeeded(id) + "/parents" + "?include=prefLabel,hasChildren,created,synonym,definition";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // Success
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      if (bpResult == null || !bpResult.isArray())
        throw new IOException("BioPortal returned an unreadable parent collection.");
      List<BpClass> children = new ArrayList<>();
      for (JsonNode n : bpResult) {
        if (!n.isObject() || !n.path("@id").isTextual() || n.path("@id").textValue().isBlank()
            || !n.path("links").path("ontology").isTextual()
            || n.path("links").path("ontology").textValue().isBlank())
          throw new IOException("BioPortal returned an incomplete parent record.");
        children.add(TOLERANT_MAPPER.convertValue(n, BpClass.class));
      }
      return children;
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public BpPagedResults<BpClass> findValueSetsByValueSetCollection(String vsCollection, int page, int pageSize, String apiKey)
    throws IOException
  {
    String url = bpApiBase + BP_SEARCH +
        "?also_search_provisional=true&valueset_roots_only=true&ontology_types=VALUE_SET_COLLECTION&ontologies="
        + vsCollection + "&page=" + page + "&pagesize=" + pageSize;
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // Success
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<BpPagedResults<BpClass>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public BpPagedResults<BpClass> findValuesByValueSet(String vsId, String vsCollection, int page, int pageSize, String apiKey)
    throws IOException
  {
    String url = bpApiBase + BP_ONTOLOGIES + vsCollection + "/classes/" + Util.encodeIfNeeded(vsId) + "/children?"
        + "page=" + page + "&pagesize=" + pageSize + "&include=prefLabel,hasChildren,created,synonym,definition";
    // In the case of the CADSR value sets collection, we also need to return the properties to be able to access to the
    // source terminology URI, which is stored using the property skos:relatedMatch, and to the VALIDVALUE, which is
    // stored using the skos:notation property.
    if (vsCollection.equals(CADSR_VALUE_SETS_ONTOLOGY)) {
      url = url + ",properties";
    }
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // Success
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<BpPagedResults<BpClass>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }


}
