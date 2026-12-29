/**
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2026 Meeds Association contact@meeds.io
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

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;

import org.exoplatform.commons.persistence.impl.EntityManagerService;
import org.exoplatform.commons.search.dao.IndexingOperationDAO;
import org.exoplatform.commons.search.domain.IndexingOperation;
import org.exoplatform.commons.search.domain.OperationType;
import org.exoplatform.commons.search.es.client.ElasticContentRequestBuilder;
import org.exoplatform.commons.search.es.client.ElasticIndexingAuditTrail;
import org.exoplatform.commons.search.index.impl.ElasticIndexingOperationProcessor;
import org.exoplatform.commons.search.index.impl.ElasticIndexingServiceConnector;
import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.container.PortalContainer;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.container.xml.ValueParam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityTransaction;

/**
 * The upgrade of an index, run by the processing of the queue of one or two
 * servers on the same search engine
 */
public class ElasticIndexUpgradeTest {

  private static final String  ALIAS     = "notes_alias";

  private static final String  OLD_INDEX = "notes_v1";

  private static final String  NEW_INDEX = "notes_v2";

  private static final String  COPY      = "POST /_reindex";

  private static final String  COPY_REQUEST = COPY + "?wait_for_completion=false&refresh=true";

  private static final String  RUNNING_COPIES_REQUEST = "GET /_tasks?actions=*reindex&detailed=true";

  private FakeSearchEngine     engine;

  private EntityManagerService entityManagerService;

  private ListAppender<ILoggingEvent> logs;

  @Before
  public void setUp() {
    PortalContainer.getInstance();
    entityManagerService = new EntityManagerService();
    entityManagerService.startRequest(null);
    engine = new FakeSearchEngine();
    engine.addIndex(OLD_INDEX, ALIAS, "1", "2", "3");
    logs = new ListAppender<>();
    logs.start();
    processorLogger().addAppender(logs);
    processorLogger().setLevel(Level.INFO);
  }

  @After
  public void tearDown() {
    entityManagerService.endRequest(null);
    processorLogger().detachAppender(logs);
    processorLogger().setLevel(null);
  }

  private static Logger processorLogger() {
    return (Logger) LoggerFactory.getLogger(ElasticIndexingOperationProcessor.class);
  }

  @Test
  public void aStartingServerChangesNothingBeforeItsQueueIsProcessed() {
    Server server = new Server(connector("wiki-page"));

    assertEquals(0, engine.countChanges());
    assertTrue(server.processor.isIndexUpgrading(ALIAS));
  }

  @Test
  public void theCopyIsStartedWithoutBeingAwaitedAndSearchStaysOnTheOldIndex() {
    Server server = new Server(connector("wiki-page"));

    server.process();

    assertEquals(1, engine.count(COPY_REQUEST));
    assertEquals(List.of(OLD_INDEX), engine.aliased(ALIAS));
    assertEquals("notes", engine.index(NEW_INDEX).meta.get("owner"));
    assertNotNull(engine.index(NEW_INDEX).meta.get("indexUpgrade"));
    server.assertQueueWaits();
  }

  @Test
  public void aCopyLongerThanAnyTimeOutChangesNothingUntilItEnds() {
    Server server = new Server(connector("wiki-page"));
    server.process();
    long changes = engine.countChanges();

    for (int processing = 0; processing < 100; processing++) {
      server.process();
    }

    assertEquals(changes, engine.countChanges());
    assertEquals(List.of(OLD_INDEX), engine.aliased(ALIAS));
    server.assertQueueWaits();

    engine.completeCopies();
    server.process();

    assertUpgraded();
    server.assertQueueTreatedOnce();
  }

  @Test
  public void aServerStartingDuringTheCopyDeletesNothingAndStartsNoCopy() {
    Server first = new Server(connector("wiki-page"));
    first.process();
    long changes = engine.countChanges();

    Server second = new Server(connector("wiki-page"));
    second.process();
    second.process();

    assertEquals(changes, engine.countChanges());
    assertEquals(1, engine.count(COPY));
    assertTrue(engine.exists(NEW_INDEX));
    second.assertQueueWaits();
  }

  @Test
  public void aServerStoppedDuringTheCopyIsRelayedByAnother() {
    new Server(connector("wiki-page")).process();
    Server second = new Server(connector("wiki-page"));

    second.process();
    engine.completeCopies();
    second.process();

    assertUpgraded();
    assertEquals(1, engine.count(COPY));
    second.assertQueueTreatedOnce();
  }

  @Test
  public void aStopBeforeTheCopyIsStartedCreatesTheNewIndexAgain() {
    engine.refuseOnce(COPY_REQUEST);
    new Server(connector("wiki-page")).process();
    assertTrue(engine.exists(NEW_INDEX));

    Server second = new Server(connector("wiki-page"));
    second.process();
    assertFalse(engine.exists(NEW_INDEX));
    second.process();
    engine.completeCopies();
    second.process();

    assertUpgraded();
  }

