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
package org.exoplatform.commons.search.index;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.junit.*;
import org.junit.runner.RunWith;
import org.mockito.*;
import org.mockito.junit.MockitoJUnitRunner;
import org.slf4j.LoggerFactory;

import org.exoplatform.commons.persistence.impl.EntityManagerService;
import org.exoplatform.commons.search.dao.IndexingOperationDAO;
import org.exoplatform.commons.search.domain.*;
import org.exoplatform.commons.search.es.client.*;
import org.exoplatform.commons.search.index.impl.ElasticIndexingOperationProcessor;
import org.exoplatform.commons.search.index.impl.ElasticIndexingServiceConnector;
import org.exoplatform.container.PortalContainer;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.container.xml.ValueParam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

@RunWith(MockitoJUnitRunner.class)
public class ElasticOperationProcessorTest {

  //Naming Convention Used: methodUnderTest_conditionEncounter_resultExpected

  private ElasticIndexingOperationProcessor elasticIndexingOperationProcessor;

  @Mock
  private IndexingOperationDAO indexingOperationDAO;
  @Mock
  private ElasticIndexingAuditTrail auditTrail;
  @Mock
  private ElasticIndexingClient elasticIndexingClient;

  @Mock
  private ElasticIndexingServiceConnector elasticIndexingServiceConnector;

  @Mock
  private ElasticContentRequestBuilder elasticContentRequestBuilder;

  private EntityManagerService entityManagerService;

  private ListAppender<ILoggingEvent> logs;

  @Before
  public void initMocks() {
    MockitoAnnotations.initMocks(this);

    // Make sure a portal container is started
    PortalContainer.getInstance();

    logs = new ListAppender<>();
    logs.start();
    processorLogger().addAppender(logs);
    processorLogger().setLevel(Level.INFO);

    entityManagerService = new EntityManagerService();
    entityManagerService.startRequest(null);
    elasticIndexingOperationProcessor = newProcessor(elasticIndexingClient);
    initElasticServiceConnector();
    initElasticContentRequestBuilder();
    elasticIndexingOperationProcessor.setInitialized(true);
  }

  private void initElasticServiceConnector() {
    lenient().when(elasticIndexingServiceConnector.getReplicas()).thenReturn(1);
    lenient().when(elasticIndexingServiceConnector.getShards()).thenReturn(5);
    lenient().when(elasticIndexingServiceConnector.getConnectorName()).thenReturn("post");
    when(elasticIndexingServiceConnector.getMapping()).thenReturn("anyMapping");
  }

  private void initElasticContentRequestBuilder() {
    when(elasticContentRequestBuilder.getCreateIndexRequestContent(eq(elasticIndexingServiceConnector))).thenReturn("SomeIndexSettings");
    when(elasticContentRequestBuilder.getCreateDocumentRequestContent(eq(elasticIndexingServiceConnector), anyString())).thenReturn("{ \"workspace\": \"collaboration\", \"title\": \"doc1.pdf\", \"file\": \"xxxx\"}");
    when(elasticContentRequestBuilder.getUpdateDocumentRequestContent(eq(elasticIndexingServiceConnector), anyString())).thenReturn("{ \"workspace\": \"collaboration\", \"title\": \"doc1.pdf\", \"file\": \"xxxx\"}");
    when(elasticContentRequestBuilder.getDeleteDocumentRequestContent(eq(elasticIndexingServiceConnector), anyString())).thenReturn("{\"delete\":{\"_index\":\"file_alias\",\"_type\":\"file\",\"_id\":\"xxxx\"}}\n");
  }

  @After
  public void clean() {
    elasticIndexingOperationProcessor.getConnectors().clear();
    entityManagerService.endRequest(null);
    processorLogger().detachAppender(logs);
    processorLogger().setLevel(null);
  }

  @Test
  public void testStart() {
    try {
      when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
      elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
      when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");

      elasticIndexingOperationProcessor.start();
      assertTrue(elasticIndexingOperationProcessor.getConnectors().containsKey("post"));

      when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post_v2");
      when(elasticIndexingServiceConnector.getPreviousIndex()).thenReturn("post_v1");
      when(elasticIndexingServiceConnector.isReindexOnUpgrade()).thenReturn(true);
      when(elasticIndexingClient.sendIsIndexExistsRequest("post_v1")).thenReturn(true);
      when(elasticIndexingClient.sendIsIndexExistsRequest("post_v2")).thenReturn(false);
      elasticIndexingOperationProcessor.start();
      assertTrue(elasticIndexingOperationProcessor.getConnectors().containsKey("post"));
    } catch (Exception e) {
      fail();
    }
  }

  @Test
  public void start_twoConnectorsOnSameAlias_aliasSwitchedOnceAfterBoth() {
    // Given: two connectors sharing the same alias (e.g. notes pages + versions)
    ElasticIndexingServiceConnector pageConnector = mockUpgradingConnector("wiki-page");
    ElasticIndexingServiceConnector versionConnector = mockUpgradingConnector("note-version");
    elasticIndexingOperationProcessor.addConnector(pageConnector);
    elasticIndexingOperationProcessor.addConnector(versionConnector);
    elasticIndexingOperationProcessor.setExecutors(new SameThreadExecutorService());
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(false);

    // When
    elasticIndexingOperationProcessor.start();

    // Then: no NPE, the ES reindex is requested once, the alias is switched
    // once and the old index deleted once, after both connectors finished
    verify(elasticIndexingClient, times(1)).sendReindexTypeRequest("notes_v2", "notes_v1", null);
    verify(elasticIndexingClient, times(1)).sendCreateIndexAliasRequest("notes_v2", "notes_v1", "notes_alias");
    verify(elasticIndexingClient, times(1)).sendDeleteIndexRequest("notes_v1");
    assertFalse(elasticIndexingOperationProcessor.isIndexUpgrading("notes_alias"));
  }

  @Test
  public void start_twoConnectorsOnSameAlias_firstFinishedDoesNotSwitchAlias() {
    // Given
    ElasticIndexingServiceConnector pageConnector = mockUpgradingConnector("wiki-page");
    ElasticIndexingServiceConnector versionConnector = mockUpgradingConnector("note-version");
    elasticIndexingOperationProcessor.addConnector(pageConnector);
    elasticIndexingOperationProcessor.addConnector(versionConnector);
    List<Runnable> submitted = new ArrayList<>();
    elasticIndexingOperationProcessor.setExecutors(new SameThreadExecutorService() {
      @Override
      public void execute(Runnable command) {
        submitted.add(command);
      }
    });
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(false);
    elasticIndexingOperationProcessor.start();
    assertEquals(2, submitted.size());

    // When: only the first connector finishes
    submitted.get(0).run();

    // Then: alias untouched, upgrade still pending for the second connector
    verify(elasticIndexingClient, never()).sendCreateIndexAliasRequest("notes_v2", "notes_v1", "notes_alias");
    verify(elasticIndexingClient, never()).sendDeleteIndexRequest("notes_v1");
    assertTrue(elasticIndexingOperationProcessor.isIndexUpgrading("notes_alias"));

    // When: the second one finishes
    submitted.get(1).run();

    // Then
    verify(elasticIndexingClient, times(1)).sendCreateIndexAliasRequest("notes_v2", "notes_v1", "notes_alias");
    verify(elasticIndexingClient, times(1)).sendDeleteIndexRequest("notes_v1");
    assertFalse(elasticIndexingOperationProcessor.isIndexUpgrading("notes_alias"));
  }

  @Test
  public void start_twoConnectorsOnSameAlias_newIndexCreatedOnceAndNeverDeleted() {
    // Given: two connectors on the same alias, and an ES where notes_v2 exists
    // as soon as it has been created
    ElasticIndexingServiceConnector pageConnector = mockUpgradingConnector("wiki-page");
    ElasticIndexingServiceConnector versionConnector = mockUpgradingConnector("note-version");
    elasticIndexingOperationProcessor.addConnector(pageConnector);
    elasticIndexingOperationProcessor.addConnector(versionConnector);
    elasticIndexingOperationProcessor.setExecutors(new SameThreadExecutorService());
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    boolean[] newIndexCreated = { false };
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenAnswer(invocation -> newIndexCreated[0]);
    when(elasticIndexingClient.sendCreateIndexRequest(eq("notes_v2"), any(), any())).thenAnswer(invocation -> {
      newIndexCreated[0] = true;
      return true;
    });

    // When
    elasticIndexingOperationProcessor.start();

    // Then: the second connector must not treat the index created by the
    // first one as an interrupted upgrade and delete it under the running reindex
    verify(elasticIndexingClient, times(1)).sendCreateIndexRequest(eq("notes_v2"), any(), any());
    verify(elasticIndexingClient, never()).sendDeleteIndexRequest("notes_v2");
    verify(elasticIndexingClient, times(1)).sendCreateIndexAliasRequest("notes_v2", "notes_v1", "notes_alias");
    verify(elasticIndexingClient, times(1)).sendDeleteIndexRequest("notes_v1");
  }

