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
package org.exoplatform.settings.jpa;

import static org.exoplatform.settings.jpa.JPAPluginSettingServiceImpl.NOTIFICATION_CHANNEL_STATUS_MODIFIED;
import static org.exoplatform.settings.jpa.JPAPluginSettingServiceImpl.NOTIFICATION_PLUGIN_STATUS_MODIFIED;

import java.util.Objects;

import org.exoplatform.commons.api.notification.model.UserSetting;
import org.exoplatform.commons.api.notification.service.setting.UserSettingService;
import org.exoplatform.commons.cache.future.FutureExoCache;
import org.exoplatform.commons.cache.future.Loader;
import org.exoplatform.services.cache.CacheService;
import org.exoplatform.services.cache.ExoCache;
import org.exoplatform.services.listener.Event;
import org.exoplatform.services.listener.Listener;
import org.exoplatform.services.listener.ListenerService;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;
import org.exoplatform.services.organization.User;

import io.meeds.common.TransactionCallbacks;

public class CacheUserSettingServiceImpl implements UserSettingService {

  public static final String                                      CACHE_NAME = "commons.UserSettingService";

  private static final Log                                        LOG        = ExoLogger.getLogger(CacheUserSettingServiceImpl.class);

  private UserSettingService                                      userSettingService;

  private ExoCache<String, UserSetting>                           userSettingCache;

  private FutureExoCache<String, UserSetting, UserSettingService> userSettingFutureCache;

  private final JPAUserSettingServiceImpl                         jpaUserSettingService;

  private volatile String                                          defaultSettingStamp;

  private volatile boolean                                         defaultSettingStampRead;

  public CacheUserSettingServiceImpl(CacheService cacheService,
                                     ListenerService listenerService,
                                     JPAUserSettingServiceImpl userSettingService) {
    this.userSettingService = userSettingService;
    this.jpaUserSettingService = userSettingService;

    userSettingCache = cacheService.getCacheInstance(CACHE_NAME);

    Loader<String, UserSetting, UserSettingService> loader = new Loader<String, UserSetting, UserSettingService>() {
      @Override
      public UserSetting retrieve(UserSettingService service, String userId) throws Exception {
        return service.get(userId);
      }
    };
    userSettingFutureCache = new FutureExoCache<>(loader, userSettingCache);
    listenerService.addListener(NOTIFICATION_CHANNEL_STATUS_MODIFIED, new Listener<String, Object>() {
      @Override
      public void onEvent(Event<String, Object> event) throws Exception {
        clearDefaultSetting();
      }
    });
    listenerService.addListener(NOTIFICATION_PLUGIN_STATUS_MODIFIED, new Listener<String, Object>() {
      @Override
      public void onEvent(Event<String, Object> event) throws Exception {
        clearDefaultSetting();
      }
    });
  }

  @Override
  public void save(UserSetting notificationSetting) {
    if (notificationSetting == null) {
      throw new IllegalArgumentException("notificationSetting argument is null");
    }
    write(notificationSetting.getUserId(), () -> userSettingService.save(notificationSetting));
  }

  @Override
  public UserSetting get(String userId) {
    String stamp = discardCachedSettingsOnDefaultsChange();
    UserSetting userSetting = load(userId);
    if (!Objects.equals(stamp, jpaUserSettingService.getDefaultSettingsStamp())) {
      // The defaults changed while this entry was loaded, which clearing the
      // cache does not cancel: the entry derives from the old defaults
      userSettingCache.remove(userId);
    }
    return userSetting == null ? null : userSetting.clone();
  }

  @Override
  public void initDefaultSettings(String userId) {
    userSettingService.initDefaultSettings(userId);
  }

  @Override
  public void initDefaultSettings(User[] users) {
    userSettingService.initDefaultSettings(users);
  }

  @Override
  public UserSetting getDefaultSettings() {
    discardCachedSettingsOnDefaultsChange();
    return userSettingService.getDefaultSettings();
  }

  @Override
  public void saveLastReadDate(String userId, Long time) {
    write(userId, () -> userSettingService.saveLastReadDate(userId, time));
  }

  @Override
  public void setUserEnabled(String username, boolean enabled) {
    write(username, () -> userSettingService.setUserEnabled(username, enabled));
  }

  @Override
  public boolean isChannelPluginStoredActive(String username, String channelId, String pluginId) {
    return userSettingService.isChannelPluginStoredActive(username, channelId, pluginId);
  }

  @Override
  public void disableChannelPlugin(String username, String channelId, String pluginId) {
    write(username, () -> userSettingService.disableChannelPlugin(username, channelId, pluginId));
  }

  @Override
  public void clearDefaultSetting() {
    userSettingCache.clearCache();
    userSettingService.clearDefaultSetting();
  }

  /**
   * @return the user's settings, null when they can't be loaded: every channel
   *         skips that recipient then, and goes on with the others
   */
  private UserSetting load(String userId) {
    try {
      return userSettingFutureCache.get(userSettingService, userId);
    } catch (RuntimeException e) {
      LOG.error("The notification settings of user {} can't be loaded", userId, e);
      return null;
    }
  }

  /**
   * Evicts the user's settings before the write, which may notify of itself,
   * after it, even failed, and again once the transaction completes: inside
   * one, a read made before the commit caches the former settings again. The
   * load in flight on this node is forgotten each time, so that it doesn't put
   * them back; one in flight on another node keeps them until they expire.
   */
  private void write(String userId, Runnable write) {
    evict(userId);
    try {
      write.run();
    } finally {
      evict(userId);
      TransactionCallbacks.afterCompletion(() -> evict(userId));
    }
  }

  private void evict(String userId) {
    if (userId != null) {
      userSettingFutureCache.removeFuture(userId);
      userSettingCache.remove(userId);
    }
  }

  /**
   * The cached user settings derive from the default ones: when the stamp of
   * the defaults changed, written on any node, they are discarded.
   * <p>
   * Each node that detects the change clears the cache cluster-wide, so a
   * change costs one clear per node. This is accepted because {@code ExoCache}
   * has no node-local clear. The first stamp a node reads is only recorded:
   * its cache holds nothing it built from older defaults.
   *
   * @return the stamp of the defaults read
   */
  private String discardCachedSettingsOnDefaultsChange() {
    String stamp = jpaUserSettingService.getDefaultSettingsStamp();
    if (!defaultSettingStampRead) {
      defaultSettingStamp = stamp;
      defaultSettingStampRead = true;
    } else if (!Objects.equals(stamp, defaultSettingStamp)) {
      defaultSettingStamp = stamp;
      userSettingCache.clearCache();
    }
    return stamp;
  }

}
