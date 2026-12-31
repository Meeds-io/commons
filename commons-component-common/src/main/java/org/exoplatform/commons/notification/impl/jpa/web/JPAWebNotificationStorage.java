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
package org.exoplatform.commons.notification.impl.jpa.web;

import java.util.*;
import java.util.stream.Collectors;

import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import io.meeds.common.ContainerTransactional;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;

import org.exoplatform.commons.api.notification.NotificationMessageUtils;
import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.model.PluginKey;
import org.exoplatform.commons.api.notification.model.WebNotificationFilter;
import org.exoplatform.commons.api.notification.service.setting.UserSettingService;
import org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage;
import org.exoplatform.commons.api.persistence.ExoTransactional;
import org.exoplatform.commons.notification.impl.jpa.web.dao.WebNotifDAO;
import org.exoplatform.commons.notification.impl.jpa.web.dao.WebParamsDAO;
import org.exoplatform.commons.notification.impl.jpa.web.dao.WebUsersDAO;
import org.exoplatform.commons.notification.impl.jpa.web.entity.WebNotifEntity;
import org.exoplatform.commons.notification.impl.jpa.web.entity.WebParamsEntity;
import org.exoplatform.commons.notification.impl.jpa.web.entity.WebUsersEntity;
import org.exoplatform.commons.persistence.impl.EntityManagerHolder;
import org.exoplatform.container.component.RequestLifeCycle;
import org.exoplatform.services.listener.ListenerService;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;

public class JPAWebNotificationStorage implements WebNotificationStorage {

  private static final Log         LOG              = ExoLogger.getLogger(JPAWebNotificationStorage.class);

  private static final int         PURGE_BATCH_SIZE = 500;

  private static final int         PURGE_LOG_GROUPS = 10;

  private final UserSettingService userSettingService;

  private WebNotifDAO              webNotifDAO;

  private WebParamsDAO             webParamsDAO;

  private WebUsersDAO              webUsersDAO;

  private ListenerService          listenerService;

  public JPAWebNotificationStorage(WebNotifDAO webNotifDAO,
                                   WebParamsDAO webParamsDAO,
                                   WebUsersDAO webUsersDAO,
                                   UserSettingService userSettingService,
                                   ListenerService listenerService) {
    this.userSettingService = userSettingService;
    this.webNotifDAO = webNotifDAO;
    this.webParamsDAO = webParamsDAO;
    this.webUsersDAO = webUsersDAO;
    this.listenerService = listenerService;
  }

  @Override
  @ExoTransactional
  public void save(NotificationInfo notification) {
    save(notification, false);
  }

  /**
   * {@inheritDoc}
   * <p>
   * The notifications are written in one transaction, all or none, and the
   * events of each are raised once it is committed, in the order of the list.
   * On a thread that is already in a transaction, they are raised before its
   * commit, as {@link #save(NotificationInfo)} raises them, and a failure marks
   * that transaction rollback-only. After a failure, the notifications keep the
   * ids they were given with.
   */
  @Override
  public void saveAll(List<NotificationInfo> notifications) {
    List<String> givenIds = notifications.stream().map(NotificationInfo::getId).toList();
    List<Boolean> created;
    try {
      created = writeAll(notifications);
    } catch (RuntimeException e) {
      // A new id would name a row that isn't there
      for (int i = 0; i < givenIds.size(); i++) {
        notifications.get(i).setId(givenIds.get(i));
      }
      throw e;
    }
    for (int i = 0; i < created.size(); i++) {
      announceSaved(notifications.get(i), created.get(i));
    }
  }

  @Override
  @ExoTransactional
  public List<NotificationInfo> get(WebNotificationFilter filter, int offset, int limit) {
    return webUsersDAO.findWebNotificationsByFilter(filter, offset, limit).stream().map(n -> {
      try {
        return this.convertWebNotifEntityToNotificationInfo(n);
      } catch (Exception e) {
        LOG.warn("Error while converting Web Notification Entity {} to DTO", n, e);
        return null;
      }
    }).filter(Objects::nonNull).toList();
  }

