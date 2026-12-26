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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.model.WebNotificationFilter;
import org.exoplatform.commons.notification.impl.jpa.web.JPAWebNotificationStorage;
import org.exoplatform.commons.notification.impl.service.storage.cache.model.ListWebNotificationsKey;
import org.exoplatform.services.cache.CacheService;
import org.exoplatform.services.cache.CachedObjectSelector;
import org.exoplatform.services.cache.ExoCache;
import org.exoplatform.services.cache.ExoCacheConfigPlugin;
import org.exoplatform.services.cache.concurrent.ConcurrentFIFOExoCache;

import io.meeds.common.TransactionCallbacks;

/**
 * What each change of a user's web notifications evicts, and what the reads that follow it cost.
 */
class CachedWebNotificationStorageEvictionTest {

  private static final WebNotificationFilter           OF_JOHN         = new WebNotificationFilter("john", false);

  private static final WebNotificationFilter           OF_MARY         = new WebNotificationFilter("mary", false);

  private final Map<String, VisitCountingCache>        caches          = new HashMap<>();

  private final List<Runnable>                         afterCompletion = new ArrayList<>();

  private MockedStatic<TransactionCallbacks>           transactionCallbacks;

  private JPAWebNotificationStorage                    store;

  private CachedWebNotificationStorage                 storage;

  @BeforeEach
  void setUp() {
    transactionCallbacks = mockStatic(TransactionCallbacks.class);
    transactionCallbacks.when(() -> TransactionCallbacks.afterCompletion(any())).thenAnswer(invocation -> {
      return afterCompletion.add(invocation.getArgument(0));
    });
    store = mock(JPAWebNotificationStorage.class);
    store("1", "john");
    store("2", "john");
    store("3", "mary");
    when(store.get(OF_JOHN, 0, 10)).thenReturn(List.of(notification("2", "john"), notification("1", "john")));
    when(store.get(OF_MARY, 0, 10)).thenReturn(List.of(notification("3", "mary")));
    when(store.getNumberOnBadge("john")).thenReturn(2);
    when(store.countUnreadByPlugin("john")).thenReturn(Map.of("plugin", 2));
    storage = new CachedWebNotificationStorage(store, cacheService());
  }

  @AfterEach
  void tearDown() {
    transactionCallbacks.close();
  }

  @Test
  void eachChangeOfAUserEvictsWhatIsCachedForThisUserOnly() {
    changesOfJohn().forEach((name, change) -> {
      readAll();
      clearInvocations(store);

      change.accept(storage);
      clearInvocations(store);
      readAll();
      readAll();

      verifyThatJohnOnlyIsReadOnce(name);
    });
  }

  @Test
  void whatIsReadBeforeAChangeCommitsIsEvictedOnceItCommits() {
    changesOfJohn().forEach((name, change) -> {
      readAll();
      afterCompletion.clear();
      change.accept(storage);
      // Another thread reads before the commit
      readAll();
      clearInvocations(store);

      afterCompletion.forEach(Runnable::run);
      readAll();
      readAll();

      verifyThatJohnOnlyIsReadOnce(name);
    });
  }

  @Test
  void aChangeOfTheParametersOfANotificationEvictsItAndTheListsOfItsRecipient() {
    readAll();
    storage.updateNotificationParameters("1", Map.of("status", "accepted"));
    for (int i = 0; i < 2; i++) {
      clearInvocations(store);

      readAll();
      readAll();

      verify(store, times(1)).get(OF_JOHN, 0, 10);
      verify(store, times(1)).get("1");
      verify(store, never()).getNumberOnBadge("john");
      verify(store, never()).get(OF_MARY, 0, 10);
      // What was read before the commit is evicted once it is made
      afterCompletion.forEach(Runnable::run);
    }
  }

  @Test
  void aChangeOfTheParametersOfAnUnknownNotificationEvictsNothing() {
    readAll();
    storage.updateNotificationParameters("4", Map.of("status", "accepted"));
    clearInvocations(store);

    readAll();

    verify(store, never()).get(OF_JOHN, 0, 10);
    verify(store, never()).get(OF_MARY, 0, 10);
  }

