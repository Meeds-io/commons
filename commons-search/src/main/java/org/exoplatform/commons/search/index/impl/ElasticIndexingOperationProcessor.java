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
package org.exoplatform.commons.search.index.impl;

import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

import jakarta.persistence.EntityManager;

import org.apache.commons.lang3.StringUtils;

import org.exoplatform.commons.api.persistence.ExoTransactional;
import org.picocontainer.Startable;

import org.exoplatform.commons.persistence.impl.EntityManagerService;
import org.exoplatform.commons.search.dao.IndexingOperationDAO;
import org.exoplatform.commons.search.domain.IndexingOperation;
import org.exoplatform.commons.search.domain.OperationType;
import org.exoplatform.commons.search.es.client.*;
import org.exoplatform.commons.search.index.IndexingOperationProcessor;
import org.exoplatform.commons.search.index.IndexingServiceConnector;
import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;

public class ElasticIndexingOperationProcessor extends IndexingOperationProcessor implements Startable {

  private static final Log                   LOG                                 =
                                                 ExoLogger.getExoLogger(ElasticIndexingOperationProcessor.class);

  private static final String                BATCH_NUMBER_PROPERTY_NAME          = "exo.es.indexing.batch.number";

  private static final Integer               BATCH_NUMBER_DEFAULT                = 1000;

  private static final String                REQUEST_SIZE_LIMIT_PROPERTY_NAME    = "exo.es.indexing.request.size.limit";

  /** in bytes, default=10MB **/
  private static final Integer               REQUEST_SIZE_LIMIT_DEFAULT          = 10485760;

  private static final String                REINDEXING_BATCH_SIZE_PROPERTY_NAME = "exo.es.reindex.batch.size";

  private static final int                   REINDEXING_BATCH_SIZE_DEFAULT_VALUE = 100;

  /** How long an upgrade waits for its old index to be loaded */
  private static final Duration              OLD_INDEX_LOAD_WAIT                 = Duration.ofMinutes(10);

  /** How often a state that lasts is logged: a failure, a running copy */
  private static final Duration              LOG_PERIOD                          = Duration.ofMinutes(5);

  /**
   * Key of the failures of the initialization: no index alias starts with an
   * underscore
   */
  private static final String                INITIALIZATION                      = "_initialization";

  /** Entry of the _meta of a new index's mapping that holds its upgrade's state */
  private static final String                UPGRADE_META_KEY                    = "indexUpgrade";

  /** In the upgrade's state: the tasks of the copies asked of the search engine */
  private static final String                COPY_TASKS_KEY                      = "copyTasks";

  /**
   * In the upgrade's state, set once the new index is ready to get the alias:
   * whether the old index is then deleted
   */
  private static final String                DELETE_SOURCE_KEY                   = "deleteSource";

  /**
   * Entry of the _meta of an old index's mapping that holds the failed copies of
   * each new index. Kept there since a new index is deleted at each failed copy
   */
  private static final String                FAILED_COPIES_META_KEY              = "indexUpgradeFailedCopies";

  private static final int                   MAX_FAILED_COPIES                   = 3;

  /** In the upgrade's state, with the previous one: the old index */
  private static final String                SOURCE_KEY                          = "source";

  /** Key of the failures that concern the search engine, and no index alias */
  private static final String                SEARCH_ENGINE                       = "_search_engine";

  private int                                reindexBatchSize                    = REINDEXING_BATCH_SIZE_DEFAULT_VALUE;

  // Service
  private final IndexingOperationDAO         indexingOperationDAO;

  private final ElasticIndexingClient        elasticIndexingClient;

  private final ElasticContentRequestBuilder elasticContentRequestBuilder;

  private final ElasticIndexingAuditTrail    auditTrail;

  private final EntityManagerService         entityManagerService;

  private Integer                            batchNumber                         = BATCH_NUMBER_DEFAULT;

  private Integer                            requestSizeLimit                    = REQUEST_SIZE_LIMIT_DEFAULT;

  /** Per index alias, the connectors whose index upgrade is pending */
  private Map<String, Set<String>>           indexUpgrading                      = new HashMap<>();

  /**
   * Old indexes of finished upgrades whose deletion failed, tried again, with
   * the new index of each
   */
  private Map<String, String>                oldIndexesToDelete                  = new HashMap<>();

  private String                             esVersion;

  private boolean                            interrupted                         = false;

  private boolean                            initialized                         = false;

  /**
   * Per key, what has been logged as a failure since its last success, with the
   * time of its last line
   */
  private Map<String, Map<String, Long>>     loggedFailures                      = new HashMap<>();

  private boolean                            versionMismatchLogged               = false;

  /**
   * Connectors whose initialization requests succeeded, so that a new try of a
   * failed initialization doesn't send them again
   */
  private Set<String>                        initializedConnectors               = new HashSet<>();

  /** Connectors whose entities this server has queued for their index upgrade */
  private Set<String>                        queuedConnectors                    = new HashSet<>();

  /** Per index alias with a running copy, when it was last logged */
  private Map<String, Long>                  loggedCopies                        = new HashMap<>();

  /** Set once the queue waiting for an upgrade is logged, until it goes on */
  private boolean                            queueWaitLogged                     = false;

  /** Old indexes of an upgrade found not loaded, and since when */
  private Map<String, Long>                  redIndexes                          = new HashMap<>();

  /** Old indexes whose wait has ended without their being loaded */
  private Set<String>                        endedWaits                          = new HashSet<>();

  /**
   * The aliases of each index, read when first needed by a try of the
   * initialization, and again once this server has added one
   */
  private Map<String, Set<String>>           aliasesByIndex;

  /** Aliases that an error says are taken */
  private Set<String>                        takenAliases                        = new HashSet<>();

  private LongSupplier                       nanoTime                            = System::nanoTime;

  public ElasticIndexingOperationProcessor(IndexingOperationDAO indexingOperationDAO,
                                           ElasticIndexingClient elasticIndexingClient,
                                           ElasticContentRequestBuilder elasticContentRequestBuilder,
                                           ElasticIndexingAuditTrail auditTrail,
                                           EntityManagerService entityManagerService,
                                           InitParams initParams) {
    this.indexingOperationDAO = indexingOperationDAO;
    this.auditTrail = auditTrail;
    this.entityManagerService = entityManagerService;
    this.elasticIndexingClient = elasticIndexingClient;
    this.elasticContentRequestBuilder = elasticContentRequestBuilder;
    if (StringUtils.isNotBlank(PropertyManager.getProperty(BATCH_NUMBER_PROPERTY_NAME))) {
      this.batchNumber = Integer.valueOf(PropertyManager.getProperty(BATCH_NUMBER_PROPERTY_NAME));
    }
    if (StringUtils.isNotBlank(PropertyManager.getProperty(REQUEST_SIZE_LIMIT_PROPERTY_NAME))) {
      this.requestSizeLimit = Integer.valueOf(PropertyManager.getProperty(REQUEST_SIZE_LIMIT_PROPERTY_NAME));
    }
    if (StringUtils.isNotBlank(PropertyManager.getProperty(REINDEXING_BATCH_SIZE_PROPERTY_NAME))) {
      this.reindexBatchSize = Integer.valueOf(PropertyManager.getProperty(REINDEXING_BATCH_SIZE_PROPERTY_NAME));
    }
    if (initParams == null || !initParams.containsKey("es.version")) {
      throw new IllegalStateException("es.version parameter is mandatory");
    }
    this.esVersion = initParams.getValueParam("es.version").getValue();
    LOG.info("Use ES Version {}", esVersion);
  }