  @Override
  @ExoTransactional
  public NotificationInfo get(String id) {
    if (StringUtils.isBlank(id) || id.startsWith(NotificationInfo.PREFIX_ID)) {
      return null;
    }
    WebUsersEntity webUsersEntity = getWebNotification(parseNotificationId(id));
    if (webUsersEntity != null) {
      return convertWebNotifEntityToNotificationInfo(webUsersEntity);
    }
    return null;
  }

  @Override
  @ExoTransactional
  public boolean remove(String notificationId) {
    WebUsersEntity webUsersEntity = getWebNotification(parseNotificationId(notificationId));
    if (webUsersEntity != null) {
      webUsersDAO.delete(webUsersEntity);
      listenerService.broadcast(NOTIFICATION_WEB_DELETED_EVENT, notificationId, null);
      broadcastBadgeUpdated(webUsersEntity.getReceiver());
      return true;
    }
    return false;
  }

  @Override
  @ContainerTransactional
  public boolean remove(long seconds) {
    Calendar cal = Calendar.getInstance();
    cal.setTimeInMillis(System.currentTimeMillis() - (seconds * 1000));
    Set<String> badgeReceivers = new LinkedHashSet<>();
    int deletedCount = 0;
    int groups = 0;
    long lastId = 0;
    try {
      List<Tuple> rows;
      do {
        rows = webUsersDAO.findWebNotifsToPurge(cal, lastId, PURGE_BATCH_SIZE);
        if (rows.isEmpty()) {
          break;
        }
        // The next group starts after this one, so that no group reads again
        // the rows already read
        lastId = rows.get(rows.size() - 1).get(0, Long.class);
        int deletedRows = deleteWebNotifications(rows, cal);
        // Releases the persistence context, the group being committed
        RequestLifeCycle.restartTransaction();
        if (deletedRows > 0) {
          deletedCount += deletedRows;
          for (Tuple row : rows) {
            listenerService.broadcast(NOTIFICATION_WEB_DELETED_EVENT, String.valueOf(row.get(3, Long.class)), null);
            if (Boolean.FALSE.equals(row.get(2, Boolean.class))) {
              badgeReceivers.add(row.get(1, String.class));
            }
          }
        }
        if (++groups % PURGE_LOG_GROUPS == 0) {
          LOG.info("Deleted {} web notifications of users so far", deletedCount);
        }
      } while (rows.size() == PURGE_BATCH_SIZE);
    } catch (Exception e) {
      LOG.error("Error while deleting old web notifications of users, {} deleted before the error."
          + " The next run starts again from the oldest ones.",
                deletedCount,
                e);
    } finally {
      // Once per receiver for the whole run, a failure included: the groups
      // committed before it have changed their counters
      badgeReceivers.forEach(this::broadcastBadgeUpdated);
    }
    LOG.info("Deleted {} web notifications of users", deletedCount);
    return deletedCount > 0;
  }

  @Override
  @ExoTransactional
  public boolean remove(String userId, long seconds) {
    Calendar calendar = Calendar.getInstance();
    long timeInMilliseconds = calendar.getTimeInMillis() - seconds * 1000;
    calendar.setTimeInMillis(timeInMilliseconds);

    boolean removed = false;
    try {
      for (WebUsersEntity webUsersEntity : webUsersDAO.findWebNotifsOfUserByLastUpdatedDate(userId, calendar)) {
        try {
          webUsersDAO.delete(webUsersEntity);
          removed = true;
        } catch (Exception e) {
          LOG.error("Failed to remove notification with id '" + webUsersEntity.getId() + "' for the user id: " + userId, e);
          return false;
        }
      }
    } finally {
      // Once for the whole batch rather than per deleted notification, and in a
      // finally because a failure midway still leaves the earlier deletions —
      // and therefore a changed counter — behind
      if (removed) {
        broadcastBadgeUpdated(userId);
      }
    }
    return removed;
  }