  @Test
  void aFormerValueThatTheCacheKeepsIsNotServedAfterAChange() {
    readAll();
    caches.values().forEach(cache -> cache.keptLocally = true);
    when(store.get(OF_JOHN, 0, 10)).thenReturn(List.of(notification("1", "john")));
    when(store.get("1")).thenReturn(notification("1", "john").setRead(true));

    storage.markAllRead("john");

    List<NotificationInfo> notifications = storage.get(OF_JOHN, 0, 10);
    assertEquals(1, notifications.size());
    assertTrue(notifications.get(0).isRead());
  }

  @Test
  void aChangeVisitsNoEntryOfTheCaches() {
    for (int i = 0; i < 100; i++) {
      String userId = "user" + i;
      String notificationId = String.valueOf(1000 + i);
      WebNotificationFilter filter = new WebNotificationFilter(userId, false);
      store(notificationId, userId);
      when(store.get(filter, 0, 10)).thenReturn(List.of(notification(notificationId, userId)));
      storage.get(filter, 0, 10);
    }

    changesOfJohn().forEach((name, change) -> {
      readAll();
      change.accept(storage);
      assertEquals(0, caches.values().stream().mapToInt(cache -> cache.visited).sum(), name);
    });
  }

  @Test
  void aBadgeResetEvictsTheCountsAndKeepsTheLists() {
    List<Consumer<CachedWebNotificationStorage>> resets = List.of(s -> s.resetNumberOnBadge("john"),
                                                                  s -> s.resetNumberOnBadge(List.of("plugin"), "john"));
    for (Consumer<CachedWebNotificationStorage> reset : resets) {
      readAll();
      afterCompletion.clear();
      reset.accept(storage);
      for (int i = 0; i < 2; i++) {
        clearInvocations(store);

        readAll();

        verify(store, times(1)).getNumberOnBadge("john");
        verify(store, times(1)).countUnreadByPlugin("john");
        verify(store, never()).get(eq(OF_JOHN), anyInt(), anyInt());
        verify(store, never()).get("1");
        // What was read before the commit is evicted once it is made
        afterCompletion.forEach(Runnable::run);
      }
    }
  }

  @Test
  void theCountsOfAUserAreTheOnesOfTheStore() {
    for (int i = 0; i < 2; i++) {
      readAll();
      assertEquals(2, storage.getNumberOnBadge("john"));
      assertEquals(Map.of("plugin", 2), storage.countUnreadByPlugin("john"));
    }
    verify(store, times(1)).getNumberOnBadge("john");
    verify(store, times(1)).countUnreadByPlugin("john");
  }

  @Test
  void aListKeepsTheOrderOfTheStoreAndSkipsWhatItDoesNotHold() {
    when(store.get(OF_JOHN, 0, 10)).thenReturn(Arrays.asList(notification("2", "john"),
                                                             null,
                                                             notification("4", "john"),
                                                             notification("1", "john")));

    for (int i = 0; i < 2; i++) {
      assertEquals(List.of("2", "1"), storage.get(OF_JOHN, 0, 10).stream().map(NotificationInfo::getId).toList());
    }
  }

  @Test
  void aNotificationIsTheOneOfTheStoreAndItsCopyIsTheCallers() {
    NotificationInfo stored = notification("1", "john").setFrom("mary")
                                                       .key("plugin")
                                                       .setTitle("title")
                                                       .setLastModifiedDate(5L)
                                                       .setOnPopOver(false)
                                                       .setResetOnBadge(true)
                                                       .setRead(true)
                                                       .with("spaceId", "7");
    when(store.get("1")).thenReturn(stored);

    for (int i = 0; i < 4; i++) {
      NotificationInfo read = i % 2 == 0 ? storage.get("1") : storage.get(OF_JOHN, 0, 10).get(1);
      assertEquals(NotificationInfo.class, read.getClass());
      assertEquals(stored.clone(), read);
      assertEquals(7, read.getSpaceId());
      read.setTitle("changed").with("spaceId", "8").with("other", "value");
    }
    assertEquals(Map.of("spaceId", "7"), stored.getOwnerParameter());
  }

