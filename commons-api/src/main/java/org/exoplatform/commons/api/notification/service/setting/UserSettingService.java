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
package org.exoplatform.commons.api.notification.service.setting;

import org.exoplatform.commons.api.notification.model.UserSetting;
import org.exoplatform.services.organization.User;

public interface UserSettingService {

  String USER_NOTIFICATION_MODIFIED_EVENT = "notifications.userSettingModified";

  /**
   * Saves the notification settings of a user.
   * 
   * @param notificationSetting The notification settings.
   */
  void save(UserSetting notificationSetting);

  /**
   * Gets the notification settings of a user by his remote Id.
   * 
   * @param userId The user's remote Id.
   * @return The notification settings.
   */
  UserSetting get(String userId);

  /**
   * Adds the default settings to a user's node.
   * 
   * @param userId The user's remote Id.
   */
  void initDefaultSettings(String userId);
  
  /**
   * Adds the default settings to a list of users.
   * 
   * @param users The list of users.
   */
  void initDefaultSettings(User[] users);

  /**
   * Returns the default settings of an user
   * @return {@link UserSetting}
   */
  UserSetting getDefaultSettings();

  /**
   * Stores the read time point when user clicks mark all read his/her messages.
   * This value will be using to decide the read status of message.
   *  + If less than the read time point, Read = TRUE
   *  + Else depends on the the status of the message
   * @param userId The user's id
   * @param time The time milliseconds 
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  void saveLastReadDate(String userId, Long time);

  /**
   * Enables user settings
   * 
   * @param username user id
   * @param enabled true/false
   */
  void setUserEnabled(String username, boolean enabled);

  /**
   * Reads whether a user has one notification type on for one channel from the
   * store, never from a cache: {@link #get(String)} may answer, for a while,
   * what the user has changed since on another node of the cluster. It says
   * nothing of the user's status, nor of the channel being on for them.
   *
   * @param username the user
   * @param channelId the channel
   * @param pluginId the notification type
   * @return whether the type is in the user's list for the channel, or in the
   *         default one for a user who has no list stored
   */
  default boolean isChannelPluginStoredActive(String username, String channelId, String pluginId) {
    UserSetting userSetting = get(username);
    return userSetting != null && userSetting.getPlugins(channelId).contains(pluginId);
  }

  /**
   * Turns one notification type off for a user on one channel, and changes
   * nothing else of their settings: unlike {@link #save(UserSetting)}, which
   * writes every channel, it undoes no other change made to them at the same
   * time. It fails with an exception when the change can't be stored. No
   * transaction may be active on the calling thread.
   *
   * @param username the user
   * @param channelId the channel the type is turned off on
   * @param pluginId the notification type
   */
  default void disableChannelPlugin(String username, String channelId, String pluginId) {
    throw new UnsupportedOperationException("This user setting service can't turn one notification type off alone");
  }

  /**
   * Reset computed default setting for users
   */
  default void clearDefaultSetting() {}

}
