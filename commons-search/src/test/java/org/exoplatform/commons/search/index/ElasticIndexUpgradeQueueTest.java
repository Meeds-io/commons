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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.exoplatform.commons.persistence.impl.EntityManagerService;
import org.exoplatform.commons.search.dao.IndexingOperationDAO;
import org.exoplatform.commons.search.domain.IndexingOperation;
import org.exoplatform.commons.search.domain.OperationType;
import org.exoplatform.commons.search.es.client.ElasticContentRequestBuilder;
import org.exoplatform.commons.search.es.client.ElasticIndexingAuditTrail;
import org.exoplatform.commons.search.index.impl.ElasticIndexingOperationProcessor;
import org.exoplatform.commons.search.index.impl.ElasticIndexingServiceConnector;
import org.exoplatform.commons.testing.BaseCommonsTestCase;
import org.exoplatform.container.PortalContainer;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.container.xml.ValueParam;

/** What an upgrade leaves in the indexing queue of the database */
public class ElasticIndexUpgradeQueueTest extends BaseCommonsTestCase {

  private IndexingOperationDAO              indexingOperationDAO;

  private FakeSearchEngine                  engine;

  private ElasticIndexingServiceConnector   connector;

  private ElasticIndexingOperationProcessor processor;

  @Override
  public void setUp() {
    PortalContainer portalContainer = PortalContainer.getInstance();
    indexingOperationDAO = portalContainer.getComponentInstanceOfType(IndexingOperationDAO.class);
    begin();
    engine = new FakeSearchEngine();
    engine.addIndex("notes_v1", "notes_alias", "1");
    connector = mock(ElasticIndexingServiceConnector.class);
    when(connector.getConnectorName()).thenReturn("wiki-page");
    when(connector.getIndexAlias()).thenReturn("notes_alias");
    when(connector.getCurrentIndex()).thenReturn("notes_v2");
    when(connector.getPreviousIndex()).thenReturn("notes_v1");
    when(connector.getMapping()).thenReturn("{}");
    ElasticContentRequestBuilder contentRequestBuilder = mock(ElasticContentRequestBuilder.class);
    when(contentRequestBuilder.getCreateIndexRequestContent(any())).thenReturn("{}");
    InitParams initParams = new InitParams();
    ValueParam version = new ValueParam();
    version.setName("es.version");
    version.setValue("9.4");
    initParams.addParameter(version);
    processor = new ElasticIndexingOperationProcessor(indexingOperationDAO,
                                                      engine,
                                                      contentRequestBuilder,
                                                      new ElasticIndexingAuditTrail(),
                                                      portalContainer.getComponentInstanceOfType(EntityManagerService.class),
                                                      initParams);
    processor.addConnector(connector);
    processor.start();
    // The upgrade is pending, and the old index is gone: the entities are listed
    engine.sendDeleteIndexRequest("notes_v1");
  }

  @Override
  protected void tearDown() {
    indexingOperationDAO.deleteAll();
    end();
  }

  public void testAListingThatFailsLeavesNothingInTheQueue() {
    when(connector.getAllIds(anyInt(), anyInt())).thenThrow(new UnsupportedOperationException());

    processor.process();

    restartTransaction();
    assertEquals(List.of(), indexingOperationDAO.findAll());
    assertEquals(List.of("notes_v2"), engine.aliased("notes_alias"));
  }

  public void testAnOperationQueuedDuringTheListingComesAfterTheRemovalOfTheIndex() {
    when(connector.getAllIds(anyInt(), anyInt())).thenAnswer(invocation -> {
      indexingOperationDAO.create(new IndexingOperation("new", "wiki-page", OperationType.CREATE));
      return List.of("1");
    });
    // The alias can't move yet, so the queue waits with its rows
    engine.refuseOnce("POST /_aliases");

    processor.process();

    restartTransaction();
    List<IndexingOperation> queued = indexingOperationDAO.findAll();
    IndexingOperation removal = queued.stream()
                                      .filter(operation -> operation.getOperation() == OperationType.DELETE_ALL)
                                      .findFirst()
                                      .orElseThrow();
    List<IndexingOperation> queuedMeanwhile = queued.stream()
                                                    .filter(operation -> "new".equals(operation.getEntityId()))
                                                    .toList();
    assertEquals(1, queuedMeanwhile.size());
    assertTrue(queuedMeanwhile.get(0).getId() > removal.getId());
  }

}
