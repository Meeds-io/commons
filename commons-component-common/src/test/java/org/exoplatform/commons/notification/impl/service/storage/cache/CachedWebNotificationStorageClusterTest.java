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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.model.WebNotificationFilter;
import org.exoplatform.commons.notification.impl.jpa.web.JPAWebNotificationStorage;
import org.exoplatform.commons.notification.impl.service.storage.cache.model.ListWebNotificationsData;
import org.exoplatform.commons.notification.impl.service.storage.cache.model.ListWebNotificationsKey;
import org.exoplatform.commons.notification.impl.service.storage.cache.model.WebNotifInfoCacheKey;
import org.exoplatform.services.cache.CacheListener;
import org.exoplatform.services.cache.CacheService;
import org.exoplatform.services.cache.ExoCache;
import org.exoplatform.services.cache.ExoCacheConfigPlugin;
import org.exoplatform.services.cache.concurrent.ConcurrentFIFOExoCache;
import org.exoplatform.services.cache.invalidation.AsyncInvalidationExoCache;
import org.exoplatform.services.cache.invalidation.HashCode;

import io.meeds.common.TransactionCallbacks;

/**
 * The web notifications and their lists on a cluster, where what a node sends about its caches reaches the other
 * nodes, and comes back to itself when another node owns the key, as a hash without the value.
 */
class CachedWebNotificationStorageClusterTest {

  private static final String                  LIST_CACHE_NAME         = "commons.WebNotificationsCache";

  private static final String                  NOTIFICATION_CACHE_NAME = "commons.WebNotificationCache";

  private static final WebNotificationFilter   FILTER                  = new WebNotificationFilter("john", false);

  private static final ListWebNotificationsKey KEY                     = new ListWebNotificationsKey(FILTER, 0, 10);

  private static final Function<CachedWebNotificationStorage, Object> BADGE_NUMBER = storage -> storage.getNumberOnBadge("john");

  private static final Function<CachedWebNotificationStorage, Object> COUNTS_BY_PLUGIN = storage -> storage.countUnreadByPlugin("john");

  private final Cluster                        cluster                 = new Cluster();

  private final List<Runnable>                 afterCompletion         = new ArrayList<>();

  private MockedStatic<TransactionCallbacks>   transactionCallbacks;

  @BeforeEach
  void setUp() {
    transactionCallbacks = mockStatic(TransactionCallbacks.class);
    transactionCallbacks.when(() -> TransactionCallbacks.afterCompletion(any())).thenAnswer(invocation -> {
      return afterCompletion.add(invocation.getArgument(0));
    });
  }

  @AfterEach
  void tearDown() {
    transactionCallbacks.close();
  }

  @Test
  void theListANodeLoadsStaysInTheCacheOfEveryNodeThatLoadedIt() throws Exception {
    Node first = new Node(cluster);
    Node second = new Node(cluster);

    first.storage.get(FILTER, 0, 10);
    second.storage.get(FILTER, 0, 10);
    assertTrue(cluster.sent.isEmpty(), "A load sends the cluster nothing");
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
  void aChangeOnAnotherNodeIsSeenByTheNodesThatLoadedTheList() throws Exception {
    Node first = new Node(cluster);
    Node second = new Node(cluster);
    first.storage.get(FILTER, 0, 10);
    second.storage.get(FILTER, 0, 10);

    first.store("1", true);
    second.storage.markAllRead("john");
    cluster.deliver();

    assertTrue(first.storage.get(FILTER, 0, 10).get(0).isRead());
    assertTrue(first.storage.get("1").isRead());
    verify(first.jpaStorage, times(2)).get(FILTER, 0, 10);
  }

  @Test
  void aListReadOnAnotherNodeBeforeAChangeCommitsIsNotServedOnceItCommits() throws Exception {
    Node first = new Node(cluster);
    Node second = new Node(cluster);
    second.storage.markAllRead("john");
    cluster.deliver();
    // The change is not committed yet
    assertFalse(first.storage.get(FILTER, 0, 10).get(0).isRead());

    first.store("1", true);
    afterCompletion.forEach(Runnable::run);
    cluster.deliver();

    assertTrue(first.storage.get(FILTER, 0, 10).get(0).isRead());
    verify(first.jpaStorage, times(2)).get(FILTER, 0, 10);
  }

  @Test
  void aChangeOfAUserLeavesTheCachedListsOfTheOthers() throws Exception {
    Node node = new Node(cluster);
    WebNotificationFilter ofMary = new WebNotificationFilter("mary", false);
    when(node.jpaStorage.get(ofMary, 0, 10)).thenReturn(List.of(notification("3", "mary", false)));
    when(node.jpaStorage.get("3")).thenReturn(notification("3", "mary", false));
    node.storage.get(ofMary, 0, 10);

    node.storage.markAllRead("john");
    cluster.deliver();

    assertEquals(1, node.storage.get(ofMary, 0, 10).size());
    verify(node.jpaStorage, times(1)).get(ofMary, 0, 10);
    verify(node.jpaStorage, times(1)).get("3");
  }

  @Test
  void aListReadBeforeAChangeIsNotServedWhenItsLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead listRead = new BlockedRead();
    doAnswer(listRead.thenReturn(List.of(notification("1", false)),
                                 List.of(notification("1", false), notification("2", false)))).when(node.jpaStorage)
                                                                                              .get(FILTER, 0, 10);

    markAllReadWhileLoading(node, listRead);

    assertEquals(2, node.storage.get(FILTER, 0, 10).size());
    assertEquals(2, node.storage.get(FILTER, 0, 10).size());
    verify(node.jpaStorage, times(2)).get(FILTER, 0, 10);
  }

