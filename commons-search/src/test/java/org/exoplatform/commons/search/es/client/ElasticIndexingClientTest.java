/*
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2026 Meeds Association contact@meeds.io
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3 of the License, or (at your option) any later version.
 *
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import org.json.simple.JSONObject;
import org.json.simple.JSONValue;
import org.junit.Test;

/** What the client sends to the search server, and what it makes of each answer. */
public class ElasticIndexingClientTest {

  @Test
  public void testAnAcceptedCreationCreatesTheIndex() {
    assertTrue(createIndex(200, 404));
  }

  @Test
  public void testAnIndexThatExistsIsNotCreated() {
    assertFalse(createIndex(500, 200));
  }

  @Test
  public void testAnIndexCreatedByAnotherServerMeanwhileIsNotCreatedHere() {
    assertFalse(createIndex(400, 404, 200));
  }

  @Test
  public void testARefusedCreationFails() {
    ElasticClientException refusal = assertThrows(ElasticClientException.class, () -> createIndex(429, 404, 404));

    assertTrue(refusal.getMessage(), refusal.getMessage().contains("notes_v2") && refusal.getMessage().contains("429"));
  }

  @Test
  public void testAServerThatDoesNotKnowItsIndexesYetDoesNotAnswer() {
    ElasticIndexingClient client = clientAnswering(200, ElasticAnswers.answer("cluster-info-not-formed"));

    ElasticClientException failure = assertThrows(ElasticClientException.class, client::sendGetESVersion);

    assertTrue(failure.getMessage(), failure.getMessage().contains("_na_"));
  }

  @Test
  public void testAServerThatKnowsItsIndexesAnswersItsVersion() {
    ElasticIndexingClient client = clientAnswering(200, ElasticAnswers.answer("cluster-info"));

    assertEquals("9.4.5", client.sendGetESVersion());
  }

  @Test
  public void testAnIndexNotLoadedIsRed() {
    assertTrue(clientAnswering(200, ElasticAnswers.answer("health-red")).sendIsIndexRedRequest("notes_v1"));
    // The answer given for an index the engine doesn't have
    assertTrue(clientAnswering(408, ElasticAnswers.answer("health-unknown")).sendIsIndexRedRequest("notes_v1"));
  }

  @Test
  public void testALoadedIndexIsNotRed() {
    assertFalse(clientAnswering(200, ElasticAnswers.answer("health-yellow")).sendIsIndexRedRequest("notes_v1"));
    assertFalse(clientAnswering(200, "{\"status\":\"green\"}").sendIsIndexRedRequest("notes_v1"));
  }

  @Test
  public void testAnAccountThatMayNotReadTheHealthWaitsForNoIndex() {
    assertFalse(clientAnswering(403, "{\"status\":403}").sendIsIndexRedRequest("notes_v1"));
  }

  @Test
  public void testAHealthThatCannotBeReadFails() {
    ElasticIndexingClient client = clientAnswering(503, "{\"status\":503}");

    ElasticClientException failure = assertThrows(ElasticClientException.class, () -> client.sendIsIndexRedRequest("notes_v1"));

    assertTrue(failure.getMessage(), failure.getMessage().contains("notes_v1") && failure.getMessage().contains("503"));
  }

  @Test
  public void testAPipelineRefusedForNowFails() {
    for (int status : new int[] { 429, 500, 503 }) {
      // The question on the pipeline, then its creation
      assertThrows(ElasticClientException.class, () -> createPipeline(status, 200));
      assertThrows(ElasticClientException.class, () -> createPipeline(404, status));
    }
  }

  @Test
  public void testAPipelineRefusedForGoodIsOnlyLogged() {
    assertEquals("Only the question on the pipeline", List.of("GET"), createPipeline(403, 200));
    assertEquals("The question, then one creation", List.of("GET", "PUT"), createPipeline(404, 400));
  }

