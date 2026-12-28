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

import static org.exoplatform.commons.api.settings.data.Context.USER;
import static org.exoplatform.settings.jpa.JPAPluginSettingServiceImpl.NOTIFICATION_CHANNEL_STATUS_MODIFIED;
import static org.exoplatform.settings.jpa.JPAPluginSettingServiceImpl.NOTIFICATION_PLUGIN_STATUS_MODIFIED;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;

import org.exoplatform.commons.api.notification.channel.AbstractChannel;
import org.exoplatform.commons.api.notification.channel.ChannelManager;
import org.exoplatform.commons.api.notification.model.PluginInfo;
import org.exoplatform.commons.api.notification.model.UserSetting;
import org.exoplatform.commons.api.notification.plugin.NotificationPluginUtils;
import org.exoplatform.commons.api.notification.service.setting.PluginSettingService;
import org.exoplatform.commons.api.notification.service.setting.UserSettingService;
import org.exoplatform.commons.api.persistence.DataInitializer;
import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Context;
import org.exoplatform.commons.api.settings.data.Scope;
import org.exoplatform.commons.notification.NotificationUtils;
import org.exoplatform.commons.notification.impl.AbstractService;
import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.services.listener.Event;
import org.exoplatform.services.listener.Listener;
import org.exoplatform.services.listener.ListenerService;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;
import org.exoplatform.services.organization.OrganizationService;
import org.exoplatform.services.organization.User;
import org.exoplatform.services.organization.UserEventListener;
import org.exoplatform.services.organization.UserStatus;

public class JPAUserSettingServiceImpl extends AbstractService implements UserSettingService {

  private static final Log     LOG                = ExoLogger.getLogger(JPAUserSettingServiceImpl.class);

  /** Setting Scope on Common Setting **/
  public static final Scope    NOTIFICATION_SCOPE = Scope.APPLICATION.id("NOTIFICATION");

  public static final String   NAME_PATTERN       = "exo:{CHANNELID}Channel";

  private OrganizationService  organizationService;

  private SettingService       settingService;

  private ChannelManager       channelManager;

  private PluginSettingService pluginSettingService;

  /**
   * The memoized default settings with the stamp they were built for,
   * published once complete
   */
  private final AtomicReference<DefaultSettingsHolder> defaultSettings = new AtomicReference<>();

  private ListenerService      listenerService;

  /**
   * This service must depend on DataInitializer to make sure data
   * structure is created before initializing it
   *
   * @param organizationService {@link OrganizationService}
   * @param settingService {@link SettingService}
   * @param channelManager {@link ChannelManager}
   * @param pluginSettingService {@link PluginSettingService}
   * @param dataInitializer {@link DataInitializer}
   * @param listenerService {@link ListenerService}
   * @throws Exception
   */
  public JPAUserSettingServiceImpl(OrganizationService organizationService,
                                   SettingService settingService,
                                   ChannelManager channelManager,
                                   PluginSettingService pluginSettingService,
                                   DataInitializer dataInitializer,
                                   ListenerService listenerService) throws Exception { // NOSONAR
    this.organizationService = organizationService;
    this.settingService = settingService;
    this.channelManager = channelManager;
    this.pluginSettingService = pluginSettingService;
    this.listenerService = listenerService;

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
    this.organizationService.addListenerPlugin(new UserEventListener() {
      @Override
      public void postSave(User user, boolean isNew) throws Exception {
        initDefaultSettings(user.getUserName());
      }
    });
  }