  @Override
  public void addConnector(IndexingServiceConnector indexingServiceConnector) {
    addConnector(indexingServiceConnector, false);
  }

  @Override
  public void addConnector(IndexingServiceConnector indexingServiceConnector, Boolean override) {
    if (getConnectors().containsKey(indexingServiceConnector.getConnectorName()) && override.equals(false)) {
      LOG.error("Impossible to add connector {}. A connector with the same name has already been registered.",
                indexingServiceConnector.getConnectorName());
    } else {
      getConnectors().put(indexingServiceConnector.getConnectorName(), indexingServiceConnector);
      LOG.info("An Indexing Connector has been added: {}", indexingServiceConnector.getConnectorName());
    }
  }

  /**
   * Handle the Indexing queue Get all data in the indexing queue, transform
   * them to ES requests, send requests to ES This method is ONLY called by the
   * job scheduler. This method is not annotated with @ExoTransactional because
   * we don't want it to be executed in one transaction. A request lifecycle is
   * started and ended for all jobs, it is done by
   * org.exoplatform.services.scheduler.impl.JobEnvironmentConfigListener. It
   * means that we have 1 entity manager per job execution. Because of that, we
   * have to take care of cleaning the persistence context regularly to avoid to
   * have too big sessions and bad performances. This method is synchronized to
   * make sure the queue is processed by only one thread at a time, since the
   * indexing queue does not support multi-thread processing for the moment.
   * While the initialization hasn't succeeded, it's tried again first, and the
   * queue waits as long as it fails. While an index is upgraded, each processing
   * moves the upgrade one step forward, and the queue waits.
   */
  @Override
  public synchronized void process() {
    if (!this.initialized) {
      initialize();
      if (!this.initialized) {
        LOG.debug("Skip ES queue processing until service is properly initialized");
        return;
      }
    }
    this.interrupted = false;
    upgradeIndexes();
    try {
      // Loop until the number of data retrieved from indexing queue is less
      // than
      // BATCH_NUMBER (default = 1000)
      int processedOperations;
      do {
        processedOperations = processBulk();
      } while (processedOperations >= batchNumber);
    } finally {
      if (this.interrupted) {
        LOG.info("Indexing queue processing interruption done");
      }
    }
  }

  /**
   * Set the indexing process as interrupted in order to terminate it as soon as
   * possible without finishing the whole process. Since the indexing process
   * can take time (for a reindexAll operation for example), it allows to
   * interrupt it gracefully (without killing the thread).
   */
  @Override
  public void interrupt() {
    LOG.info("Indexing queue processing has been interrupted. Please wait until the service exists cleanly...");
    this.interrupted = true;
  }

  private boolean isInterrupted() {
    if (Thread.currentThread().isInterrupted()) {
      LOG.info("Thread running indexing queue processing has been interrupted. Please wait until the service exists cleanly...");
      this.interrupted = true;
    }
    return this.interrupted;
  }

  private boolean isUpgradeInProgress() {
    return !indexUpgrading.isEmpty();
  }
  private int processBulk() {
    // Choose operation to delete from Queue one by one instead
    if (isUpgradeInProgress()) {
      if (!queueWaitLogged) {
        queueWaitLogged = true;
        LOG.info("The indexing queue waits while the indexes of the aliases {} are upgraded", indexUpgrading.keySet());
      }
      return 0;
    }
    queueWaitLogged = false;

    Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted = new EnumMap<>(OperationType.class);
    List<IndexingOperation> indexingOperations;
    long maxIndexingOperationId = 0;

    // Get BATCH_NUMBER (default = 1000) first indexing operations
    indexingOperations = indexingOperationDAO.findAllFirst(batchNumber);
    if (indexingOperations.isEmpty()) {
      return 0;
    }

    // Get all Indexing operations and order them per operation and type in map:
    // <Operation, <Type, List<IndexingOperation>>>
    for (IndexingOperation indexingOperation : indexingOperations) {
      putIndexingOperationInMemoryQueue(indexingOperation, indexingQueueSorted);
      // Get the max ID of IndexingOperation of the bulk
      if (maxIndexingOperationId < indexingOperation.getId()) {
        maxIndexingOperationId = indexingOperation.getId();
      }
    }

    processInit(indexingQueueSorted);
    if (isUpgradeInProgress()) {
      // An index to upgrade has been found: the operations stay in the queue
      return 0;
    }
    processDeleteAll(indexingQueueSorted);
    Set<IndexingOperation> operationsToRequeue = new LinkedHashSet<>();
    processCUD(indexingQueueSorted, operationsToRequeue);

    if (isInterrupted()) {
      throw new IllegalStateException("Indexing queue processing interrupted");
    }

    // Removes the processed IDs from the “indexing queue” table that have
    // timestamp older than the timestamp of
    // start of processing
    indexingOperationDAO.deleteAllIndexingOperationsHavingIdLessThanOrEqual(maxIndexingOperationId);
    if (!operationsToRequeue.isEmpty()) {
      indexingOperationDAO.createAll(new ArrayList<>(operationsToRequeue));
    }

    // clear entity manager content after each bulk
    entityManagerService.getEntityManager().clear();

    return indexingOperations.size();
  }

  /**
   * Add an indexing operation to the Temporary inMemory IndexingQueue
   * 
   * @param indexingOperation the operation to add to the Temporary inMemory
   *          IndexingQueue
   * @param indexingQueueSorted Temporary inMemory IndexingQueue
   */
  private void putIndexingOperationInMemoryQueue(IndexingOperation indexingOperation,
                                                 Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted) {
    // Check if the Indexing Operation map already contains a specific operation
    if (!indexingQueueSorted.containsKey(indexingOperation.getOperation())) {
      // If not add a new operation in the map
      indexingQueueSorted.put(indexingOperation.getOperation(), new HashMap<>());
    }
    // Check if the operation map already contains a specific type
    if (!indexingQueueSorted.get(indexingOperation.getOperation()).containsKey(indexingOperation.getEntityIndex())) {
      // If not add a new type for the operation above
      indexingQueueSorted.get(indexingOperation.getOperation())
                         .put(indexingOperation.getEntityIndex(),
                              new ArrayList<>());
    }
    // Add the indexing operation in the specific Operation -> Type
    indexingQueueSorted.get(indexingOperation.getOperation()).get(indexingOperation.getEntityIndex()).add(indexingOperation);
  }