  @Test
  public void process_searchServerAnswersAfterStart_initializesOnceThenTreatsQueue() {
    // Given: a search server that doesn't answer at start, and a connector
    // registered after that try
    elasticIndexingOperationProcessor.setInitialized(false);
    when(elasticIndexingClient.sendGetESVersion()).thenThrow(new ElasticClientException("Connection refused"))
                                                  .thenReturn("8.6.0");
    elasticIndexingOperationProcessor.start();
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");
    IndexingOperation delete = new IndexingOperation("1", "post", OperationType.DELETE);
    delete.setId(1L);
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(Collections.singletonList(delete));

    // When
    elasticIndexingOperationProcessor.process();
    elasticIndexingOperationProcessor.process();

    // Then: initialized once, the queue treated at each processing
    verify(elasticIndexingClient, times(2)).sendGetESVersion();
    verify(elasticIndexingClient, times(1)).sendCreateIndexRequest(eq("post"), any(), any());
    verify(elasticIndexingClient, times(2)).sendCUDRequest(anyString());
  }

  @Test
  public void process_searchServerStillNotAnswering_leavesQueueAndTriesAgain() {
    // Given
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingClient.sendGetESVersion()).thenThrow(new ElasticClientException("Connection refused"));
    elasticIndexingOperationProcessor.start();