  @Test
  public void aCreationWhoseAnswerIsLostCreatesTheNewIndexAgain() {
    engine.loseAnswerOnce("PUT /" + NEW_INDEX);
    Server server = new Server(connector("wiki-page"));

    server.process();
    server.process();
    server.process();
    engine.completeCopies();
    server.process();

    assertEquals(1, engine.count("DELETE /" + NEW_INDEX));
    assertUpgraded();
  }

  @Test
  public void aCopyWhoseTaskWasNotRecordedIsFollowedAndNoOtherIsStarted() {
    engine.loseAnswerOnce(COPY_REQUEST);
    new Server(connector("wiki-page")).process();
    Server second = new Server(connector("wiki-page"));

    second.process();
    second.process();

    assertEquals(1, engine.count(COPY));
    assertEquals(0, engine.count("DELETE /" + NEW_INDEX));
    second.assertQueueWaits();

    engine.completeCopies();
    second.process();

    assertUpgraded();
    second.assertQueueTreatedOnce();
  }

  @Test
  public void aCopyWhoseTaskCouldNotBeWrittenIsFollowed() {
    // The second update of the mapping records the task
    engine.refuseOnceAfter("PUT /" + NEW_INDEX + "/_mapping", 1);
    Server server = new Server(connector("wiki-page"));

    server.process();
    server.process();
    engine.completeCopies();
    server.process();

    assertEquals(1, engine.count(COPY));
    assertEquals(0, engine.count("DELETE /" + NEW_INDEX));
    assertUpgraded();
  }

  @Test
  public void anIndexCreatedAgainByACopyIsDeletedOnlyOnceTheCopyHasEnded() {
    engine.loseAnswerOnce(COPY_REQUEST);
    new Server(connector("wiki-page")).process();
    // Deleted under the copy, which creates it again, without its mapping
    engine.sendDeleteIndexRequest(NEW_INDEX);
    engine.writeCopies();
    Server server = new Server(connector("wiki-page"));
    long changes = engine.countChanges();

    server.process();
    server.process();

    assertEquals(changes, engine.countChanges());
    server.assertQueueWaits();

    engine.completeCopies();
    server.process();
    assertFalse(engine.exists(NEW_INDEX));
    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
  }

  @Test
  public void documentsWrittenBetweenTwoTurnsOfACopyAreNotAskedAgain() {
    Server server = new Server(connector("wiki-page"));
    server.process();

    engine.writeCopies();
    server.process();
    engine.writeCopies();
    server.process();
    engine.completeCopies();
    server.process();

    assertEquals(1, engine.count(COPY));
    assertUpgraded();
  }

  @Test
  public void anOldIndexWithoutTheAliasIsSearchedDuringTheCopy() {
    engine.index(OLD_INDEX).aliases.clear();

    new Server(connector("wiki-page")).process();

    assertEquals(List.of(OLD_INDEX), engine.aliased(ALIAS));
    assertEquals(1, engine.count(COPY));
  }

  @Test
  public void noCopyIsStartedThatCouldNotBeFollowed() {
    engine.refuseOnce("PUT /" + NEW_INDEX + "/_mapping");

    new Server(connector("wiki-page")).process();

    assertEquals(0, engine.count(COPY));
  }

  @Test
  public void anIndexAppearingBeforeItsCreationGetsNoCopy() {
    Server server = new Server(connector("wiki-page"));
    engine.appearAfterNextLookup(NEW_INDEX);

    server.process();

    assertEquals(0, engine.count(COPY));

    server.process();
    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
  }

  @Test
  public void aCopyFailingThreeTimesIsReplacedByAnIndexingFromTheDatabase() {
    Server first = new Server(listingConnector("wiki-page"));
    Server second = new Server(listingConnector("wiki-page"));

    first.process();
    engine.failCopies();
    second.process();
    assertFalse(engine.exists(NEW_INDEX));
    second.process();
    engine.loseCopies();
    first.process();
    assertFalse(engine.exists(NEW_INDEX));
    first.process();
    engine.failCopies();
    verify(first.queue, never()).create(any());
    verify(second.queue, never()).create(any());

    second.process();

    assertEquals(3, engine.count(COPY));
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertFalse(engine.exists(OLD_INDEX));
    assertReindexedFromDatabase(second);
    second.assertQueueTreatedOnce();
    first.process();
    first.assertQueueTreatedOnce();
    assertEquals(3, engine.count(COPY));
  }

  @Test
  public void aFailedCopyIsCountedOnceWhenItsIndexCantBeDeletedAtOnce() {
    Server server = new Server(listingConnector("wiki-page"));
    server.process();
    engine.failCopies();
    engine.refuseOnce("DELETE /" + NEW_INDEX);

    server.process();
    server.process();
    server.process();

    assertEquals(2, engine.count(COPY));
    Map<?, ?> failedCopies = (Map<?, ?>) engine.index(OLD_INDEX).meta.get("indexUpgradeFailedCopies");
    assertEquals(1, ((List<?>) failedCopies.get(NEW_INDEX)).size());
    assertEquals(List.of(OLD_INDEX), engine.aliased(ALIAS));
    verify(server.queue, never()).create(any());
  }

