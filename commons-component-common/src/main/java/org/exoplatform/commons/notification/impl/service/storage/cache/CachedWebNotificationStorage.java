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
package org.exoplatform.commons.notification.impl.service.storage.cache;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import org.apache.commons.lang3.StringUtils;

import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.model.WebNotificationFilter;
import org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage;
import org.exoplatform.commons.cache.future.FutureExoCache;
import org.exoplatform.commons.cache.future.Loader;
import org.exoplatform.commons.notification.impl.jpa.web.JPAWebNotificationStorage;
import org.exoplatform.commons.notification.impl.service.storage.cache.model.*;
import org.exoplatform.services.cache.*;

import io.meeds.common.TransactionCallbacks;

/**
 * Caches the web notifications, their lists and their counts.
 * <p>
 * A change of a user's notifications evicts by key only: it removes the user's stamp, on every node, whatever the
 * caches hold. A list or a notification is cached with the stamp its recipient had before the store was read, and is
 * served while that stamp is still the recipient's. Otherwise it is loaded again, and replaced under its key. Once the
 * removal of the stamp reached a node, this node no longer serves a list or a notification whose load overlapped the
 * change. The counts have no stamp: a change also drops the load of a count that is running on its own node, so that
 * what this load read is not cached, unless the load is already writing it. One that is running on another node may be
 * cached there after the change.
 * <p>
 * A stamp belongs to one node: it is created by the first read that finds none, and never sent. A stamp the cache
 * evicts costs its user a reload. The stamps are in the cache of the lists, where the read of a page adds one entry,
 * not in the cache of the notifications, where it adds one for each notification of the page.
 */
public class CachedWebNotificationStorage implements WebNotificationStorage {
  //
  private static final String WEB_NOTIFICATION_CACHING_NAME = "commons.WebNotificationCache";
  private static final String LIST_WEB_NOTIFICATION_CACHING_NAME = "commons.WebNotificationsCache";
  private static final String WEB_NOTIFICATION_COUNT_CACHING_NAME = "commons.WebNotificationCountCache";
  private static final String WEB_NOTIFICATION_BY_PLUGIN_COUNT_CACHING_NAME = "commons.WebNotificationCountByPluginCache";
  // Names the key of a user's stamp among the lists: no notification has such a parameter, and no list filters on it
  private static final String STAMP_PARAMETER = NotificationInfo.PREFIX_ID + "Stamp";
  //
  private final ExoCache<WebNotifInfoCacheKey, NotificationInfo> webNotificationCache;
  private final ExoCache<WebNotifInfoCacheKey, IntegerData> webNotificationCountCache;
  private final ExoCache<WebNotifInfoCacheKey, Map<String, Integer>> webNotificationCountByPluginCache;
  private final ExoCache<ListWebNotificationsKey, ListWebNotificationsData> webNotificationsCache;
  //
  private FutureExoCache<WebNotifInfoCacheKey, NotificationInfo, ServiceContext<NotificationInfo>> futureWebNotificationCache;
  private FutureExoCache<ListWebNotificationsKey, ListWebNotificationsData, ServiceContext<ListWebNotificationsData>> futureWebNotificationsCache;
  private FutureExoCache<WebNotifInfoCacheKey, IntegerData, ServiceContext<IntegerData>> futureWebNotificationCountCache;
  private FutureExoCache<WebNotifInfoCacheKey, Map<String, Integer>, Object> futureWebNotificationCountByPluginCache;

  private WebNotificationStorage storage;

