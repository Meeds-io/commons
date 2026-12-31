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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

import org.junit.Test;

/** What the client makes of each answer of the search server. */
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
    ElasticIndexingClient client = clientAnswering(200, "{\"cluster_uuid\":\"_na_\",\"version\":{\"number\":\"9.4.5\"}}");

    ElasticClientException failure = assertThrows(ElasticClientException.class, client::sendGetESVersion);

    assertTrue(failure.getMessage(), failure.getMessage().contains("_na_"));
  }

  @Test
  public void testAServerThatKnowsItsIndexesAnswersItsVersion() {
    ElasticIndexingClient client = clientAnswering(200, "{\"cluster_uuid\":\"gWc1k3VgRpyL\",\"version\":{\"number\":\"9.4.5\"}}");

    assertEquals("9.4.5", client.sendGetESVersion());
  }

  @Test
  public void testAnIndexNotLoadedIsRed() {
    assertTrue(clientAnswering(200, "{\"status\":\"red\",\"timed_out\":false}").sendIsIndexRedRequest("notes_v1"));
    assertTrue(clientAnswering(408, "{\"status\":\"red\",\"timed_out\":true}").sendIsIndexRedRequest("notes_v1"));
  }

  @Test
  public void testALoadedIndexIsNotRed() {
    assertFalse(clientAnswering(200, "{\"status\":\"yellow\"}").sendIsIndexRedRequest("notes_v1"));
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

}
