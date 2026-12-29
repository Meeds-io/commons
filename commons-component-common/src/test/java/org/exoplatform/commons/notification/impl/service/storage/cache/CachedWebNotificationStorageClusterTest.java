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
package org.exoplatform.commons.notification.impl.service.storage.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.model.WebNotificationFilter;
import org.exoplatform.commons.notification.impl.jpa.web.JPAWebNotificationStorage;
import org.exoplatform.commons.notification.impl.service.storage.cache.model.ListWebNotificationsData;
import org.exoplatform.commons.notification.impl.service.storage.cache.model.ListWebNotificationsKey;
import org.exoplatform.services.cache.CacheListener;
import org.exoplatform.services.cache.CacheService;
import org.exoplatform.services.cache.ExoCache;
import org.exoplatform.services.cache.ExoCacheConfigPlugin;
import org.exoplatform.services.cache.concurrent.ConcurrentFIFOExoCache;
import org.exoplatform.services.cache.invalidation.AsyncInvalidationExoCache;
import org.exoplatform.services.cache.invalidation.HashCode;

/**
 * The lists of web notifications on a cluster, where what a node sends about its cache reaches the other nodes, and
 * comes back to itself when another node owns the key, as a hash without the value.
 */
class CachedWebNotificationStorageClusterTest {

  private static final String                LIST_CACHE_NAME = "commons.WebNotificationsCache";

  private static final WebNotificationFilter FILTER          = new WebNotificationFilter("john", false);

  private static final ListWebNotificationsKey KEY           = new ListWebNotificationsKey(FILTER, 0, 10);

  private final Cluster                      cluster         = new Cluster();

  @Test
  void theListANodeLoadsStaysInTheCacheOfEveryNodeThatLoadedIt() throws Exception {
    Node first = new Node(cluster);
    Node second = new Node(cluster);

    first.storage.get(FILTER, 0, 10);
    second.storage.get(FILTER, 0, 10);
    // Only the lists cache is replicated here: a load sends the cluster nothing about them
    assertTrue(cluster.sent.isEmpty());
    cluster.deliver();

    for (Node node : List.of(first, second)) {
      ListWebNotificationsData cached = node.lists.get(KEY);
      assertNotNull(cached);
      assertEquals(List.of("1", "2"), cached.getList());
      assertEquals(2, node.storage.get(FILTER, 0, 10).size());
      verify(node.jpaStorage, times(1)).get(FILTER, 0, 10);
    }
  }

  @Test
  void aChangeOnAnotherNodeEvictsTheListANodeLoaded() throws Exception {
    Node first = new Node(cluster);
    Node second = new Node(cluster);
    first.storage.get(FILTER, 0, 10);
    second.storage.get(FILTER, 0, 10);
    cluster.deliver();
    assertNotNull(first.lists.get(KEY));

    second.storage.markAllRead("john");
    cluster.deliver();

    assertNull(first.lists.get(KEY));
  }

  @Test
  void aListReadBeforeAChangeIsNotCachedWhenItsLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    CountDownLatch databaseRead = new CountDownLatch(1);
    CountDownLatch changed = new CountDownLatch(1);
    doAnswer(invocation -> {
      List<NotificationInfo> readBeforeTheChange = List.of(NotificationInfo.instance().setId("1").to("john"));
      databaseRead.countDown();
      assertTrue(changed.await(10, TimeUnit.SECONDS));
      return readBeforeTheChange;
    }).when(node.jpaStorage).get(FILTER, 0, 10);

    CompletableFuture<List<NotificationInfo>> load = CompletableFuture.supplyAsync(() -> node.storage.get(FILTER, 0, 10));
    assertTrue(databaseRead.await(10, TimeUnit.SECONDS));
    node.storage.markAllRead("john");
    changed.countDown();
    load.get(10, TimeUnit.SECONDS);