  @Override
  public void save(UserSetting model) {
    String userId = model.getUserId();
    String channelActives = NotificationUtils.listToString(model.getChannelActives(), VALUE_PATTERN);
    String mutedSpaces = NotificationUtils.listToString(model.getMutedSpaces().stream().map(String::valueOf).toList(),
                                                        VALUE_PATTERN);

    // Notification scope
    // Save plugins active
    Set<String> channels = model.getAllChannelPlugins().keySet();
    for (String channelId : channels) {
      saveUserSetting(userId,
                      NOTIFICATION_SCOPE,
                      getChannelProperty(channelId),
                      NotificationUtils.listToString(model.getPlugins(channelId), VALUE_PATTERN));
    }
    saveUserSetting(userId, NOTIFICATION_SCOPE, EXO_IS_ACTIVE, channelActives);
    // The digest choices of the legacy engine (removed in eXIP 7.3.0.22) are not
    // read any more: the rows a user may still have go away the next time he saves
    settingService.remove(USER.id(userId), NOTIFICATION_SCOPE, EXO_DAILY);
    settingService.remove(USER.id(userId), NOTIFICATION_SCOPE, EXO_WEEKLY);
    saveUserSetting(userId, NOTIFICATION_SCOPE, EXO_MUTED_SPACES, mutedSpaces);
    if (model.getLastReadDate() > 0) {
      saveLastReadDate(userId, model.getLastReadDate());
    }

    // Global scope
    saveUserSetting(userId, Scope.GLOBAL, EXO_IS_ENABLED, "" + model.isEnabled());

    broadcastEvent(USER_NOTIFICATION_MODIFIED_EVENT, model);
  }

  @Override
  public void setUserEnabled(String username, boolean enabled) {
    saveUserSetting(username, Scope.GLOBAL, EXO_IS_ENABLED, "" + enabled);
  }

  @Override
  public boolean isChannelPluginStoredActive(String username, String channelId, String pluginId) {
    SettingValue<?> stored = settingService.getFromStore(USER.id(username), NOTIFICATION_SCOPE, getChannelProperty(channelId));
    List<String> plugins = stored == null || stored.getValue() == null ? getDefaultSettings().getPlugins(channelId)
                                                                       : getArrayListValue(stored.getValue().toString(), new ArrayList<>());
    return plugins.contains(pluginId);
  }

  /**
   * {@inheritDoc}
   * <p>
   * A user who never saved their settings has no list stored for the channel:
   * the one stored then is the list they have by default, without the type, as
   * a stored list replaces the default one whole.
   */
  @Override
  public void disableChannelPlugin(String username, String channelId, String pluginId) {
    // Read before the change, which reads no setting
    List<String> defaultPlugins = getDefaultSettings().getPlugins(channelId);
    settingService.update(USER.id(username), NOTIFICATION_SCOPE, getChannelProperty(channelId), stored -> {
      List<String> plugins = stored == null ? defaultPlugins : getArrayListValue(stored, new ArrayList<>());
      return NotificationUtils.listToString(plugins.stream().filter(plugin -> !pluginId.equals(plugin)).toList(), VALUE_PATTERN);
    });
    broadcastEvent(USER_NOTIFICATION_MODIFIED_EVENT, get(username));
  }

