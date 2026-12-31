/**
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2020 - 2025 Meeds Association contact@meeds.io
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3 of the License, or (at your option) any later version.
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin Street, Fifth Floor, Boston, MA 02110-1301, USA.
 */
package org.exoplatform.commons.search.es.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.core5.http.HttpStatus;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.JSONValue;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;

public class ElasticIndexingClient extends ElasticClient {
  public static final String        EMPTY_JSON                               = "{}";

  private static final Log          LOG                                      =
                                        ExoLogger.getExoLogger(ElasticIndexingClient.class);

  private static final String       ES_INDEX_CLIENT_PROPERTY_NAME            = "exo.es.index.server.url";

  private static final String       ES_INDEX_CLIENT_PROPERTY_USERNAME        = "exo.es.index.server.username";

  private static final String       ES_INDEX_CLIENT_PROPERTY_PASSWORD        = "exo.es.index.server.password";

  private static final String       ES_INDEX_CLIENT_PROPERTY_MAX_CONNECTIONS = "exo.es.index.http.connections.max";

  private int                 maxPoolConnections;

  /** Set once the account of the platform is refused the health of an index */
  private boolean             healthRefusalLogged;

  public ElasticIndexingClient(ElasticIndexingAuditTrail auditTrail) {
    super(auditTrail);
    if (auditTrail == null) {
      throw new IllegalArgumentException("AuditTrail is null");
    }
    // Get url client from exo global properties
    if (StringUtils.isNotBlank(PropertyManager.getProperty(ES_INDEX_CLIENT_PROPERTY_NAME))) {
      this.urlClient = PropertyManager.getProperty(ES_INDEX_CLIENT_PROPERTY_NAME);
      LOG.info("Using {} as Indexing URL", this.urlClient);
    } else {
      LOG.info("Using default as Indexing URL");
    }
    initHttpClient();
  }

  /**
   * Send request to ES to create a new index
   *
   * @return true when this request created the index, false when it exists
   *         already
   * @throws ElasticClientException when the index can't be created
   */
  public boolean sendCreateIndexRequest(String index, String settings, String mappings) {
    String indexURL = urlClient + "/" + index;
    if (sendIsIndexExistsRequest(index)) {
      LOG.info("Index {} already exists. Index creation requests will not be sent.", index);
      return false;
    } else {
      LOG.info("Index {} doesn't exist. Index creation requests will be sent.", index);

      String query = "{\"settings\": " + settings + ", \"mappings\": " + mappings + "}";
      long startTime = System.currentTimeMillis();
      ElasticResponse responseCreate = sendHttpPutRequest(indexURL, query);
      auditTrail.audit(ElasticIndexingAuditTrail.CREATE_INDEX,
                       null,
                       index,
                       responseCreate.getStatusCode(),
                       responseCreate.getMessage(),
                       (System.currentTimeMillis() - startTime));
      if (responseCreate.getStatusCode() == HttpStatus.SC_OK) {
        return true;
      } else if (sendIsIndexExistsRequest(index)) {
        LOG.info("Index {} has been created by another server in the meantime.", index);
        return false;
      } else {
        throw new ElasticClientException("Can't create index " + index + ", response code = " + responseCreate.getStatusCode()
            + ", message = " + ElasticIndexingAuditTrail.hideAnswerValues(responseCreate.getMessage()));
      }
    }
  }

  /**
   * Send request to ES to perform a C-reate, U-pdate or D-elete operation on a
   * ES document
   * 
   * @param bulkRequest JSON containing C-reate, U-pdate or D-elete operation
   */
  public void sendCUDRequest(String bulkRequest) {
    long startTime = System.currentTimeMillis();
    ElasticResponse response = sendHttpPostRequest(urlClient + "/_bulk", bulkRequest);
    logBulkResponse(response.getMessage(), (System.currentTimeMillis() - startTime));
  }