  @Test
  public void aFailedCopyThatCouldNotBeRecordedIsCountedAtTheNextTurn() {
    Server server = new Server(listingConnector("wiki-page"));
    server.process();
    engine.failCopies();
    engine.refuseOnce("PUT /" + OLD_INDEX + "/_mapping");

    server.process();
    server.process();

    Map<?, ?> failedCopies = (Map<?, ?>) engine.index(OLD_INDEX).meta.get("indexUpgradeFailedCopies");
    assertEquals(1, ((List<?>) failedCopies.get(NEW_INDEX)).size());
    assertFalse(engine.exists(NEW_INDEX));
  }

  @Test
  public void aRefusedCreationOfTheNewIndexIsAskedAgain() {
    engine.refuseOnce("PUT /" + NEW_INDEX);
    Server server = new Server(connector("wiki-page"));

    server.process();
    assertFalse(engine.exists(NEW_INDEX));
    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
  }

  @Test
  public void anOldIndexNotLoadedIsCopiedOnceItIs() {
    engine.notLoaded(OLD_INDEX);
    Server server = new Server(connector("wiki-page"));

    server.process();
    server.process();

    assertEquals(0, engine.countChanges());
    server.assertQueueWaits();

    engine.loadIndexes();
    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
    assertEquals(1, logged("isn't loaded yet").size());
    assertEquals(1, logged("is loaded, its upgrade goes on").size());
    assertEquals(0, logged("no longer waits for it").size());
  }

  @Test
  public void anOldIndexStillNotLoadedAfterTenMinutesIsCopiedAllTheSame() {
    engine.notLoaded(OLD_INDEX);
    ElasticIndexingServiceConnector connector = connector("wiki-page");
    when(connector.getAllIds(anyInt(), anyInt())).thenThrow(new UnsupportedOperationException());
    Server server = new Server(connector);
    server.process();

    server.nanoTime.set(Duration.ofMinutes(9).toNanos());
    server.process();
    assertEquals(0, engine.count(COPY));

    server.nanoTime.set(Duration.ofMinutes(11).toNanos());
    server.process();

    assertEquals(1, engine.count(COPY));

    // The engine refuses to read an index that isn't loaded: after the third
    // copy, the entities are read in the database, where this type can't be
    for (int turn = 0; turn < 5; turn++) {
      server.process();
    }

    assertEquals(3, engine.count(COPY));
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertEquals(Set.of("1", "2", "3"), engine.index(OLD_INDEX).documents.keySet());
    server.assertQueueTreatedOnce();
    assertEquals(1, logged("no longer waits for it").size());
    assertEquals(0, logged("is loaded, its upgrade goes on").size());
  }

  @Test
  public void aRestartOfTheSearchEngineDuringACopyLosesNothing() {
    Server server = new Server(connector("wiki-page"));
    server.process();
    engine.restart();
    long changes = engine.countChanges();

    server.process();

    // The engine doesn't know its indexes: none of them passes for absent
    assertEquals(changes, engine.countChanges());
    server.assertQueueWaits();
    assertEquals(1, logged("The index upgrades wait for the search server").size());
    assertEquals(0, logged("Error while upgrading index").size());

    engine.formCluster();
    server.process();
    // The copy was lost, and no index is loaded yet: nothing is counted
    server.process();
    assertEquals(1, engine.count(COPY));
    assertTrue(engine.exists(NEW_INDEX));
    assertEquals(0, logged("Copy 1 of 3").size());

    engine.loadIndexes();
    server.process();
    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
    server.assertQueueTreatedOnce();
  }

  @Test
  public void theIndexThatHasTheAliasIsUpgradedAndAnIntermediateOneIsLeft() {
    engine.addIndex("notes_v1b", null, "1");
    Server server = new Server(withAnIntermediateIndex(connector("wiki-page")));

    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
    assertTrue(engine.exists("notes_v1b"));
    assertEquals(1, logged("The indexes [notes_v1b] exist without the alias").size());
  }

  @Test
  public void theOldIndexIsKeptWhenItsEntitiesCantBeListedAndCantBeCopied() {
    ElasticIndexingServiceConnector connector = connector("wiki-page");
    when(connector.getAllIds(anyInt(), anyInt())).thenThrow(new UnsupportedOperationException());
    Server server = new Server(connector);

    for (int copy = 0; copy < 3; copy++) {
      server.process();
      engine.failCopies();
      server.process();
    }

    assertEquals(3, engine.count(COPY));
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertEquals(Set.of("1", "2", "3"), engine.index(OLD_INDEX).documents.keySet());
    // The removal of the index isn't kept either
    assertEquals(List.of(), server.queued);
    server.assertQueueTreatedOnce();
  }

  @Test
  public void aCopiedIndexReplacesTheOldOneWhoseEntitiesCantBeListedAgain() {
    ElasticIndexingServiceConnector connector = connector("wiki-page");
    when(connector.isReindexOnUpgrade()).thenReturn(true);
    when(connector.getAllIds(anyInt(), anyInt())).thenThrow(new UnsupportedOperationException());
    Server server = new Server(connector);

    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
    assertEquals(List.of(), server.queued);
  }

