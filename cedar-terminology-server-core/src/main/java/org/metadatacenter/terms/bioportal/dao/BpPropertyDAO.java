package org.metadatacenter.terms.bioportal.dao;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.client5.http.fluent.Request;
import org.apache.hc.core5.util.Timeout;
import org.metadatacenter.terms.bioportal.domainObjects.BpProperty;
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
import java.util.List;

import static org.metadatacenter.cedar.terminology.util.Constants.*;
import static org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER;
import static org.metadatacenter.util.json.JsonMapper.TOLERANT_MAPPER;
import org.jspecify.annotations.Nullable;

public class BpPropertyDAO
{
  private final String bpApiBase;
  private final int connectTimeout;
  private final int socketTimeout;

  private static final Logger logger = LoggerFactory.getLogger(BpPropertyDAO.class);

  public BpPropertyDAO(String bpApiBase, int connectTimeout, int socketTimeout)
  {
    this.bpApiBase = bpApiBase;
    this.connectTimeout = connectTimeout;
    this.socketTimeout = socketTimeout;
  }

  public BpProperty find(String id, String ontology, String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_PROPERTIES + id;

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The property was successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.convertValue(bpResult, BpProperty.class);
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpProperty> findAllPropertiesInOntology(String ontology, String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_PROPERTIES;
    logger.debug("BioPortal properties URL: {}", url);
    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The properties were successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<List<BpProperty>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpTreeNode> getTree(String id, String ontology, String apiKey) throws IOException {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_PROPERTIES + id + "/tree";
    logger.debug("BioPortal property tree URL: {}", url);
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

  public List<BpProperty> getChildren(String id, String ontology, String apiKey) throws IOException
  {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_PROPERTIES + id + "/children";

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // Success
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<List<BpProperty>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpProperty> getDescendants(String id, String ontology, String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_PROPERTIES + id + "/descendants";

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The descendants were successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<List<BpProperty>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpProperty> getParents(String id, String ontology, String apiKey) throws IOException
  {
    String url = bpApiBase + BP_ONTOLOGIES + ontology + "/" + BP_PROPERTIES + id + "/parents";

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // Success
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.readValue(STRICT_MAPPER.treeAsTokens(bpResult),
          new TypeReference<List<BpProperty>>() {});
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

}