  @Test
  void aListReadBeforeAChangeOfAnotherNodeIsNotServedWhenItsLoadEndsAfterIt() throws Exception {
    Node loading = new Node(cluster);
    Node changing = new Node(cluster);
    BlockedRead listRead = new BlockedRead();
    doAnswer(listRead.thenReturn(List.of(notification("1", false)),
                                 List.of(notification("1", false), notification("2", false)))).when(loading.jpaStorage)
                                                                                              .get(FILTER, 0, 10);

    changeWhileLoading(loading, listRead, () -> {
      changing.storage.markAllRead("john");
      cluster.deliver();
    });

    assertEquals(2, loading.storage.get(FILTER, 0, 10).size());
  }

  @Test
  void aListReadWhileAChangeIsBeingStoredIsNotServedAfterIt() throws Exception {
    // Each change is stored after a read of the list that does not see it yet
    Map<String, Consumer<CachedWebNotificationStorage>> changes = Map.of("markAllRead",
                                                                         storage -> storage.markAllRead("john"),
                                                                         "remove",
                                                                         storage -> storage.remove("john", 10));
    for (Map.Entry<String, Consumer<CachedWebNotificationStorage>> change : changes.entrySet()) {
      Node node = new Node(new Cluster());
      AtomicBoolean stored = new AtomicBoolean();
      doAnswer(invocation -> stored.get() ? List.of() : List.of(notification("1", false), notification("2", false)))
          .when(node.jpaStorage)
          .get(FILTER, 0, 10);
      Answer<Object> readThenStore = invocation -> {
        assertEquals(2, node.storage.get(FILTER, 0, 10).size());
        stored.set(true);
        return invocation.getMethod().getReturnType() == boolean.class ? Boolean.TRUE : null;
      };
      doAnswer(readThenStore).when(node.jpaStorage).markAllRead("john");
      doAnswer(readThenStore).when(node.jpaStorage).remove("john", 10);

      change.getValue().accept(node.storage);

      assertEquals(0, node.storage.get(FILTER, 0, 10).size(), change.getKey());
    }
  }

  @Test
  void aReaderThatJoinsAListLoadOlderThanAChangeSeesTheChange() throws Exception {
    Node node = new Node(cluster);
    BlockedRead listRead = new BlockedRead();
    doAnswer(listRead.thenReturn(List.of(notification("1", false)),
                                 List.of(notification("1", false), notification("2", false)))).when(node.jpaStorage)
                                                                                              .get(FILTER, 0, 10);

    assertEquals(2, readByJoiningALoadOlderThanAChange(node, listRead, storage -> storage.get(FILTER, 0, 10)).size());
    assertEquals(2, node.storage.get(FILTER, 0, 10).size());
  }