  @Test
  public void theRemovalOfAnIndexIsQueuedBeforeItsEntitiesAreListed() {
    ElasticIndexingServiceConnector connector = listingConnector("wiki-page");
    when(connector.isReindexOnUpgrade()).thenReturn(true);
    Server server = new Server(connector);
    server.process();
    engine.completeCopies();

    server.process();

    InOrder order = inOrder(server.queue, connector);
    order.verify(server.queue).create(argThat(operation -> operation.getOperation() == OperationType.DELETE_ALL));
    order.verify(connector).getAllIds(anyInt(), anyInt());
    order.verify(server.queue).createAll(any());
  }

  @Test
  public void theEntitiesAreQueuedPageByPageWithoutBeingKeptInMemory() {
    ElasticIndexingServiceConnector connector = pagingConnector("wiki-page");
    Server server = pagedByTwo(connector);
    engine.sendDeleteIndexRequest(OLD_INDEX);

    server.process();

    assertEquals(List.of("1", "2", "3"), server.queuedIds());
    verify(server.entityManager, times(2)).flush();
    verify(server.entityManager, atLeast(2)).clear();
  }

  @Test
  public void aListingThatFailsAfterAFirstPageLeavesNothing() {
    ElasticIndexingServiceConnector connector = pagingConnector("wiki-page");
    when(connector.getAllIds(2, 2)).thenThrow(new UnsupportedOperationException());
    Server server = pagedByTwo(connector);
    engine.sendDeleteIndexRequest(OLD_INDEX);

    server.process();

    assertEquals(List.of(), server.queued);
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertEquals(1, logged("Index notes_v1 doesn't exist and the connectors [wiki-page]").size());
  }

  @Test
  public void anInterruptedListingIsDoneAgain() {
    ElasticIndexingServiceConnector connector = pagingConnector("wiki-page");
    Server server = pagedByTwo(connector);
    engine.sendDeleteIndexRequest(OLD_INDEX);
    when(connector.getAllIds(0, 2)).thenAnswer(invocation -> {
      server.processor.interrupt();
      return List.of("1", "2");
    }).thenReturn(List.of("1", "2"));

    server.process();

    assertEquals(List.of(), engine.aliased(ALIAS));
    server.assertQueueWaits();
    server.queued.clear();

    server.process();

    assertEquals(List.of("1", "2", "3"), server.queuedIds());
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
  }

  @Test
  public void aRefusedRecordOfTheEndOfTheListingListsNothingAgain() {
    ElasticIndexingServiceConnector connector = listingConnector("wiki-page");
    Server server = new Server(connector);
    engine.sendDeleteIndexRequest(OLD_INDEX);
    engine.refuseOnce("PUT /" + NEW_INDEX + "/_mapping");

    server.process();
    server.process();

    verify(connector, times(1)).getAllIds(anyInt(), anyInt());
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
  }

  @Test
  public void aRefusedSwitchWithoutAnyOldIndexIsAskedAgainWithoutListingAgain() {
    ElasticIndexingServiceConnector connector = listingConnector("wiki-page");
    Server server = new Server(connector);
    engine.sendDeleteIndexRequest(OLD_INDEX);
    engine.refuseOnce("POST /_aliases");

    server.process();
    assertEquals(List.of(), engine.aliased(ALIAS));
    server.process();

    verify(connector, times(1)).getAllIds(anyInt(), anyInt());
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    server.assertQueueTreatedOnce();
  }

  @Test
  public void aRunningCopyIsLoggedEveryFiveMinutesAndTheWaitingQueueOnce() {
    Server server = new Server(connector("wiki-page"));
    server.process();

    server.nanoTime.set(Duration.ofMinutes(4).toNanos());
    server.process();
    assertEquals(0, logged("documents created out of").size());

    server.nanoTime.set(Duration.ofMinutes(5).toNanos());
    server.process();
    server.process();

    List<String> progress = logged("documents created out of");
    assertEquals(1, progress.size());
    assertTrue(progress.get(0), progress.get(0).startsWith("Copy of index notes_v1 into notes_v2 runs, task "));
    assertTrue(progress.get(0), progress.get(0).endsWith(": 1 documents created out of 3"));
    assertEquals(1, logged("The indexing queue waits").size());

    engine.completeCopies();
    server.process();

    assertEquals(1, logged("Upgrade of index alias notes_alias finished, it refers to index notes_v2").size());
  }

  @Test
  public void twoConnectorsOfOneAliasShareOneIndexOneCopyAndOneSwitch() {
    Server server = new Server(connector("wiki-page"), connector("note-version"));

    server.process();
    engine.completeCopies();
    server.process();

    assertEquals(1, engine.countExactly("PUT /" + NEW_INDEX));
    assertEquals(1, engine.count(COPY));
    assertEquals(1, engine.count("POST /_aliases"));
    assertEquals(1, engine.count("DELETE /" + OLD_INDEX));
    assertUpgraded();
  }