  /**
   * Send request to ES to delete all documents of the given type
   */
  public void sendDeleteAllDocsRequest(String index) {
    long startTime = System.currentTimeMillis();
    String request = getDeleteAllDocumentsRequestContent();
    ElasticResponse response = sendHttpPostRequest(
                                                   urlClient + "/" + index
                                                       + "/_delete_by_query?conflicts=proceed&wait_for_completion=true",
                                                   request);
    auditTrail.audit(ElasticIndexingAuditTrail.DELETE_ALL,
                     null,
                     index,
                     response.getStatusCode(),
                     response.getMessage(),
                     (System.currentTimeMillis() - startTime));
  }
  /**
   * Send request to ES to create a new Ingest pipeline for attachment
   * 
   * @param index
   * @param pipelineName
   * @param processorMappings
   * @throws ElasticClientException when the search server doesn't answer, or
   *           refuses a request for the time being
   */
  public void sendCreateAttachmentPipelineRequest(String index, String pipelineName, String processorMappings) {
    String url = urlClient + "/_ingest/pipeline/" + pipelineName;
    ElasticResponse responseExists = sendHttpGetRequest(url);
    failIfRefusedForNow(responseExists, pipelineName);
    if (responseExists.getStatusCode() == HttpStatus.SC_OK || responseExists.getStatusCode() == HttpStatus.SC_NOT_FOUND
        || responseExists.getStatusCode() == HttpStatus.SC_BAD_REQUEST) {
      if (EMPTY_JSON.equals(responseExists.getMessage())) {
        LOG.info("Pipeline doesn't exist for index {}. Mapping creation requests will be sent.", index);

        long startTime = System.currentTimeMillis();
        ElasticResponse response = sendHttpPutRequest(url, processorMappings);
        auditTrail.audit(ElasticIndexingAuditTrail.CREATE_PIPELINE,
                         null,
                         index,
                         response.getStatusCode(),
                         response.getMessage(),
                         (System.currentTimeMillis() - startTime));
        failIfRefusedForNow(response, pipelineName);
      } else {
        LOG.info("Pipeline already exists for index {}. Pipeline creation requests will not be sent.", index);
      }
    } else {
      LOG.error("Error while creating pipeline: Unsupported HttpStatusCode {}. url={}", responseExists.getStatusCode(), url);
    }
  }

  /**
   * Fails on a refusal that may not last (429 or 5xx), so that a new try sends
   * the request again. Any other refusal is only logged: it lasts, and would
   * hold the indexing of every type
   */
  private void failIfRefusedForNow(ElasticResponse response, String pipelineName) {
    int status = response.getStatusCode();
    if (status == HttpStatus.SC_TOO_MANY_REQUESTS || status >= HttpStatus.SC_INTERNAL_SERVER_ERROR) {
      throw new ElasticClientException("Can't create pipeline " + pipelineName + ", response code = " + status
          + ", message = " + ElasticIndexingAuditTrail.hideAnswerValues(response.getMessage()));
    }
  }

  /**
   * Send request to ES to create a new Ingest pipeline for attachment
   * 
   * @param index
   * @param id
   * @param pipelineName
   * @param pipelineRequestOperation
   */
  public void sendCreateDocOnPipeline(String index, String id, String pipelineName, String pipelineRequestOperation) {
    refreshIndex(index);
    String pipelineURL = urlClient + "/_ingest/pipeline/" + pipelineName;
    ElasticResponse responseExists = sendHttpGetRequest(pipelineURL);
    if (responseExists.getStatusCode() == HttpStatus.SC_OK) {
      long startTime = System.currentTimeMillis();
      String url = urlClient + "/" + index + "/_doc/" + id + "?pipeline=" + pipelineName;
      ElasticResponse response = sendHttpPutRequest(url, pipelineRequestOperation);
      auditTrail.audit(ElasticIndexingAuditTrail.CREATE_DOC_PIPELINE,
                       null,
                       index,
                       response.getStatusCode(),
                       response.getMessage(),
                       (System.currentTimeMillis() - startTime));
    } else {
      LOG.error("Error while creating attachment on pipeline '{}': Unsupported HttpStatusCode {}. url={}",
                pipelineName,
                responseExists.getStatusCode(),
                pipelineURL);
    }
  }