  @Test
  void theStampOfAUserIsServedAsNoList() {
    readAll();
    List<ListWebNotificationsKey> stampKeys = caches.get("commons.WebNotificationsCache").keys.stream()
                                                                                              .map(ListWebNotificationsKey.class::cast)
                                                                                              .filter(key -> key.getParameter() != null)
                                                                                              .toList();
    assertEquals(2, stampKeys.size());

    for (ListWebNotificationsKey key : stampKeys) {
      // The store holds no notification of this parameter
      assertEquals(List.of(), storage.get(key, key.getOffset(), key.getLimit()));
    }
    assertEquals(2, storage.get(OF_JOHN, 0, 10).size());
    verify(store, times(1)).get(OF_JOHN, 0, 10);
  }

  /**
   * Checks that the reads made since the invocations were cleared loaded once what is cached for john, and nothing of
   * mary
   */
  private void verifyThatJohnOnlyIsReadOnce(String change) {
    verify(store, times(1).description(change)).get(OF_JOHN, 0, 10);
    verify(store, times(1).description(change)).get("1");
    verify(store, times(1).description(change)).get("2");
    verify(store, times(1).description(change)).getNumberOnBadge("john");
    verify(store, times(1).description(change)).countUnreadByPlugin("john");
    verify(store, never().description(change)).get(OF_MARY, 0, 10);
    verify(store, never().description(change)).get("3");
  }

  private Map<String, Consumer<CachedWebNotificationStorage>> changesOfJohn() {
    Map<String, Consumer<CachedWebNotificationStorage>> changes = new LinkedHashMap<>();
    changes.put("save a new one", s -> s.save(notification("5", "john")));
    changes.put("save an update", s -> s.save(notification("1", "john").setUpdate(true)));
    changes.put("save a page", s -> s.saveAll(List.of(notification("5", "john"), notification("6", "john"))));
    changes.put("update", s -> s.update(notification("1", "john"), true));
    changes.put("markRead", s -> s.markRead("1"));
    changes.put("markAllRead", s -> s.markAllRead("john"));
    changes.put("markAllRead of plugins", s -> s.markAllRead(List.of("plugin"), "john"));
    changes.put("hidePopover", s -> s.hidePopover("1"));
    changes.put("updateAllRead", s -> s.updateAllRead("john"));
    changes.put("remove", s -> s.remove("1"));
    changes.put("remove the old ones", s -> s.remove("john", 10));
    return changes;
  }

  private void readAll() {
    storage.get(OF_JOHN, 0, 10);
    storage.get(OF_MARY, 0, 10);
    storage.getNumberOnBadge("john");
    storage.countUnreadByPlugin("john");
  }

  private void store(String id, String userId) {
    doAnswer(invocation -> notification(id, userId)).when(store).get(id);
  }

  private static NotificationInfo notification(String id, String userId) {
    return NotificationInfo.instance().setId(id).to(userId);
  }

  private CacheService cacheService() {
    return new CacheService() {
      @Override
      public void addExoCacheConfig(ExoCacheConfigPlugin plugin) {
        // Not used
      }

      @SuppressWarnings("unchecked")
      @Override
      public <K extends Serializable, V> ExoCache<K, V> getCacheInstance(String region) {
        return (ExoCache<K, V>) caches.computeIfAbsent(region, VisitCountingCache::new);
      }

      @Override
      public java.util.Collection<ExoCache<? extends Serializable, ?>> getAllCacheInstances() {
        return new ArrayList<>(caches.values());
      }
    };
  }

  /**
   * Counts the entries that its users go through, whatever they look for
   */
  private static class VisitCountingCache extends ConcurrentFIFOExoCache<Serializable, Object> {

    private final List<Serializable> keys = new ArrayList<>();

    private int                      visited;

    private boolean                  keptLocally;

    VisitCountingCache(String name) {
      super(name, 1000);
    }

    @Override
    public void putLocal(Serializable key, Object value) {
      keys.add(key);
      super.putLocal(key, value);
    }

    @Override
    public void removeLocal(Serializable key) {
      if (!keptLocally) {
        super.removeLocal(key);
      }
    }

    @Override
    public void select(CachedObjectSelector<? super Serializable, ? super Object> selector) throws Exception {
      visited += getCacheSize();
      super.select(selector);
    }

    @Override
    public List<? extends Object> getCachedObjects() {
      visited += getCacheSize();
      return super.getCachedObjects();
    }
  }

}