  /**
   * Process all the Create / Update / Delete operations
   * 
   * @param indexingQueueSorted Temporary inMemory IndexingQueue
   * @param operationsToRequeue filled with the update operations to queue again
   *          once the current bulk is removed from the queue
   */
  private void processCUD(Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted,
                          Set<IndexingOperation> operationsToRequeue) {
    // Initialize bulk request for CUD operations
    StringBuilder bulkRequest = new StringBuilder();

    // Process Delete document operation
    if (indexingQueueSorted.containsKey(OperationType.DELETE)) {
      Map<String, List<IndexingOperation>> deleteIndexingOperationsMap = indexingQueueSorted.get(OperationType.DELETE);
      for (String entityIndex : deleteIndexingOperationsMap.keySet()) {
        ElasticIndexingServiceConnector connector = (ElasticIndexingServiceConnector) getConnectors().get(entityIndex);
        if (connector == null) {
          continue;
        }
        List<IndexingOperation> deleteIndexingOperationsList = deleteIndexingOperationsMap.get(entityIndex);
        if (deleteIndexingOperationsList == null || deleteIndexingOperationsList.isEmpty()) {
          continue;
        }
        Iterator<IndexingOperation> deleteIndexingOperationsIterator = deleteIndexingOperationsList.iterator();
        while (deleteIndexingOperationsIterator.hasNext()) {
          if (isInterrupted()) {
            return;
          }
          IndexingOperation deleteIndexQueue = deleteIndexingOperationsIterator.next();
          try {
            String deleteDocumentRequestContent = elasticContentRequestBuilder.getDeleteDocumentRequestContent(connector,
                                                                                                               deleteIndexQueue.getEntityId());
            if (deleteDocumentRequestContent != null) {
              bulkRequest.append(deleteDocumentRequestContent);
            }
            // Choose operation to delete from Queue one by one instead
          } catch (Exception e) {
            LOG.warn("Error while *deleting* index entry of entity, type = " + entityIndex + ", id ="
                + (deleteIndexQueue == null ? null : deleteIndexQueue.getEntityId()) + ", cause:", e);
          } finally {
            // Remove the delete operations from the map
            indexingQueueSorted.remove(OperationType.DELETE, deleteIndexQueue.getEntityId());
          }

          // Delete added indexation operation from queue even if the request
          // fails
          deleteIndexingOperationsIterator.remove();

          // Remove the object from other create or update operations planned
          // before the timestamp of the delete operation
          deleteOperationsByEntityIdForTypesBefore(new OperationType[] { OperationType.CREATE },
                                                   indexingQueueSorted,
                                                   deleteIndexQueue);
          deleteOperationsByEntityIdForTypes(new OperationType[] { OperationType.UPDATE }, indexingQueueSorted, deleteIndexQueue);
          // Check if the bulk request limit size is already reached
          bulkRequest = checkBulkRequestSizeReachedLimitation(bulkRequest);
        }
      }
    }

    // Process Create document operation
    if (indexingQueueSorted.containsKey(OperationType.CREATE)) {
      Map<String, List<IndexingOperation>> createIndexingOperationsMap = indexingQueueSorted.get(OperationType.CREATE);
      for (String entityIndex : createIndexingOperationsMap.keySet()) {
        ElasticIndexingServiceConnector connector = (ElasticIndexingServiceConnector) getConnectors().get(entityIndex);
        if (connector == null) {
          continue;
        }
        List<IndexingOperation> createIndexingOperationsList = createIndexingOperationsMap.get(entityIndex);
        if (createIndexingOperationsList == null || createIndexingOperationsList.isEmpty()) {
          continue;
        }
        // The content of a document is read when it is sent: one creation per
        // document is sent in a bulk
        Set<String> createdEntityIds = new HashSet<>();
        Iterator<IndexingOperation> createIndexingOperationsIterator = createIndexingOperationsList.iterator();
        while (createIndexingOperationsIterator.hasNext()) {
          if (isInterrupted()) {
            return;
          }
          IndexingOperation createIndexQueue = createIndexingOperationsIterator.next();
          if (!createdEntityIds.add(createIndexQueue.getEntityId())) {
            continue;
          }
          try {
            if (connector.isNeedIngestPipeline()) {
              String singleRequestOperation =
                                            elasticContentRequestBuilder.getCreatePipelineDocumentRequestContent(connector,
                                                                                                                 createIndexQueue.getEntityId());
              if (singleRequestOperation != null) {
                elasticIndexingClient.sendCreateDocOnPipeline(connector.getIndexAlias(),
                                                              createIndexQueue.getEntityId(),
                                                              connector.getPipelineName(),
                                                              singleRequestOperation);
              }
              // Delete this single operation since it's not indexed in bulk
              indexingQueueSorted.remove(OperationType.CREATE, createIndexQueue.getEntityId());
              indexingQueueSorted.remove(OperationType.UPDATE, createIndexQueue.getEntityId());
            } else {
              String singleRequestOperation =
                                            elasticContentRequestBuilder.getCreateDocumentRequestContent(connector,
                                                                                                         createIndexQueue.getEntityId());
              if (singleRequestOperation != null) {
                bulkRequest.append(singleRequestOperation);
              }
            }
          } catch (Exception e) {
            LOG.warn("Error while *creating* index entry of entity, type = " + entityIndex + ", id ="
                + (createIndexQueue == null ? null : createIndexQueue.getEntityId()) + ", cause:", e);
          } finally {

            // Delete added indexation operation from queue even if the request
            // fails
            createIndexingOperationsIterator.remove();

            // Remove the object from other update operations for this entityId
            deleteOperationsByEntityIdForTypes(new OperationType[] { OperationType.UPDATE },
                                               indexingQueueSorted,
                                               createIndexQueue);

            // Delete this single operation since it's not indexed in bulk
            indexingQueueSorted.remove(OperationType.CREATE, createIndexQueue.getEntityId());
          }

          // Check if the bulk request limit size is already reached
          bulkRequest = checkBulkRequestSizeReachedLimitation(bulkRequest);
        }
      }
    }

    // Process Update document operation
    if (indexingQueueSorted.containsKey(OperationType.UPDATE)) {
      Map<String, List<IndexingOperation>> updateIndexingOperationsMap = indexingQueueSorted.get(OperationType.UPDATE);
      for (String entityIndex : updateIndexingOperationsMap.keySet()) {
        ElasticIndexingServiceConnector connector = (ElasticIndexingServiceConnector) getConnectors().get(entityIndex);
        if (connector == null) {
          continue;
        }
        List<IndexingOperation> updateIndexingOperationsList = updateIndexingOperationsMap.get(entityIndex);
        if (updateIndexingOperationsList == null || updateIndexingOperationsList.isEmpty()) {
          continue;
        }
        // The content of a document is read when it is sent: one update per
        // document is sent in a bulk
        Set<String> updatedEntityIds = new HashSet<>();
        Iterator<IndexingOperation> updateIndexingOperationsIterator = updateIndexingOperationsList.iterator();
        while (updateIndexingOperationsIterator.hasNext()) {
          if (isInterrupted()) {
            return;
          }
          IndexingOperation updateIndexQueue = updateIndexingOperationsIterator.next();
          if (!updatedEntityIds.add(updateIndexQueue.getEntityId())) {
            // The update operations of a file, sent through the ingest pipeline,
            // can be queued before its change is saved: a file with several of
            // them is read once more by a next bulk, in case this one read it
            // before the save
            // Only a document which had several of them is queued again: a single
            // one queued again would be queued at every bulk. A document sent in
            // a bulk request is not queued again, and its other operations do not
            // retry an update which failed
            if (connector.isNeedIngestPipeline()) {
              operationsToRequeue.add(new IndexingOperation(updateIndexQueue.getEntityId(), entityIndex, OperationType.UPDATE));
            }
            continue;
          }
          try {
            if (connector.isNeedIngestPipeline()) {
              String singleRequestOperation =
                                            elasticContentRequestBuilder.getCreatePipelineDocumentRequestContent(connector,
                                                                                                                 updateIndexQueue.getEntityId());
              if (singleRequestOperation != null) {
                elasticIndexingClient.sendCreateDocOnPipeline(connector.getIndexAlias(),
                                                              updateIndexQueue.getEntityId(),
                                                              connector.getPipelineName(),
                                                              singleRequestOperation);
              }
            } else {
              String singleRequestOperation =
                                            elasticContentRequestBuilder.getUpdateDocumentRequestContent(connector,
                                                                                                         updateIndexQueue.getEntityId());
              if (singleRequestOperation != null) {
                bulkRequest.append(singleRequestOperation);
              }
            }
          } catch (Exception e) {
            LOG.warn("Error while *updating* index entry of entity, type = " + entityIndex + ", id ="
                + (updateIndexQueue == null ? null : updateIndexQueue.getEntityId()) + ", cause:", e);
          } finally {
            // Delete this single operation since it's not indexed in bulk
            indexingQueueSorted.remove(OperationType.UPDATE, updateIndexQueue.getEntityId());
          }

          // Delete added indexation operation from queue even if the request
          // fails
          updateIndexingOperationsIterator.remove();

          // Check if the bulk request limit size is already reached
          bulkRequest = checkBulkRequestSizeReachedLimitation(bulkRequest);
        }
      }
    }

    if (bulkRequest.length() > 0 && !isInterrupted()) {
      elasticIndexingClient.sendCUDRequest(bulkRequest.toString());
    }
  }

