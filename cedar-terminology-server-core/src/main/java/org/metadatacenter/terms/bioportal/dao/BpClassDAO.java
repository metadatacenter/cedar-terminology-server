package org.metadatacenter.terms.bioportal.dao;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.core5.http.ClassicHttpResponse;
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
}
