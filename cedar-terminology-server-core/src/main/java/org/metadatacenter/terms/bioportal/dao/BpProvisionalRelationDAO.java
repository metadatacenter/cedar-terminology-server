package org.metadatacenter.terms.bioportal.dao;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.client5.http.fluent.Request;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.util.Timeout;
import org.metadatacenter.terms.bioportal.domainObjects.BpProvisionalRelation;
import org.metadatacenter.terms.util.HTTPException;
import org.metadatacenter.terms.util.HttpUtil;
import org.metadatacenter.terms.util.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.core.Response.Status;
import org.metadatacenter.terms.util.BioPortalFailure;
import java.io.IOException;

import static org.metadatacenter.cedar.terminology.util.Constants.BP_PROVISIONAL_RELATIONS;
import static org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER;
import static org.metadatacenter.util.json.JsonMapper.TOLERANT_MAPPER;

public class BpProvisionalRelationDAO {
  private final String bpApiBase;
  private final int connectTimeout;
  private final int socketTimeout;

  private static final Logger logger = LoggerFactory.getLogger(BpProvisionalRelationDAO.class);

  public BpProvisionalRelationDAO(String bpApiBase, int connectTimeout, int socketTimeout) {
    this.bpApiBase = bpApiBase;
    this.connectTimeout = connectTimeout;
    this.socketTimeout = socketTimeout;
  }

  public BpProvisionalRelation find(String id, String apiKey) throws IOException {
    String url = bpApiBase + BP_PROVISIONAL_RELATIONS + id;
    logger.info("Url: " + url);

    ClassicHttpResponse response = HttpUtil.makeHttpRequest(Request.get(url)
        .addHeader("Authorization", Util.getBioPortalAuthHeader(apiKey)).
        connectTimeout(Timeout.ofMilliseconds(connectTimeout)).responseTimeout(Timeout.ofMilliseconds(socketTimeout)));

    int statusCode = response.getCode();
    // The relation was successfully retrieved
    if (statusCode == Status.OK.getStatusCode()) {
      JsonNode bpResult = STRICT_MAPPER.readTree(response.getEntity().getContent());
      return TOLERANT_MAPPER.convertValue(bpResult, BpProvisionalRelation.class);
    } else {
      throw BioPortalFailure.relay(statusCode, url);
    }
  }

}