  public CachedWebNotificationStorage(JPAWebNotificationStorage storage, CacheService cacheService) {
    this.storage = storage;
    webNotificationCache = cacheService.getCacheInstance(WEB_NOTIFICATION_CACHING_NAME);
    webNotificationsCache = cacheService.getCacheInstance(LIST_WEB_NOTIFICATION_CACHING_NAME);
    webNotificationCountCache = cacheService.getCacheInstance(WEB_NOTIFICATION_COUNT_CACHING_NAME);
    webNotificationCountByPluginCache = cacheService.getCacheInstance(WEB_NOTIFICATION_BY_PLUGIN_COUNT_CACHING_NAME);
    //
    futureWebNotificationCache = createFutureCache(webNotificationCache);
    futureWebNotificationsCache = createFutureCache(webNotificationsCache);
    futureWebNotificationCountCache = createFutureCache(webNotificationCountCache);
    futureWebNotificationCountByPluginCache = new FutureExoCache<>(new Loader<WebNotifInfoCacheKey, Map<String, Integer>, Object>() {
      @Override
      public Map<String, Integer> retrieve(Object context,
                                           WebNotifInfoCacheKey key) throws Exception {
        return storage.countUnreadByPlugin(key.getId());
      }
    }, webNotificationCountByPluginCache);
  }

  @Override
  public void save(NotificationInfo notification) {
    //check the notification is existing or not
    //calling update or create new. 
    if (notification.isUpdate()) {
      storage.update(notification, true);
    } else {
      storage.save(notification);
    }
    updateCacheByUser(notification.getTo());
  }

  @Override
  public void saveAll(List<NotificationInfo> notifications) {
    if (notifications.isEmpty()) {
      return;
    }
    try {
      storage.saveAll(notifications);
    } finally {
      // A storage that writes them one by one may have written some before it failed
      notifications.stream()
                   .map(NotificationInfo::getTo)
                   .filter(Objects::nonNull)
                   .distinct()
                   .forEach(this::updateCacheByUser);
    }
  }

  @Override
  public void update(NotificationInfo notification, boolean moveTop) {
    notification.setUpdate(true);
    notification.setResetOnBadge(!moveTop);

    storage.update(notification, moveTop);
    updateCacheByUser(notification.getTo());
  }

  @Override
  public void updateNotificationParameters(String notificationId, Map<String, String> ownerParameters) {
    storage.updateNotificationParameters(notificationId, ownerParameters);
    String userId = getRecipient(notificationId);
    clearWebNotificationCache(notificationId);
    if (userId != null) {
      clearStamp(userId);
    }
  }

  @Override
  public void markRead(String notificationId) {
    storage.markRead(notificationId);
    updateRead(notificationId);
  }

  @Override
  public void markAllRead(String userId) {
    storage.markAllRead(userId);
    updateCacheByUser(userId);
  }

  @Override
  public void markAllRead(List<String> plugins, String username) {
    storage.markAllRead(plugins, username);
    updateCacheByUser(username);
  }

  @Override
  public void hidePopover(String notificationId) {
    storage.hidePopover(notificationId);
    updateRead(notificationId);
  }

  @Override
  public List<NotificationInfo> get(WebNotificationFilter filter, int offset, int limit) {
    final ListWebNotificationsKey key = new ListWebNotificationsKey(filter,
                                                                    offset,
                                                                    limit);
    String userId = filter.getUserId();
    String stamp = getStamp(userId);
    ListWebNotificationsData keys = read(webNotificationsCache,
                                         futureWebNotificationsCache,
                                         key,
                                         data -> stamp.equals(data.getStamp()),
                                         () -> buildWebNotifDataIds(key, storage.get(filter, offset, limit), stamp));
    return buildNotifications(keys, userId, stamp);
  }

  @Override
  public boolean remove(String notificationId) {
    NotificationInfo notification = get(notificationId);
    if (notification == null) {
      return false;
    }
    //
    storage.remove(notificationId);
    //
    clearWebNotificationCache(notificationId);
    updateCacheByUser(notification.getTo());
    return true;
  }

  @Override
  public NotificationInfo get(final String notificationId) {
    // Only the notification names its recipient: one this node does not hold yet is cached without a stamp, and the
    // next read loads it again under the stamp of the recipient it names
    NotificationInfo cached = webNotificationCache.get(WebNotifInfoCacheKey.key(notificationId));
    String userId = cached == null ? null : cached.getTo();
    return getNotification(notificationId, userId, cached == null ? null : getStamp(userId));
  }

  public NotificationInfo getUnreadNotification(String pluginId, String activityId, String owner) {
    return storage.getUnreadNotification(pluginId, activityId, owner);
  }