  @Test
  void aReaderThatJoinsANotificationLoadOlderThanAChangeSeesTheChange() throws Exception {
    Map<String, Function<CachedWebNotificationStorage, NotificationInfo>> reads =
                                                                                Map.of("in a list",
                                                                                       storage -> storage.get(FILTER, 0, 10)
                                                                                                         .get(0),
                                                                                       "alone",
                                                                                       storage -> storage.get("1"));
    for (Map.Entry<String, Function<CachedWebNotificationStorage, NotificationInfo>> read : reads.entrySet()) {
      Node node = new Node(new Cluster());
      BlockedRead notificationRead = new BlockedRead();
      doAnswer(notificationRead.thenReturn(notification("1", false), notification("1", true))).when(node.jpaStorage).get("1");

      assertTrue(readByJoiningALoadOlderThanAChange(node, notificationRead, read.getValue()).isRead(), read.getKey());
    }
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
  void aNotificationReadBeforeAChangeIsNotServedWhenItsLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead notificationRead = new BlockedRead();
    doAnswer(notificationRead.thenReturn(notification("1", false), notification("1", true))).when(node.jpaStorage).get("1");
    when(node.jpaStorage.get(FILTER, 0, 10)).thenReturn(List.of(notification("1", false)));

    markAllReadWhileLoading(node, notificationRead);

    assertTrue(node.storage.get(FILTER, 0, 10).get(0).isRead());
    assertTrue(node.storage.get("1").isRead());
  }

  @Test
  void aNotificationReadAloneBeforeAChangeIsNotServedWhenItsLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead notificationRead = new BlockedRead();
    doAnswer(notificationRead.thenReturn(notification("1", false), notification("1", true))).when(node.jpaStorage).get("1");

    CompletableFuture<NotificationInfo> load = CompletableFuture.supplyAsync(() -> node.storage.get("1"));
    assertTrue(notificationRead.done.await(10, TimeUnit.SECONDS));
    node.storage.markAllRead("john");
    notificationRead.release.countDown();
    load.get(10, TimeUnit.SECONDS);