  @Test
  public void theAliasIsSwitchedOnceTheCopyOfEveryPipelineHasEnded() {
    ElasticIndexingServiceConnector page = connector("wiki-page");
    ElasticIndexingServiceConnector version = connector("note-version");
    when(page.getReindexPipelineName()).thenReturn("page-pipeline");
    when(version.getReindexPipelineName()).thenReturn("version-pipeline");
    Server server = new Server(page, version);

    server.process();
    engine.completeOneCopy();
    server.process();

    assertEquals(2, engine.count(COPY));
    assertEquals(List.of(OLD_INDEX), engine.aliased(ALIAS));
    server.assertQueueWaits();

    engine.completeCopies();
    server.process();

    assertUpgraded();
  }

  @Test
  public void anAliasSwitchedByAnotherServerFreesTheQueueHere() {
    Server first = new Server(connector("wiki-page"));
    Server second = new Server(connector("wiki-page"));
    first.process();
    second.process();
    engine.completeCopies();
    first.process();
    long changes = engine.countChanges();

    second.process();

    assertEquals(changes, engine.countChanges());
    assertFalse(second.processor.isIndexUpgrading(ALIAS));
    second.assertQueueTreatedOnce();
  }

  @Test
  public void anUpgradeDoneByAnotherServerAfterAFailedInitializationFreesTheQueue() {
    ElasticIndexingServiceConnector post = mock(ElasticIndexingServiceConnector.class);
    when(post.getConnectorName()).thenReturn("post");
    when(post.getIndexAlias()).thenReturn("post_alias");
    when(post.getCurrentIndex()).thenReturn("post_v1");
    when(post.getMapping()).thenReturn("{}");
    engine.refuseOnce("PUT /post_v1");
    Server first = new Server(connector("wiki-page"), post);
    Server second = new Server(connector("wiki-page"));
    second.process();
    engine.completeCopies();
    second.process();

    first.process();

    assertUpgraded();
    assertEquals(List.of("post_v1"), engine.aliased("post_alias"));
    assertFalse(first.processor.isIndexUpgrading(ALIAS));
    first.assertQueueTreatedOnce();
  }

  @Test
  public void anOldIndexLeftByAStoppedServerIsRemovedByARunningOne() {
    Server first = new Server(connector("wiki-page"));
    Server second = new Server(connector("wiki-page"));
    first.process();
    engine.completeCopies();
    engine.refuseOnce("DELETE /" + OLD_INDEX);
    first.process();
    assertTrue(engine.exists(OLD_INDEX));

    second.process();

    assertUpgraded();
  }

  @Test
  public void aFailedSwitchIsTriedAgainWithoutIndexingAgain() {
    ElasticIndexingServiceConnector connector = listingConnector("wiki-page");
    when(connector.isReindexOnUpgrade()).thenReturn(true);
    Server server = new Server(connector);
    server.process();
    engine.completeCopies();
    engine.refuseOnce("POST /_aliases");

    server.process();

    assertEquals(List.of(OLD_INDEX), engine.aliased(ALIAS));
    assertTrue(engine.exists(OLD_INDEX));
    server.assertQueueWaits();

    server.process();

    assertUpgraded();
    assertReindexedFromDatabase(server);
    server.assertQueueTreatedOnce();
  }

  @Test
  public void aFailedDeletionOfTheOldIndexIsTriedAgainWhileTheQueueGoesOn() {
    Server server = new Server(connector("wiki-page"));
    server.process();
    engine.completeCopies();
    engine.refuseOnce("DELETE /" + OLD_INDEX);

    server.process();

    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertTrue(engine.exists(OLD_INDEX));
    // Any other server removes the old index too, as long as the state says so
    assertNotNull(engine.index(NEW_INDEX).meta.get("indexUpgrade"));
    server.assertQueueTreatedOnce();

    server.process();
    server.process();

    assertUpgraded();
    assertEquals(2, engine.count("DELETE /" + OLD_INDEX));
  }

  @Test
  public void aNewIndexWithoutAnyOldOneIsFilledFromTheDatabase() {
    Server server = new Server(listingConnector("wiki-page"));
    engine.sendDeleteIndexRequest(OLD_INDEX);

    server.process();

    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertEquals(0, engine.count(COPY));
    assertReindexedFromDatabase(server);
  }

  @Test
  public void aPipelineMissedWhileTheNewIndexIsCreatedIsCreatedBeforeTheAliasMoves() {
    ElasticIndexingServiceConnector connector = listingConnector("file");
    when(connector.isNeedIngestPipeline()).thenReturn(true);
    when(connector.getPipelineName()).thenReturn("attachment");
    Server server = new Server(connector);
    engine.sendDeleteIndexRequest(OLD_INDEX);
    engine.loseAnswerOnce("GET /_ingest/pipeline/attachment");

    server.process();
    assertEquals(List.of(), engine.aliased(ALIAS));

    server.process();

    assertEquals(1, engine.countExactly("PUT /_ingest/pipeline/attachment"));
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
  }