  @Override
  public boolean remove(String userId, long seconds) {
    try {
      return storage.remove(userId, seconds);
    } finally {
      updateCacheByUser(userId);
    }
  }

  @Override
  public boolean remove(long seconds) {
    boolean removed = false;
    try {
      removed = storage.remove(seconds);
      return removed;
    } finally {
      if(removed) {
        // a count being loaded during the removal isn't kept
        futureWebNotificationCountCache.clearFutures();
        futureWebNotificationCountByPluginCache.clearFutures();
        webNotificationCache.clearCache();
        webNotificationCountCache.clearCache();
        webNotificationCountByPluginCache.clearCache();
        webNotificationsCache.clearCache();
      }
    }
  }

  @Override
  public int getNumberOnBadge(final String userId) {
    if (StringUtils.isNotBlank(userId)) {
      WebNotifInfoCacheKey key = WebNotifInfoCacheKey.key(userId);
      IntegerData numberOfMessageData = futureWebNotificationCountCache.get(() -> new IntegerData(storage.getNumberOnBadge(userId)),
                                                                            key);
      return numberOfMessageData.build().intValue();
    } else {
      return 0;
    }
  }

  @Override
  public Map<String, Integer> countUnreadByPlugin(String userId) {
    return futureWebNotificationCountByPluginCache.get(null, WebNotifInfoCacheKey.key(userId));
  }

  @Override
  public void resetNumberOnBadge(String userId) {
    storage.resetNumberOnBadge(userId);
    clearWebNotificationCountCache(userId);
  }

  @Override
  public void resetNumberOnBadge(List<String> plugins, String username) {
    storage.resetNumberOnBadge(plugins, username);
    clearWebNotificationCountCache(username);
  }

  public void setStorage(WebNotificationStorage storage) {
    this.storage = storage;
  }

  public void updateAllRead(String userId) {
    updateCacheByUser(userId);
  }

  private void updateRead(String notificationId) {
    String userId = getRecipient(notificationId);
    if (userId != null) {
      updateCacheByUser(userId);
    }
  }

  /**
   * Gets the user a notification was sent to, null when there is no such notification
   */
  private String getRecipient(String notificationId) {
    NotificationInfo notification = webNotificationCache.get(WebNotifInfoCacheKey.key(notificationId));
    if (notification == null) {
      // Another node may hold the notification and the lists of its recipient, whom the store names
      notification = storage.get(notificationId);
    }
    return notification == null ? null : notification.getTo();
  }

  private void updateCacheByUser(final String userId) {
    clearStamp(userId);
    clearWebNotificationCountCache(userId);
  }

  private void clearStamp(String userId) {
    evict(() -> webNotificationsCache.remove(stampKey(userId)));
  }

  /**
   * Evicts now, and again once the transaction of this thread completes, when there is one: another thread that reads
   * before the commit caches the former state again.
   */
  private static void evict(Runnable eviction) {
    eviction.run();
    TransactionCallbacks.afterCompletion(eviction);
  }

  /**
   * Gets the stamp of a user on this node, a new one when it has none. A load takes it before it reads the store: a
   * change evicted since then has removed it, so that what the load read is not served any more.
   */
  private String getStamp(String userId) {
    ListWebNotificationsKey key = stampKey(userId);
    ListWebNotificationsData stamped = webNotificationsCache.get(key);
    if (stamped == null) {
      stamped = new ListWebNotificationsData(key, UUID.randomUUID().toString());
      webNotificationsCache.putLocal(key, stamped);
    }
    return stamped.getStamp();
  }

  private static ListWebNotificationsKey stampKey(String userId) {
    return new ListWebNotificationsKey(new WebNotificationFilter(userId).setParameter(STAMP_PARAMETER, ""), 0, 0);
  }