  /**
   * Asks to create a pipeline, with the statuses of the question on it and of
   * its creation
   *
   * @return the methods of the requests sent, in order
   */
  private List<String> createPipeline(int existenceStatus, int creationStatus) {
    List<String> requests = new ArrayList<>();
    new ElasticIndexingClient(new ElasticIndexingAuditTrail()) {
      @Override
      protected ElasticResponse sendHttpGetRequest(String url) {
        requests.add("GET");
        return new ElasticResponse("{}", existenceStatus);
      }

      @Override
      protected ElasticResponse sendHttpPutRequest(String url, String content) {
        requests.add("PUT");
        return new ElasticResponse("{}", creationStatus);
      }
    }.sendCreateAttachmentPipelineRequest("notes_v2", "attachment", "{}");
    return requests;
  }

  /** A client whose every question gets this answer. */
  private ElasticIndexingClient clientAnswering(int status, String body) {
    return new ElasticIndexingClient(new ElasticIndexingAuditTrail()) {
      @Override
      protected ElasticResponse sendHttpGetRequest(String url) {
        return new ElasticResponse(body, status);
      }
    };
  }

  /** Asks to create an index, with the status of the creation and those of the questions on its existence, in order. */
  private boolean createIndex(int creationStatus, Integer... existenceStatuses) {
    Deque<Integer> statuses = new ArrayDeque<>(Arrays.asList(existenceStatuses));
    ElasticIndexingClient client = new ElasticIndexingClient(new ElasticIndexingAuditTrail()) {
      @Override
      protected ElasticResponse sendHttpGetRequest(String url) {
        return new ElasticResponse("{}", statuses.remove());
      }

      @Override
      protected ElasticResponse sendHttpPutRequest(String url, String content) {
        return new ElasticResponse("{}", creationStatus);
      }
    };
    return client.sendCreateIndexRequest("notes_v2", "{}", "{}");
  }

  @Test
  public void testACopyIsStartedWithoutBeingAwaited() {
    AnsweringClient client = new AnsweringClient(new ElasticResponse(ElasticAnswers.answer("reindex-started"), 200));

    assertEquals("_fzcRikwScGCR8mga6WwCQ:398", client.sendReindexTypeRequest("notes_v2", "notes_v1", null));

    String copy = client.requests.get(0);
    assertTrue(copy, copy.startsWith("POST /_reindex?wait_for_completion=false&refresh=true "));
    JSONObject body = (JSONObject) JSONValue.parse(copy.substring(copy.indexOf('{')));
    assertEquals("proceed", body.get("conflicts"));
    assertEquals("create", ((JSONObject) body.get("dest")).get("op_type"));
  }

  @Test
  public void testACopyWithoutTaskIsNotStarted() {
    AnsweringClient client = new AnsweringClient(new ElasticResponse("{\"total\":2}", 200));

    assertThrows(ElasticClientException.class, () -> client.sendReindexTypeRequest("notes_v2", "notes_v1", null));
  }

  @Test
  public void testARunningCopyHasNotEndedAndSaysHowFarItIs() {
    ReindexTask task = task(200, ElasticAnswers.answer("task-running"));

    assertFalse(task.completed());
    assertEquals(100, task.created());
    assertEquals(300, task.total());
  }

  @Test
  public void testACopyThatFindsDocumentsAlreadyThereSucceeds() {
    ReindexTask task = task(200, ElasticAnswers.answer("task-ended"));

    assertTrue(task.completed());
    assertNull(task.failure());
    assertEquals(200, task.created());
  }

  @Test
  public void testAnEndedCopyThatMissesDocumentsFailed() {
    for (String answer : List.of(ElasticAnswers.answer("task-refused"),
                                 ElasticAnswers.answer("task-cancelled"),
                                 ElasticAnswers.answer("task-red-source"),
                                 "{\"completed\":true,\"response\":{\"timed_out\":true,\"failures\":[]}}",
                                 "{\"completed\":true}")) {
      ReindexTask task = task(200, answer);

      assertTrue(answer, task.completed());
      assertTrue(answer, task.failure() != null);
    }
  }