  /**
   * Send request to ES to create a new index alias for new ES Index and remove
   * it from old index if exists
   */
  public void sendCreateIndexAliasRequest(String index, String oldIndex, String indexAlias) {
    if (oldIndex == null) {
      LOG.info("Index alias '{}' will be created to refer the index '{}'", indexAlias, index);
    } else {
      LOG.info("Index alias '{}' will be created to refer the index {} instead of old index '{}'", indexAlias, index, oldIndex);
    }
    long startTime = System.currentTimeMillis();
    String aliasesURL = urlClient + "/_aliases";
    ElasticResponse responseUpdateIndex = sendHttpPostRequest(aliasesURL,
                                                              getCreateAliasRequestContent(index, oldIndex, indexAlias));
    if (responseUpdateIndex.getStatusCode() == HttpStatus.SC_OK) {
      auditTrail.audit(ElasticIndexingAuditTrail.CREATE_INDEX_ALIAS,
                       null,
                       index,
                       responseUpdateIndex.getStatusCode(),
                       responseUpdateIndex.getMessage(),
                       (System.currentTimeMillis() - startTime));
    } else {
      auditTrail.audit(ElasticIndexingAuditTrail.CREATE_INDEX_ALIAS,
                       null,
                       index,
                       responseUpdateIndex.getStatusCode(),
                       responseUpdateIndex.getMessage(),
                       (System.currentTimeMillis() - startTime));
      throw new ElasticClientException("Index alias " + indexAlias + " update from old index " + oldIndex + " to new index "
          + index + " error, http code = '" + responseUpdateIndex.getStatusCode() + "', message = '"
          + responseUpdateIndex.getMessage() + "'");
    }
  }

  /**
   * Send request to ES to get every index with its aliases
   *
   * @return the aliases of each index, by index name
   */
  @SuppressWarnings("unchecked")
  public Map<String, Set<String>> sendGetAliasesRequest() {
    Map<String, Set<String>> aliases = new HashMap<>();
    for (Map.Entry<?, ?> index : readAliases().entrySet()) {
      JSONObject indexAliases = (JSONObject) ((Map<?, ?>) index.getValue()).get("aliases");
      aliases.put((String) index.getKey(), indexAliases.keySet());
    }
    return aliases;
  }

  private Map<?, ?> readAliases() {
    String aliasesURL = urlClient + "/_aliases";
    ElasticResponse responseAliases = sendHttpGetRequest(aliasesURL);
    // An ES communication can happen, so throw an exception
    if (responseAliases.getStatusCode() != HttpStatus.SC_OK) {
      throw new ElasticClientException("Can't get aliases from URL " + aliasesURL);
    }
    String jsonResponse = responseAliases.getMessage();
    try {
      return (Map<?, ?>) new JSONParser().parse(jsonResponse);
    } catch (ParseException e) {
      throw new ElasticClientException("Unable to parse JSON response: " + jsonResponse, e);
    }
  }

  /**
   * Send request to ES to get index aliases
   */
  @SuppressWarnings("unchecked")
  public Set<String> sendGetIndexAliasesRequest(String index) {
    String indexAliasURL = urlClient + "/" + index + "/_alias/";
    ElasticResponse responseExists = sendHttpGetRequest(indexAliasURL);
    // Test if he alias already exists
    if (responseExists.getStatusCode() == HttpStatus.SC_OK) {
      // Get all aliases information
      Map<?, ?> json = readAliases();

      // if alias exists and old index doesn't exist
      // this means the alias is made on new index name
      // So nothing to change
      if (!json.containsKey(index)) {
        return Collections.emptySet();
      }
      JSONObject indexAliases = (JSONObject) (((Map<?, ?>) json.get(index)).get("aliases"));
      return indexAliases.keySet();
    } else {
      throw new ElasticClientException("Uknow response code was sent by ES: \\n\\t\\t code = " + responseExists.getStatusCode()
          + ", \\n\\t\\t message: " + responseExists.getMessage());
    }
  }

  /**
   * Send request to ES to count all documents found in index
   */
  public long sendCountIndexObjectsRequest(String index) {
    refreshIndex(index);
    String indexCountObjectsURL = urlClient + "/" + index + "/_count?q=*";
    ElasticResponse mappingsResponse = sendHttpGetRequest(indexCountObjectsURL);
    if (mappingsResponse.getStatusCode() == HttpStatus.SC_OK) {
      String jsonResponse = mappingsResponse.getMessage();
      // Parse mappings
      JSONParser parser = new JSONParser();
      Map<?, ?> json;
      try {
        json = (Map<?, ?>) parser.parse(jsonResponse);
      } catch (ParseException e) {
        throw new ElasticClientException("Unable to parse JSON response: " + jsonResponse, e);
      }

      if (!json.containsKey("count")) {
        throw new ElasticClientException("Unexpected content in JSON response from ES: " + jsonResponse);
      }
      return (Long) json.get("count");
    } else {
      throw new ElasticClientException("Uknow response code was sent by ES: \\n\\t\\t code = " + mappingsResponse.getStatusCode()
          + ", \\n\\t\\t message: " + mappingsResponse.getMessage());
    }
  }