  @Test
  public void anUpgradeFoundByAnInitOperationLeavesTheQueueUntilItEnds() {
    Server server = new Server();
    ElasticIndexingServiceConnector connector = connector("wiki-page");
    server.processor.addConnector(connector);
    IndexingOperation init = new IndexingOperation(null, "wiki-page", OperationType.INIT);
    init.setId(1L);
    when(server.queue.findAllFirst(anyInt())).thenReturn(List.of(init));

    server.process();

    assertEquals(0, engine.countChanges());
    assertTrue(server.processor.isIndexUpgrading(ALIAS));
    verify(server.queue, never()).deleteAllIndexingOperationsHavingIdLessThanOrEqual(anyLong());

    server.process();

    assertEquals(1, engine.count(COPY));
  }

  @Test
  public void failuresThatAlternateAreLoggedOnceEach() {
    Server server = new Server(connector("wiki-page"));

    for (int turn = 0; turn < 10; turn++) {
      engine.refuseOnce(turn % 2 == 0 ? "GET /" + NEW_INDEX : "GET /" + OLD_INDEX);
      server.process();
    }

    assertEquals(2, logged("Error while upgrading index").size());

    // Forgotten once a copy starts
    server.process();
    assertEquals(1, engine.count(COPY));
    engine.refuseOnce("GET /" + NEW_INDEX);
    server.process();

    assertEquals(3, logged("Error while upgrading index").size());
  }

  @Test
  public void aFailureThatLastsIsLoggedAgainEveryFiveMinutes() {
    Server server = new Server(connector("wiki-page"));

    for (int minute = 0; minute <= 11; minute++) {
      server.nanoTime.set(Duration.ofMinutes(minute).toNanos());
      engine.refuseOnce("GET /" + NEW_INDEX);
      server.process();
    }

    assertEquals(3, logged("Error while upgrading index").size());
  }

  @Test
  public void aNewIndexThatTheEngineCannotPlaceCountsNoFailedCopy() {
    // As on a full disk: the new index is created, and no shard of it placed
    engine.notLoaded(NEW_INDEX);
    Server server = new Server(connector("wiki-page"));
    server.process();

    for (int minute = 0; minute <= 11; minute++) {
      server.nanoTime.set(Duration.ofMinutes(minute).toNanos());
      server.process();
    }

    assertEquals(1, engine.count(COPY));
    assertEquals(List.of(OLD_INDEX), engine.aliased(ALIAS));
    assertTrue(engine.exists(NEW_INDEX));
    assertEquals(0, logged("Copy 1 of 3").size());
    assertEquals(3, logged("hasn't placed the new index").size());
    assertTrue(logged("hasn't placed the new index").get(0).endsWith("delete the index " + NEW_INDEX
        + ": the upgrade creates it again"));
    server.assertQueueWaits();

    engine.loadIndexes();
    server.process();
    assertEquals(1, logged("Copy 1 of 3").size());
    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
    assertEquals(2, engine.count(COPY));
  }

  @Test
  public void anEngineRestartingWhileAnAliasIsTreatedIsAskedAgainForTheNextOne() {
    engine.addIndex("wiki_v1", "wiki_alias", "7", "8");
    ElasticIndexingServiceConnector notes = connector("note");
    ElasticIndexingServiceConnector wiki = connector("wiki-page");
    when(wiki.getIndexAlias()).thenReturn("wiki_alias");
    when(wiki.getCurrentIndex()).thenReturn("wiki_v2");
    when(wiki.getPreviousIndex()).thenReturn("wiki_v1");
    // The engine restarts while the entities of the first alias treated are listed
    AtomicBoolean restarted = new AtomicBoolean();
    for (ElasticIndexingServiceConnector connector : List.of(notes, wiki)) {
      when(connector.isReindexOnUpgrade()).thenReturn(true);
      when(connector.getAllIds(anyInt(), anyInt())).thenAnswer(invocation -> {
        if (restarted.compareAndSet(false, true)) {
          engine.restart();
        }
        return List.of("1");
      });
    }
    Server server = new Server(notes, wiki);
    server.process();
    engine.completeCopies();

    server.process();

    // The write of the first one is refused, the second one isn't treated
    assertEquals(1, logged("Error while upgrading index").size());
    assertEquals(1, logged("The index upgrades wait for the search server").size());

    engine.formCluster();
    engine.loadIndexes();
    server.process();

    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertEquals(List.of("wiki_v2"), engine.aliased("wiki_alias"));
  }

  @Test
  public void anEngineRestartingIsNotBelievedAboutAMissingIndex() {
    Server server = new Server(connector("wiki-page"));
    server.process();

    // Restarted between the question of its version and the lookups
    engine.restartBriefly("GET /" + NEW_INDEX);
    server.process();

    assertTrue(engine.exists(OLD_INDEX));
    assertEquals(List.of(OLD_INDEX), engine.aliased(ALIAS));
    assertEquals(1, engine.count(COPY));
  }

  @Test
  public void anIndexDeletedUnderTheCopyJustStartedIsNotRecordedAndIsCreatedAgain() {
    // Another server, which had read that no copy ran, deletes the new index
    // while the copy just started writes into it
    engine.afterNext(COPY_REQUEST, () -> {
      engine.writeCopies();
      engine.sendDeleteIndexRequest(NEW_INDEX);
      engine.writeCopies();
    });
    Server server = new Server(connector("wiki-page"));

    server.process();
    server.process();

    assertEquals(1, engine.count(COPY));
    server.assertQueueWaits();

    engine.completeCopies();
    server.process();
    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
    assertEquals(2, engine.count(COPY));
  }