    assertNull(node.lists.get(KEY));
    node.storage.get(FILTER, 0, 10);
    verify(node.jpaStorage, times(2)).get(FILTER, 0, 10);
  }

  @Test
  void aColdListReadsEachOfItsNotificationsOnceAndAWarmOneNone() throws Exception {
    Node node = new Node(cluster);

    node.storage.get(FILTER, 0, 10);
    node.storage.get(FILTER, 0, 10);

    verify(node.jpaStorage, times(1)).get(FILTER, 0, 10);
    verify(node.jpaStorage, times(1)).get("1");
    verify(node.jpaStorage, times(1)).get("2");
  }

  @Test
  void theNotificationsReadByAListLoadBeforeAChangeAreNotServedAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead listRead = new BlockedRead();
    doAnswer(listRead.thenReturn(List.of(notification("1", false)), List.of(notification("1", true))))
        .when(node.jpaStorage)
        .get(FILTER, 0, 10);
    when(node.jpaStorage.get("1")).thenReturn(notification("1", true));

    markAllReadWhileLoading(node, listRead);

    assertTrue(node.storage.get(FILTER, 0, 10).get(0).isRead());
  }

  @Test
  void aNotificationReadBeforeAChangeIsNotCachedWhenItsLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead notificationRead = new BlockedRead();
    doAnswer(notificationRead.thenReturn(notification("1", false), notification("1", true))).when(node.jpaStorage).get("1");
    when(node.jpaStorage.get(FILTER, 0, 10)).thenReturn(List.of(notification("1", false)));

    markAllReadWhileLoading(node, notificationRead);

    assertTrue(node.storage.get(FILTER, 0, 10).get(0).isRead());
  }

  private static void markAllReadWhileLoading(Node node, BlockedRead read) throws Exception {
    CompletableFuture<List<NotificationInfo>> load = CompletableFuture.supplyAsync(() -> node.storage.get(FILTER, 0, 10));
    assertTrue(read.done.await(10, TimeUnit.SECONDS));
    node.storage.markAllRead("john");
    read.release.countDown();
    load.get(10, TimeUnit.SECONDS);
  }

  private static NotificationInfo notification(String id, boolean read) {
    NotificationInfo notification = NotificationInfo.instance().setId(id).to("john");
    notification.setRead(read);
    return notification;
  }

  /**
   * A database read whose first call returns what it read only once released, the next ones returning at once
   */
  private static class BlockedRead {

    private final CountDownLatch done    = new CountDownLatch(1);

    private final CountDownLatch release = new CountDownLatch(1);

    Answer<Object> thenReturn(Object first, Object next) {
      return invocation -> {
        if (done.getCount() == 0) {
          return next;
        }
        done.countDown();
        assertTrue(release.await(10, TimeUnit.SECONDS));
        return first;
      };
    }

  }

  /**
   * A node of the cluster, with its own local caches and the same stored notifications
   */
  private static class Node {

    private final JPAWebNotificationStorage                                  jpaStorage = mock(JPAWebNotificationStorage.class);

    private final AsyncInvalidationExoCache<Serializable, Object>            listCache;

    private final ExoCache<ListWebNotificationsKey, ListWebNotificationsData> lists;

    private final CachedWebNotificationStorage                               storage;

    @SuppressWarnings({ "unchecked", "rawtypes" })
    Node(Cluster cluster) {
      listCache = new AsyncInvalidationExoCache<>(cluster.newReplicatedCache());
      lists = (ExoCache) listCache;
      when(jpaStorage.get(FILTER, 0, 10)).thenReturn(List.of(notification("1", false), notification("2", false)));
      when(jpaStorage.get("1")).thenReturn(notification("1", false));
      when(jpaStorage.get("2")).thenReturn(notification("2", false));
      storage = new CachedWebNotificationStorage(jpaStorage, cacheService(listCache));
    }

  }

  /**
   * Holds what the nodes send about their caches until it is delivered, after the loads, as the asynchronous
   * replication does
   */
  private static class Cluster {

    private final List<CacheListener<Serializable, HashCode<Object>>> listeners = new ArrayList<>();

    private final List<Map.Entry<Serializable, HashCode<Object>>>     sent      = new ArrayList<>();

    ExoCache<Serializable, HashCode<Object>> newReplicatedCache() {
      ConcurrentFIFOExoCache<Serializable, HashCode<Object>> cache = new ConcurrentFIFOExoCache<>() {
        @Override
        public void put(Serializable key, HashCode<Object> hash) {
          sent.add(Map.entry(key, hash));
        }

        @SuppressWarnings("unchecked")
        @Override
        public void addCacheListener(CacheListener<? super Serializable, ? super HashCode<Object>> listener) {
          listeners.add((CacheListener<Serializable, HashCode<Object>>) listener);
        }
      };
      cache.setName(LIST_CACHE_NAME);
      cache.setMaxSize(100);
      return cache;
    }

    @SuppressWarnings("unchecked")
    void deliver() throws Exception {
      for (Map.Entry<Serializable, HashCode<Object>> message : sent) {
        for (CacheListener<Serializable, HashCode<Object>> listener : listeners) {
          listener.onPut(null,
                         (Serializable) overTheWire(message.getKey()),
                         (HashCode<Object>) overTheWire(message.getValue()));
        }
      }
      sent.clear();
    }

  }

  private static CacheService cacheService(ExoCache<Serializable, Object> listCache) {
    Map<String, ExoCache<Serializable, Object>> caches = new HashMap<>();
    caches.put(LIST_CACHE_NAME, listCache);
    return new CacheService() {
      @Override
      public void addExoCacheConfig(ExoCacheConfigPlugin plugin) {
        // Not used
      }

      @SuppressWarnings("unchecked")
      @Override
      public <K extends Serializable, V> ExoCache<K, V> getCacheInstance(String region) {
        return (ExoCache<K, V>) caches.computeIfAbsent(region, name -> {
          ConcurrentFIFOExoCache<Serializable, Object> cache = new ConcurrentFIFOExoCache<>();
          cache.setName(name);
          cache.setMaxSize(100);
          return cache;
        });
      }

      @Override
      public java.util.Collection<ExoCache<? extends Serializable, ?>> getAllCacheInstances() {
        return new ArrayList<>(caches.values());
      }
    };
  }

  private static Object overTheWire(Object value) throws IOException, ClassNotFoundException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(value);
    }
    try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      return in.readObject();
    }
  }

}
