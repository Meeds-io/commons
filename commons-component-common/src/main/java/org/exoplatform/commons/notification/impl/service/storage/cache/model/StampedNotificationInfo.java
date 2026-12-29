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
package org.exoplatform.commons.notification.impl.service.storage.cache.model;

import org.exoplatform.commons.api.notification.model.NotificationInfo;

/**
 * A web notification as the cache holds it, with the stamp its recipient had before the store was read. It stays a
 * {@link NotificationInfo}, the type of that cache's values for everything that reads or selects them.
 */
public class StampedNotificationInfo extends NotificationInfo {

  private static final long serialVersionUID = 3364950872116540263L;

  private final String      stamp;

  /**
   * @param notification the notification, whose content this one shares
   * @param stamp the stamp, null when the recipient was not known before the store was read
   */
  public StampedNotificationInfo(NotificationInfo notification, String stamp) {
    super(notification.getId(),
          notification.getKey(),
          notification.getFrom(),
          notification.getTo(),
          notification.getOrder(),
          notification.getOwnerParameter(),
          notification.getSendToUserIds(),
          notification.getExcludedUsersIds(),
          notification.getSendToDaily(),
          notification.getSendToWeekly(),
          notification.getLastModifiedDate(),
          notification.getTitle(),
          notification.getChannelKey(),
          notification.getDateCreated(),
          notification.isOnPopOver(),
          notification.isRead(),
          notification.isResetOnBadge(),
          notification.isUpdate(),
          // Read from the owner parameters when it is asked for
          0,
          notification.isMutable(),
          notification.isSpaceMuted());
    this.stamp = stamp;
  }

  public String getStamp() {
    return stamp;
  }

}