  /**
   * Process all the requests for “init of the ES create mapping” (Operation
   * type = I) in the indexing queue (if any)
   * 
   * @param indexingQueueSorted Temporary inMemory IndexingQueue
   */
  private void processInit(Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted) {
    if (indexingQueueSorted.containsKey(OperationType.INIT)) {
      aliasesByIndex = null;
      for (String entityIndex : indexingQueueSorted.get(OperationType.INIT).keySet()) {
        ElasticIndexingServiceConnector connector = (ElasticIndexingServiceConnector) getConnectors().get(entityIndex);
        if (isInterrupted() || connector == null) {
          return;
        }
        detectUpgrade(entityIndex, connector);
        if (!isIndexUpgrading(connector.getIndexAlias())) {
          sendInitRequests(connector);
        }
      }
      indexingQueueSorted.remove(OperationType.INIT);
    }
  }

  /**
   * Process all the requests for “remove all documents of type” (Operation type =
   * X) in the indexing queue (if any) = Delete type in ES
   * 
   * @param indexingQueueSorted Temporary inMemory IndexingQueue
   */
  private void processDeleteAll(Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted) {
    if (indexingQueueSorted.containsKey(OperationType.DELETE_ALL)) {
      for (String entityType : indexingQueueSorted.get(OperationType.DELETE_ALL).keySet()) {
        if (isInterrupted()) {
          return;
        }
        if (indexingQueueSorted.get(OperationType.DELETE_ALL).containsKey(entityType)) {
          for (IndexingOperation indexingOperation : indexingQueueSorted.get(OperationType.DELETE_ALL).get(entityType)) {
            processDeleteAll(indexingOperation, indexingQueueSorted);
          }
        }
      }
      indexingQueueSorted.remove(OperationType.DELETE_ALL);
    }
  }

  /**
   * @param indexingOperation
   * @param indexingQueueSorted Temporary inMemory IndexingQueue
   */
  private void processDeleteAll(IndexingOperation indexingOperation,
                                Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted) {
    // Remove the type (= remove all documents of this type) and recreate it
    ElasticIndexingServiceConnector connector =
                                              (ElasticIndexingServiceConnector) getConnectors().get(indexingOperation.getEntityIndex());
    // log in Audit Trail
    auditTrail.audit(ElasticIndexingAuditTrail.DELETE_ALL, null, connector.getCurrentIndex(), null, null, 0);
    // Call ES
    elasticIndexingClient.sendDeleteAllDocsRequest(connector.getCurrentIndex());
    // Remove all useless CUD operation that was plan before this delete all
    deleteOperationsForTypesBefore(new OperationType[] { OperationType.CREATE, OperationType.UPDATE, OperationType.DELETE },
                                   indexingQueueSorted,
                                   indexingOperation);
  }

  private void deleteOperationsForTypesBefore(OperationType[] operations,
                                              Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted,
                                              IndexingOperation refIindexOperation) {
    for (OperationType operation : operations) {
      if (indexingQueueSorted.containsKey(operation)) {
        if (indexingQueueSorted.get(operation).containsKey(refIindexOperation.getEntityIndex())) {
          for (Iterator<IndexingOperation> iterator = indexingQueueSorted.get(operation)
                  .get(refIindexOperation.getEntityIndex())
                  .iterator(); iterator.hasNext();) {
            IndexingOperation indexingOperation = iterator.next();
            // Check id higher than the timestamp of the reference
            // indexing operation, the index operation is removed
            if (refIindexOperation.getId() > indexingOperation.getId()) {
              iterator.remove();
            }
          }
        }
      }
    }
  }

  /**
   * Reindex all the entities of the given entity type. The removal of the whole
   * index is queued before the entities are listed, so that an entity created
   * during the listing is indexed after it. A listing that fails leaves nothing
   * queued: a connector that can't list its entities leaves its index as it is.
   *
   * @param index Entity type of the entities to reindex
   * @return false when interrupted before every entity was queued
   */
  @ExoTransactional
  private boolean reindexAllByEntityIndex(String index) {
    long startTime = System.currentTimeMillis();
    IndexingServiceConnector connector = getConnectors().get(index);
    if (connector != null) {
      int offset = 0;
      int numberIndexed;
      try {
        // 1- Delete all documents in ES (and purge the indexing queue)
        indexingOperationDAO.create(new IndexingOperation(null, index, OperationType.DELETE_ALL));
        do {
          if (isInterrupted()) {
            return false;
          }
          // 2- Get the documents ID, page by page
          List<String> ids = connector.getAllIds(offset, reindexBatchSize);
          if (ids == null) {
            numberIndexed = 0;
          } else {
            List<IndexingOperation> operations = new ArrayList<>(ids.size());
            for (String id : ids) {
              operations.add(new IndexingOperation(id, index, OperationType.CREATE));
            }
            // 3- Inject as a CUD operation
            indexingOperationDAO.createAll(operations);
            flushAndClear();
            numberIndexed = ids.size();
            offset += reindexBatchSize;
          }
        } while (numberIndexed == reindexBatchSize);
      } catch (RuntimeException e) {
        // The transaction of a method that throws is committed unless marked
        rollbackOnly();
        throw e;
      }
      // 4- log in Audit Trail
      auditTrail.audit(ElasticIndexingAuditTrail.REINDEX_ALL, null, index, null, null, (System.currentTimeMillis() - startTime));
    }
    return true;
  }

  /** Writes the queued operations, and keeps none of them in memory */
  private void flushAndClear() {
    EntityManager entityManager = entityManagerService.getEntityManager();
    if (entityManager != null && entityManager.getTransaction().isActive()) {
      entityManager.flush();
      entityManager.clear();
    }
  }

  private void rollbackOnly() {
    EntityManager entityManager = entityManagerService.getEntityManager();
    if (entityManager != null && entityManager.getTransaction().isActive()) {
      entityManager.getTransaction().setRollbackOnly();
    }
  }

  private void deleteOperationsByEntityIdForTypesBefore(OperationType[] operations,
                                                        Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted,
                                                        IndexingOperation indexQueue) {
    for (OperationType operation : operations) {
      if (indexingQueueSorted.containsKey(operation)) {
        if (indexingQueueSorted.get(operation).containsKey(indexQueue.getEntityIndex())) {
          for (Iterator<IndexingOperation> iterator = indexingQueueSorted.get(operation)
                                                                         .get(indexQueue.getEntityIndex())
                                                                         .iterator(); iterator.hasNext();) {
            IndexingOperation indexingOperation = iterator.next();
            // Check Id higher than the Id of the CUD indexing queue, the index
            // queue is removed
            if ((indexQueue.getId() > indexingOperation.getId())
                && indexingOperation.getEntityId().equals(indexQueue.getEntityId())) {
              iterator.remove();
            }
          }
        }
      }
    }
  }

