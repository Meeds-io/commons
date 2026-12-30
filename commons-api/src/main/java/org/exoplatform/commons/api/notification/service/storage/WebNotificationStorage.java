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
package org.exoplatform.commons.api.notification.service.storage;

import java.util.List;
import java.util.Map;

import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.model.WebNotificationFilter;

public interface WebNotificationStorage {

  static final String      NOTIFICATION_WEB_SAVED_EVENT    = "notification.web.saved";

  /**
   * Raised for a new web notification only, after
   * {@link #NOTIFICATION_WEB_SAVED_EVENT}. The source is the notification id and
   * the data is the username of its recipient, so a listener that serves only
   * some users can tell them apart without reading the notification. It can be
   * raised before the notification is committed.
   */
  static final String      NOTIFICATION_WEB_CREATED_EVENT  = "notification.web.created";

  static final String      NOTIFICATION_WEB_DELETED_EVENT  = "notification.web.deleted";

  static final String      NOTIFICATION_WEB_READ_EVENT     = "notification.web.read";

  static final String      NOTIFICATION_WEB_READ_ALL_EVENT = "notification.web.readAll";

  /**
   * Raised whenever a user's badge counter may have changed, whatever the
   * operation that caused it: a notification saved, updated, removed, all of
   * them marked read, or the counter reset when the user opens the notification
   * drawer.
   * <p>
   * Unlike the events above, which carry a <em>notification</em> id, this one
   * carries the <strong>username</strong> as source — which is what a consumer
   * displaying that counter somewhere else needs.
   * <p>
   * <strong>Freshness is eventual, not immediate.</strong> The event is raised
   * from the storage, before the caching decorator invalidates the counter and,
   * for several operations, before the change is committed, so a listener
   * re-reading {@code getNumberOnBadge} straight away may still get the
   * pre-change value. {@link #saveAll(List)} raises the events of the whole page
   * before any of their counters is invalidated. Consumers are expected to be
   * asynchronous and to bound their own staleness — the Application Center
   * badge, for instance, re-reads through its REST endpoint and falls back on
   * its cache TTL. Do not rely on this event as a happens-after barrier for the
   * cached counter.
   */
  static final String      NOTIFICATION_WEB_BADGE_UPDATED_EVENT = "notification.web.badgeUpdated";

  /**
   * Creates the new notification message to the specified user.
   * The userId gets from the notification#getTo().
   * 
   * @param notification the notification
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  void save(NotificationInfo notification);

  /**
   * Creates or updates several notification messages, each as
   * {@link #save(NotificationInfo)} does for one.
   *
   * @param notifications the notifications, each naming its receiver in
   *          notification#getTo()
   */
  default void saveAll(List<NotificationInfo> notifications) {
    notifications.forEach(this::save);
  }
  
  /**
   * Update an existing notification message.
   * 
   * @param notification the notification
   * @param moveTop After updating, MUST move the notification to top of list
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  void update(NotificationInfo notification, boolean moveTop);

  /**
   * Update an existing notification notification parameters
   * 
   * @param notificationId the Notification Id
   * @param ownerParameters parameters to save
   */
  default void updateNotificationParameters(String notificationId, Map<String, String> ownerParameters) {
    throw new UnsupportedOperationException();
  }

  /**
   * Marks the notification to be read by the userId
   * 
   * @param notificationId the Notification Id
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  void markRead(String notificationId);

  /**
   * Marks all notifications what belong to the user to be read.
   * 
   * 
   * @param userId the userId
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  void markAllRead(String userId);

  void markAllRead(List<String> plugins, String username);

  /**
   * Updates the notification's popover status to be FALSE value
   * However it's still showing on View All page.
   * 
   * @param notificationId the Notification Id
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  void hidePopover(String notificationId);

  /**
   * Gets the notification list by the given filter.
   * 
   * The filter consist of these criteria:
   * + UserId
   * + isPopover TRUE/FALSE
   * + Read TRUE/FALSE
   * 
   * @param filter the filter condition
   * @param offset
   * @param limit
   * @return The notification list matched the given filter
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  List<NotificationInfo> get(WebNotificationFilter filter, int offset, int limit);

  /**
   * Gets the notification by the Id
   * 
   * @param notificationId
   * @return the Notification matched the given Id
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  NotificationInfo get(String notificationId);
  
  /**
   * Removes the notification by given Id
   * 
   * @param notificationId the Id of the notification
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  boolean remove(String notificationId);

  /**
   * Remove the NotificationInfo live after X days
   * 
   * @param userId 
   * @param seconds 
   * @return Returns TRUE if removing successfully Otherwise FALSE
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  boolean remove(String userId, long seconds);
  
  /**
   * Gets the notification by the given conditions
   * @param pluginId
   * @param activityId
   * @param owner
   * @return
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  NotificationInfo getUnreadNotification(String pluginId, String activityId, String owner);

  /**
   * Gets the number on the badge by the specified user 
   * 
   * @param userId the userId
   * @return
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  int getNumberOnBadge(String userId);

  Map<String, Integer> countUnreadByPlugin(String userId);

  /**
   * Reset the number on badge of the specified user
   *  
   * @param userId the userId
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  void resetNumberOnBadge(String userId);

  void resetNumberOnBadge(List<String> plugins, String username);

  /**
   * Removes the web notifications of users last updated more than the given
   * number of seconds ago, with the notifications that no remaining user's row
   * names. A failure stops the removal, the rows already removed staying
   * removed.
   * 
   * @param seconds age in seconds above which a user's notification is removed
   * @return true when at least one user's notification was removed, a removal
   *         stopped by a failure included
   * @LevelAPI Platform
   * @since PLF 4.2
   */
  boolean remove(long seconds);

}