  /**
   * Send request to ES to get version
   *
   * @return the version number of the search server
   * @throws ElasticClientException when the server doesn't answer, or doesn't
   *           know its indexes yet: its cluster isn't formed, and a question
   *           about an index that exists would be answered as if it didn't
   */
  public String sendGetESVersion() {
    ElasticResponse mappingsResponse = sendHttpGetRequest(urlClient);
    if (mappingsResponse.getStatusCode() == HttpStatus.SC_OK) {
      String jsonResponse = mappingsResponse.getMessage();
      // Parse mappings
      JSONParser parser = new JSONParser();
      Map<?, ?> json;
      try {
        json = (Map<?, ?>) parser.parse(jsonResponse);
      } catch (ParseException e) {
        throw new ElasticClientException("Unable to parse JSON response: " + jsonResponse, e);
      }

      if ("_na_".equals(json.get("cluster_uuid"))) {
        throw new ElasticClientException("The search server doesn't know its indexes yet, its cluster isn't formed (cluster_uuid '_na_')");
      }
      if (!json.containsKey("version")) {
        throw new ElasticClientException("Unexpected content in JSON response from ES: " + jsonResponse);
      }
      return (String) ((JSONObject) json.get("version")).get("number");
    } else {
      throw new ElasticClientException("Uknow response code was sent by ES: \\n\\t\\t code = " + mappingsResponse.getStatusCode()
          + ", \\n\\t\\t message: " + mappingsResponse.getMessage());
    }
  }

  /**
   * Send request to ES to read whether an index is loaded
   *
   * @param index an index known to exist: the health of an unknown one is red
   *          too
   * @return true while a primary shard of the index isn't loaded: it can't be
   *         searched nor copied then. False too when the account of the platform
   *         may not read its health
   * @throws ElasticClientException when the health can't be read
   */
  public boolean sendIsIndexRedRequest(String index) {
    ElasticResponse response = sendHttpGetRequest(urlClient + "/_cluster/health/" + index + "?timeout=0s");
    if (response.getStatusCode() == HttpStatus.SC_FORBIDDEN) {
      if (!healthRefusalLogged) {
        healthRefusalLogged = true;
        LOG.warn("The search server refuses the health of index {} to the account of the platform: an index upgrade doesn't wait for the old index to be loaded",
                 index);
      }
      return false;
    }
    // 408 is the answer when the time-out of 0s is over, with the health in it
    if (response.getStatusCode() == HttpStatus.SC_OK || response.getStatusCode() == HttpStatus.SC_REQUEST_TIMEOUT) {
      try {
        Object status = ((JSONObject) new JSONParser().parse(response.getMessage())).get("status");
        if (status != null) {
          return "red".equals(status);
        }
      } catch (ParseException e) {
        throw new ElasticClientException("Unable to parse JSON response: " + response.getMessage(), e);
      }
    }
    throw new ElasticClientException("Can't get the health of index " + index + ", response code = " + response.getStatusCode()
        + ", message = " + response.getMessage());
  }

  /**
   * Deletes an index from ES
   * 
   * @param index index name to delete
   */
  public void sendDeleteIndexRequest(String index) {
    long startTime = System.currentTimeMillis();
    ElasticResponse response = sendHttpDeleteRequest(urlClient + "/" + index);
    auditTrail.audit(ElasticIndexingAuditTrail.DELETE_INDEX,
                     null,
                     index,
                     response.getStatusCode(),
                     response.getMessage(),
                     (System.currentTimeMillis() - startTime));
    if (response.getStatusCode() != HttpStatus.SC_OK) {
      throw new ElasticClientException("Can't delete index " + index + ", reqponse code = " + response.getStatusCode()
          + ", message = " + response.getMessage());
    }
  }