  @Override
  @ExoTransactional
  public void markRead(String notificationId) {
    long notifIdLong = parseNotificationId(notificationId);
    WebUsersEntity webUsersEntity = webUsersDAO.find(notifIdLong);
    if (webUsersEntity != null) {
      webUsersEntity.setRead(true);
      webUsersEntity.setResetNumberOnBadge(true);
      webUsersEntity = webUsersDAO.update(webUsersEntity);
      listenerService.broadcast(NOTIFICATION_WEB_READ_EVENT, notificationId, null);

      // FIXME: Start:: Delete when all Web notifs migrated to use Vue based
      // templates
      NotificationInfo notification = get(notificationId);
      Map<String, String> ownerParameters = notification.getOwnerParameter();
      ownerParameters.put(NotificationMessageUtils.READ_PORPERTY.getKey(), String.valueOf(webUsersEntity.isRead()));
      updateNotificationParameters(webUsersEntity.getNotification(), ownerParameters);
      // FIXME: End
      // Resetting the badge flag above changes the counted number, exactly as
      // hidePopover does
      broadcastBadgeUpdated(webUsersEntity.getReceiver());
    }
  }

  @Override
  @ExoTransactional
  public void hidePopover(String notificationId) {
    WebUsersEntity webUsersEntity = webUsersDAO.find(parseNotificationId(notificationId));
    if (webUsersEntity != null) {
      webUsersEntity.setShowPopover(false);
      webUsersEntity.setRead(true);
      webUsersEntity.setResetNumberOnBadge(true);
      webUsersEntity = webUsersDAO.update(webUsersEntity);

      // FIXME: Start:: Delete when all Web notifs migrated to use Vue based
      // templates
      NotificationInfo notification = get(notificationId);
      Map<String, String> ownerParameters = notification.getOwnerParameter();
      ownerParameters.put(NotificationMessageUtils.READ_PORPERTY.getKey(), String.valueOf(webUsersEntity.isRead()));
      ownerParameters.put(NotificationMessageUtils.SHOW_POPOVER_PROPERTY.getKey(),
                          String.valueOf(webUsersEntity.isShowPopover()));
      updateNotificationParameters(webUsersEntity.getNotification(), ownerParameters);
      // FIXME: End
      broadcastBadgeUpdated(webUsersEntity.getReceiver());
    }
  }

  @Override
  @ExoTransactional
  public void markAllRead(String username) {
    webUsersDAO.markAllRead(username);
    userSettingService.saveLastReadDate(username, System.currentTimeMillis());
    listenerService.broadcast(NOTIFICATION_WEB_READ_ALL_EVENT, username, null);
    broadcastBadgeUpdated(username);
  }

  @Override
  public void markAllRead(List<String> plugins, String username) {
    List<Long> unreadIds = webUsersDAO.findUnreadIdsByUserAndPlugins(plugins, username);
    if (CollectionUtils.isNotEmpty(unreadIds)) {
      webUsersDAO.markAsReadByIds(unreadIds);
      unreadIds.forEach(id -> listenerService.broadcast(NOTIFICATION_WEB_READ_EVENT, String.valueOf(id), null));
      broadcastBadgeUpdated(username);
    }
  }

  @Override
  @ExoTransactional
  public NotificationInfo getUnreadNotification(String pluginId, String activityId, String userId) {
    List<WebUsersEntity> list = webUsersDAO.findUnreadNotification(pluginId, userId, "activityId", activityId);

    if (!list.isEmpty()) {
      WebUsersEntity webUsersNotification = list.get(0);
      return convertWebNotifEntityToNotificationInfo(webUsersNotification);
    }
    return null;
  }

  @Override
  @ExoTransactional
  public void update(NotificationInfo notification, boolean moveTop) {
    // if moveTop == true, the number on badge will increase
    // else the number on badge will not increase
    save(notification, moveTop);
  }

