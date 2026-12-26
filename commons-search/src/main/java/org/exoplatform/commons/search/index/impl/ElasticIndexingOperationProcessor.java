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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

import org.apache.commons.lang3.StringUtils;

import org.exoplatform.commons.api.persistence.ExoTransactional;
import org.exoplatform.container.ExoContainer;
import org.exoplatform.container.ExoContainerContext;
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

  /** How often a state that lasts is logged */
  private static final Duration              LOG_PERIOD                          = Duration.ofMinutes(5);

  /**
   * Key of the failures of the initialization: no index alias starts with an
   * underscore
   */
  private static final String                INITIALIZATION                      = "_initialization";

  private int                                reindexBatchSize                    = REINDEXING_BATCH_SIZE_DEFAULT_VALUE;

  // Service
  private final IndexingOperationDAO         indexingOperationDAO;

  private final ElasticIndexingClient        elasticIndexingClient;

  private final ElasticContentRequestBuilder elasticContentRequestBuilder;

  private final ElasticIndexingAuditTrail    auditTrail;

  private final EntityManagerService         entityManagerService;

  private Integer                            batchNumber                         = BATCH_NUMBER_DEFAULT;

  private Integer                            requestSizeLimit                    = REQUEST_SIZE_LIMIT_DEFAULT;

  private Map<String, Set<String>>           indexUpgrading                      = new HashMap<>();

  /** Per index alias, the ES reindex requests already sent (see ReindexESType) */
  private Map<String, Set<String>>           reindexedIndexes                    = new HashMap<>();

  /** Index aliases whose new index was already (re)created for the upgrade */
  private Set<String>                        upgradeInitializedAliases           = new HashSet<>();

  private ExecutorService                    executors                           = Executors.newCachedThreadPool();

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
   * failed initialization neither sends them nor submits their reindex again
   */
  private Set<String>                        initializedConnectors               = new HashSet<>();

  /**
   * New indexes of an upgrade this processor asked to create: a later try goes
   * on with them, whatever the answer to that request was
   */
  private Set<String>                        requestedIndexes                    = new HashSet<>();

  /** New indexes of an upgrade left to another server, each logged once */
  private Set<String>                        awaitedIndexes                      = new HashSet<>();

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
   * queue waits as long as it fails.
   */
  @Override
  public synchronized void process() {
    if (!this.initialized) {
      initialize(false);
      if (!this.initialized) {
        LOG.debug("Skip ES queue processing until service is properly initialized");
        return;
      }
    }
    this.interrupted = false;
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
      LOG.info("Migration of indexes is in progress, indexation is suspended until migration finishes");
      return 0;
    }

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
        IndexingServiceConnector connector = getConnectors().get(entityIndex);
        if (isInterrupted() || connector == null) {
          return;
        }
        sendInitRequests(connector, false);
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
   * Reindex all the entities of the given entity type.
   *
   * @param index Entity type of the entities to reindex
   */
  @ExoTransactional
  private void reindexAllByEntityIndex(String index) {
    long startTime = System.currentTimeMillis();
    IndexingServiceConnector connector = getConnectors().get(index);
    if(connector != null) {

      // 1- Delete all documents in ES (and purge the indexing queue)
      indexingOperationDAO.create(new IndexingOperation(null, index, OperationType.DELETE_ALL));
      int offset = 0;
      int numberIndexed;
      do {
        if (isInterrupted()) {
          return;
        }
        // 2- Get all the documents ID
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
          numberIndexed = ids.size();
          offset += reindexBatchSize;
        }
      } while (numberIndexed == reindexBatchSize);
      // 4- log in Audit Trail
      auditTrail.audit(ElasticIndexingAuditTrail.REINDEX_ALL, null, index, null, null, (System.currentTimeMillis() - startTime));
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
   * @param indexingServiceConnector the connector to initialize
   * @param starting true while the server starts: only then is a new index
   *          without its alias taken for an interrupted upgrade and created again.
   *          Later, another running server may be filling it
   * @return false when the upgrade of the index is left to another server, or
   *         waits for the old index to be loaded
   */
  private boolean sendInitRequests(IndexingServiceConnector indexingServiceConnector, boolean starting) {
    ElasticIndexingServiceConnector connector = (ElasticIndexingServiceConnector) indexingServiceConnector;

    String indexAlias = connector.getIndexAlias();
    String index = connector.getCurrentIndex();
    String previousIndex = connector.getPreviousIndex();

    if (indexUpgrading.containsKey(indexAlias)) {
      // Several connectors can share the same alias: the new index must be
      // (re)created once per alias, otherwise the second connector would see
      // the index just created by the first one, treat the upgrade as
      // interrupted and delete it while its reindex is running
      boolean firstConnectorOfAlias;
      synchronized (indexUpgrading) {
        firstConnectorOfAlias = !upgradeInitializedAliases.contains(indexAlias);
      }
      if (firstConnectorOfAlias) {
        boolean newIndexExists = elasticIndexingClient.sendIsIndexExistsRequest(index);
        if (newIndexExists && !starting && !requestedIndexes.contains(index)) {
          if (awaitedIndexes.add(index)) {
            LOG.warn("The ES index {} exists without its alias {}: another server fills it, or its upgrade was interrupted. The indexing queue waits for this alias. If no server is upgrading this index, restart one to do it again",
                     index,
                     indexAlias);
          }
          return false;
        }

        if (isAwaitingOldIndex(previousIndex)) {
          return false;
        }

        // If the upgrade is incomplete (should point the alias on previous index)
        boolean aliasExistsOnPreviousIndex = elasticIndexingClient.sendGetIndexAliasesRequest(previousIndex).contains(indexAlias);
        if (!aliasExistsOnPreviousIndex) {
          boolean aliasExistsOnCurrentIndex = newIndexExists && elasticIndexingClient.sendGetIndexAliasesRequest(index).contains(indexAlias);
          // If the alias points to the new index, point it again to the previous one, else add new alias to previous
          elasticIndexingClient.sendCreateIndexAliasRequest(previousIndex, aliasExistsOnCurrentIndex ? index : null, indexAlias);
        }

        if (newIndexExists && starting) {
          // Upgrade was interrupted, so remove it and upgrade again
          LOG.warn("ES index upgrade '{}' was interrupted, the new index {} will be recreated", previousIndex, index);
          elasticIndexingClient.sendDeleteIndexRequest(index);
        }
        // Send request to create index
        requestedIndexes.add(index);
        elasticIndexingClient.sendCreateIndexRequest(index,
                                                     elasticContentRequestBuilder.getCreateIndexRequestContent(connector),
                                                     connector.getMapping());
        // Marked once the index is there, so that a new try after a failure
        // creates it before it submits any reindex
        synchronized (indexUpgrading) {
          upgradeInitializedAliases.add(indexAlias);
        }
      }
      if (connector.isNeedIngestPipeline()) {
        elasticIndexingClient.sendCreateAttachmentPipelineRequest(index, connector.getPipelineName(), connector.getAttachmentProcessor());
      }

      // Init reindex. Once the reindex finished, the index alias will be updated to new index
      executors.submit(new ReindexESType(ExoContainerContext.getCurrentContainer(), connector));
    } else {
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
      // after a lost answer to its creation, or a failed alias request, a new
      // try finds the index already there. A connector that declares no alias
      // is served by the name of its index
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
    return true;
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
    initialize(true);
  }

  @Override
  public void stop() {
    executors.shutdownNow();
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
   * need. A failure isn't final: {@link #process()} tries again, for the
   * connectors left, those registered in the meantime included. Synchronized as
   * {@link #process()}, so that two tries of this server never run together.
   *
   * @param starting true for the try made while the server starts
   */
  private synchronized void initialize(boolean starting) {
    try {
      String version = elasticIndexingClient.sendGetESVersion();
      if (!versionMismatchLogged && (version == null || !version.startsWith(this.esVersion + "."))) {
        LOG.error("Expected Version of ES version is " + this.esVersion + " but was " + version
            + ". If this is a compatible version, you can configure 'exo.es.version.minor' to delete this error message.");
        versionMismatchLogged = true;
      }
      // ES index and type need to be created for all registered connectors
      aliasesByIndex = null;
      this.initialized = initConnectors(starting);
      if (this.initialized) {
        initializedConnectors.clear();
        requestedIndexes.clear();
        redIndexes.clear();
        endedWaits.clear();
        boolean failed = loggedFailures.remove(INITIALIZATION) != null;
        if (failed || !awaitedIndexes.isEmpty()) {
          awaitedIndexes.clear();
          LOG.info("ES connectors initialized");
        }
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
   * @param key what fails: an index alias, or {@link #INITIALIZATION}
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

  /**
   * @param starting true for the try made while the server starts
   * @return true when every connector is initialized, false when the upgrade of
   *         an index is left to another server or waits for its old index
   */
  private boolean initConnectors(boolean starting) {
    for (Map.Entry<String, IndexingServiceConnector> entry: getConnectors().entrySet()) {
      if (initializedConnectors.contains(entry.getKey())) {
        continue;
      }
      ElasticIndexingServiceConnector connector = (ElasticIndexingServiceConnector) entry.getValue();
      String previousIndex = connector.getPreviousIndex();
      String index = connector.getCurrentIndex();
      String indexAlias = connector.getIndexAlias();

      boolean needsUpgrade = false;
      if (StringUtils.isNotBlank(previousIndex)) {
        if (connector.getPreviousIndices() != null) {
          previousIndex = connector.getPreviousIndices()
                                   .stream()
                                   .filter(i -> elasticIndexingClient.sendIsIndexExistsRequest(i))
                                   .findFirst()
                                   .orElse(previousIndex);
          connector.setPreviousIndex(previousIndex);
        }
        // Need to check the upgrade status (incomplete/ not run == new index doesn't exist or indexAlias is not added to new index)
        needsUpgrade = elasticIndexingClient.sendIsIndexExistsRequest(previousIndex)
                && (!elasticIndexingClient.sendIsIndexExistsRequest(index)
                || !elasticIndexingClient.sendGetIndexAliasesRequest(index).contains(indexAlias));
      }

      synchronized (indexUpgrading) {
        if (needsUpgrade) {
          indexUpgrading.computeIfAbsent(indexAlias, k -> new HashSet<>()).add(entry.getKey());
        } else if (markConnectorUpgraded(indexAlias, entry.getKey())) {
          // Marked by an earlier try that failed: another server has done this
          // upgrade in the meantime
          removeUpgradedAlias(indexAlias);
        }
      }
    }
    boolean allInitialized = true;
    for (Map.Entry<String, IndexingServiceConnector> entry : getConnectors().entrySet()) {
      if (!initializedConnectors.contains(entry.getKey())) {
        if (sendInitRequests(entry.getValue(), starting)) {
          initializedConnectors.add(entry.getKey());
        } else {
          allInitialized = false;
        }
      }
    }
    return allInitialized;
  }

  /**
   * Replaces the executor used to run the index upgrades. Meant for tests, to
   * run {@link ReindexESType} synchronously.
   *
   * @param executors the executor to use
   */
  public void setExecutors(ExecutorService executors) {
    this.executors = executors;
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

  /**
   * Marks the upgrade of one connector as finished. Several connectors can
   * share the same index alias (e.g. notes: pages + page versions), in which
   * case the alias must be switched only once, after the last of them.
   *
   * @return true if no other connector of that alias is still upgrading
   */
  private boolean markConnectorUpgraded(String indexAlias, String connectorName) {
    synchronized (indexUpgrading) {
      Set<String> pendingConnectors = indexUpgrading.get(indexAlias);
      if (pendingConnectors == null) {
        return false;
      }
      pendingConnectors.remove(connectorName);
      return pendingConnectors.isEmpty();
    }
  }

  private void removeUpgradedAlias(String indexAlias) {
    synchronized (indexUpgrading) {
      indexUpgrading.remove(indexAlias);
      reindexedIndexes.remove(indexAlias);
      upgradeInitializedAliases.remove(indexAlias);
      if (indexUpgrading.isEmpty()) {
        LOG.info("ES indexes migration finished (except indexes that will be reindexed from DB)");
      }
    }
  }

  public class ReindexESType implements Runnable {

    private ElasticIndexingServiceConnector indexingServiceConnector;

    private ExoContainer exoContainer;

    public ReindexESType(ExoContainer exoContainer, ElasticIndexingServiceConnector connector) {
      this.exoContainer = exoContainer;
      this.indexingServiceConnector = connector;
    }

    @Override
    public void run() {
      String indexAlias = indexingServiceConnector.getIndexAlias();
      String connectorName = indexingServiceConnector.getConnectorName();
      String currentIndex = indexingServiceConnector.getCurrentIndex();
      String previousIndex = indexingServiceConnector.getPreviousIndex();
      try {
        LOG.info("Reindexing index alias {} from old index {} to new index {} for connector {}",
                 indexAlias,
                 previousIndex,
                 currentIndex,
                 connectorName);
        try {
          // The ES-side reindex copies the whole index: run it once per
          // alias/pipeline, even when several connectors share the alias
          String reindexKey = previousIndex + ">" + currentIndex + "|" + indexingServiceConnector.getReindexPipelineName();
          boolean reindexRequested;
          synchronized (indexUpgrading) {
            reindexRequested = reindexedIndexes.computeIfAbsent(indexAlias, k -> new HashSet<>()).add(reindexKey);
          }
          if (reindexRequested) {
            elasticIndexingClient.sendReindexTypeRequest(currentIndex,
                                                         previousIndex,
                                                         indexingServiceConnector.getReindexPipelineName());
          } else {
            LOG.info("ES reindex from {} to {} already requested by another connector of alias {}, skipping it for connector {}",
                     previousIndex,
                     currentIndex,
                     indexAlias,
                     connectorName);
          }
          if (indexingServiceConnector.isReindexOnUpgrade()) {
            ExoContainerContext.setCurrentContainer(exoContainer);
            reindexAllByEntityIndex(connectorName);
          }
          LOG.info("Reindexation finished for index alias {} from old index {} to new index {} for connector {}",
                   indexAlias,
                   previousIndex,
                   currentIndex,
                   connectorName);
        } catch (Exception e) {
          LOG.warn("Reindexation using pipeline error for index alias {} from old index {} to new index {}, for connector {}. The reindexation will proceed from eXo DB",
                   indexAlias,
                   previousIndex,
                   currentIndex,
                   connectorName,
                   e);
        }

        // This algorithm should be thread safe
        boolean lastConnectorOfAlias = markConnectorUpgraded(indexAlias, connectorName);
        if (!lastConnectorOfAlias) {
          LOG.info("The index {} has some types not completely migrated yet, the old index will be deleted after migration is finished",
                   previousIndex);
        } else {
          LOG.info("Switching index alias {} from old index {} to new index {}", indexAlias, previousIndex, currentIndex);
          elasticIndexingClient.sendCreateIndexAliasRequest(currentIndex, previousIndex, indexAlias);

          LOG.info("Remove old index {}", previousIndex);
          elasticIndexingClient.sendDeleteIndexRequest(previousIndex);
        }
      } catch (Exception e) {
        LOG.error("An error occurred while upgrading index {} for connector {}", previousIndex, connectorName, e);
      } finally {
        // Release the slot of this connector even on failure, and drop the
        // alias entry once no connector of that alias is pending anymore
        if (markConnectorUpgraded(indexAlias, connectorName)) {
          removeUpgradedAlias(indexAlias);
        }
      }
    }
  }
}