  @Override
  public UserSetting get(String userId) {// NOSONAR
    UserSetting userSettings = getDefaultSettings();
    userSettings.setUserId(userId);
    Boolean recipientEnabled = isRecipientEnabled(userId);
    userSettings.setEnabled(recipientEnabled == null || recipientEnabled);
    userSettings.applyDefaultValues();

    Map<Scope, Map<String, SettingValue<String>>> userNotificationSettings = settingService.getSettingsByContext(USER.id(userId));
    if (userNotificationSettings == null || userNotificationSettings.isEmpty()) {
      return userSettings;
    }

    List<AbstractChannel> allChannels = channelManager.getChannels();
    Map<String, AbstractChannel> channelPluginByName = allChannels.stream()
                                                                  .collect(Collectors.toMap(channel -> getChannelProperty(channel.getId()),
                                                                                            Function.identity()));

    // Global Settings: the stored status, a copy of the identity store's,
    // decides only when the identity store could not be read
    if (recipientEnabled == null
        && userNotificationSettings.containsKey(Scope.GLOBAL)
        && userNotificationSettings.get(Scope.GLOBAL).containsKey(EXO_IS_ENABLED)) {
      SettingValue<String> enabledSetting = userNotificationSettings.get(Scope.GLOBAL).get(EXO_IS_ENABLED);
      boolean isEnabled = enabledSetting != null
          && StringUtils.isNotBlank(enabledSetting.getValue())
          && Boolean.valueOf(enabledSetting.getValue());
      userSettings.setEnabled(isEnabled);
    }

    if (userNotificationSettings.containsKey(NOTIFICATION_SCOPE)) {
      Set<String> channelActives = userSettings.getChannelActives();
      List<String> mutedSpaces = userSettings.getMutedSpaces().stream().map(String::valueOf).toList();

      // Notification settings
      Map<String, SettingValue<String>> notificationSettings = userNotificationSettings.get(NOTIFICATION_SCOPE);
      for (Map.Entry<String, SettingValue<String>> settingValue : notificationSettings.entrySet()) {
        String key = settingValue.getKey();
        String value = settingValue.getValue().getValue();
        if (value == null) {
          continue;
        }
        if (EXO_IS_ACTIVE.equals(key)) {
          userSettings.setChannelActives(NotificationUtils.stringToSet(getValues(value)));
          channelActives.forEach(channelId -> {
            if (!userSettings.getChannelActives().contains(channelId)
                && getUserSetting(userId,
                                  NOTIFICATION_SCOPE,
                                  getChannelProperty(channelId)) == null) {
              userSettings.getChannelActives().add(channelId);
            }
          });
        } else if (EXO_LAST_READ_DATE.equals(key)) {
          try {
            userSettings.setLastReadDate(Long.parseLong(value));
          } catch (NumberFormatException e) {
            LOG.warn("The setting {} of user {} is not a number, the default value is used", key, userId);
          }
        } else if (EXO_DAILY.equals(key) || EXO_WEEKLY.equals(key)) {
          // Settings written by the legacy digest engine, removed in eXIP
          // 7.3.0.22: still present in the database of upgraded platforms,
          // deliberately ignored
          continue;
        } else if (EXO_MUTED_SPACES.equals(key)) {
          userSettings.setMutedSpaces(readMutedSpaces(userId, key, getArrayListValue(value, mutedSpaces)));
        } else if (channelPluginByName.containsKey(key)) {
          AbstractChannel channel = channelPluginByName.get(key);
          userSettings.setChannelPlugins(channel.getId(), getArrayListValue(value, new ArrayList<>()));
        } else if (PropertyManager.isDevelopping()) {
          LOG.warn("A setting was found for user {}, but not considered", userId);
        } else {
          LOG.debug("A setting was found for user {}, but not considered", userId);
        }
      }
    }
    return userSettings;
  }

  @Override
  public void initDefaultSettings(String userName) {
    try {
      fillDefaultSettingsOfUser(userName);
    } catch (Exception e) {
      LOG.error("Failed to init default settings for user " + userName, e);
    }
  }

  @Override
  public void initDefaultSettings(User[] users) {
    for (User user : users) {
      String userName = user.getUserName();
      try {
        fillDefaultSettingsOfUser(userName);
      } catch (Exception e) {
        LOG.error("Failed to init default settings for user " + userName, e);
      }
    }
  }

  @Override
  public UserSetting getDefaultSettings() { // NOSONAR
    String stamp = getDefaultSettingsStamp();
    DefaultSettingsHolder holder = defaultSettings.get();
    if (holder == null || !Objects.equals(stamp, holder.stamp()) || PropertyManager.isDevelopping()) {
      holder = new DefaultSettingsHolder(stamp, buildDefaultSettings());
      defaultSettings.set(holder);
    }
    return holder.setting().clone();
  }

  private UserSetting buildDefaultSettings() {
    UserSetting setting = UserSetting.getInstance();
    for (AbstractChannel channel : channelManager.getChannels()) {
      if (pluginSettingService.isChannelActive(channel.getId())) {
        setting.setChannelActive(channel.getId());
      }
      setting.setChannelDefaultValueActive(channel.getId(), pluginSettingService.getDefaultChannelValue(channel.getId()));
    }
    List<PluginInfo> plugins = pluginSettingService.getAllPlugins();
    for (PluginInfo pluginInfo : plugins) {
      List<String> pluginChannels = pluginSettingService.getPluginChannels(pluginInfo.getType());
      for (String defaultConf : pluginInfo.getDefaultConfig()) {
        // The daily and weekly default configurations belonged to the legacy
        // digest engine, removed in eXIP 7.3.0.22: only instantly counts
        if (UserSetting.FREQUENCY.getFrequecy(defaultConf) == UserSetting.FREQUENCY.INSTANTLY) {
          for (String channelId : pluginChannels) {
            setting.addChannelPlugin(channelId, pluginInfo.getType());
          }
        }
      }
    }
    return setting;
  }