  @Override
  public void updateNotificationParameters(String notificationId, Map<String, String> ownerParameters) {
    WebUsersEntity webUsersEntity = webUsersDAO.find(parseNotificationId(notificationId));
    if (webUsersEntity != null) {
      updateNotificationParameters(webUsersEntity.getNotification(), ownerParameters);
    }
  }

  @Override
  @ExoTransactional
  public int getNumberOnBadge(String userId) {
    return webUsersDAO.getNumberOnBadge(userId);
  }

  @Override
  public Map<String, Integer> countUnreadByPlugin(String userId) {
    return webUsersDAO.countUnreadByPlugin(userId);
  }

  @Override
  public void resetNumberOnBadge(String userId) {
    if (webUsersDAO.resetNumberOnBadge(userId) > 0) {
      broadcastBadgeUpdated(userId);
    }
  }

  @Override
  public void resetNumberOnBadge(List<String> plugins, String username) {
    if (webUsersDAO.resetNumberOnBadgeByPlugins(plugins, username) > 0) {
      broadcastBadgeUpdated(username);
    }
  }

  private void save(NotificationInfo notification, boolean moveTop) {
    announceSaved(notification, write(notification, moveTop));
  }

  /**
   * Writes notifications in one transaction, all or none.
   *
   * @return for each notification, whether it is a new one
   */
  @ContainerTransactional(atomic = true)
  private List<Boolean> writeAll(List<NotificationInfo> notifications) {
    return notifications.stream().map(notification -> write(notification, notification.isUpdate())).toList();
  }

  /**
   * Creates the notification message to the specified user, without announcing
   * it.
   *
   * @param notification The notification to save
   * @param moveTop The status to update count on Popover or not
   * @return true when it is a new notification
   */
  private boolean write(NotificationInfo notification, boolean moveTop) {
    WebUsersEntity webUsersEntity = null;
    if (notification.getId() != null && !notification.getId().startsWith(NotificationInfo.PREFIX_ID)) {
      webUsersEntity = webUsersDAO.find(Long.parseLong(notification.getId()));
    }
    boolean isNew = webUsersEntity == null;
    WebNotifEntity webNotifEntity = null;
    if (isNew) {
      webNotifEntity = new WebNotifEntity();
      webUsersEntity = new WebUsersEntity();
    } else {
      webNotifEntity = webUsersEntity.getNotification();
    }
    // fill WebNotifEntity with data from notification
    webNotifEntity.setType(notification.getKey().getId());
    webNotifEntity.setText(notification.getTitle());
    webNotifEntity.setSender(notification.getFrom());
    if (webNotifEntity.getCreationDate() == null) {
      webNotifEntity.setCreationDate(Calendar.getInstance());
    }
    if (isNew) {
      webNotifEntity = webNotifDAO.create(webNotifEntity);
    } else {
      webNotifEntity = webNotifDAO.update(webNotifEntity);
    }

    Map<String, String> ownerParameters = notification.getOwnerParameter();
    if (!isNew) {
      updateNotificationParameters(webNotifEntity, ownerParameters);
    }

    // fill WebUsersEntity with data from notification
    webUsersEntity.setReceiver(notification.getTo());
    Calendar calendar = Calendar.getInstance();
    if (moveTop) {
      webUsersEntity.setUpdateDate(calendar);
    } else if (notification.getLastModifiedDate() > 0) {
      calendar.setTimeInMillis(notification.getLastModifiedDate());
      webUsersEntity.setUpdateDate(calendar);
    } else {
      webUsersEntity.setUpdateDate(webNotifEntity.getCreationDate());
    }

    webUsersEntity.setResetNumberOnBadge(notification.isResetOnBadge());
    // FIXME: Start:: Delete when all Web notifs migrated to use Vue based
    // templates
    if (ownerParameters != null && ownerParameters.containsKey(NotificationMessageUtils.READ_PORPERTY.getKey())) {
      webUsersEntity.setRead(Boolean.parseBoolean(ownerParameters.get(NotificationMessageUtils.READ_PORPERTY.getKey())
                                                                 .toLowerCase()));
    } else {
      webUsersEntity.setRead(notification.isRead());
    }
    if (ownerParameters != null && ownerParameters.containsKey(NotificationMessageUtils.SHOW_POPOVER_PROPERTY.getKey())) {
      webUsersEntity.setShowPopover(Boolean.parseBoolean(ownerParameters.get(NotificationMessageUtils.SHOW_POPOVER_PROPERTY.getKey())
                                                                        .toLowerCase()));
    } else {
      webUsersEntity.setShowPopover(notification.isOnPopOver());
    }
    // FIXME: End

    webUsersEntity.setNotification(webNotifEntity);
    if (isNew) {
      webUsersEntity = webUsersDAO.create(webUsersEntity);
      notification.setId(String.valueOf(webUsersEntity.getId()));
      insertParameters(webUsersEntity, ownerParameters);
    } else {
      webUsersDAO.update(webUsersEntity);
    }
    return isNew;
  }