  private void deleteOperationsByEntityIdForTypes(OperationType[] operations,
                                                  Map<OperationType, Map<String, List<IndexingOperation>>> indexingQueueSorted,
                                                  IndexingOperation indexQueue) {
    for (OperationType operation : operations) {
      if (indexingQueueSorted.containsKey(operation)) {
        if (indexingQueueSorted.get(operation).containsKey(indexQueue.getEntityIndex())) {
          for (Iterator<IndexingOperation> iterator = indexingQueueSorted.get(operation)
                                                                         .get(indexQueue.getEntityIndex())
                                                                         .iterator(); iterator.hasNext();) {
            IndexingOperation indexingOperation = iterator.next();
            if (indexingOperation.getEntityId().equals(indexQueue.getEntityId())) {
              iterator.remove();
            }
          }
        }
      }
    }
  }

  /**
   * Creates in the search engine what a connector whose index isn't to upgrade
   * needs
   *
   * @param connector the connector to initialize
   */
  private void sendInitRequests(ElasticIndexingServiceConnector connector) {
    String indexAlias = connector.getIndexAlias();
    String index = connector.getCurrentIndex();
    boolean useAlias = true;
    if (index == null) {
      index = indexAlias;
      useAlias = false;
    }

    // Send request to create index
    elasticIndexingClient.sendCreateIndexRequest(index,
                                                 elasticContentRequestBuilder.getCreateIndexRequestContent(connector),
                                                 connector.getMapping());
    // Set whenever it's missing, not only by the try that creates the index:
    // after a lost answer to its creation, or a failed alias request, a new try
    // finds the index already there. A connector that declares no alias is
    // served by the name of its index
    if (useAlias && !index.equals(indexAlias)) {
      setMissingAlias(index, indexAlias);
    }

    if (connector.isNeedIngestPipeline()) {
      elasticIndexingClient.sendCreateAttachmentPipelineRequest(index,
              connector.getPipelineName(),
              connector.getAttachmentProcessor());
    }
    // Make sure that the migration is not executed twice on the same connector
    connector.setPreviousIndex(null);
  }

  /**
   * Gives the alias to the index when no index carries it nor has its name.
   * Given to a second index, the search server would refuse every change of the
   * type; the name of an index, it refuses as an alias. The alias is then left
   * as it is, and an error names the index in the way
   */
  private void setMissingAlias(String index, String indexAlias) {
    if (aliasesByIndex == null) {
      aliasesByIndex = elasticIndexingClient.sendGetAliasesRequest();
    }
    if (aliasesByIndex.getOrDefault(index, Collections.emptySet()).contains(indexAlias)) {
      return;
    }
    Optional<String> inTheWay = aliasesByIndex.entrySet()
                                              .stream()
                                              .filter(entry -> indexAlias.equals(entry.getKey())
                                                  || entry.getValue().contains(indexAlias))
                                              .map(Map.Entry::getKey)
                                              .findFirst();
    if (inTheWay.isEmpty()) {
      elasticIndexingClient.sendCreateIndexAliasRequest(index, null, indexAlias);
      aliasesByIndex = null;
    } else if (takenAliases.add(indexAlias)) {
      LOG.error("The ES index {} doesn't get the alias {}, as the index {} has that alias or that name: the type stays served by the latter",
                index,
                indexAlias,
                inTheWay.get());
    }
  }

  /**
   * Whether the upgrade of an index waits for its old index to be loaded, since
   * a copy from it would be refused. The indexing queue waits with the upgrade.
   * The wait is ten minutes at most, as an index that has lost a shard stays
   * red: the upgrade then goes on as with a loaded index, and a copy that the
   * search server refuses is handled as any failed copy
   */
  private boolean isAwaitingOldIndex(String previousIndex) {
    if (!elasticIndexingClient.sendIsIndexRedRequest(previousIndex)) {
      endedWaits.remove(previousIndex);
      if (redIndexes.remove(previousIndex) != null) {
        LOG.info("The ES index {} is loaded, its upgrade goes on", previousIndex);
      }
      return false;
    }
    Long redSince = redIndexes.get(previousIndex);
    if (redSince == null) {
      redSince = nanoTime.getAsLong();
      redIndexes.put(previousIndex, redSince);
      LOG.warn("The ES index {} isn't loaded yet, its health is red. Its upgrade, and the indexing queue with it, waits for it, {} minutes at most",
               previousIndex,
               OLD_INDEX_LOAD_WAIT.toMinutes());
    }
    if (nanoTime.getAsLong() - redSince < OLD_INDEX_LOAD_WAIT.toNanos()) {
      return true;
    }
    if (endedWaits.add(previousIndex)) {
      LOG.warn("The ES index {} still isn't loaded after {} minutes, its upgrade no longer waits for it",
               previousIndex,
               OLD_INDEX_LOAD_WAIT.toMinutes());
    }
    return false;
  }

  /**
   * If the bulk request already reached a size limitation, the bulk request
   * need to be sent immediately
   *
   * @param bulkRequest to analyze
   * @return
   */
  private StringBuilder checkBulkRequestSizeReachedLimitation(StringBuilder bulkRequest) {
    if (bulkRequest.length() >= requestSizeLimit) {
      elasticIndexingClient.sendCUDRequest(bulkRequest.toString());
      // return an empty bulk request
      return new StringBuilder();
    } else {
      return bulkRequest;
    }
  }

  public Integer getBatchNumber() {
    return batchNumber;
  }

  public void setBatchNumber(Integer batchNumber) {
    this.batchNumber = batchNumber;
  }

  public Integer getRequestSizeLimit() {
    return requestSizeLimit;
  }

  public void setRequestSizeLimit(Integer requestSizeLimit) {
    this.requestSizeLimit = requestSizeLimit;
  }

  @Override
  public void start() {
    initialize();
  }

  @Override
  public void stop() {
    // Nothing to stop: index upgrades are run by the processing of the queue
  }

  public void setInitialized(boolean initialized) {
    this.initialized = initialized;
  }

  /**
   * Replaces the clock that times the waits of an index upgrade and the repeats
   * of the log. Meant for tests.
   *
   * @param nanoTime a monotonic clock, in nanoseconds
   */
  public void setNanoTime(LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
  }

  /**
   * Checks the search server and creates in it what the registered connectors
   * need, the upgrade of an index excepted. A failure isn't final:
   * {@link #process()} tries again, for the connectors left, those registered in
   * the meantime included. Synchronized as {@link #process()}, so that two tries
   * of this server never run together.
   */
  private synchronized void initialize() {
    try {
      String version = elasticIndexingClient.sendGetESVersion();
      if (!versionMismatchLogged && (version == null || !version.startsWith(this.esVersion + "."))) {
        LOG.error("Expected Version of ES version is " + this.esVersion + " but was " + version
            + ". If this is a compatible version, you can configure 'exo.es.version.minor' to delete this error message.");
        versionMismatchLogged = true;
      }
      // ES index and type need to be created for all registered connectors
      aliasesByIndex = null;
      initConnectors();
      this.initialized = true;
      initializedConnectors.clear();
      if (loggedFailures.remove(INITIALIZATION) != null) {
        LOG.info("ES connectors initialized");
      }
    } catch (Exception e) {
      if (isLogDue(INITIALIZATION, e.toString())) {
        LOG.error("Error while initializing ES connectors. The indexing queue waits until a new try succeeds", e);
      } else {
        LOG.debug("Error while initializing ES connectors, it's tried again", e);
      }
    }
  }