    // When
    elasticIndexingOperationProcessor.process();
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient, times(3)).sendGetESVersion();
    verify(elasticIndexingClient, never()).sendCreateIndexRequest(any(), any(), any());
    verify(indexingOperationDAO, never()).findAllFirst(anyInt());
  }

  @Test
  public void process_searchServerFailingForAnotherCause_logsEachCauseThenAgainEveryFiveMinutes() {
    // Given: a search server that isn't up, then refuses the account
    long[] now = { 5_000_000_000L };
    elasticIndexingOperationProcessor.setNanoTime(() -> now[0]);
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingClient.sendGetESVersion()).thenThrow(new ElasticClientException("Connection refused"))
                                                  .thenThrow(new ElasticClientException("Unauthorized"));
    elasticIndexingOperationProcessor.start();

    // When
    elasticIndexingOperationProcessor.process();
    elasticIndexingOperationProcessor.process();

    // Then: each cause is logged once
    assertEquals(2, logged("Error while initializing ES connectors").size());

    // When: the second cause lasts five minutes
    now[0] += TimeUnit.MINUTES.toNanos(5);
    elasticIndexingOperationProcessor.process();

    // Then
    assertEquals(3, logged("Error while initializing ES connectors").size());
  }

  @Test
  public void process_ingestPipelineRefusedForNow_asksForItAgainAtTheNextTry() {
    // Given: a search server too busy to create the ingest pipeline at start
    Deque<Integer> creationStatuses = new ArrayDeque<>(List.of(429, 200));
    List<String> creations = new ArrayList<>();
    ElasticIndexingClient client = new ElasticIndexingClient(new ElasticIndexingAuditTrail()) {
      @Override
      protected ElasticResponse sendHttpGetRequest(String url) {
        String path = url.substring(urlClient.length());
        if (path.isEmpty()) {
          return new ElasticResponse("{\"cluster_uuid\":\"gWc1k3VgRpyL\",\"version\":{\"number\":\"8.6.0\"}}", 200);
        }
        return new ElasticResponse("{}", path.equals("/post") ? 200 : 404);
      }

      @Override
      protected ElasticResponse sendHttpPutRequest(String url, String content) {
        creations.add(url.substring(urlClient.length()));
        return new ElasticResponse("{}", creationStatuses.remove());
      }
    };
    ElasticIndexingOperationProcessor processor = newProcessor(client);
    processor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");
    when(elasticIndexingServiceConnector.isNeedIngestPipeline()).thenReturn(true);
    when(elasticIndexingServiceConnector.getPipelineName()).thenReturn("attachment");
    when(elasticIndexingServiceConnector.getAttachmentProcessor()).thenReturn("{}");

    // When
    processor.start();
    processor.process();

    // Then: asked again, and the queue is read once it's there
    assertEquals(List.of("/_ingest/pipeline/attachment", "/_ingest/pipeline/attachment"), creations);
    verify(indexingOperationDAO).findAllFirst(anyInt());
  }

  @Test
  public void process_alreadyInitialized_doesNotInitializeAgain() {
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);

    elasticIndexingOperationProcessor.process();

    verify(elasticIndexingClient, never()).sendGetESVersion();
    verify(elasticIndexingClient, never()).sendCreateIndexRequest(any(), any(), any());
    verify(indexingOperationDAO, times(1)).findAllFirst(anyInt());
  }

  @Test
  public void process_aliasRequestFailedAtStart_createsAliasAtNextTry() {
    // Given: an index created by the first try, whose alias request fails
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");
    when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post_v1");
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendCreateIndexRequest(eq("post_v1"), any(), any())).thenReturn(true, false);
    doThrow(new ElasticClientException("Connection reset")).doNothing()
                                                          .when(elasticIndexingClient)
                                                          .sendCreateIndexAliasRequest("post_v1", null, "post");
    elasticIndexingOperationProcessor.start();

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient, times(2)).sendCreateIndexAliasRequest("post_v1", null, "post");
  }

  @Test
  public void process_newIndexCreationFailedAtStart_createsItBeforeReindexing() {
    // Given
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(mockUpgradingConnector("wiki-page"));
    List<Runnable> submitted = holdSubmittedReindexes();
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(false);
    ElasticClientException failure = new ElasticClientException("Connection reset");
    when(elasticIndexingClient.sendCreateIndexRequest(eq("notes_v2"), any(), any())).thenThrow(failure).thenReturn(true);
    elasticIndexingOperationProcessor.start();
    assertTrue(submitted.isEmpty());

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient, times(2)).sendCreateIndexRequest(eq("notes_v2"), any(), any());
    assertEquals(1, submitted.size());
  }

  @Test
  public void process_retryAfterPartialUpgrade_reindexesEachConnectorOnceAndSwitchesAlias() {
    // Given: two connectors of one alias, the second one of the first try
    // failing after the reindex of the first one is submitted
    ElasticIndexingServiceConnector pageConnector = mockUpgradingConnector("wiki-page");
    ElasticIndexingServiceConnector versionConnector = mockUpgradingConnector("note-version");
    for (ElasticIndexingServiceConnector connector : Arrays.asList(pageConnector, versionConnector)) {
      when(connector.isNeedIngestPipeline()).thenReturn(true);
      when(connector.getPipelineName()).thenReturn("notes-pipeline");
      when(connector.getAttachmentProcessor()).thenReturn("processor");
      elasticIndexingOperationProcessor.addConnector(connector);
    }
    elasticIndexingOperationProcessor.setInitialized(false);
    List<Runnable> submitted = holdSubmittedReindexes();
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(false);
    doNothing().doThrow(new ElasticClientException("Connection reset"))
               .doNothing()
               .when(elasticIndexingClient)
               .sendCreateAttachmentPipelineRequest(eq("notes_v2"), any(), any());
    elasticIndexingOperationProcessor.start();
    assertEquals(1, submitted.size());

    // When: the first connector finishes, then the initialization is tried again
    submitted.get(0).run();
    elasticIndexingOperationProcessor.process();

    // Then: only the second connector is submitted, and it switches the alias
    assertEquals(2, submitted.size());
    submitted.get(1).run();
    verify(elasticIndexingClient, times(1)).sendReindexTypeRequest("notes_v2", "notes_v1", null);
    verify(elasticIndexingClient, times(1)).sendCreateIndexAliasRequest("notes_v2", "notes_v1", "notes_alias");
    verify(elasticIndexingClient, times(1)).sendDeleteIndexRequest("notes_v1");
    assertFalse(elasticIndexingOperationProcessor.isIndexUpgrading("notes_alias"));
  }

  @Test
  public void process_newIndexFilledByAnotherServer_leavesItAndWaitsForItsAlias() {
    // Given: a search server that didn't answer at start, then a new index that
    // another server created and fills
    elasticIndexingOperationProcessor.setInitialized(false);
    when(elasticIndexingClient.sendGetESVersion()).thenThrow(new ElasticClientException("Connection refused"))
                                                  .thenReturn("8.6.0");
    ElasticIndexingServiceConnector connector = mockUpgradingConnector("wiki-page");
    elasticIndexingOperationProcessor.addConnector(connector);
    List<Runnable> submitted = holdSubmittedReindexes();
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(true);
    when(elasticIndexingClient.sendGetIndexAliasesRequest("notes_v2")).thenReturn(Collections.emptySet());
    elasticIndexingOperationProcessor.start();

    // When
    elasticIndexingOperationProcessor.process();
    elasticIndexingOperationProcessor.process();

    // Then: nothing is sent for that index, and the queue waits
    verify(elasticIndexingClient, never()).sendDeleteIndexRequest(any());
    verify(elasticIndexingClient, never()).sendCreateIndexRequest(any(), any(), any());
    assertTrue(submitted.isEmpty());
    verify(indexingOperationDAO, never()).findAllFirst(anyInt());

    // When: the other server has finished
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(false);
    elasticIndexingOperationProcessor.process();

    // Then
    assertTrue(submitted.isEmpty());
    verify(elasticIndexingClient, never()).sendDeleteIndexRequest(any());
    assertFalse(elasticIndexingOperationProcessor.isIndexUpgrading("notes_alias"));
    verify(indexingOperationDAO, times(1)).findAllFirst(anyInt());
  }

  @Test
  public void process_upgradeDoneByAnotherServerAfterAFailedTry_treatsTheQueue() {
    // Given: a first try that fails once it has found the index to upgrade
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(mockUpgradingConnector("wiki-page"));
    List<Runnable> submitted = holdSubmittedReindexes();
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(false);
    ElasticClientException failure = new ElasticClientException("Connection reset");
    when(elasticIndexingClient.sendGetIndexAliasesRequest("notes_v1")).thenThrow(failure);
    elasticIndexingOperationProcessor.start();
    assertTrue(elasticIndexingOperationProcessor.isIndexUpgrading("notes_alias"));

    // When: another server does the whole upgrade before the next try
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(false);
    elasticIndexingOperationProcessor.process();

    // Then
    assertTrue(submitted.isEmpty());
    verify(elasticIndexingClient, never()).sendDeleteIndexRequest(any());
    assertFalse(elasticIndexingOperationProcessor.isIndexUpgrading("notes_alias"));
    verify(indexingOperationDAO, times(1)).findAllFirst(anyInt());
  }

  @Test
  public void process_answerToTheCreationLost_goesOnWithTheIndex() {
    // Given: an index created although the request of the first try failed
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(mockUpgradingConnector("wiki-page"));
    List<Runnable> submitted = holdSubmittedReindexes();
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    boolean[] newIndexCreated = { false };
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenAnswer(invocation -> newIndexCreated[0]);
    when(elasticIndexingClient.sendCreateIndexRequest(eq("notes_v2"), any(), any())).thenAnswer(invocation -> {
      if (newIndexCreated[0]) {
        return false;
      }
      newIndexCreated[0] = true;
      throw new ElasticClientException("Read timed out");
    });
    elasticIndexingOperationProcessor.start();
    assertTrue(submitted.isEmpty());

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient, never()).sendDeleteIndexRequest(any());
    assertEquals(1, submitted.size());
  }

  @Test
  public void start_newIndexWithoutItsAlias_createsItAgain() {
    // Given: an upgrade that the stop of the server interrupted
    elasticIndexingOperationProcessor.addConnector(mockUpgradingConnector("wiki-page"));
    List<Runnable> submitted = holdSubmittedReindexes();
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(true);

    // When
    elasticIndexingOperationProcessor.start();

    // Then
    InOrder inOrder = inOrder(elasticIndexingClient);
    inOrder.verify(elasticIndexingClient).sendDeleteIndexRequest("notes_v2");
    inOrder.verify(elasticIndexingClient).sendCreateIndexRequest(eq("notes_v2"), any(), any());
    assertEquals(1, submitted.size());
  }

  @Test
  public void process_searchServerNotKnowingItsIndexesYet_initializesAtTheNextTry() {
    // Given: a search server that has just opened its port: it answers, with no
    // cluster yet, and says of an existing index that there is none
    List<String> requests = new ArrayList<>();
    boolean[] formed = { false };
    ElasticIndexingClient client = new ElasticIndexingClient(new ElasticIndexingAuditTrail()) {
      @Override
      protected ElasticResponse sendHttpGetRequest(String url) {
        String path = url.substring(urlClient.length());
        if (path.isEmpty()) {
          String clusterId = formed[0] ? "gWc1k3VgRpyL" : "_na_";
          return new ElasticResponse("{\"cluster_uuid\":\"" + clusterId + "\",\"version\":{\"number\":\"8.6.0\"}}", 200);
        }
        if (path.equals("/_aliases")) {
          return new ElasticResponse("{\"post_v1\":{\"aliases\":{}}}", 200);
        }
        return new ElasticResponse("{}", formed[0] && path.startsWith("/post_v1/") ? 200 : 404);
      }

      @Override
      protected ElasticResponse sendHttpPutRequest(String url, String content) {
        requests.add("PUT " + url.substring(urlClient.length()));
        return new ElasticResponse("{}", 200);
      }

      @Override
      protected ElasticResponse sendHttpPostRequest(String url, String content) {
        requests.add("POST " + url.substring(urlClient.length()));
        return new ElasticResponse("{}", 200);
      }
    };
    ElasticIndexingOperationProcessor processor = newProcessor(client);
    processor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");
    when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post_v1");

    // When
    processor.start();

    // Then: a failed try, with nothing created and the queue unread
    assertTrue(requests.toString(), requests.isEmpty());
    verify(indexingOperationDAO, never()).findAllFirst(anyInt());

    // When: the cluster is formed
    formed[0] = true;
    processor.process();

    // Then
    assertEquals(Arrays.asList("PUT /post_v1", "POST /_aliases"), requests);
    verify(indexingOperationDAO, times(1)).findAllFirst(anyInt());
  }

  @Test
  public void process_oldIndexNotLoaded_waitsForItBeforeAnyChange() {
    // Given: an old index of which the search server hasn't loaded the shards yet
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(mockUpgradingConnector("wiki-page"));
    List<Runnable> submitted = holdSubmittedReindexes();
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(false);
    when(elasticIndexingClient.sendIsIndexRedRequest("notes_v1")).thenReturn(true);

    // When
    elasticIndexingOperationProcessor.start();
    elasticIndexingOperationProcessor.process();

    // Then: neither the new index, nor the alias of the old one, nor a copy
    verify(elasticIndexingClient, never()).sendCreateIndexRequest(any(), any(), any());
    verify(elasticIndexingClient, never()).sendGetIndexAliasesRequest("notes_v1");
    verify(elasticIndexingClient, never()).sendCreateIndexAliasRequest(any(), any(), any());
    assertTrue(submitted.isEmpty());
    verify(indexingOperationDAO, never()).findAllFirst(anyInt());

    // When: it is loaded
    when(elasticIndexingClient.sendIsIndexRedRequest("notes_v1")).thenReturn(false);
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCreateIndexRequest(eq("notes_v2"), any(), any());
    assertEquals(1, submitted.size());
    assertEquals(1, logged("is loaded, its upgrade goes on").size());
    assertEquals(0, logged("no longer waits for it").size());
  }

  @Test
  public void process_oldIndexStillNotLoadedAfterTenMinutes_upgradesAllTheSame() {
    // Given: an old index that has lost a shard, and the clock of this server
    long[] now = { 5_000_000_000L };
    elasticIndexingOperationProcessor.setNanoTime(() -> now[0]);
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(mockUpgradingConnector("wiki-page"));
    List<Runnable> submitted = holdSubmittedReindexes();
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendIsIndexExistsRequest("notes_v2")).thenReturn(false);
    when(elasticIndexingClient.sendIsIndexRedRequest("notes_v1")).thenReturn(true);
    when(elasticIndexingClient.sendCreateIndexRequest(eq("notes_v2"), any(), any()))
                                                                                    .thenThrow(new ElasticClientException("Read timed out"))
                                                                                    .thenReturn(true);
    elasticIndexingOperationProcessor.start();

    // When: just short of ten minutes
    now[0] += TimeUnit.MINUTES.toNanos(10) - 1;
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient, never()).sendCreateIndexRequest(any(), any(), any());
    assertTrue(submitted.isEmpty());

    // When: ten minutes, with a first try that fails after the wait
    now[0]++;
    elasticIndexingOperationProcessor.process();
    elasticIndexingOperationProcessor.process();

    // Then: the end of the wait is said once
    verify(elasticIndexingClient, times(2)).sendCreateIndexRequest(eq("notes_v2"), any(), any());
    assertEquals(1, submitted.size());
    assertEquals(1, logged("isn't loaded yet").size());
    assertEquals(1, logged("no longer waits for it").size());
    assertEquals(0, logged("is loaded, its upgrade goes on").size());
  }

  @Test
  public void process_answerToTheCreationOfAnIndexLost_setsItsAliasAtTheNextTry() {
    // Given: an index created although the request of the first try failed
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");
    when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post_v1");
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendCreateIndexRequest(eq("post_v1"), any(), any()))
                                                                                   .thenThrow(new ElasticClientException("Read timed out"))
                                                                                   .thenReturn(false);
    elasticIndexingOperationProcessor.start();

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCreateIndexAliasRequest("post_v1", null, "post");
  }

  @Test
  public void start_indexThatCarriesItsAlias_leavesTheAliasAsItIs() {
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");
    when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post_v1");
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendGetAliasesRequest()).thenReturn(Collections.singletonMap("post_v1",
                                                                                            Collections.singleton("post")));

    elasticIndexingOperationProcessor.start();

    verify(elasticIndexingClient).sendCreateIndexRequest(eq("post_v1"), any(), any());
    verify(elasticIndexingClient, never()).sendCreateIndexAliasRequest(any(), any(), any());
    assertEquals(0, logged("doesn't get the alias").size());
  }

  @Test
  public void process_aliasSetAlthoughItsAnswerWasLost_isNotAskedAgain() {
    // Given: the search server gives the alias, and the first try gets no answer
    elasticIndexingOperationProcessor.setInitialized(false);
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");
    when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post_v1");
    when(elasticIndexingClient.sendGetESVersion()).thenReturn("8.6.0");
    when(elasticIndexingClient.sendGetAliasesRequest()).thenReturn(Collections.emptyMap(),
                                                                   Collections.singletonMap("post_v1",
                                                                                            Collections.singleton("post")));
    doThrow(new ElasticClientException("Read timed out")).when(elasticIndexingClient)
                                                         .sendCreateIndexAliasRequest("post_v1", null, "post");
    elasticIndexingOperationProcessor.start();

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCreateIndexAliasRequest("post_v1", null, "post");
    verify(indexingOperationDAO).findAllFirst(anyInt());
  }

  @Test
  public void start_anIndexHasTheNameOfTheAlias_leavesItWithAnError() {
    assertAliasNotAskedFor("post",
                           "{\"post\":{\"aliases\":{}},\"post_v1\":{\"aliases\":{}}}",
                           "The ES index post_v1 doesn't get the alias post, as the index post has that alias or that name");
  }

  @Test
  public void start_anotherIndexHasTheAlias_leavesItWithAnError() {
    assertAliasNotAskedFor("post",
                           "{\"post_v0\":{\"aliases\":{\"post\":{}}},\"post_v1\":{\"aliases\":{}}}",
                           "The ES index post_v1 doesn't get the alias post, as the index post_v0 has that alias or that name");
  }

  @Test
  public void start_connectorThatDeclaresNoAlias_asksForNone() {
    // Such a connector has the name of its index as alias
    assertAliasNotAskedFor("post_v1", "{\"post_v1\":{\"aliases\":{}}}", null);
  }

  @Test
  public void start_twoConnectorsOfOneIndex_setItsAliasOnce() {
    // Given: a search server whose list of aliases follows what it is asked
    Map<String, Set<String>> aliases = new HashMap<>();
    when(elasticIndexingClient.sendGetAliasesRequest()).thenAnswer(invocation -> new HashMap<>(aliases));
    doAnswer(invocation -> {
      aliases.put("post_v1", Collections.singleton("post"));
      return null;
    }).when(elasticIndexingClient).sendCreateIndexAliasRequest("post_v1", null, "post");
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("post");
    when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post_v1");
    ElasticIndexingServiceConnector comments = mock(ElasticIndexingServiceConnector.class);
    when(comments.getConnectorName()).thenReturn("comment");
    when(comments.getIndexAlias()).thenReturn("post");
    when(comments.getCurrentIndex()).thenReturn("post_v1");
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.addConnector(comments);

    // When
    elasticIndexingOperationProcessor.start();

    // Then
    verify(elasticIndexingClient).sendCreateIndexAliasRequest("post_v1", null, "post");
    assertEquals(0, logged("doesn't get the alias").size());
  }

  /**
   * Starts a server whose only connector writes into <code>post_v1</code>, on a
   * search server with the given answer of <code>/_aliases</code>: nothing is
   * changed, the queue is read, and the given error, if any, is logged
   */
  private void assertAliasNotAskedFor(String alias, String aliases, String error) {
    List<String> requests = new ArrayList<>();
    ElasticIndexingClient client = new ElasticIndexingClient(new ElasticIndexingAuditTrail()) {
      @Override
      protected ElasticResponse sendHttpGetRequest(String url) {
        String path = url.substring(urlClient.length());
        if (path.isEmpty()) {
          return new ElasticResponse("{\"cluster_uuid\":\"gWc1k3VgRpyL\",\"version\":{\"number\":\"8.6.0\"}}", 200);
        }
        if (path.equals("/_aliases")) {
          return new ElasticResponse(aliases, 200);
        }
        return new ElasticResponse("{}", path.equals("/post_v1") ? 200 : 404);
      }

      @Override
      protected ElasticResponse sendHttpPutRequest(String url, String content) {
        requests.add("PUT " + url.substring(urlClient.length()));
        return new ElasticResponse("{}", 200);
      }

      @Override
      protected ElasticResponse sendHttpPostRequest(String url, String content) {
        requests.add("POST " + url.substring(urlClient.length()));
        return new ElasticResponse("{}", 200);
      }
    };
    ElasticIndexingOperationProcessor processor = newProcessor(client);
    processor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn(alias);
    when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post_v1");
    // An initialization asked through the queue
    IndexingOperation init = new IndexingOperation(null, "post", OperationType.INIT);
    init.setId(1L);
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(List.of(init), Collections.emptyList());

    processor.start();
    processor.process();

    assertTrue(requests.toString(), requests.isEmpty());
    verify(indexingOperationDAO).findAllFirst(anyInt());
    List<String> errors = logs.list.stream()
                                   .filter(event -> event.getLevel().isGreaterOrEqual(Level.ERROR))
                                   .map(ILoggingEvent::getFormattedMessage)
                                   .toList();
    if (error == null) {
      assertTrue(errors.toString(), errors.isEmpty());
    } else {
      assertEquals(errors.toString(), 1, errors.size());
      assertTrue(errors.get(0), errors.get(0).startsWith(error));
    }
  }

  private static Logger processorLogger() {
    return (Logger) LoggerFactory.getLogger(ElasticIndexingOperationProcessor.class);
  }

  private List<String> logged(String text) {
    return logs.list.stream().map(ILoggingEvent::getFormattedMessage).filter(line -> line.contains(text)).toList();
  }

  private ElasticIndexingOperationProcessor newProcessor(ElasticIndexingClient client) {
    InitParams initParams = new InitParams();
    ValueParam param = new ValueParam();
    param.setName("es.version");
    param.setValue("8.6");
    initParams.addParameter(param);
    return new ElasticIndexingOperationProcessor(indexingOperationDAO,
                                                 client,
                                                 elasticContentRequestBuilder,
                                                 auditTrail,
                                                 entityManagerService,
                                                 initParams);
  }

  /** Keeps the submitted reindex tasks, for the test to run them */
  private List<Runnable> holdSubmittedReindexes() {
    List<Runnable> submitted = new ArrayList<>();
    elasticIndexingOperationProcessor.setExecutors(new SameThreadExecutorService() {
      @Override
      public void execute(Runnable command) {
        submitted.add(command);
      }
    });
    return submitted;
  }

  private ElasticIndexingServiceConnector mockUpgradingConnector(String name) {
    ElasticIndexingServiceConnector connector = mock(ElasticIndexingServiceConnector.class);
    when(connector.getConnectorName()).thenReturn(name);
    when(connector.getIndexAlias()).thenReturn("notes_alias");
    when(connector.getCurrentIndex()).thenReturn("notes_v2");
    when(connector.getPreviousIndex()).thenReturn("notes_v1");
    lenient().when(connector.isReindexOnUpgrade()).thenReturn(false);
    lenient().when(connector.getMapping()).thenReturn("anyMapping");
    return connector;
  }

  /** Runs submitted tasks synchronously, on the caller thread */
  private static class SameThreadExecutorService extends java.util.concurrent.AbstractExecutorService {
    private boolean shutdown;

    @Override
    public void execute(Runnable command) {
      command.run();
    }

    @Override
    public void shutdown() {
      shutdown = true;
    }

    @Override
    public List<Runnable> shutdownNow() {
      shutdown = true;
      return Collections.emptyList();
    }

    @Override
    public boolean isShutdown() {
      return shutdown;
    }

    @Override
    public boolean isTerminated() {
      return shutdown;
    }

    @Override
    public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) {
      return true;
    }
  }

  @Test
  public void addConnector_ifNewConnector_connectorAdded() {
    //Given
    assertEquals(0, elasticIndexingOperationProcessor.getConnectors().size());
    //When
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    //Then
    assertEquals(1, elasticIndexingOperationProcessor.getConnectors().size());
  }

  @Test
  public void addConnector_ifConnectorAlreadyExist_connectorNotAdded() {
    //Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    assertEquals(1, elasticIndexingOperationProcessor.getConnectors().size());
    //When
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    //Then
    assertEquals(1, elasticIndexingOperationProcessor.getConnectors().size());
  }

  @Test
  public void addConnector_ifConnectorAlreadyExist_initIndexingQueueNotCreated() {
    //Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    IndexingOperation indexingOperation = new IndexingOperation(null,"post",OperationType.INIT);
    //When
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    //Then
    verify(indexingOperationDAO, times(0)).create(indexingOperation);
  }

  @Test
  public void process_ifAllOperationsInQueue_requestShouldBeSentInAnExpectedOrder() throws ParseException {
    //Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    IndexingOperation create = new IndexingOperation("1","post",OperationType.CREATE);
    create.setId(4L);
    IndexingOperation delete = new IndexingOperation("1","post",OperationType.DELETE);
    delete.setId(5L);
    IndexingOperation update = new IndexingOperation("1","post",OperationType.UPDATE);
    update.setId(2L);
    IndexingOperation init = new IndexingOperation(null,"post",OperationType.INIT);
    init.setId(3L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create);
    indexingOperations.add(delete);
    indexingOperations.add(update);
    indexingOperations.add(init);
    Document document = new Document("1", new Date());
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.create("1")).thenReturn(document);
    lenient().when(elasticIndexingServiceConnector.update("1")).thenReturn(document);

    //When
    elasticIndexingOperationProcessor.process();

    //Then

    //Check Client invocation
    InOrder orderClient = inOrder(elasticIndexingClient);
    //Operation I
    String createIndexRequestContent = elasticContentRequestBuilder.getCreateIndexRequestContent(elasticIndexingServiceConnector);

    orderClient.verify(elasticIndexingClient)
               .sendCreateIndexRequest(elasticIndexingServiceConnector.getIndexAlias(),
                                       createIndexRequestContent,
                                       elasticIndexingServiceConnector.getMapping());
    //Then Operation D, C and U
    orderClient.verify(elasticIndexingClient).sendCUDRequest(anyString());
    //Then no more interaction with client
    verifyNoMoreInteractions(elasticIndexingClient);
  }

  @Test
  public void process_ifAllOperationsInQueue_requestShouldBeCreatedInAnExpectedOrder() throws ParseException {
    //Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.getConnectors().put("post1", elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.getConnectors().put("post2", elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.getConnectors().put("post3", elasticIndexingServiceConnector);
    IndexingOperation init = new IndexingOperation(null,"post",OperationType.INIT);
    init.setId(4L);
    IndexingOperation delete = new IndexingOperation("1","post1",OperationType.DELETE);
    delete.setId(2L);
    IndexingOperation create = new IndexingOperation("2","post2",OperationType.CREATE);
    create.setId(1L);
    IndexingOperation update = new IndexingOperation("3","post3",OperationType.UPDATE);
    update.setId(3L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create);
    indexingOperations.add(delete);
    indexingOperations.add(update);
    indexingOperations.add(init);
    Document document = new Document("1", new Date());
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.create("2")).thenReturn(document);
    lenient().when(elasticIndexingServiceConnector.update("3")).thenReturn(document);

    //When
    elasticIndexingOperationProcessor.process();

    //Then

    //Check Request Builder invocation
    InOrder orderRequestBuilder = inOrder(elasticContentRequestBuilder);
    //Operation I
    orderRequestBuilder.verify(elasticContentRequestBuilder).getCreateIndexRequestContent(elasticIndexingServiceConnector);
    //Then Operation D, C and U
    orderRequestBuilder.verify(elasticContentRequestBuilder).getDeleteDocumentRequestContent(any(ElasticIndexingServiceConnector.class), anyString());
    orderRequestBuilder.verify(elasticContentRequestBuilder).getCreateDocumentRequestContent(elasticIndexingServiceConnector, "2");
    orderRequestBuilder.verify(elasticContentRequestBuilder).getUpdateDocumentRequestContent(elasticIndexingServiceConnector, "3");
    //Then no more interaction with builder
    verifyNoMoreInteractions(elasticContentRequestBuilder);
  }

  @Test
  public void process_ifAllOperationsInQueue_requestShouldContinueOnException() throws ParseException {
    //Given
    elasticIndexingOperationProcessor.getConnectors().put("post1", elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.getConnectors().put("post2", elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.getConnectors().put("post3", elasticIndexingServiceConnector);

    List<IndexingOperation> indexingOperations = new ArrayList<>();

    IndexingOperation delete = new IndexingOperation("1","post1",OperationType.DELETE);
    delete.setId(2L);
    indexingOperations.add(delete);

    IndexingOperation create = new IndexingOperation("2","post2",OperationType.CREATE);
    create.setId(1L);
    indexingOperations.add(create);

    IndexingOperation update = new IndexingOperation("3","post3",OperationType.UPDATE);
    update.setId(3L);
    indexingOperations.add(update);

    //When an exception is thrown during process
    doThrow(new RuntimeException("Fake error")).when(elasticContentRequestBuilder).getDeleteDocumentRequestContent(elasticIndexingServiceConnector, "1");
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    elasticIndexingOperationProcessor.process();

    //Then Operation C and U was called
    verify(elasticContentRequestBuilder).getDeleteDocumentRequestContent(any(ElasticIndexingServiceConnector.class), eq("1"));
    verify(elasticContentRequestBuilder).getCreateDocumentRequestContent(any(ElasticIndexingServiceConnector.class), eq("2"));
    verify(elasticContentRequestBuilder).getUpdateDocumentRequestContent(any(ElasticIndexingServiceConnector.class), eq("3"));
  }

  @Test
  public void process_ifDeleteOperation_allOldestCreateOperationsWithSameEntityIdStillInQueueShouldBeCanceled() throws ParseException {
    //Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    //Delete operation are older than create and update
    IndexingOperation delete = new IndexingOperation("1","post",OperationType.DELETE);
    delete.setId(2L);
    IndexingOperation create = new IndexingOperation("1","post",OperationType.CREATE);
    create.setId(1L);
    IndexingOperation update = new IndexingOperation("1","post",OperationType.UPDATE);
    update.setId(3L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create);
    indexingOperations.add(delete);
    indexingOperations.add(update);
    Document document = new Document("1", new Date());
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.create("1")).thenReturn(document);
    lenient().when(elasticIndexingServiceConnector.update("1")).thenReturn(document);

    //When
    elasticIndexingOperationProcessor.process();

    //Then
    InOrder order = inOrder(elasticIndexingClient);
    //Only one delete request should be build
    verify(elasticContentRequestBuilder, times(1)).getDeleteDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verifyNoMoreInteractions(elasticContentRequestBuilder);
    //Only one CUD request should be send
    order.verify(elasticIndexingClient, times(1)).sendCUDRequest(anyString());
    verifyNoMoreInteractions(elasticIndexingClient);
  }

  @Test
  public void process_ifDeleteAllOperation_allOldestCreateUpdateDeleteOperationsWithSameTypeStillInQueueShouldBeCanceled() throws ParseException {
    //Given
    when(elasticIndexingServiceConnector.getCurrentIndex()).thenReturn("post");
    elasticIndexingOperationProcessor.getConnectors().put("post", elasticIndexingServiceConnector);
    IndexingOperation deleteAll = new IndexingOperation(null,"post",OperationType.DELETE_ALL);
    deleteAll.setId(5L);
    //CUD operation are older than delete all
    IndexingOperation create = new IndexingOperation("1","post",OperationType.CREATE);
    create.setId(1L);
    IndexingOperation delete = new IndexingOperation("1","post",OperationType.DELETE);
    delete.setId(2L);
    IndexingOperation update = new IndexingOperation("1","post",OperationType.UPDATE);
    update.setId(3L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create);
    indexingOperations.add(delete);
    indexingOperations.add(update);
    indexingOperations.add(deleteAll);
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);

    //When
    elasticIndexingOperationProcessor.process();

    //Then
    InOrder orderClient = inOrder(elasticIndexingClient);
    //Remove and recreate type request
    orderClient.verify(elasticIndexingClient).sendDeleteAllDocsRequest("post");
    //No CUD request
    verifyNoMoreInteractions(elasticIndexingClient);
  }



  @Test
  public void process_ifCreateOperation_allOldestAndNewestUpdateOperationsWithSameEntityIdStillInQueueShouldBeCanceled() throws ParseException {
    //Given
    SimpleDateFormat sdf = new SimpleDateFormat("dd/MM/yyyy");
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    IndexingOperation create = new IndexingOperation("1","post",OperationType.CREATE);
    create.setId(1L);
    IndexingOperation oldUpdate = new IndexingOperation("1","post",OperationType.UPDATE);
    oldUpdate.setId(2L);
    IndexingOperation newUpdate = new IndexingOperation("1","post",OperationType.UPDATE);
    newUpdate.setId(3L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create);
    indexingOperations.add(oldUpdate);
    indexingOperations.add(newUpdate);
    Document document = new Document("1", sdf.parse("19/01/1989"));
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.create("1")).thenReturn(document);
    lenient().when(elasticIndexingServiceConnector.update("1")).thenReturn(document);

    //When
    elasticIndexingOperationProcessor.process();

    //Then
    InOrder order = inOrder(elasticIndexingClient);
    //Only one create request should be build (update operations are canceled)
    verify(elasticContentRequestBuilder, times(1)).getCreateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verifyNoMoreInteractions(elasticContentRequestBuilder);
    //Only one CUD request should be send
    order.verify(elasticIndexingClient, times(1)).sendCUDRequest(anyString());
    verifyNoMoreInteractions(elasticIndexingClient);
  }

  @Test
  public void process_ifDeleteAllOperation_allNewestCreateDeleteOperationsStillInQueueShouldBeProcessed() throws ParseException {
    //Given
    SimpleDateFormat sdf = new SimpleDateFormat("dd/MM/yyyy");
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    IndexingOperation create = new IndexingOperation("1","post",OperationType.CREATE);
    create.setId(3L);
    IndexingOperation delete = new IndexingOperation("1","post",OperationType.DELETE);
    delete.setId(2L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create);
    indexingOperations.add(delete);
    Document document = new Document("1", sdf.parse("19/01/1989"));
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.create("1")).thenReturn(document);

    //When
    elasticIndexingOperationProcessor.process();

    //Then
    InOrder orderClient = inOrder(elasticIndexingClient);
    //Create and Delete requests should be build
    verify(elasticContentRequestBuilder, times(1)).getCreateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verify(elasticContentRequestBuilder, times(1)).getDeleteDocumentRequestContent(elasticIndexingServiceConnector, "1");
    //Only one CUD request should be send
    orderClient.verify(elasticIndexingClient, times(1)).sendCUDRequest(anyString());
    verifyNoMoreInteractions(elasticIndexingClient);
  }

  @Test
  public void process_ifDeleteOperation_allNewestCreateOperationsStillInQueueShouldBeProcessed() throws ParseException {
    //Given
    SimpleDateFormat sdf = new SimpleDateFormat("dd/MM/yyyy");
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    //Delete operation are older than create
    IndexingOperation delete = new IndexingOperation("1","post",OperationType.DELETE);
    delete.setId(1L);
    IndexingOperation create = new IndexingOperation("1","post",OperationType.CREATE);
    create.setId(2L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create);
    indexingOperations.add(delete);
    Document document = new Document("1", sdf.parse("19/01/1989"));
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.create("1")).thenReturn(document);

    //When
    elasticIndexingOperationProcessor.process();

    //Then
    InOrder order = inOrder(elasticContentRequestBuilder);
    //Only one delete and one create request should be build
    order.verify(elasticContentRequestBuilder, times(1)).getDeleteDocumentRequestContent(elasticIndexingServiceConnector, "1");
    order.verify(elasticContentRequestBuilder, times(1)).getCreateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verifyNoMoreInteractions(elasticContentRequestBuilder);
    //Only one CUD request should be send
    verify(elasticIndexingClient, times(1)).sendCUDRequest(anyString());
    verifyNoMoreInteractions(elasticIndexingClient);
  }

  public void process_ifDeleteOperation_allNewestUpdateOperationsWithSameEntityIdStillInQueueShouldBeCanceled() throws ParseException {
    //Given
    SimpleDateFormat sdf = new SimpleDateFormat("dd/MM/yyyy");
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    //Delete operation are older than update
    IndexingOperation delete = new IndexingOperation("1","post",OperationType.DELETE);
    delete.setId(1L);
    IndexingOperation update = new IndexingOperation("1","post",OperationType.UPDATE);
    update.setId(2L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(update);
    indexingOperations.add(delete);
    Document document = new Document("1", sdf.parse("19/01/1989"));
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.update("1")).thenReturn(document);

    //When
    elasticIndexingOperationProcessor.process();

    //Then
    //Only one delete request should be build
    verify(elasticContentRequestBuilder, times(1)).getDeleteDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verifyNoMoreInteractions(elasticContentRequestBuilder);
    //Only one CUD request should be send
    verify(elasticIndexingClient, times(1)).sendCUDRequest(anyString());
    verifyNoMoreInteractions(elasticIndexingClient);
  }

  @Test
  public void process_ifBulkRequestReachedSizeLimit_requestIsSent() throws ParseException {
    //Given
    elasticIndexingOperationProcessor.setRequestSizeLimit(1);
    SimpleDateFormat sdf = new SimpleDateFormat("dd/MM/yyyy");
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    IndexingOperation create1 = new IndexingOperation("1","post",OperationType.CREATE);
    create1.setId(1L);
    IndexingOperation create2 = new IndexingOperation("2","post",OperationType.CREATE);
    create2.setId(2L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create1);
    indexingOperations.add(create2);
    Document document1 = new Document("1", sdf.parse("19/01/1989"));
    Document document2 = new Document("2", sdf.parse("19/01/1989"));
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.create("1")).thenReturn(document1);
    lenient().when(elasticIndexingServiceConnector.create("2")).thenReturn(document2);

    //When
    elasticIndexingOperationProcessor.process();

    //Then
    //Two CUD request should be send because the first create request will reached the limit size (= 1 byte)
    verify(elasticIndexingClient, times(2)).sendCUDRequest(anyString());
    verifyNoMoreInteractions(elasticIndexingClient);
  }

  @Test
  public void process_ifAllOperationsInQueue_requestShouldNotBeSentIfDocumentsAreNull() throws ParseException {
    //Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    IndexingOperation create = new IndexingOperation("1","post",OperationType.CREATE);
    create.setId(4L);
    IndexingOperation delete = new IndexingOperation("1","post",OperationType.DELETE);
    delete.setId(5L);
    IndexingOperation update = new IndexingOperation("1","post",OperationType.UPDATE);
    update.setId(2L);
    IndexingOperation init = new IndexingOperation(null,"post",OperationType.INIT);
    init.setId(3L);
    List<IndexingOperation> indexingOperations = new ArrayList<>();
    indexingOperations.add(create);
    indexingOperations.add(delete);
    indexingOperations.add(update);
    indexingOperations.add(init);
    Document document = new Document("1", new Date());
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(indexingOperations);
    lenient().when(elasticIndexingServiceConnector.create("1")).thenReturn(document);
    lenient().when(elasticIndexingServiceConnector.update("1")).thenReturn(document);
    lenient().when(elasticContentRequestBuilder.getCreateDocumentRequestContent(eq(elasticIndexingServiceConnector), anyString())).thenReturn(null);
    lenient().when(elasticContentRequestBuilder.getUpdateDocumentRequestContent(eq(elasticIndexingServiceConnector), anyString())).thenReturn(null);
    when(elasticContentRequestBuilder.getDeleteDocumentRequestContent(eq(elasticIndexingServiceConnector), anyString())).thenReturn(null);


    //When
    elasticIndexingOperationProcessor.process();

    //Then

    //Check Client invocation
    verify(elasticIndexingClient, never()).sendCUDRequest(anyString());
  }

  @Test
  public void process_ifSeveralUpdateOperationsOfOneDocument_oneBulkLineIsSent() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    stubUpdateRequestContent("1");
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(new ArrayList<>(Arrays.asList(updateOperation("1", "post", 1),
                                                                                               updateOperation("1", "post", 2),
                                                                                               updateOperation("1", "post", 3))));

    // When
    elasticIndexingOperationProcessor.process();

    // Then: one request for the document, and every row is removed
    verify(elasticContentRequestBuilder, times(1)).getUpdateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verify(elasticIndexingClient).sendCUDRequest("update 1\n");
    verify(indexingOperationDAO).deleteAllIndexingOperationsHavingIdLessThanOrEqual(3L);
  }

  @Test
  public void process_ifSeveralUpdateOperationsOfOnePipelineDocument_itIsSentOnceThenOnceByTheNextBulk() {
    // Given
    initPipelineConnector();
    List<IndexingOperation> queue = initQueue(updateOperation("1", "post", 1),
                                              updateOperation("1", "post", 2),
                                              updateOperation("1", "post", 3));
    when(elasticContentRequestBuilder.getCreatePipelineDocumentRequestContent(elasticIndexingServiceConnector,
                                                                              "1")).thenReturn("former content", "new content");

    // When
    elasticIndexingOperationProcessor.process();

    // Then: one request, and one update queued once the bulk is removed
    verify(elasticIndexingClient).sendCreateDocOnPipeline("file_alias", "1", "file_pipeline", "former content");
    InOrder order = inOrder(indexingOperationDAO);
    order.verify(indexingOperationDAO).deleteAllIndexingOperationsHavingIdLessThanOrEqual(3L);
    order.verify(indexingOperationDAO).createAll(anyList());
    assertEquals(1, queue.size());
    assertEquals("1", queue.get(0).getEntityId());
    assertEquals("post", queue.get(0).getEntityIndex());
    assertEquals(OperationType.UPDATE, queue.get(0).getOperation());

    // When
    elasticIndexingOperationProcessor.process();

    // Then: the document is read again, and nothing is left
    verify(elasticIndexingClient).sendCreateDocOnPipeline("file_alias", "1", "file_pipeline", "new content");
    verify(elasticIndexingClient, times(2)).sendCreateDocOnPipeline(anyString(), anyString(), anyString(), anyString());
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifOneUpdateOperationOfAPipelineDocument_nothingIsQueuedAgain() {
    // Given
    initPipelineConnector();
    List<IndexingOperation> queue = initQueue(updateOperation("1", "post", 1));
    when(elasticContentRequestBuilder.getCreatePipelineDocumentRequestContent(elasticIndexingServiceConnector,
                                                                              "1")).thenReturn("document 1");

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCreateDocOnPipeline("file_alias", "1", "file_pipeline", "document 1");
    verify(indexingOperationDAO, never()).createAll(anyList());
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifSeveralUpdateOperationsOfOneBulkDocument_nothingIsQueuedAgain() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    stubUpdateRequestContent("1");
    List<IndexingOperation> queue = initQueue(updateOperation("1", "post", 1), updateOperation("1", "post", 2));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCUDRequest("update 1\n");
    verify(indexingOperationDAO, never()).createAll(anyList());
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifDeleteAndCreateAmongUpdatesOfAPipelineDocument_nothingIsQueuedAgain() {
    // Given
    initPipelineConnector();
    IndexingOperation delete = new IndexingOperation("1", "post", OperationType.DELETE);
    delete.setId(2L);
    IndexingOperation create = new IndexingOperation("1", "post", OperationType.CREATE);
    create.setId(4L);
    List<IndexingOperation> queue = initQueue(updateOperation("1", "post", 1),
                                              delete,
                                              updateOperation("1", "post", 3),
                                              create,
                                              updateOperation("1", "post", 5),
                                              updateOperation("1", "post", 6));
    when(elasticContentRequestBuilder.getCreatePipelineDocumentRequestContent(elasticIndexingServiceConnector,
                                                                              "1")).thenReturn("document 1");

    // When
    elasticIndexingOperationProcessor.process();

    // Then: the create is the only request reading the document
    verify(elasticContentRequestBuilder, times(1)).getCreatePipelineDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verify(elasticContentRequestBuilder).getDeleteDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verify(indexingOperationDAO, never()).createAll(anyList());
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifPipelineSendFails_itIsSentAgainByTheNextBulk() {
    // Given
    initPipelineConnector();
    List<IndexingOperation> queue = initQueue(updateOperation("1", "post", 1), updateOperation("1", "post", 2));
    when(elasticContentRequestBuilder.getCreatePipelineDocumentRequestContent(elasticIndexingServiceConnector,
                                                                              "1")).thenReturn("document 1");
    doThrow(new IllegalStateException("Fake error")).doNothing()
                                                    .when(elasticIndexingClient)
                                                    .sendCreateDocOnPipeline("file_alias", "1", "file_pipeline", "document 1");

    // When
    elasticIndexingOperationProcessor.process();
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient, times(2)).sendCreateDocOnPipeline("file_alias", "1", "file_pipeline", "document 1");
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifUpdateOperationsOfTwoDocuments_oneLineEachInQueueOrder() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    stubUpdateRequestContent("1");
    stubUpdateRequestContent("2");
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(new ArrayList<>(Arrays.asList(updateOperation("2", "post", 1),
                                                                                               updateOperation("1", "post", 2),
                                                                                               updateOperation("2", "post", 3),
                                                                                               updateOperation("1", "post", 4))));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCUDRequest("update 2\nupdate 1\n");
  }

  @Test
  public void process_ifSameDocumentIdInTwoConnectors_bothAreUpdated() {
    // Given
    elasticIndexingOperationProcessor.getConnectors().put("post1", elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.getConnectors().put("post2", elasticIndexingServiceConnector);
    stubUpdateRequestContent("1");
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(new ArrayList<>(Arrays.asList(updateOperation("1", "post1", 1),
                                                                                               updateOperation("1", "post2", 2))));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCUDRequest("update 1\nupdate 1\n");
  }

  @Test
  public void process_ifUpdatedDocumentFails_nextDocumentIsStillSent() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    doThrow(new IllegalStateException("Fake error")).when(elasticContentRequestBuilder)
                                                    .getUpdateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    stubUpdateRequestContent("2");
    when(indexingOperationDAO.findAllFirst(anyInt())).thenReturn(new ArrayList<>(Arrays.asList(updateOperation("1", "post", 1),
                                                                                               updateOperation("1", "post", 2),
                                                                                               updateOperation("2", "post", 3))));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticContentRequestBuilder, times(1)).getUpdateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verify(elasticIndexingClient).sendCUDRequest("update 2\n");
  }

  @Test
  public void process_ifUpdateOperationQueuedAfterTheBulkIsRead_itIsSentByTheNextBulk() {
    // Given: the second update of the document is queued once the first bulk
    // has been read
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.setBatchNumber(2);
    stubUpdateRequestContent("1");
    when(indexingOperationDAO.findAllFirst(2)).thenReturn(new ArrayList<>(Arrays.asList(updateOperation("1", "post", 1),
                                                                                        updateOperation("1", "post", 2))),
                                                          new ArrayList<>(Arrays.asList(updateOperation("1", "post", 3))));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    InOrder order = inOrder(elasticIndexingClient, indexingOperationDAO);
    order.verify(elasticIndexingClient).sendCUDRequest("update 1\n");
    order.verify(indexingOperationDAO).deleteAllIndexingOperationsHavingIdLessThanOrEqual(2L);
    order.verify(elasticIndexingClient).sendCUDRequest("update 1\n");
    order.verify(indexingOperationDAO).deleteAllIndexingOperationsHavingIdLessThanOrEqual(3L);
  }

  @Test
  public void process_ifTwoCreateOperationsOfOneDocument_oneBulkLineIsSent() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    stubCreateRequestContent("1");
    List<IndexingOperation> queue = initQueue(createOperation("1", "post", 1),
                                              updateOperation("1", "post", 2),
                                              createOperation("1", "post", 3));

    // When
    elasticIndexingOperationProcessor.process();

    // Then: one request for the document, and every row is removed
    verify(elasticContentRequestBuilder, times(1)).getCreateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verify(elasticIndexingClient).sendCUDRequest("create 1\n");
    verify(indexingOperationDAO, never()).createAll(anyList());
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifTwoCreateOperationsOfOnePipelineDocument_itIsSentOnce() {
    // Given
    initPipelineConnector();
    List<IndexingOperation> queue = initQueue(createOperation("1", "post", 1), createOperation("1", "post", 2));
    when(elasticContentRequestBuilder.getCreatePipelineDocumentRequestContent(elasticIndexingServiceConnector,
                                                                              "1")).thenReturn("document 1");

    // When
    elasticIndexingOperationProcessor.process();

    // Then: one request, and nothing is queued again
    verify(elasticIndexingClient, times(1)).sendCreateDocOnPipeline("file_alias", "1", "file_pipeline", "document 1");
    verify(indexingOperationDAO, never()).createAll(anyList());
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifCreateOperationsOfTwoDocuments_oneLineEachInQueueOrder() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    stubCreateRequestContent("1");
    stubCreateRequestContent("2");
    initQueue(createOperation("2", "post", 1),
              createOperation("1", "post", 2),
              createOperation("2", "post", 3),
              createOperation("1", "post", 4));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCUDRequest("create 2\ncreate 1\n");
  }

  @Test
  public void process_ifSameDocumentIdCreatedInTwoConnectors_bothAreCreated() {
    // Given
    elasticIndexingOperationProcessor.getConnectors().put("post1", elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.getConnectors().put("post2", elasticIndexingServiceConnector);
    stubCreateRequestContent("1");
    initQueue(createOperation("1", "post1", 1), createOperation("1", "post2", 2));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCUDRequest("create 1\ncreate 1\n");
  }

  @Test
  public void process_ifDocumentDeletedBetweenCreateOperations_itIsDeletedThenCreatedOnce() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    stubCreateRequestContent("1");
    when(elasticContentRequestBuilder.getDeleteDocumentRequestContent(elasticIndexingServiceConnector,
                                                                      "1")).thenReturn("delete 1\n");
    IndexingOperation delete = new IndexingOperation("1", "post", OperationType.DELETE);
    delete.setId(2L);
    initQueue(createOperation("1", "post", 1), delete, createOperation("1", "post", 3), createOperation("1", "post", 4));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCUDRequest("delete 1\ncreate 1\n");
  }

  @Test
  public void process_ifCreatedDocumentFails_nextDocumentIsStillSent() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    doThrow(new IllegalStateException("Fake error")).when(elasticContentRequestBuilder)
                                                    .getCreateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    stubCreateRequestContent("2");
    List<IndexingOperation> queue = initQueue(createOperation("1", "post", 1),
                                              createOperation("1", "post", 2),
                                              createOperation("2", "post", 3));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticContentRequestBuilder, times(1)).getCreateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verify(elasticIndexingClient).sendCUDRequest("create 2\n");
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifNoDocumentForTwoCreateOperations_nothingIsSentAndTheyLeaveTheQueue() {
    // Given
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticContentRequestBuilder.getCreateDocumentRequestContent(elasticIndexingServiceConnector, "1")).thenReturn(null);
    List<IndexingOperation> queue = initQueue(createOperation("1", "post", 1), createOperation("1", "post", 2));

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticContentRequestBuilder, times(1)).getCreateDocumentRequestContent(elasticIndexingServiceConnector, "1");
    verify(elasticIndexingClient, never()).sendCUDRequest(anyString());
    assertTrue(queue.isEmpty());
  }

  @Test
  public void process_ifCreateOperationQueuedAfterTheBulkIsRead_itIsSentByTheNextBulk() {
    // Given: the first creation gives no document yet, and a second one of the
    // same document is queued once the first bulk has been read
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    elasticIndexingOperationProcessor.setBatchNumber(1);
    when(elasticContentRequestBuilder.getCreateDocumentRequestContent(elasticIndexingServiceConnector,
                                                                      "1")).thenReturn(null, "create 1\n");
    when(indexingOperationDAO.findAllFirst(1)).thenReturn(new ArrayList<>(Arrays.asList(createOperation("1", "post", 1))),
                                                          new ArrayList<>(Arrays.asList(createOperation("1", "post", 2))),
                                                          new ArrayList<>());

    // When
    elasticIndexingOperationProcessor.process();

    // Then
    verify(elasticIndexingClient).sendCUDRequest("create 1\n");
  }

  private void initPipelineConnector() {
    elasticIndexingOperationProcessor.addConnector(elasticIndexingServiceConnector);
    when(elasticIndexingServiceConnector.isNeedIngestPipeline()).thenReturn(true);
    when(elasticIndexingServiceConnector.getIndexAlias()).thenReturn("file_alias");
    when(elasticIndexingServiceConnector.getPipelineName()).thenReturn("file_pipeline");
  }

  /**
   * Makes the DAO read, remove and add operations in an in-memory queue
   * 
   * @param operations the initial content of the queue
   * @return the queue
   */
  private List<IndexingOperation> initQueue(IndexingOperation... operations) {
    List<IndexingOperation> queue = new ArrayList<>(Arrays.asList(operations));
    long[] lastId = { queue.stream().mapToLong(IndexingOperation::getId).max().orElse(0) };
    lenient().when(indexingOperationDAO.findAllFirst(anyInt())).thenAnswer(invocation -> new ArrayList<>(queue));
    lenient().doAnswer(invocation -> {
      long maxId = invocation.getArgument(0);
      queue.removeIf(operation -> operation.getId() <= maxId);
      return null;
    }).when(indexingOperationDAO).deleteAllIndexingOperationsHavingIdLessThanOrEqual(anyLong());
    lenient().doAnswer(invocation -> {
      List<IndexingOperation> created = invocation.getArgument(0);
      created.forEach(operation -> {
        operation.setId(++lastId[0]);
        queue.add(operation);
      });
      return null;
    }).when(indexingOperationDAO).createAll(anyList());
    return queue;
  }

  private IndexingOperation createOperation(String entityId, String entityIndex, long id) {
    IndexingOperation operation = new IndexingOperation(entityId, entityIndex, OperationType.CREATE);
    operation.setId(id);
    return operation;
  }

  private void stubCreateRequestContent(String entityId) {
    when(elasticContentRequestBuilder.getCreateDocumentRequestContent(elasticIndexingServiceConnector,
                                                                      entityId)).thenReturn("create " + entityId + "\n");
  }

  private IndexingOperation updateOperation(String entityId, String entityIndex, long id) {
    IndexingOperation operation = new IndexingOperation(entityId, entityIndex, OperationType.UPDATE);
    operation.setId(id);
    return operation;
  }

  private void stubUpdateRequestContent(String entityId) {
    when(elasticContentRequestBuilder.getUpdateDocumentRequestContent(elasticIndexingServiceConnector,
                                                                      entityId)).thenReturn("update " + entityId + "\n");
  }

}