  private void announceSaved(NotificationInfo notification, boolean isNew) {
    listenerService.broadcast(NOTIFICATION_WEB_SAVED_EVENT, notification.getId(), isNew);
    if (isNew) {
      listenerService.broadcast(NOTIFICATION_WEB_CREATED_EVENT, notification.getId(), notification.getTo());
    }
    // save, update and saveAll all announce here: the badge event is raised once
    // for each notification
    broadcastBadgeUpdated(notification.getTo());
  }

  /**
   * Announces that a user's notification badge counter may have changed.
   * <p>
   * Centralized on purpose: the counter is altered by a handful of unrelated
   * operations — a notification saved or updated, one removed, a whole batch
   * purged, all of them marked read, the popover hidden, or the counter reset
   * when the user opens the drawer — and every one of them must raise the same
   * event. Consumers displaying that counter elsewhere, such as the Application
   * Center badge on the notification centre tile, then need to know about one
   * event rather than about each operation.
   * <p>
   * Kept out of {@code WebNotificationService}: several services call this
   * storage directly rather than going through it, so the service layer is not
   * an exhaustive interception point.
   *
   * @param username the user whose counter changed, ignored when blank
   */
  private void broadcastBadgeUpdated(String username) {
    if (StringUtils.isBlank(username)) {
      return;
    }
    listenerService.broadcast(NOTIFICATION_WEB_BADGE_UPDATED_EVENT, username, null);
  }

  /**
   * Writes the parameters of a new notification with one statement, where one
   * entity each would send one statement each. Their rows don't join the
   * persistence context: the user row and the notification, whose collection
   * lacks them, leave it, so that a later read loads them from the database. On
   * failure the transaction is marked rollback-only: the notification isn't
   * committed without its parameters.
   */
  private void insertParameters(WebUsersEntity webUsersEntity, Map<String, String> ownerParameters) {
    if (ownerParameters == null || ownerParameters.isEmpty()) {
      return;
    }
    WebNotifEntity webNotifEntity = webUsersEntity.getNotification();
    EntityManager entityManager = EntityManagerHolder.get();
    try {
      // Inserts the notification row, which the parameters refer to
      entityManager.flush();
      webParamsDAO.insertAll(webNotifEntity.getId(), ownerParameters);
    } catch (RuntimeException e) {
      entityManager.getTransaction().setRollbackOnly();
      throw e;
    }
    entityManager.detach(webUsersEntity);
    entityManager.detach(webNotifEntity);
  }