  /**
   * @param key what fails: an index alias, {@link #SEARCH_ENGINE} or
   *          {@link #INITIALIZATION}
   * @param failure what keeps it from going on
   * @return true when this failure hasn't been logged for this key since its
   *         last success, or not during the last period
   */
  private boolean isLogDue(String key, String failure) {
    long now = nanoTime.getAsLong();
    Map<String, Long> logged = loggedFailures.computeIfAbsent(key, k -> new HashMap<>());
    logged.values().removeIf(time -> now - time >= LOG_PERIOD.toNanos());
    return logged.putIfAbsent(failure, now) == null;
  }

  private void initConnectors() {
    for (Map.Entry<String, IndexingServiceConnector> entry : getConnectors().entrySet()) {
      if (!initializedConnectors.contains(entry.getKey())) {
        detectUpgrade(entry.getKey(), (ElasticIndexingServiceConnector) entry.getValue());
      }
    }
    for (Map.Entry<String, IndexingServiceConnector> entry : getConnectors().entrySet()) {
      ElasticIndexingServiceConnector connector = (ElasticIndexingServiceConnector) entry.getValue();
      // The connectors of an alias to upgrade are left to the upgrade
      if (!initializedConnectors.contains(entry.getKey()) && !isIndexUpgrading(connector.getIndexAlias())) {
        sendInitRequests(connector);
        initializedConnectors.add(entry.getKey());
      }
    }
  }

  /**
   * Marks the upgrade of the connector's index as pending when one of its
   * previous indexes exists and its current one doesn't have the alias. Among
   * the previous indexes, the one that has the alias is upgraded, else the
   * first: an upgrade that didn't end leaves a newer index without the alias and
   * with a part of the documents only. Nothing is changed in the search engine:
   * the processing of the queue does the upgrade.
   */
  private void detectUpgrade(String connectorName, ElasticIndexingServiceConnector connector) {
    String previousIndex = connector.getPreviousIndex();
    String index = connector.getCurrentIndex();
    String indexAlias = connector.getIndexAlias();

    boolean needsUpgrade = false;
    List<String> leftIndexes = Collections.emptyList();
    if (StringUtils.isNotBlank(previousIndex)) {
      if (connector.getPreviousIndices() != null) {
        List<String> existing = connector.getPreviousIndices()
                                         .stream()
                                         .filter(elasticIndexingClient::sendIsIndexExistsRequest)
                                         .toList();
        List<String> aliased = existing.stream().filter(i -> hasAlias(i, indexAlias)).toList();
        if (!existing.isEmpty()) {
          previousIndex = aliased.isEmpty() ? existing.get(0) : aliased.get(0);
        }
        String upgraded = previousIndex;
        leftIndexes = existing.stream().filter(i -> !i.equals(upgraded) && !aliased.contains(i)).toList();
        connector.setPreviousIndex(previousIndex);
      }
      // Need to check the upgrade status (incomplete/ not run == new index doesn't exist or indexAlias is not added to new index)
      if (elasticIndexingClient.sendIsIndexExistsRequest(previousIndex)) {
        needsUpgrade = !elasticIndexingClient.sendIsIndexExistsRequest(index) || !hasAlias(index, indexAlias);
        if (!needsUpgrade) {
          markLeftOldIndex(index);
        }
      }
    }

    if (needsUpgrade) {
      synchronized (indexUpgrading) {
        if (!indexUpgrading.containsKey(indexAlias)) {
          LOG.info("Index {} has to be upgraded to {}", previousIndex, index);
          if (!leftIndexes.isEmpty()) {
            LOG.info("The indexes {} exist without the alias {}: they are neither copied nor removed", leftIndexes, indexAlias);
          }
        }
        indexUpgrading.computeIfAbsent(indexAlias, k -> new HashSet<>()).add(connectorName);
      }
    }
  }

  /**
   * Marks for removal the old index that a finished upgrade has left, when the
   * server that had to remove it stopped or couldn't. The state of the upgrade
   * names it: another old index, which the upgrade didn't copy, is left
   */
  private void markLeftOldIndex(String index) {
    Map<?, ?> state = getMetaEntry(index, UPGRADE_META_KEY);
    if (Boolean.TRUE.equals(state.get(DELETE_SOURCE_KEY)) && state.get(SOURCE_KEY) instanceof String source) {
      oldIndexesToDelete.put(source, index);
    }
  }

  /**
   * Moves each pending index upgrade one step forward, without waiting for the
   * search engine to end a copy. The state of an upgrade is read from the search
   * engine, so that any server goes on with it.
   */
  private void upgradeIndexes() {
    if (!isUpgradeInProgress() && oldIndexesToDelete.isEmpty()) {
      return;
    }
    if (!oldIndexesToDelete.isEmpty() && isSearchServerReady()) {
      Map.copyOf(oldIndexesToDelete).forEach(this::deleteOldIndex);
    }
    List<String> indexAliases;
    synchronized (indexUpgrading) {
      indexAliases = new ArrayList<>(indexUpgrading.keySet());
    }
    for (String indexAlias : indexAliases) {
      // Asked for each alias: a pass over several of them can outlast a restart
      // of the search server
      if (!isSearchServerReady()) {
        return;
      }
      ElasticIndexingServiceConnector connector = getUpgradingConnector(indexAlias);
      try {
        upgradeIndex(indexAlias, connector);
      } catch (Exception e) {
        if (isLogDue(indexAlias, e.toString())) {
          LOG.error("Error while upgrading index {} to {}, alias {}. It's tried again, and the indexing queue waits",
                    connector.getPreviousIndex(),
                    connector.getCurrentIndex(),
                    indexAlias,
                    e);
        } else {
          LOG.debug("Error while upgrading the index of alias {}, it's tried again", indexAlias, e);
        }
      }
    }
  }

  /**
   * @return true when the search server knows its indexes: one that has just
   *         started says of an existing index that there is none until its
   *         cluster is formed, and the question of its version fails then
   */
  private boolean isSearchServerReady() {
    try {
      elasticIndexingClient.sendGetESVersion();
      loggedFailures.remove(SEARCH_ENGINE);
      return true;
    } catch (Exception e) {
      if (isLogDue(SEARCH_ENGINE, e.toString())) {
        LOG.warn("The index upgrades wait for the search server: {}", e.getMessage());
      }
      return false;
    }
  }

  private ElasticIndexingServiceConnector getUpgradingConnector(String indexAlias) {
    String connectorName;
    synchronized (indexUpgrading) {
      connectorName = indexUpgrading.get(indexAlias).iterator().next();
    }
    return (ElasticIndexingServiceConnector) getConnectors().get(connectorName);
  }

  private void upgradeIndex(String indexAlias, ElasticIndexingServiceConnector connector) {
    String index = connector.getCurrentIndex();
    String previousIndex = connector.getPreviousIndex();

    boolean indexExists = elasticIndexingClient.sendIsIndexExistsRequest(index);
    if (indexExists && hasAlias(index, indexAlias)) {
      // The alias has been switched, by this server or by another one
      finishUpgrade(indexAlias, index, previousIndex);
    } else if (indexExists && getMetaEntry(index, UPGRADE_META_KEY).get(DELETE_SOURCE_KEY) instanceof Boolean) {
      // Ready for the alias, whatever became of the old index since
      switchAlias(indexAlias, index, previousIndex);
    } else if (isIndexGone(previousIndex)) {
      // Nothing left to copy
      createUpgradedIndex(connector, index);
      fillAndSwitchAlias(indexAlias, index, previousIndex, false);
    } else if (!indexExists) {
      startCopy(indexAlias, connector, index, previousIndex);
    } else {
      followCopy(indexAlias, index, previousIndex);
    }
  }