  @Test
  public void testRefusedDocumentsAreCountedAndReportedWithoutTheValuesTheEngineQuotes() {
    ReindexTask task = task(200, ElasticAnswers.answer("task-refused"));

    assertTrue(task.failure(), task.failure().startsWith("6 documents refused"));
    assertTrue(task.failure(), task.failure().contains("\"7\"") && task.failure().contains("\"107\""));
    assertFalse(task.failure(), task.failure().contains("\"157\""));
    assertFalse(task.failure(), task.failure().contains("not a number"));
  }

  @Test
  public void testACopyTheEngineNoLongerKnowsFailed() {
    ReindexTask task = task(404, ElasticAnswers.answer("task-unknown"));

    assertTrue(task.completed());
    assertTrue(task.failure() != null);
  }

  @Test
  public void testAStateThatCannotBeReadIsNotTheEndOfTheCopy() {
    assertThrows(ElasticClientException.class, () -> task(500, "{}"));
  }

  @Test
  public void testTheRunningCopiesIntoAnIndexAreListed() {
    AnsweringClient client = new AnsweringClient(new ElasticResponse(ElasticAnswers.answer("tasks-running"), 200),
                                                 new ElasticResponse(ElasticAnswers.answer("tasks-running"), 200),
                                                 new ElasticResponse(ElasticAnswers.answer("tasks-none-running"), 200));

    assertEquals(new RunningCopies(List.of("_fzcRikwScGCR8mga6WwCQ:398"), List.of()),
                 client.sendGetRunningCopiesRequest("notes_v1", "notes_v2"));
    // The index the copy reads is not the one it writes into
    assertEquals(new RunningCopies(List.of(), List.of()), client.sendGetRunningCopiesRequest("notes_v0", "notes_v1"));
    assertEquals(new RunningCopies(List.of(), List.of()), client.sendGetRunningCopiesRequest("notes_v1", "notes_v2"));
    assertTrue(client.requests.get(0), client.requests.get(0).startsWith("GET /_tasks?actions=*reindex&detailed=true "));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testASliceOfACopyIsNotListedAsACopy() {
    JSONObject answer = (JSONObject) JSONValue.parse(ElasticAnswers.answer("tasks-running"));
    JSONObject node = (JSONObject) ((JSONObject) answer.get("nodes")).values().iterator().next();
    JSONObject tasks = (JSONObject) node.get("tasks");
    JSONObject slice = (JSONObject) JSONValue.parse(((JSONObject) tasks.values().iterator().next()).toJSONString());
    slice.put("parent_task_id", "_fzcRikwScGCR8mga6WwCQ:398");
    tasks.put("_fzcRikwScGCR8mga6WwCQ:399", slice);
    AnsweringClient client = new AnsweringClient(new ElasticResponse(answer.toJSONString(), 200));

    assertEquals(new RunningCopies(List.of("_fzcRikwScGCR8mga6WwCQ:398"), List.of()),
                 client.sendGetRunningCopiesRequest("notes_v1", "notes_v2"));
  }

  @Test
  public void testACopyOfAnotherIndexIsNotTakenForTheOneAskedAbout() {
    AnsweringClient client = new AnsweringClient(new ElasticResponse(ElasticAnswers.answer("tasks-running"), 200));

    assertEquals(new RunningCopies(List.of(), List.of("_fzcRikwScGCR8mga6WwCQ:398")),
                 client.sendGetRunningCopiesRequest("notes_v", "notes_v2"));
  }

  @Test
  public void testRunningCopiesThatCannotBeReadAreNotNone() {
    for (ElasticResponse answer : List.of(new ElasticResponse("{}", 200), new ElasticResponse("{\"nodes\":{}}", 403))) {
      AnsweringClient client = new AnsweringClient(answer);

      assertThrows(ElasticClientException.class, () -> client.sendGetRunningCopiesRequest("notes_v1", "notes_v2"));
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testAListThatANodeOrATaskIsMissingFromIsNotRead() {
    for (String failures : List.of("node_failures", "task_failures")) {
      JSONObject answer = (JSONObject) JSONValue.parse(ElasticAnswers.answer("tasks-running"));
      answer.put(failures, List.of(Map.of("type", "failed_node_exception")));
      AnsweringClient client = new AnsweringClient(new ElasticResponse(answer.toJSONString(), 200));

      assertThrows(ElasticClientException.class, () -> client.sendGetRunningCopiesRequest("notes_v1", "notes_v2"));
    }
  }

  @Test
  public void testTheStateOfAnUpgradeIsReadFromTheMapping() {
    AnsweringClient client = new AnsweringClient(new ElasticResponse(ElasticAnswers.answer("mapping-meta"), 200));

    assertEquals(List.of("node:1"),
                 ((JSONObject) client.sendGetIndexMetaRequest("notes_v2").get("indexUpgrade")).get("copyTasks"));
  }

  @Test
  public void testAnEntryOfTheMetadataIsRemoved() {
    AnsweringClient client = new AnsweringClient(new ElasticResponse(ElasticAnswers.answer("mapping-meta"), 200),
                                                 new ElasticResponse("{\"acknowledged\":true}", 200));

    client.sendPutIndexMetaRequest("notes_v2", "indexUpgrade", null);

    String update = client.requests.get(1);
    assertEquals(new JSONObject(), ((JSONObject) JSONValue.parse(update.substring(update.indexOf('{')))).get("_meta"));
  }

  @Test
  public void testAnEntryOfTheMetadataIsSetAndTheOthersAreKept() {
    AnsweringClient client =
                           new AnsweringClient(new ElasticResponse("{\"notes_v2\":{\"mappings\":{\"_meta\":{\"owner\":\"notes\"}}}}",
                                                                   200),
                                               new ElasticResponse("{\"acknowledged\":true}", 200));

    client.sendPutIndexMetaRequest("notes_v2", "indexUpgrade", Map.of("copyTasks", List.of("node:1")));

    String update = client.requests.get(1);
    assertTrue(update, update.startsWith("PUT /notes_v2/_mapping "));
    JSONObject meta = (JSONObject) ((JSONObject) JSONValue.parse(update.substring(update.indexOf('{')))).get("_meta");
    assertEquals("notes", meta.get("owner"));
    assertEquals(List.of("node:1"), ((JSONObject) meta.get("indexUpgrade")).get("copyTasks"));
  }

  @Test
  public void testAMappingWithoutMetadataHasNone() {
    AnsweringClient client = new AnsweringClient(new ElasticResponse("{\"notes_v2\":{\"mappings\":{}}}", 200));

    assertTrue(client.sendGetIndexMetaRequest("notes_v2").isEmpty());
  }

  @Test
  public void testTheMetadataOfAnotherIndexIsNotTaken() {
    AnsweringClient client = new AnsweringClient(new ElasticResponse("{\"notes_v1\":{\"mappings\":{}}}", 200));

    assertThrows(ElasticClientException.class, () -> client.sendGetIndexMetaRequest("notes_v2"));
  }

  private ReindexTask task(int status, String answer) {
    return new AnsweringClient(new ElasticResponse(answer, status)).sendGetTaskRequest("node:1");
  }

  /** A client whose search server gives the answers in order, the requests being kept */
  private static class AnsweringClient extends ElasticIndexingClient {
    private final Deque<ElasticResponse> answers;

    private final List<String>           requests = new ArrayList<>();

    private AnsweringClient(ElasticResponse... answers) {
      super(new ElasticIndexingAuditTrail());
      this.answers = new ArrayDeque<>(Arrays.asList(answers));
    }

    @Override
    protected ElasticResponse sendHttpGetRequest(String url) {
      return answer("GET", url, "");
    }

    @Override
    protected ElasticResponse sendHttpPostRequest(String url, String content) {
      return answer("POST", url, content);
    }

    @Override
    protected ElasticResponse sendHttpPutRequest(String url, String content) {
      return answer("PUT", url, content);
    }

    private ElasticResponse answer(String method, String url, String content) {
      requests.add(method + " " + url.substring(urlClient.length()) + " " + content);
      return answers.remove();
    }
  }

}