  private void updateNotificationParameters(WebNotifEntity webNotifEntity, Map<String, String> ownerParameters) {
    Set<WebParamsEntity> parameters = webNotifEntity.getParameters();
    if (ownerParameters != null && !ownerParameters.isEmpty()) {
      for (String propertyName : ownerParameters.keySet()) {
        // fill WebParamsEntity with data from notification
        WebParamsEntity webParamsEntity = null;
        boolean isParamNew = true;
        for (WebParamsEntity webParamsEntityTmp : parameters) {
          if (webParamsEntityTmp.getName().equals(propertyName)) {
            webParamsEntity = webParamsEntityTmp;
            isParamNew = false;
            break;
          }
        }
        if (webParamsEntity == null) {
          webParamsEntity = new WebParamsEntity();
        }
        webParamsEntity.setName(propertyName);
        webParamsEntity.setValue(ownerParameters.get(propertyName));
        webParamsEntity.setNotification(webNotifEntity);
        if (isParamNew) {
          webParamsDAO.create(webParamsEntity);
        } else {
          webParamsDAO.update(webParamsEntity);
        }
      }
    }
  }

  /**
   * Deletes the given rows of users still older than the date, then the
   * parameters and the notifications that no remaining row names, in one
   * transaction rolled back on failure
   *
   * @param rows id, receiver, reset number on badge and notification id of the
   *          rows of users to delete
   * @param date a row updated on or after it since it was read is kept
   * @return number of rows of users deleted
   */
  @ContainerTransactional(atomic = true)
  private int deleteWebNotifications(List<Tuple> rows, Calendar date) {
    int deletedRows = webUsersDAO.deleteByIds(rows.stream().map(row -> row.get(0, Long.class)).toList(), date);
    List<Long> notificationIds = rows.stream().map(row -> row.get(3, Long.class)).distinct().toList();
    Set<Long> namedIds = new HashSet<>(webUsersDAO.findNamedNotificationIds(notificationIds));
    List<Long> orphanIds = notificationIds.stream().filter(id -> !namedIds.contains(id)).toList();
    if (!orphanIds.isEmpty()) {
      webParamsDAO.deleteByNotificationIds(orphanIds);
      webNotifDAO.deleteByIds(orphanIds);
    }
    return deletedRows;
  }

  private long parseNotificationId(String notificationId) {
    return Long.parseLong(notificationId);
  }

  @ExoTransactional
  private WebUsersEntity getWebNotification(Long notificationId) {
    return webUsersDAO.find(notificationId);
  }

  /**
   * Convert user web notification entity to notification DTO
   * 
   * @param webUsersEntity user web notification
   * @return notification DTO
   */
  public NotificationInfo convertWebNotifEntityToNotificationInfo(WebUsersEntity webUsersEntity) {
    NotificationInfo notificationInfo = new NotificationInfo();
    WebNotifEntity notification = webUsersEntity.getNotification();

    notificationInfo.setLastModifiedDate(webUsersEntity.getUpdateDate());

    Set<WebParamsEntity> parameters = notification.getParameters();
    Map<String, String> ownerParameters =
                                        parameters.stream()
                                                  .collect(Collectors.toMap(WebParamsEntity::getName,
                                                                            value -> value.getValue() == null ? ""
                                                                                                              : value.getValue(),
                                                                            (v1, v2) -> v2));
    // FIXME: Start:: Delete when all Web notifs migrated to use Vue based
    // templates
    ownerParameters = new HashMap<>(ownerParameters);
    ownerParameters.put(NotificationMessageUtils.READ_PORPERTY.getKey(), String.valueOf(webUsersEntity.isRead()));
    ownerParameters.put(NotificationMessageUtils.SHOW_POPOVER_PROPERTY.getKey(), String.valueOf(webUsersEntity.isShowPopover()));
    // FIXME: End
    notificationInfo.setOwnerParameter(ownerParameters);
    notificationInfo.key(new PluginKey(notification.getType()));
    notificationInfo.setTitle(notification.getText());
    notificationInfo.setFrom(notification.getSender());
    notificationInfo.to(webUsersEntity.getReceiver());
    notificationInfo.setRead(webUsersEntity.isRead());
    notificationInfo.setOnPopOver(webUsersEntity.isShowPopover());
    notificationInfo.setResetOnBadge(webUsersEntity.isResetNumberOnBadge());
    notificationInfo.setDateCreated(notification.getCreationDate());
    notificationInfo.setId(String.valueOf(webUsersEntity.getId()));
    return notificationInfo;
  }
}
