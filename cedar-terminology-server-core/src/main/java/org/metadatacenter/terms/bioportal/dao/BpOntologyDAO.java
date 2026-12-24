package org.metadatacenter.terms.bioportal.dao;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.client5.http.fluent.Request;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.util.Timeout;
import org.metadatacenter.terms.bioportal.domainObjects.*;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.util.HttpUtil;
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

public class BpOntologyDAO {

  private final String bpApiBase;
  private final int connectTimeout;
  private final int socketTimeout;

  private static final Logger logger = LoggerFactory.getLogger(BpOntologyDAO.class);

  public BpOntologyDAO(String bpApiBase, int connectTimeout, int socketTimeout) {
    this.bpApiBase = bpApiBase;
    this.connectTimeout = connectTimeout;
    this.socketTimeout = socketTimeout;
  }

  public BpOntology find(String id, String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + Util.encodePathSegment(id) + "?" + BP_INCLUDE_ALL;
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The ontology was successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      if (bpResult == null || !bpResult.isObject()) {
        throw new HTTPException(Status.BAD_GATEWAY.getStatusCode());
      }
      return TOLERANT_MAPPER.convertValue(bpResult, BpOntology.class);
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public BpOntologySubmission getLatestSubmission(@Nullable String id, String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + id + "/latest_submission";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The latest submission was successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.convertValue(bpResult, BpOntologySubmission.class);
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpOntology> findAll(String apiKey) throws HTTPException, IOException {
    String url = bpApiBase + BP_ONTOLOGIES + "?" + BP_INCLUDE_ALL;
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The ontologies were successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      List<BpOntology> ontologies = new ArrayList<>();
      for (JsonNode n : bpResult) {
        ontologies.add(TOLERANT_MAPPER.convertValue(n, BpOntology.class));
      }
      return ontologies;
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public BpOntologyMetrics getOntologyMetrics(String id, String apiKey) throws IOException {
    String url = bpApiBase + BP_ONTOLOGIES + id + "/metrics";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The ontology metrics were successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.convertValue(bpResult, BpOntologyMetrics.class);
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpOntologyMetrics> getAllOntologyMetrics(String apiKey) throws IOException {
    String url = bpApiBase + "metrics";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The metrics of every ontology were successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      List<BpOntologyMetrics> metrics = new ArrayList<>();
      for (JsonNode n : bpResult) {
        metrics.add(TOLERANT_MAPPER.convertValue(n, BpOntologyMetrics.class));
      }
      return metrics;
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpOntologyCategory> getOntologyCategories(@Nullable String id, String apiKey) throws IOException {
    return getCategories(bpApiBase + BP_ONTOLOGIES + id + "/categories", apiKey);
  }

  public List<BpOntologyCategory> getAllCategories(String apiKey) throws IOException {
    return getCategories(bpApiBase + "categories", apiKey);
  }

  private List<BpOntologyCategory> getCategories(String url, String apiKey) throws IOException {
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The categories were successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      List<BpOntologyCategory> categories = new ArrayList<>();
      for (JsonNode n : bpResult) {
        categories.add(TOLERANT_MAPPER.convertValue(n, BpOntologyCategory.class));
      }
      return categories;
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpClass> getRootClasses(String id, String apiKey) throws IOException {
    String url = bpApiBase + BP_ONTOLOGIES + id + "/" + BP_CLASSES + "roots?include=prefLabel,hasChildren,created,synonym,definition";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // Success
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      List<BpClass> roots = new ArrayList<>();
      for (JsonNode n : bpResult) {
        roots.add(TOLERANT_MAPPER.convertValue(n, BpClass.class));
      }
      return roots;
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

  public List<BpProperty> getRootProperties(String id, String apiKey) throws IOException {
    String url = bpApiBase + BP_ONTOLOGIES + id + "/" + BP_PROPERTIES + "roots";
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
            connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // Success
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      List<BpProperty> roots = new ArrayList<>();
      for (JsonNode n : bpResult) {
        roots.add(TOLERANT_MAPPER.convertValue(n, BpProperty.class));
      }
      return roots;
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

}