  @Test
  public void anIndexDeletedUnderTheCopyFollowedIsNotRecordedAndIsCreatedAgain() {
    Server server = new Server(connector("wiki-page"));
    // The copy runs and its answer is lost: the next processing follows it
    engine.loseAnswerOnce(COPY_REQUEST);
    server.process();
    // Another server deletes the new index once the running copies are listed
    engine.afterNext(RUNNING_COPIES_REQUEST, () -> {
      engine.writeCopies();
      engine.sendDeleteIndexRequest(NEW_INDEX);
      engine.writeCopies();
    });

    server.process();
    server.process();

    assertEquals(1, engine.count(COPY));
    server.assertQueueWaits();

    engine.completeCopies();
    server.process();
    server.process();
    engine.completeCopies();
    server.process();

    assertUpgraded();
    assertEquals(2, engine.count(COPY));
  }

  @Test
  public void aCopyOfAnotherIndexIsNeitherFollowedNorLeftInTheNewIndex() {
    Server server = new Server(connector("wiki-page"));
    // The copy of the upgrade runs, and its answer is lost
    engine.loseAnswerOnce(COPY_REQUEST);
    server.process();
    // Someone copies another index into the new one, and this copy ends first
    engine.addIndex("notes_old", null, "9");
    engine.sendReindexTypeRequest(NEW_INDEX, "notes_old", null);
    server.process();
    engine.completeCopiesOf("notes_old");

    server.process();
    engine.completeCopies();
    server.process();
    server.process();
    engine.completeCopies();
    server.process();

    // The index that had documents of another one has been created again
    assertUpgraded();
    assertEquals(3, engine.count(COPY));
  }

  @Test
  public void anEngineRestartingDoesNotMakeAnOldIndexForgotten() {
    Server server = new Server(connector("wiki-page"));
    server.process();
    engine.completeCopies();
    engine.refuseOnce("DELETE /" + OLD_INDEX);
    server.process();
    assertTrue(engine.exists(OLD_INDEX));

    // The engine doesn't know its indexes: the old one doesn't pass for removed
    engine.restart();
    server.process();
    engine.formCluster();
    engine.loadIndexes();
    server.process();

    assertUpgraded();
  }

  @Test
  public void anOldIndexThatCouldNotBeRemovedIsRemovedByAServerStartedLater() {
    engine.addIndex("notes_v1b", null, "1");
    Server first = new Server(withAnIntermediateIndex(connector("wiki-page")));
    first.process();
    engine.completeCopies();
    engine.refuseOnce("DELETE /" + OLD_INDEX);
    first.process();
    assertTrue(engine.exists(OLD_INDEX));

    // That server stops, and another one starts
    new Server(withAnIntermediateIndex(connector("wiki-page"))).process();

    assertUpgraded();
    // The index that the upgrade didn't copy stays
    assertTrue(engine.exists("notes_v1b"));
  }

  @Test
  public void anOldIndexGivenTheAliasAgainIsKeptAndUpgradedAgainByALaterServer() {
    Server first = new Server(connector("wiki-page"));
    first.process();
    engine.completeCopies();
    engine.refuseOnce("DELETE /" + OLD_INDEX);
    first.process();

    // The alias is given back to the old index, which is written again
    engine.sendCreateIndexAliasRequest(OLD_INDEX, NEW_INDEX, ALIAS);
    engine.index(OLD_INDEX).documents.put("4", "1");
    first.process();
    first.process();

    assertTrue(engine.exists(OLD_INDEX));
    assertEquals(1, engine.count("DELETE /" + OLD_INDEX));
    assertEquals(1, logged("isn't removed").size());

    Server second = new Server(connector("wiki-page"));
    second.process();
    second.process();
    engine.completeCopies();
    second.process();

    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertEquals(Set.of("1", "2", "3", "4"), engine.index(NEW_INDEX).documents.keySet());
    assertFalse(engine.exists(OLD_INDEX));
  }

  /** A connector of which an earlier upgrade has left an index without alias */
  private static ElasticIndexingServiceConnector withAnIntermediateIndex(ElasticIndexingServiceConnector connector) {
    AtomicReference<String> previousIndex = new AtomicReference<>("notes_v1b");
    when(connector.getPreviousIndices()).thenReturn(List.of("notes_v1b", OLD_INDEX));
    when(connector.getPreviousIndex()).thenAnswer(invocation -> previousIndex.get());
    doAnswer(invocation -> {
      previousIndex.set(invocation.getArgument(0));
      return null;
    }).when(connector).setPreviousIndex(anyString());
    return connector;
  }

  /** @return the lines logged with this text */
  private List<String> logged(String text) {
    return logs.list.stream().map(ILoggingEvent::getFormattedMessage).filter(line -> line.contains(text)).toList();
  }