  @Override
  public void saveLastReadDate(String userId, Long time) {
    settingService.set(USER.id(userId), NOTIFICATION_SCOPE, EXO_LAST_READ_DATE, SettingValue.create(time));
  }

  @Override
  public void clearDefaultSetting() {
    this.defaultSettings.set(null);
  }

  /**
   * @return the stamp written on each change of a channel or plugin status,
   *         read through the settings store, thus the same on every node of
   *         the cluster; null when none has been written
   */
  public String getDefaultSettingsStamp() {
    SettingValue<?> stamp = settingService.get(JPAPluginSettingServiceImpl.DEFAULT_SETTINGS_STAMP_CONTEXT,
                                               JPAPluginSettingServiceImpl.DEFAULT_SETTINGS_STAMP_SCOPE,
                                               JPAPluginSettingServiceImpl.DEFAULT_SETTINGS_STAMP_KEY);
    return stamp == null || stamp.getValue() == null ? null : stamp.getValue().toString();
  }

  private String getChannelProperty(String channelId) {
    return NAME_PATTERN.replace("{CHANNELID}", channelId);
  }

  private SettingValue<?> getUserSetting(String userId, Scope scope, String key) {
    return settingService.get(USER.id(userId), scope, key);
  }

  private void saveUserSetting(String userId, Scope scope, String key, String value) {
    settingService.set(USER.id(userId), scope, key, SettingValue.create(value));
  }

  /**
   * Keeps the muted spaces that are numbers and skips the others: the valid
   * ones must survive the next save of the user's settings.
   */
  private List<Long> readMutedSpaces(String userId, String key, List<String> values) {
    List<Long> spaceIds = new ArrayList<>();
    boolean skipped = false;
    for (String spaceId : values) {
      try {
        spaceIds.add(Long.parseLong(spaceId));
      } catch (NumberFormatException e) {
        skipped = true;
      }
    }
    if (skipped) {
      LOG.warn("The setting {} of user {} holds a value that is not a number, it is skipped", key, userId);
    }
    return spaceIds;
  }

  private List<String> getArrayListValue(String value, List<String> defaultValue) {
    if (StringUtils.isNotBlank(value) && !"false".equals(value)) {
      if ("true".equals(value)) {
        value = UserSetting.EMAIL_CHANNEL;
      }
      return NotificationUtils.stringToList(getValues(value));
    }
    return defaultValue;
  }

  private void fillDefaultSettingsOfUser(String username) {
    settingService.save(Context.USER.id(username));
  }

  /**
   * A recipient with no account in the identity store is a guest when its
   * username is a mail address: the address it is notified at
   * ({@link NotificationPluginUtils#getTo(String)}), such as a guest invited
   * to an agenda event by mail address (EXO-61764). The account is looked up
   * whatever its status, so a disabled account whose username is a mail
   * address stays disabled. A removed account whose username is a mail
   * address is read as a guest too: neither the identity store nor these
   * settings keep a trace of it, so only its sender, which knows the
   * recipient's identity, can leave it out.
   *
   * @param userId username of the recipient
   * @return whether the user is enabled in the identity store, or for a
   *         username with no account whether it is a guest; null when the
   *         identity store could not be read
   */
  private Boolean isRecipientEnabled(String userId) {
    try {
      User user = organizationService.getUserHandler().findUserByName(userId, UserStatus.ANY);
      if (user != null) {
        return user.isEnabled();
      }
      return NotificationPluginUtils.isValidEmail(userId);
    } catch (Exception e) {
      LOG.warn("Error getting the status of user {} from the identity store, its stored status is used instead", userId, e);
      return null; // NOSONAR
    }
  }

  private void broadcastEvent(String eventName, UserSetting model) {
    try {
      listenerService.broadcast(eventName, model.getUserId(), model);
    } catch (Exception e) {
      LOG.warn("Error broadcasting modification on User Notification Settings '{}'", model, e);
    }
  }

  private record DefaultSettingsHolder(String stamp, UserSetting setting) {
  }

}