  /**
   * This operation reindex the documents from old index/type to new index/type
   * mapping. A pipeline could be used when reindexing in case Ingest Attachment
   * plugin is used by a target type. Only the documents the new index lacks are
   * written, and the new index is refreshed once they are. The request doesn't
   * wait for the copy, whose state is read with
   * {@link #sendGetTaskRequest(String)}.
   *
   * @param index    target index name
   * @param oldIndex source index name
   * @param pipeline ingest pipeline of the copy, if any
   * @return the identifier of the task that copies the documents
   * @throws ElasticClientException when the copy isn't started
   */
  public String sendReindexTypeRequest(String index, String oldIndex, String pipeline) {
    long startTime = System.currentTimeMillis();
    String request = getReindexRequestContent(index, oldIndex, pipeline);
    ElasticResponse response = sendHttpPostRequest(urlClient + "/_reindex?wait_for_completion=false&refresh=true", request);
    auditTrail.audit(ElasticIndexingAuditTrail.REINDEX_TYPE,
                     null,
                     index,
                     response.getStatusCode(),
                     ElasticIndexingAuditTrail.hideAnswerValues(response.getMessage()),
                     (System.currentTimeMillis() - startTime));
    if (response.getStatusCode() != HttpStatus.SC_OK) {
      throw new ElasticClientException("Can't reindex index " + index + ", response code = "
          + response.getStatusCode()
          + ", message = " + ElasticIndexingAuditTrail.hideAnswerValues(response.getMessage()));
    }
    Object task = parseAnswer(response.getMessage()).get("task");
    if (!(task instanceof String)) {
      throw new ElasticClientException("Can't reindex index " + index + ": the answer names no task");
    }
    return (String) task;
  }

  /**
   * Reads the state of a copy of documents started with
   * {@link #sendReindexTypeRequest(String, String, String)}. A task the search
   * engine no longer knows is an ended copy that failed.
   *
   * @param taskId identifier of the task
   * @return the state of the copy
   * @throws ElasticClientException when the state can't be read
   */
  public ReindexTask sendGetTaskRequest(String taskId) {
    ElasticResponse response = sendHttpGetRequest(urlClient + "/_tasks/" + taskId);
    if (response.getStatusCode() == HttpStatus.SC_NOT_FOUND) {
      return new ReindexTask(true, "the search engine no longer knows the task " + taskId, 0, 0);
    }
    if (response.getStatusCode() != HttpStatus.SC_OK) {
      throw new ElasticClientException("Can't get task " + taskId + ", response code = " + response.getStatusCode()
          + ", message = " + ElasticIndexingAuditTrail.hideAnswerValues(response.getMessage()));
    }
    JSONObject task = parseAnswer(response.getMessage());
    JSONObject status = task.get("task") instanceof JSONObject running && running.get("status") instanceof JSONObject s ? s
                                                                                                                   : new JSONObject();
    long created = status.get("created") instanceof Long count ? count : 0;
    long total = status.get("total") instanceof Long count ? count : 0;
    if (!Boolean.TRUE.equals(task.get("completed"))) {
      return new ReindexTask(false, null, created, total);
    }
    // A copy that was stopped or that rejected documents ends without error
    if (task.get("error") == null && task.get("response") instanceof JSONObject copy
        && !(copy.get("failures") instanceof JSONArray failures && !failures.isEmpty())
        && !Boolean.TRUE.equals(copy.get("timed_out"))
        && copy.get("canceled") == null) {
      return new ReindexTask(true, null, created, total);
    }
    return new ReindexTask(true, describeFailure(task), created, total);
  }