  /**
   * Asked twice: a search server that restarts says that an index doesn't exist,
   * and it's believed only once it says that it knows its indexes
   */
  private boolean isIndexGone(String index) {
    if (elasticIndexingClient.sendIsIndexExistsRequest(index)) {
      return false;
    }
    elasticIndexingClient.sendGetESVersion();
    return !elasticIndexingClient.sendIsIndexExistsRequest(index);
  }

  private void startCopy(String indexAlias,
                         ElasticIndexingServiceConnector connector,
                         String index,
                         String previousIndex) {
    // A copy from an index not loaded yet would be refused
    if (isAwaitingOldIndex(previousIndex)) {
      return;
    }
    // The search goes on through the alias of the old index during the copy
    if (!hasAlias(previousIndex, indexAlias)) {
      elasticIndexingClient.sendCreateIndexAliasRequest(previousIndex, null, indexAlias);
    }
    if (!createUpgradedIndex(connector, index)) {
      // Created in the meantime: its state is read at the next processing
      return;
    }
    // Written before any copy: a search engine that refuses it gets no copy
    // that couldn't be followed
    elasticIndexingClient.sendPutIndexMetaRequest(index, UPGRADE_META_KEY, Map.of(COPY_TASKS_KEY, List.of()));

    // The search engine copies the whole index: once per pipeline, whatever the
    // number of connectors sharing the alias
    Set<String> pipelines = new LinkedHashSet<>();
    getConnectorsOfAlias(indexAlias).forEach(c -> pipelines.add(c.getReindexPipelineName()));
    List<String> tasks = new ArrayList<>();
    for (String pipeline : pipelines) {
      tasks.add(elasticIndexingClient.sendReindexTypeRequest(index, previousIndex, pipeline));
    }
    // An index deleted under the copy is created again by its next write,
    // without mapping: the state written above is gone, and the copy isn't
    // recorded there, so that the index is created again once it has ended
    if (!getMetaEntry(index, UPGRADE_META_KEY).containsKey(COPY_TASKS_KEY)) {
      return;
    }
    elasticIndexingClient.sendPutIndexMetaRequest(index, UPGRADE_META_KEY, Map.of(COPY_TASKS_KEY, tasks));
    loggedFailures.remove(indexAlias);
    loggedCopies.put(indexAlias, nanoTime.getAsLong());
    LOG.info("Copy of index {} into {} started, tasks {}", previousIndex, index, tasks);
  }

  /**
   * Creates the new index of an upgrade, when it doesn't exist, and the ingest
   * pipelines of its connectors
   *
   * @return true when this call created the index
   */
  private boolean createUpgradedIndex(ElasticIndexingServiceConnector connector, String index) {
    String settings = elasticContentRequestBuilder.getCreateIndexRequestContent(connector);
    boolean created = elasticIndexingClient.sendCreateIndexRequest(index, settings, connector.getMapping());
    for (ElasticIndexingServiceConnector aliasConnector : getConnectorsOfAlias(connector.getIndexAlias())) {
      if (aliasConnector.isNeedIngestPipeline()) {
        elasticIndexingClient.sendCreateAttachmentPipelineRequest(index,
                                                                  aliasConnector.getPipelineName(),
                                                                  aliasConnector.getAttachmentProcessor());
      }
    }
    return created;
  }

  private void followCopy(String indexAlias, String index, String previousIndex) {
    Map<?, ?> state = getMetaEntry(index, UPGRADE_META_KEY);
    List<String> tasks = state.get(COPY_TASKS_KEY) instanceof List<?> list ? list.stream().map(String::valueOf).toList()
                                                                           : Collections.emptyList();
    if (tasks.isEmpty()) {
      followUnrecordedCopy(indexAlias, index, previousIndex, state.containsKey(COPY_TASKS_KEY));
      return;
    }
    String failure = null;
    for (String task : tasks) {
      ReindexTask copy = elasticIndexingClient.sendGetTaskRequest(task);
      if (!copy.completed()) {
        if (isCopyLogDue(indexAlias)) {
          LOG.info("Copy of index {} into {} runs, task {}: {} documents created out of {}",
                   previousIndex,
                   index,
                   task,
                   copy.created(),
                   copy.total());
        }
        return;
      }
      if (copy.failure() != null) {
        failure = copy.failure();
      }
    }
    loggedCopies.remove(indexAlias);
    if (failure == null) {
      fillAndSwitchAlias(indexAlias, index, previousIndex, true);
    } else if (elasticIndexingClient.sendIsIndexRedRequest(index)) {
      // Not counted while no shard of the new index is placed: a disk short of
      // space, a lost node, or an engine that restarted and still loads it
      if (isLogDue(indexAlias, index)) {
        LOG.warn("The copy of index {} into {} failed, and the search server hasn't placed the new index, its health is red. Check the free disk space of the search server. The upgrade, and the indexing queue with it, waits for the index, and the copy doesn't count as failed until then. If the disk has room, delete the index {}: the upgrade creates it again",
                 previousIndex,
                 index,
                 index);
      }
    } else if (recordFailedCopy(previousIndex, index, String.join(",", tasks), failure) < MAX_FAILED_COPIES) {
      elasticIndexingClient.sendDeleteIndexRequest(index);
    } else {
      fillAndSwitchAlias(indexAlias, index, previousIndex, false);
    }
  }

  /**
   * A new index without a recorded copy. A copy the search engine accepted can
   * write into it all the same, when the server stopped or lost the answer
   * before it recorded the task: that copy is followed, and no other is started
   * beside it. Beside a copy of another index, it isn't followed: the new index
   * is created again once no copy writes into it
   *
   * @param stateKept false when the index lost the state of its upgrade: the
   *          copy created it again, without its mapping, or another index was
   *          copied into it
   */
  private void followUnrecordedCopy(String indexAlias, String index, String previousIndex, boolean stateKept) {
    RunningCopies running = elasticIndexingClient.sendGetRunningCopiesRequest(previousIndex, index);
    if (running.ofSource().isEmpty() && running.others().isEmpty()) {
      // Once an error is logged for this upgrade, this is its consequence
      if (!loggedFailures.containsKey(indexAlias)) {
        LOG.warn("The upgrade of index {} to {} was interrupted and no copy writes into the new index, it's created again",
                 previousIndex,
                 index);
      }
      elasticIndexingClient.sendDeleteIndexRequest(index);
    } else if (stateKept && running.others().isEmpty()) {
      // Read again, as the copies were listed since: an index deleted meanwhile
      // is created again by the copy, without its mapping, and nothing is
      // recorded there
      if (!getMetaEntry(index, UPGRADE_META_KEY).containsKey(COPY_TASKS_KEY)) {
        return;
      }
      elasticIndexingClient.sendPutIndexMetaRequest(index, UPGRADE_META_KEY, Map.of(COPY_TASKS_KEY, running.ofSource()));
      loggedCopies.put(indexAlias, nanoTime.getAsLong());
      LOG.info("A copy of index {} into {} runs already, tasks {}: the upgrade follows it",
               previousIndex,
               index,
               running.ofSource());
    } else {
      // Without the state of its upgrade, the index is created again once no
      // copy writes into it: the documents of another index can't be told apart
      if (stateKept) {
        elasticIndexingClient.sendPutIndexMetaRequest(index, UPGRADE_META_KEY, null);
      }
      if (isCopyLogDue(indexAlias)) {
        LOG.warn("The upgrade can't follow the copies that write into index {}, tasks {} from the old index, {} from others: it's created again once they have ended",
                 index,
                 running.ofSource(),
                 running.others());
      }
    }
  }