  /**
   * Reads a value through its future cache. A value that this call loaded is served as is: the store was read after the
   * call. Another one, cached or loaded by a call this one joined, is served only when it is current for the reader.
   * Otherwise it is evicted from this node and loaded once more. When a load older than the reader is joined again, the
   * store is read without the cache.
   *
   * @param current whether a value that another call loaded may be served to this one
   */
  private static <K extends CacheKey, V extends Serializable> V read(ExoCache<K, V> cache,
                                                                     FutureExoCache<K, V, ServiceContext<V>> futureCache,
                                                                     K key,
                                                                     Predicate<V> current,
                                                                     ServiceContext<V> loader) {
    AtomicBoolean loaded = new AtomicBoolean();
    ServiceContext<V> ownLoad = () -> {
      loaded.set(true);
      return loader.execute();
    };
    V value = futureCache.get(ownLoad, key);
    if (loaded.get() || (value != null && current.test(value))) {
      return value;
    }
    cache.removeLocal(key);
    value = futureCache.get(ownLoad, key);
    if (loaded.get() || (value != null && current.test(value))) {
      return value;
    }
    return loader.execute();
  }

  /**
   * @param userId the user whose notification it is, null when not known
   * @param stamp the stamp of this user, null when not known
   */
  private NotificationInfo getNotification(String notificationId, String userId, String stamp) {
    NotificationInfo notification = read(webNotificationCache,
                                         futureWebNotificationCache,
                                         WebNotifInfoCacheKey.key(notificationId),
                                         info -> stamp != null && info instanceof StampedNotificationInfo stamped
                                             && stamp.equals(stamped.getStamp()),
                                         () -> loadNotification(notificationId, userId, stamp));
    return notification == null ? null : notification.clone();
  }

  private NotificationInfo loadNotification(String notificationId, String userId, String stamp) {
    NotificationInfo notification = storage.get(notificationId);
    if (notification == null) {
      return null;
    }
    // The changes of a notification remove the stamp of its recipient, and of no one else
    return new StampedNotificationInfo(notification, StringUtils.equals(userId, notification.getTo()) ? stamp : null);
  }

  /**
   * Builds the list to cache. It is not put here: the future cache puts it, once complete, on this node only. A put of
   * the list before it is filled would send the cluster the hash of an empty list, which evicts the loaded one.
   * <p>
   * The notifications are not cached here either. Each one is loaded on its own, through the single-notification future
   * cache, when a read builds the page ({@link #buildNotifications}).
   */
  private ListWebNotificationsData buildWebNotifDataIds(ListWebNotificationsKey key,
                                                        List<NotificationInfo> notifications,
                                                        String stamp) {
    ListWebNotificationsData data = new ListWebNotificationsData(key, stamp);
    //
    for (int i = 0, len = notifications.size(); i < len; i++) {
      NotificationInfo notif = notifications.get(i);
      // handle the activity is NULL
      if (notif == null) {
        continue;
      }
      // Insert notification at the end of list
      if (!data.contains(notif.getId())) {
        data.insertLast(notif.getId());
      }
    }
    return data;
  }
  
  private List<NotificationInfo> buildNotifications(ListWebNotificationsData data, String userId, String stamp) {
    List<NotificationInfo> notifications = new ArrayList<>();
    for (String id : data.getList()) {
      NotificationInfo a = getNotification(id, userId, stamp);
      if (a != null) {
        notifications.add(a);
      }
    }
    return notifications;
  }

  /**
   * Clear the notification badge number of the specified user.
   * @param userId
   */
  private void clearWebNotificationCountCache(String userId) {
    WebNotifInfoCacheKey key = WebNotifInfoCacheKey.key(userId);
    evict(() -> {
      // The running loads first: one that ends after the removal of the key would cache what it read before the change
      futureWebNotificationCountCache.removeFuture(key);
      futureWebNotificationCountByPluginCache.removeFuture(key);
      webNotificationCountCache.remove(key);
      webNotificationCountByPluginCache.remove(key);
    });
  }

  /**
   * Clear the notification from the cache.
   * @param notificationId
   */
  public void clearWebNotificationCache(String notificationId) {
    WebNotifInfoCacheKey key = WebNotifInfoCacheKey.key(notificationId);
    webNotificationCache.remove(key);
  }

  private <K extends CacheKey, V extends Serializable> FutureExoCache<K, V, ServiceContext<V>> createFutureCache(ExoCache<K, V> cache) {
    return new FutureExoCache<>(new CacheLoader<>(), cache);
  }
}