  /**
   * @param source the index that the copies of an upgrade read
   * @param index the index that they write into
   * @return the copies running into the index, those reading the source apart
   * @throws ElasticClientException when the running copies can't be read, or
   *           can be read in part only
   */
  public RunningCopies sendGetRunningCopiesRequest(String source, String index) {
    ElasticResponse response = sendHttpGetRequest(urlClient + "/_tasks?actions=*reindex&detailed=true");
    Map<?, ?> answer = response.getStatusCode() == HttpStatus.SC_OK ? parseAnswer(response.getMessage())
                                                                    : Collections.emptyMap();
    // With the failure of a node or of a task, the list misses their copies
    if (!(answer.get("nodes") instanceof JSONObject nodes) || answer.get("node_failures") != null
        || answer.get("task_failures") != null) {
      throw new ElasticClientException("Can't get the running copies, response code = " + response.getStatusCode()
          + ", message = " + ElasticIndexingAuditTrail.hideAnswerValues(response.getMessage()));
    }
    String copyOfSource = "reindex from [" + source + "] to [" + index + "]";
    String destination = " to [" + index + "]";
    List<String> ofSource = new ArrayList<>();
    List<String> others = new ArrayList<>();
    for (Object node : nodes.values()) {
      if (node instanceof JSONObject content && content.get("tasks") instanceof JSONObject tasks) {
        for (Object task : tasks.entrySet()) {
          Map.Entry<?, ?> entry = (Map.Entry<?, ?>) task;
          // The copy itself, not one of its slices
          if (entry.getValue() instanceof JSONObject running && running.get("parent_task_id") == null) {
            String description = String.valueOf(running.get("description"));
            if (description.equals(copyOfSource)) {
              ofSource.add((String) entry.getKey());
            } else if (description.contains(destination)) {
              others.add((String) entry.getKey());
            }
          }
        }
      }
    }
    return new RunningCopies(ofSource, others);
  }

  /**
   * What stopped an ended copy, or how many documents it refused and the first
   * of them, without the values the engine quotes
   */
  private String describeFailure(JSONObject task) {
    if (task.get("response") instanceof JSONObject copy && copy.get("failures") instanceof JSONArray failures
        && !failures.isEmpty()) {
      return failures.size() + " documents refused, the first ones: "
          + ElasticIndexingAuditTrail.hideAnswerValues(failures.subList(0, Math.min(3, failures.size())).toString());
    }
    Object cause = task.get("error") != null ? task.get("error") : task.get("response");
    return ElasticIndexingAuditTrail.hideAnswerValues(String.valueOf(cause));
  }

  /**
   * @param index name of an index, not of an alias
   * @return the <code>_meta</code> of the mapping of the index, empty when it has
   *         none
   * @throws ElasticClientException when the mapping can't be read
   */
  @SuppressWarnings("unchecked")
  public Map<String, Object> sendGetIndexMetaRequest(String index) {
    ElasticResponse response = sendHttpGetRequest(urlClient + "/" + index + "/_mapping");
    if (response.getStatusCode() == HttpStatus.SC_OK
        && parseAnswer(response.getMessage()).get(index) instanceof JSONObject answer
        && answer.get("mappings") instanceof JSONObject mappings) {
      return mappings.get("_meta") instanceof JSONObject meta ? meta : new JSONObject();
    }
    throw new ElasticClientException("Can't get the mapping of index " + index + ", response code = "
        + response.getStatusCode() + ", message = " + ElasticIndexingAuditTrail.hideAnswerValues(response.getMessage()));
  }

  /**
   * Sets one entry of the <code>_meta</code> of the mapping of an index, the
   * other entries kept
   *
   * @param index name of an index, not of an alias
   * @param key name of the entry
   * @param value value of the entry: a map, a list, a string, a number or a
   *          boolean, or null to remove the entry
   * @throws ElasticClientException when the mapping can't be updated
   */
  @SuppressWarnings("unchecked")
  public void sendPutIndexMetaRequest(String index, String key, Object value) {
    JSONObject meta = new JSONObject();
    meta.putAll(sendGetIndexMetaRequest(index));
    if (value == null) {
      meta.remove(key);
    } else {
      meta.put(key, value);
    }
    JSONObject request = new JSONObject();
    request.put("_meta", meta);
    ElasticResponse response = sendHttpPutRequest(urlClient + "/" + index + "/_mapping", request.toJSONString());
    if (response.getStatusCode() != HttpStatus.SC_OK) {
      throw new ElasticClientException("Can't update the mapping of index " + index + ", response code = "
          + response.getStatusCode() + ", message = " + ElasticIndexingAuditTrail.hideAnswerValues(response.getMessage()));
    }
  }

  /**
   * Send request to ES to test if index exists
   *
   * @param index ES index
   * @return true if index exists in ES
   */
  public boolean sendIsIndexExistsRequest(String index) {
    String indexURL = urlClient + "/" + index;
    ElasticResponse responseExists = sendHttpGetRequest(indexURL);
    if (responseExists.getStatusCode() == HttpStatus.SC_OK) {
      return true;
    } else if (responseExists.getStatusCode() == HttpStatus.SC_NOT_FOUND
        || responseExists.getStatusCode() == HttpStatus.SC_BAD_REQUEST) {
      return false;
    } else {
      throw new ElasticClientException("Can't get index '" + index + "' status");
    }
  }