  private static ElasticIndexingServiceConnector pagingConnector(String name) {
    ElasticIndexingServiceConnector connector = connector(name);
    when(connector.getAllIds(0, 2)).thenReturn(List.of("1", "2"));
    when(connector.getAllIds(2, 2)).thenReturn(List.of("3"));
    return connector;
  }

  private Server pagedByTwo(ElasticIndexingServiceConnector connector) {
    PropertyManager.setProperty("exo.es.reindex.batch.size", "2");
    try {
      return new Server(connector);
    } finally {
      PropertyManager.setProperty("exo.es.reindex.batch.size", "");
    }
  }

  /** The alias refers to the new index, which holds every document */
  private void assertUpgraded() {
    assertEquals(List.of(NEW_INDEX), engine.aliased(ALIAS));
    assertEquals(Set.of("1", "2", "3"), engine.index(NEW_INDEX).documents.keySet());
    assertFalse(engine.exists(OLD_INDEX));
    // The state of the upgrade doesn't stay on the index
    assertNull(engine.index(NEW_INDEX).meta.get("indexUpgrade"));
  }

  private void assertReindexedFromDatabase(Server server) {
    verify(server.queue).create(argThat(operation -> operation.getOperation() == OperationType.DELETE_ALL));
    verify(server.queue).createAll(argThat(operations -> operations.stream()
                                                                   .map(IndexingOperation::getEntityId)
                                                                   .toList()
                                                                   .equals(List.of("1", "2", "3"))));
  }

  private static ElasticIndexingServiceConnector connector(String name) {
    ElasticIndexingServiceConnector connector = mock(ElasticIndexingServiceConnector.class);
    when(connector.getConnectorName()).thenReturn(name);
    when(connector.getIndexAlias()).thenReturn(ALIAS);
    when(connector.getCurrentIndex()).thenReturn(NEW_INDEX);
    when(connector.getPreviousIndex()).thenReturn(OLD_INDEX);
    when(connector.getMapping()).thenReturn("{\"_meta\":{\"owner\":\"notes\"},\"properties\":{}}");
    return connector;
  }

  private static ElasticIndexingServiceConnector listingConnector(String name) {
    ElasticIndexingServiceConnector connector = connector(name);
    when(connector.getAllIds(anyInt(), anyInt())).thenReturn(List.of("1", "2", "3"));
    return connector;
  }

  /** One server: its own processor, connectors and view of the queue */
  private class Server {
    private final IndexingOperationDAO              queue = mock(IndexingOperationDAO.class);

    private final ElasticIndexingOperationProcessor processor;

    /** The operations queued, without those of a listing rolled back */
    private final List<IndexingOperation>           queued        = new ArrayList<>();

    private final EntityManager                     entityManager = mock(EntityManager.class);

    private final AtomicLong                        nanoTime      = new AtomicLong();

    /** Where the rows of the last listing begin */
    private int                                     listingStart;

    private Server(ElasticIndexingServiceConnector... connectors) {
      ElasticContentRequestBuilder contentRequestBuilder = mock(ElasticContentRequestBuilder.class);
      when(contentRequestBuilder.getCreateIndexRequestContent(any())).thenReturn("{}");
      InitParams initParams = new InitParams();
      ValueParam version = new ValueParam();
      version.setName("es.version");
      version.setValue("8.6");
      initParams.addParameter(version);
      processor = new ElasticIndexingOperationProcessor(queue,
                                                        engine,
                                                        contentRequestBuilder,
                                                        new ElasticIndexingAuditTrail(),
                                                        transactions(),
                                                        initParams);
      processor.setNanoTime(nanoTime::get);
      Arrays.stream(connectors).forEach(processor::addConnector);
      processor.start();
    }

    /**
     * A queue and transactions that drop, at a rollback, the rows of the listing
     * that began with the removal of the index
     */
    private EntityManagerService transactions() {
      when(queue.create(any())).thenAnswer(invocation -> {
        IndexingOperation operation = invocation.getArgument(0);
        if (operation.getOperation() == OperationType.DELETE_ALL) {
          listingStart = queued.size();
        }
        queued.add(operation);
        return operation;
      });
      doAnswer(invocation -> {
        queued.addAll(invocation.<List<IndexingOperation>> getArgument(0));
        return null;
      }).when(queue).createAll(any());
      EntityTransaction transaction = mock(EntityTransaction.class);
      when(transaction.isActive()).thenReturn(true);
      doAnswer(invocation -> {
        queued.subList(listingStart, queued.size()).clear();
        return null;
      }).when(transaction).setRollbackOnly();
      when(entityManager.getTransaction()).thenReturn(transaction);
      EntityManagerService transactions = mock(EntityManagerService.class);
      when(transactions.getEntityManager()).thenReturn(entityManager);
      return transactions;
    }

    private List<String> queuedIds() {
      return queued.stream().map(IndexingOperation::getEntityId).filter(Objects::nonNull).toList();
    }

    private void process() {
      processor.process();
    }

    private void assertQueueWaits() {
      verify(queue, never()).findAllFirst(anyInt());
    }

    private void assertQueueTreatedOnce() {
      verify(queue, times(1)).findAllFirst(anyInt());
    }
  }
}