    assertTrue(node.storage.get("1").isRead());
  }

  @Test
  void aNotificationReadBeforeItsParametersChangeIsNotServedWhenItsLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead notificationRead = new BlockedRead();
    doAnswer(notificationRead.thenReturn(notification("1", false).with("status", "pending"),
                                         notification("1", false).with("status", "accepted"))).when(node.jpaStorage).get("1");

    changeWhileLoading(node,
                       notificationRead,
                       () -> node.storage.updateNotificationParameters("1", Map.of("status", "accepted")));

    assertEquals("accepted", node.storage.get(FILTER, 0, 10).get(0).getValueOwnerParameter("status"));
    assertEquals("accepted", node.storage.get("1").getValueOwnerParameter("status"));
  }

  @Test
  void aNotificationReadAloneIsServedFromTheCacheOnceItsRecipientIsKnown() throws Exception {
    Node node = new Node(cluster);

    for (int i = 0; i < 4; i++) {
      assertFalse(node.storage.get("1").isRead());
    }
    verify(node.jpaStorage, times(2)).get("1");

    node.store("1", true);
    node.storage.markAllRead("john");
    for (int i = 0; i < 4; i++) {
      assertTrue(node.storage.get("1").isRead());
    }
    verify(node.jpaStorage, times(3)).get("1");
  }

  @Test
  void aNotificationRemovedDuringItsLoadIsNotServedAfterIt() throws Exception {
    Node node = new Node(cluster);
    WebNotifInfoCacheKey key = WebNotifInfoCacheKey.key("1");
    node.storage.get(FILTER, 0, 10);
    NotificationInfo cached = node.notifications.get(key);
    node.notifications.removeLocal(key);
    BlockedRead notificationRead = new BlockedRead();
    doAnswer(notificationRead.thenReturn(notification("1", false), null)).when(node.jpaStorage).get("1");

    changeWhileLoading(node, notificationRead, () -> {
      // The removal finds in the cache whose notification it is, instead of waiting for the load
      node.notifications.putLocal(key, cached);
      assertTrue(node.storage.remove("1"));
    });

    assertNull(node.storage.get("1"));
  }

  @Test
  void aBadgeNumberReadBeforeAChangeIsNotServedWhenItsLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead badgeRead = new BlockedRead();
    when(node.jpaStorage.getNumberOnBadge("john")).thenAnswer(badgeRead.thenReturn(2, 0));

    changeWhileLoading(node, badgeRead, BADGE_NUMBER, () -> node.storage.markAllRead("john"));

    assertEquals(0, node.storage.getNumberOnBadge("john"));
  }

  @Test
  void theCountsByPluginReadBeforeAChangeAreNotServedWhenTheirLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead countsRead = new BlockedRead();
    when(node.jpaStorage.countUnreadByPlugin("john")).thenAnswer(countsRead.thenReturn(Map.of("LikePlugin", 2), Map.of()));

    changeWhileLoading(node, countsRead, COUNTS_BY_PLUGIN, () -> node.storage.markAllRead("john"));

    assertEquals(Map.of(), node.storage.countUnreadByPlugin("john"));
  }

  @Test
  void aBadgeNumberReadBeforeAChangeCommitsIsNotServedWhenItsLoadEndsAfterTheCommit() throws Exception {
    Node node = new Node(cluster);
    BlockedRead badgeRead = new BlockedRead();
    when(node.jpaStorage.getNumberOnBadge("john")).thenAnswer(badgeRead.thenReturn(2, 0));
    node.storage.markAllRead("john");

    changeWhileLoading(node, badgeRead, BADGE_NUMBER, () -> afterCompletion.forEach(Runnable::run));

    assertEquals(0, node.storage.getNumberOnBadge("john"));
  }

  @Test
  void theCountsByPluginReadBeforeAChangeCommitsAreNotServedWhenTheirLoadEndsAfterTheCommit() throws Exception {
    Node node = new Node(cluster);
    BlockedRead countsRead = new BlockedRead();
    when(node.jpaStorage.countUnreadByPlugin("john")).thenAnswer(countsRead.thenReturn(Map.of("LikePlugin", 2), Map.of()));
    node.storage.markAllRead("john");

    changeWhileLoading(node, countsRead, COUNTS_BY_PLUGIN, () -> afterCompletion.forEach(Runnable::run));

    assertEquals(Map.of(), node.storage.countUnreadByPlugin("john"));
  }

  @Test
  void aBadgeNumberReadBeforeTheRemovalOfTheOldNotificationsIsNotServedWhenItsLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead badgeRead = new BlockedRead();
    when(node.jpaStorage.getNumberOnBadge("john")).thenAnswer(badgeRead.thenReturn(2, 0));
    when(node.jpaStorage.remove(30)).thenReturn(true);

    changeWhileLoading(node, badgeRead, BADGE_NUMBER, () -> assertTrue(node.storage.remove(30)));

    assertEquals(0, node.storage.getNumberOnBadge("john"));
  }

  @Test
  void theCountsByPluginReadBeforeTheRemovalOfTheOldNotificationsAreNotServedWhenTheirLoadEndsAfterIt() throws Exception {
    Node node = new Node(cluster);
    BlockedRead countsRead = new BlockedRead();
    when(node.jpaStorage.countUnreadByPlugin("john")).thenAnswer(countsRead.thenReturn(Map.of("LikePlugin", 2), Map.of()));
    when(node.jpaStorage.remove(30)).thenReturn(true);

    changeWhileLoading(node, countsRead, COUNTS_BY_PLUGIN, () -> assertTrue(node.storage.remove(30)));

    assertEquals(Map.of(), node.storage.countUnreadByPlugin("john"));
  }

  @Test
  void aReaderThatArrivesDuringACountLoadOlderThanAChangeSeesTheChange() throws Exception {
    Node node = new Node(cluster);
    BlockedRead badgeRead = new BlockedRead();
    when(node.jpaStorage.getNumberOnBadge("john")).thenAnswer(badgeRead.thenReturn(2, 0));
    BlockedRead countsRead = new BlockedRead();
    when(node.jpaStorage.countUnreadByPlugin("john")).thenAnswer(countsRead.thenReturn(Map.of("LikePlugin", 2), Map.of()));

    assertEquals(0, readByJoiningALoadOlderThanAChange(node, badgeRead, BADGE_NUMBER));
    assertEquals(Map.of(), readByJoiningALoadOlderThanAChange(node, countsRead, COUNTS_BY_PLUGIN));
  }

  @Test
  void aStampTheCacheEvictsCostsAReloadAndNeverServesAnOlderValue() throws Exception {
    Node node = new Node(cluster);
    node.storage.get(FILTER, 0, 10);
    node.store("1", true);

    node.lists.clearCache();

    assertTrue(node.storage.get(FILTER, 0, 10).get(0).isRead());
    verify(node.jpaStorage, times(2)).get(FILTER, 0, 10);
    node.storage.get(FILTER, 0, 10);
    verify(node.jpaStorage, times(2)).get(FILTER, 0, 10);
  }

  @Test
  void theValuesOfAFormerStampAreReplacedUnderTheirKeys() throws Exception {
    Node node = new Node(cluster);
    node.storage.get(FILTER, 0, 10);
    int lists = node.lists.getCacheSize();
    int notifications = node.notifications.getCacheSize();

    for (int i = 0; i < 5; i++) {
      node.storage.markAllRead("john");
      node.storage.get(FILTER, 0, 10);
    }

    assertEquals(lists, node.lists.getCacheSize());
    assertEquals(notifications, node.notifications.getCacheSize());
  }

  @Test
  void theNotificationsOfARecipientWrittenInAnotherCaseFollowItsChanges() throws Exception {
    // The store may compare the names of users without their case
    Node node = new Node(cluster);
    WebNotificationFilter filter = new WebNotificationFilter("John", false);
    when(node.jpaStorage.get(filter, 0, 10)).thenReturn(List.of(notification("1", false)));
    assertFalse(node.storage.get(filter, 0, 10).get(0).isRead());

    node.store("1", true);
    node.storage.markAllRead("john");

    assertTrue(node.storage.get(filter, 0, 10).get(0).isRead());
  }

  @Test
  void theSelectionsOfANodeThatSelectsOnEachChangeEvictWhatThisNodeLoaded() throws Exception {
    Node selecting = new Node(cluster);
    Node node = new Node(cluster);
    BlockedRead listRead = new BlockedRead();
    doAnswer(listRead.thenReturn(List.of(notification("1", false)), List.of(notification("1", true))))
        .when(node.jpaStorage)
        .get(FILTER, 0, 10);
    node.storage.get("1");

    changeWhileLoading(node, listRead, () -> {
      node.store("1", true);
      selecting.lists.select(new WebNotificationListsOfUserSelector("john"));
      selecting.notifications.select(new WebNotificationsOfUserSelector("john"));
      cluster.deliver();
    });

    assertTrue(node.storage.get(FILTER, 0, 10).get(0).isRead());
    assertTrue(node.storage.get("1").isRead());
    verify(node.jpaStorage, times(2)).get(FILTER, 0, 10);
  }

  @Test
  void aChangeSendsKeysThatEveryVersionReads() {
    Node node = new Node(cluster);

    node.storage.markAllRead("john");

    assertFalse(cluster.sent.isEmpty());
    for (Message message : cluster.sent) {
      assertEquals(LIST_CACHE_NAME.equals(message.cache()) ? ListWebNotificationsKey.class : WebNotifInfoCacheKey.class,
                   message.key().getClass(),
                   message.cache());
    }
  }

  private static void markAllReadWhileLoading(Node node, BlockedRead read) throws Exception {
    changeWhileLoading(node, read, () -> node.storage.markAllRead("john"));
  }

  /**
   * Makes a change once the load of the list read the database, and before this load ends
   */
  private static void changeWhileLoading(Node node, BlockedRead read, Change change) throws Exception {
    changeWhileLoading(node, read, storage -> storage.get(FILTER, 0, 10), change);
  }

  /**
   * Makes a change once the load a reader started read the database, and before this load ends
   */
  private static void changeWhileLoading(Node node,
                                         BlockedRead read,
                                         Function<CachedWebNotificationStorage, ?> reader,
                                         Change change) throws Exception {
    CompletableFuture<Object> load = CompletableFuture.supplyAsync(() -> reader.apply(node.storage));
    assertTrue(read.done.await(10, TimeUnit.SECONDS));
    change.make();
    read.release.countDown();
    load.get(10, TimeUnit.SECONDS);
  }

  /**
   * Reads after a change, while a load that read the database before this change is still running
   */
  private static <T> T readByJoiningALoadOlderThanAChange(Node node,
                                                          BlockedRead read,
                                                          Function<CachedWebNotificationStorage, T> reader) throws Exception {
    CompletableFuture<T> load = CompletableFuture.supplyAsync(() -> reader.apply(node.storage));
    assertTrue(read.done.await(10, TimeUnit.SECONDS));
    node.storage.markAllRead("john");

    CompletableFuture<T> result = new CompletableFuture<>();
    Thread readerThread = new Thread(() -> {
      try {
        result.complete(reader.apply(node.storage));
      } catch (Throwable e) { // NOSONAR
        result.completeExceptionally(e);
      }
    });
    readerThread.start();
    // The reader waits for the load that is running, or ends without it
    long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (readerThread.getState() != Thread.State.WAITING && readerThread.getState() != Thread.State.TERMINATED) {
      assertTrue(System.nanoTime() < timeout);
      Thread.sleep(5);
    }
    read.release.countDown();
    load.get(10, TimeUnit.SECONDS);
    return result.get(10, TimeUnit.SECONDS);
  }

  private static NotificationInfo notification(String id, boolean read) {
    return notification(id, "john", read);
  }

  private static NotificationInfo notification(String id, String userId, boolean read) {
    NotificationInfo notification = NotificationInfo.instance().setId(id).to(userId);
    notification.setRead(read);
    return notification;
  }

  private interface Change {

    void make() throws Exception;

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

    private final JPAWebNotificationStorage                                   jpaStorage = mock(JPAWebNotificationStorage.class);

    private final ExoCache<ListWebNotificationsKey, ListWebNotificationsData> lists;

    private final ExoCache<WebNotifInfoCacheKey, NotificationInfo>            notifications;

    private final CachedWebNotificationStorage                                storage;

    Node(Cluster cluster) {
      CacheService cacheService = cacheService(cluster);
      lists = cacheService.getCacheInstance(LIST_CACHE_NAME);
      notifications = cacheService.getCacheInstance(NOTIFICATION_CACHE_NAME);
      when(jpaStorage.get(FILTER, 0, 10)).thenReturn(List.of(notification("1", false), notification("2", false)));
      store("1", false);
      store("2", false);
      storage = new CachedWebNotificationStorage(jpaStorage, cacheService);
    }

    void store(String id, boolean read) {
      doAnswer(invocation -> notification(id, read)).when(jpaStorage).get(id);
    }

  }

  /**
   * What a node sends about one of its caches
   */
  private record Message(String cache, Serializable key, HashCode<Object> hash) {
  }

  /**
   * Holds what the nodes send about their caches until it is delivered, after the loads, as the asynchronous
   * replication does
   */
  private static class Cluster {

    private final Map<String, List<CacheListener<Serializable, HashCode<Object>>>> listeners = new HashMap<>();

    private final List<Message>                                                    sent      = new ArrayList<>();

    ExoCache<Serializable, HashCode<Object>> newReplicatedCache(String cacheName) {
      ConcurrentFIFOExoCache<Serializable, HashCode<Object>> cache = new ConcurrentFIFOExoCache<>() {
        @Override
        public void put(Serializable key, HashCode<Object> hash) {
          sent.add(new Message(cacheName, key, hash));
        }

        @SuppressWarnings("unchecked")
        @Override
        public void addCacheListener(CacheListener<? super Serializable, ? super HashCode<Object>> listener) {
          listeners.computeIfAbsent(cacheName, key -> new ArrayList<>())
                   .add((CacheListener<Serializable, HashCode<Object>>) listener);
        }
      };
      cache.setName(cacheName);
      cache.setMaxSize(100);
      return cache;
    }

    @SuppressWarnings("unchecked")
    void deliver() throws Exception {
      for (Message message : sent) {
        for (CacheListener<Serializable, HashCode<Object>> listener : listeners.get(message.cache())) {
          listener.onPut(null,
                         (Serializable) overTheWire(message.key()),
                         (HashCode<Object>) overTheWire(message.hash()));
        }
      }
      sent.clear();
    }

  }

  private static CacheService cacheService(Cluster cluster) {
    Map<String, ExoCache<Serializable, Object>> caches = new HashMap<>();
    return new CacheService() {
      @Override
      public void addExoCacheConfig(ExoCacheConfigPlugin plugin) {
        // Not used
      }

      @SuppressWarnings("unchecked")
      @Override
      public <K extends Serializable, V> ExoCache<K, V> getCacheInstance(String region) {
        return (ExoCache<K, V>) caches.computeIfAbsent(region,
                                                       name -> new AsyncInvalidationExoCache<>(cluster.newReplicatedCache(name)));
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