  /**
   * The exception doesn't quote the answer, which may hold indexed values
   */
  private JSONObject parseAnswer(String answer) {
    Object parsed;
    try {
      parsed = new JSONParser().parse(answer);
    } catch (ParseException e) {
      throw new ElasticClientException("Unable to parse the JSON answer of the search engine", e);
    }
    if (parsed instanceof JSONObject json) {
      return json;
    }
    throw new ElasticClientException("The answer of the search engine isn't a JSON object");
  }

  private void refreshIndex(String index) {
    String indexRefreshURL = urlClient + "/" + index + "/_refresh";
    sendHttpPostRequest(indexRefreshURL, null);
  }

  private void logBulkResponse(String response, long executionTime) {
    try {
      Object parsedResponse = JSONValue.parseWithException(response);
      if (!(parsedResponse instanceof JSONObject)) {
        LOG.error("Unable to parse Bulk response: response is not a JSON. response={}", response);
        throw new ElasticClientException("Unable to parse Bulk response: response is not a JSON.");
      }
      // process items
      Object items = ((JSONObject) parsedResponse).get("items");
      if (items != null) {
        if (!(items instanceof JSONArray)) {
          LOG.error("Unable to parse Bulk response: items is not a JSONArray. items={}", items);
          throw new ElasticClientException("Unable to parse Bulk response: items is not a JSONArray.");
        }
        // Looping over all the items is required because
        // in case of error, ES send a response with Status 200 and a flag
        // errors:true
        // in the JSON message
        for (Object item : ((JSONArray) items).toArray()) {
          if (!(item instanceof JSONObject)) {
            LOG.error("Unable to parse Bulk response: item is not a JSONObject. item={}", item);
            throw new ElasticClientException("Unable to parse Bulk response: item is not a JSONObject.");
          }
          logBulkResponseItem((JSONObject) item, executionTime);
        }
      } else {
        logRefusedBulkRequest((JSONObject) parsedResponse, executionTime);
      }
    } catch (ParseException e) {
      throw new ElasticClientException("Unable to parse Bulk response", e);
    }
  }

  /**
   * A bulk request the search engine refuses as a whole is answered with a
   * top-level error and no item: its reason is the only trace of the refused
   * documents.
   */
  private void logRefusedBulkRequest(JSONObject answer, long executionTime) {
    Object error = answer.get("error");
    if (error instanceof JSONObject) {
      Object reason = ((JSONObject) error).get("reason");
      Object status = answer.get("status");
      auditTrail.logRejectedDocumentBulkOperation(ElasticIndexingAuditTrail.BULK_REQUEST,
                                                  null,
                                                  null,
                                                  status instanceof Number ? ((Number) status).intValue() : null,
                                                  reason instanceof String ? (String) reason : null,
                                                  executionTime);
    }
  }

  @SuppressWarnings({ "unchecked", "rawtypes" })
  private void logBulkResponseItem(JSONObject item, long executionTime) {
    for (Map.Entry operation : (Set<Map.Entry>) item.entrySet()) {
      String operationName = operation.getKey() == null ? null : (String) operation.getKey();
      if (operation.getValue() != null) {
        JSONObject operationDetails = (JSONObject) operation.getValue();
        String index = operationDetails.get("_index") == null ? null : (String) operationDetails.get("_index");
        String id = operationDetails.get("_id") == null ? null : (String) operationDetails.get("_id");
        Long status = operationDetails.get("status") == null ? null : (Long) operationDetails.get("status");
        String error =
                     operationDetails.get("error") == null ? null
                                                           : (String) ((JSONObject) operationDetails.get("error")).get("reason");
        Integer httpStatusCode = status == null ? null : status.intValue();
        if (ElasticIndexingAuditTrail.isError(httpStatusCode)) {
          auditTrail.logRejectedDocumentBulkOperation(operationName, id, index, httpStatusCode, error, executionTime);
        } else {
          if (auditTrail.isFullLogEnabled()) {
            auditTrail.logAcceptedBulkOperation(operationName, id, index, httpStatusCode, error, executionTime);
          }
        }
      }
    }
  }
  