  /** @return true when the copy of this alias wasn't logged during the last period */
  private boolean isCopyLogDue(String indexAlias) {
    long now = nanoTime.getAsLong();
    Long logged = loggedCopies.get(indexAlias);
    if (logged != null && now - logged < LOG_PERIOD.toNanos()) {
      return false;
    }
    loggedCopies.put(indexAlias, now);
    return true;
  }

  /**
   * @param attempt identifies the failed copy, so that it's counted once
   * @return the number of failed copies of the old index into the new one
   */
  private int recordFailedCopy(String previousIndex, String index, String attempt, String failure) {
    Map<Object, Object> failedCopies = new HashMap<>(getMetaEntry(previousIndex, FAILED_COPIES_META_KEY));
    List<Object> attempts = failedCopies.get(index) instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
    if (!attempts.contains(attempt)) {
      attempts.add(attempt);
      failedCopies.put(index, attempts);
      elasticIndexingClient.sendPutIndexMetaRequest(previousIndex, FAILED_COPIES_META_KEY, failedCopies);
      LOG.warn("Copy {} of {} of index {} into {} failed: {}",
               attempts.size(),
               MAX_FAILED_COPIES,
               previousIndex,
               index,
               failure);
    }
    return attempts.size();
  }

  /**
   * Queues the indexing from the database of the connectors that need it, then
   * gives the alias to the new index.
   *
   * The connectors of one alias share reindexOnUpgrade: the removal that one
   * queues empties their shared index.
   *
   * @param copied false when the old index isn't copied: every entity is then
   *          indexed again from the database
   */
  private void fillAndSwitchAlias(String indexAlias, String index, String previousIndex, boolean copied) {
    List<String> unlisted = new ArrayList<>();
    for (ElasticIndexingServiceConnector connector : getConnectorsOfAlias(indexAlias)) {
      String connectorName = connector.getConnectorName();
      if (copied && !connector.isReindexOnUpgrade() || queuedConnectors.contains(connectorName)) {
        continue;
      }
      try {
        if (!reindexAllByEntityIndex(connectorName)) {
          // Interrupted: done again at the next processing
          return;
        }
        // Queued once by this server, however many times what follows fails
        queuedConnectors.add(connectorName);
      } catch (UnsupportedOperationException e) {
        unlisted.add(connectorName);
      }
    }
    // Without a whole copy, only the old index holds the documents of a
    // connector that can't list its entities
    boolean deleteSource = copied || unlisted.isEmpty();
    // Once written, a failed switch is tried again without indexing again
    elasticIndexingClient.sendPutIndexMetaRequest(index,
                                                  UPGRADE_META_KEY,
                                                  Map.of(DELETE_SOURCE_KEY, deleteSource, SOURCE_KEY, previousIndex));
    if (!deleteSource && !elasticIndexingClient.sendIsIndexExistsRequest(previousIndex)) {
      LOG.error("Index {} doesn't exist and the connectors {} can't list their entities: index {} has none of their documents,"
          + " which can't be indexed again",
                previousIndex,
                unlisted,
                index);
    } else if (!deleteSource) {
      LOG.error("Index {} isn't fully copied into {} and the connectors {} can't list their entities. The index {} isn't removed:"
          + " the documents left in it aren't found until they're copied into {}",
                previousIndex,
                index,
                unlisted,
                previousIndex,
                index);
    } else if (!copied) {
      LOG.warn("Index {} isn't copied into {}: the entities are indexed again from eXo database", previousIndex, index);
    } else if (!unlisted.isEmpty()) {
      LOG.warn("Connectors {} can't list their entities: they are only copied from index {}", unlisted, previousIndex);
    }
    switchAlias(indexAlias, index, previousIndex);
  }

  private void switchAlias(String indexAlias, String index, String previousIndex) {
    boolean onPreviousIndex = elasticIndexingClient.sendIsIndexExistsRequest(previousIndex)
        && hasAlias(previousIndex, indexAlias);
    elasticIndexingClient.sendCreateIndexAliasRequest(index, onPreviousIndex ? previousIndex : null, indexAlias);
    finishUpgrade(indexAlias, index, previousIndex);
  }

  private void finishUpgrade(String indexAlias, String index, String previousIndex) {
    Map<?, ?> state = getMetaEntry(index, UPGRADE_META_KEY);
    LOG.info("Upgrade of index alias {} finished, it refers to index {}", indexAlias, index);
    getConnectorsOfAlias(indexAlias).forEach(c -> queuedConnectors.remove(c.getConnectorName()));
    synchronized (indexUpgrading) {
      indexUpgrading.remove(indexAlias);
      if (indexUpgrading.isEmpty()) {
        LOG.info("ES indexes migration finished (except indexes that will be reindexed from DB)");
      }
    }
    loggedFailures.remove(indexAlias);
    loggedCopies.remove(indexAlias);
    redIndexes.remove(previousIndex);
    endedWaits.remove(previousIndex);
    if (Boolean.TRUE.equals(state.get(DELETE_SOURCE_KEY))) {
      deleteOldIndex(previousIndex, index);
    } else if (!state.isEmpty()) {
      removeUpgradeState(index);
    }
  }

  /**
   * Removes the old index of a finished upgrade, then the state of that upgrade.
   * The state stays as long as the old index does, for any server to remove it.
   * An old index that has an alias is in use: it stays, and the state goes, so
   * that a server that starts upgrades from it again rather than take the alias
   * back
   */
  private void deleteOldIndex(String oldIndex, String index) {
    try {
      if (elasticIndexingClient.sendIsIndexExistsRequest(oldIndex)) {
        Set<String> aliases = elasticIndexingClient.sendGetIndexAliasesRequest(oldIndex);
        if (aliases.isEmpty()) {
          elasticIndexingClient.sendDeleteIndexRequest(oldIndex);
          LOG.info("Old index {} removed", oldIndex);
        } else {
          LOG.warn("The old index {} isn't removed: it has the aliases {}", oldIndex, aliases);
        }
      }
      oldIndexesToDelete.remove(oldIndex);
    } catch (Exception e) {
      if (oldIndexesToDelete.put(oldIndex, index) == null) {
        LOG.warn("Can't remove the old index {}, it's tried again", oldIndex, e);
      }
      return;
    }
    removeUpgradeState(index);
  }

  /**
   * Removed last: left there, the state would give the alias back to the new
   * index at once if the alias were moved to the old one again
   */
  private void removeUpgradeState(String index) {
    try {
      elasticIndexingClient.sendPutIndexMetaRequest(index, UPGRADE_META_KEY, null);
    } catch (Exception e) {
      LOG.warn("Can't remove the state of the finished upgrade from index {}", index, e);
    }
  }

  private List<ElasticIndexingServiceConnector> getConnectorsOfAlias(String indexAlias) {
    return getConnectors().values()
                          .stream()
                          .map(ElasticIndexingServiceConnector.class::cast)
                          .filter(connector -> indexAlias.equals(connector.getIndexAlias()))
                          .toList();
  }

  private boolean hasAlias(String index, String indexAlias) {
    return elasticIndexingClient.sendGetIndexAliasesRequest(index).contains(indexAlias);
  }

  private Map<?, ?> getMetaEntry(String index, String key) {
    return elasticIndexingClient.sendGetIndexMetaRequest(index).get(key) instanceof Map<?, ?> entry ? entry
                                                                                                    : Collections.emptyMap();
  }

  /**
   * Whether an ES index upgrade is still pending for the given alias.
   *
   * @param indexAlias the index alias
   * @return true if at least one connector of that alias hasn't finished its
   *         upgrade yet
   */
  public boolean isIndexUpgrading(String indexAlias) {
    synchronized (indexUpgrading) {
      return indexUpgrading.containsKey(indexAlias);
    }
  }
}