  private String getDeleteAllDocumentsRequestContent() {
    JSONObject deleteAllRequest = new JSONObject();
    JSONObject deleteQueryRequest = new JSONObject();
    deleteQueryRequest.put("match_all", new JSONObject());
    deleteAllRequest.put("query", deleteQueryRequest);

    String request = deleteAllRequest.toJSONString();
    LOG.debug("Delete All request to ES: \n {}", request);
    return request;
  }

  @SuppressWarnings({ "unchecked" })
  private String getReindexRequestContent(String index, String oldIndex, String pipeline) {
    JSONObject reindexRequest = new JSONObject();

    JSONObject reindexSourceRequest = new JSONObject();
    reindexSourceRequest.put("index", oldIndex);
    reindexRequest.put("source", reindexSourceRequest);

    JSONObject reindexDestRequest = new JSONObject();
    reindexDestRequest.put("index", index);
    if (pipeline != null) {
      reindexDestRequest.put("pipeline", pipeline);
    }
    // A document the new index already has is newer than the copied one, or the
    // same: it stays, and it isn't a failure of the copy
    reindexDestRequest.put("op_type", "create");
    reindexRequest.put("dest", reindexDestRequest);
    reindexRequest.put("conflicts", "proceed");

    String request = reindexRequest.toJSONString();

    LOG.debug("Reindex Request from old index {} type {} to new index : \n {}", oldIndex, index, request);
    return request;
  }

  @SuppressWarnings({ "unchecked" })
  private String getCreateAliasRequestContent(String index, String oldIndex, String alias) {
    JSONObject updateAliasRequest = new JSONObject();
    JSONArray updateAliasActionsRequest = new JSONArray();
    updateAliasRequest.put("actions", updateAliasActionsRequest);
    if (oldIndex != null) {
      JSONObject updateAliasActionRemoveRequest = new JSONObject();
      JSONObject updateAliasActionRemoveOptionsRequest = new JSONObject();
      updateAliasActionRemoveRequest.put("remove", updateAliasActionRemoveOptionsRequest);
      updateAliasActionRemoveOptionsRequest.put("alias", alias);
      updateAliasActionRemoveOptionsRequest.put("index", oldIndex);
      updateAliasActionsRequest.add(updateAliasActionRemoveRequest);
    }
    JSONObject updateAliasActionAddRequest = new JSONObject();
    JSONObject updateAliasActionAddOptionsRequest = new JSONObject();
    updateAliasActionAddRequest.put("add", updateAliasActionAddOptionsRequest);
    updateAliasActionAddOptionsRequest.put("alias", alias);
    updateAliasActionAddOptionsRequest.put("index", index);
    updateAliasActionsRequest.add(updateAliasActionAddRequest);

    String request = updateAliasRequest.toJSONString();

    LOG.debug("Create Index alias ES: \n {}", request);
    return request;
  }

  @Override
  protected String getEsUsernameProperty() {
    return PropertyManager.getProperty(ES_INDEX_CLIENT_PROPERTY_USERNAME);
  }

  @Override
  protected String getEsPasswordProperty() {
    return PropertyManager.getProperty(ES_INDEX_CLIENT_PROPERTY_PASSWORD);
  }

  @Override
  protected HttpClientConnectionManager getClientConnectionManager() {
    PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();
    connectionManager.setDefaultMaxPerRoute(getMaxConnections());
    return connectionManager;
  }

  @Override
  protected int getMaxConnections() {
    if (maxPoolConnections <= 0) {
      String maxConnectionsValue = PropertyManager.getProperty(ES_INDEX_CLIENT_PROPERTY_MAX_CONNECTIONS);
      if (StringUtils.isNotBlank(maxConnectionsValue) && StringUtils.isNumeric(maxConnectionsValue.trim())) {
        maxPoolConnections = Integer.parseInt(maxConnectionsValue.trim());
      }
      if (maxPoolConnections <= 0) {
        LOG.info("Using default HTTP max connections for property {}={}.",
                 ES_INDEX_CLIENT_PROPERTY_MAX_CONNECTIONS,
                 DEFAULT_MAX_HTTP_POOL_CONNECTIONS);
        maxPoolConnections = DEFAULT_MAX_HTTP_POOL_CONNECTIONS;
      }
    }
    return maxPoolConnections;
  }

  protected void resetMaxConnections() {
    this.maxPoolConnections = 0;
  }

}
