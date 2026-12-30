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
package org.exoplatform.commons.notification.impl.jpa.web.dao;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import jakarta.persistence.Tuple;
import jakarta.persistence.TypedQuery;

import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import io.meeds.common.ContainerTransactional;

import org.exoplatform.commons.api.notification.model.PluginKey;
import org.exoplatform.commons.api.notification.model.WebNotificationFilter;
import org.exoplatform.commons.api.persistence.ExoTransactional;
import org.exoplatform.commons.notification.impl.jpa.web.entity.WebUsersEntity;
import org.exoplatform.commons.persistence.impl.GenericDAOJPAImpl;

public class WebUsersDAO extends GenericDAOJPAImpl<WebUsersEntity, Long> {

  private static final String  QUERY_FILTER_FIND_PREFIX  = "NotificationsWebUsersEntity.findFilteredWebNotifs";

  private static final String  QUERY_FILTER_COUNT_PREFIX = "NotificationsWebUsersEntity.countFilteredWebNotifs";

  private static final String  RECEIVER_PARAM            = "receiver";

  private static final String  DATE_PARAM                = "calendar";

  private static final String  PARAM_VALUE               = "paramValue";

  private static final String  PARAM_NAME                = "paramName";

  private static final String  PLUGIN_ID_PARAM           = "pluginId";

  private static final String  IS_ON_POPOVER_PARAM       = "isOnPopover";

  private static final String  USER_ID_PARAM             = "userId";

  private static final String  IS_READ_PARAM             = "isRead";

  private static final String  PLUGIN_IDS_PARAM          = "pluginIds";

  private static final String  LAST_ID_PARAM             = "lastId";

  private static final String  IDS_PARAM                 = "ids";

  private static final String  NOTIFICATION_IDS_PARAM    = "notificationIds";

  private static final int     IDS_SLICE_SIZE            = 1000;

  private Map<String, Boolean> filterNamedQueries        = new HashMap<>();

  @ExoTransactional
  public List<WebUsersEntity> findWebNotifsByFilter(List<String> pluginIds,
                                                    String userId,
                                                    Boolean isOnPopover,
                                                    int offset,
                                                    int limit) {
    TypedQuery<WebUsersEntity> query =
                                     getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findWebNotifsByPluginFilter",
                                                                         WebUsersEntity.class)
                                                       .setParameter(PLUGIN_IDS_PARAM, pluginIds)
                                                       .setParameter(USER_ID_PARAM, userId)
                                                       .setParameter(IS_ON_POPOVER_PARAM, isOnPopover)
                                                       .setFirstResult(offset);
    if (limit >= 0) {
      return query.setMaxResults(limit).getResultList();
    } else {
      return query.getResultList();
    }
  }

  @ExoTransactional
  public List<WebUsersEntity> findNotificationsByTypeAndParams(List<String> pluginIds,
                                                               String paramName,
                                                               String paramValue,
                                                               String receiver,
                                                               int offset,
                                                               int limit) {
    TypedQuery<WebUsersEntity> query =
                                     getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findNotificationsByTypeAndParams",
                                                                         WebUsersEntity.class)
                                                       .setParameter(PLUGIN_IDS_PARAM, pluginIds)
                                                       .setParameter(PARAM_NAME, paramName)
                                                       .setParameter(PARAM_VALUE, paramValue)
                                                       .setParameter(RECEIVER_PARAM, receiver)
                                                       .setFirstResult(offset);
    if (limit >= 0) {
      return query.setMaxResults(limit).getResultList();
    } else {
      return query.getResultList();
    }
  }

  @ExoTransactional
  public List<WebUsersEntity> findWebNotifsByFilter(String userId, int offset, int limit) {
    TypedQuery<WebUsersEntity> query =
                                     getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findWebNotifsByUserFilter",
                                                                         WebUsersEntity.class)
                                                       .setParameter(USER_ID_PARAM, userId)
                                                       .setFirstResult(offset);
    if (limit >= 0) {
      return query.setMaxResults(limit).getResultList();
    } else {
      return query.getResultList();
    }
  }

  @ExoTransactional
  public List<WebUsersEntity> findWebNotifsByFilter(String userId, boolean isOnPopover, int offset, int limit) {
    TypedQuery<WebUsersEntity> query =
                                     getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findWebNotifsByPopoverFilter",
                                                                         WebUsersEntity.class)
                                                       .setParameter(USER_ID_PARAM, userId)
                                                       .setParameter(IS_ON_POPOVER_PARAM, isOnPopover)
                                                       .setFirstResult(offset);
    if (limit >= 0) {
      return query.setMaxResults(limit).getResultList();
    } else {
      return query.getResultList();
    }
  }

  @ExoTransactional
  public List<WebUsersEntity> findWebNotifsOfUserByLastUpdatedDate(String userId, Calendar calendar) {
    return getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findWebNotifsOfUserByLastUpdatedDate",
                                               WebUsersEntity.class)
                             .setParameter(USER_ID_PARAM, userId)
                             .setParameter(DATE_PARAM, calendar)
                             .getResultList();
  }

  @ExoTransactional
  public List<WebUsersEntity> findUnreadNotification(String pluginId, String userId, String paramName, String paramValue) {
    return getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findUnreadNotification", WebUsersEntity.class)
                             .setParameter(PLUGIN_ID_PARAM, pluginId)
                             .setParameter(USER_ID_PARAM, userId)
                             .setParameter(PARAM_NAME, paramName)
                             .setParameter(PARAM_VALUE, paramValue)
                             .getResultList();
  }

  @ExoTransactional
  public void markAllRead(String userId) {
    getEntityManager().createNamedQuery("NotificationsWebUsersEntity.markWebNotifsAsReadByUser")
                      .setParameter(USER_ID_PARAM, userId)
                      .executeUpdate();
  }

  /**
   * @return id, receiver, reset number on badge and notification id of the rows
   *         last updated before the date whose id is above lastId, in id order,
   *         without loading any entity
   */
  public List<Tuple> findWebNotifsToPurge(Calendar date, long lastId, int limit) {
    return getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findWebNotifsToPurge", Tuple.class)
                             .setParameter(DATE_PARAM, date)
                             .setParameter(LAST_ID_PARAM, lastId)
                             .setMaxResults(limit)
                             .getResultList();
  }

  /**
   * @return the given notification ids that a row of a user still names
   */
  public List<Long> findNamedNotificationIds(List<Long> notificationIds) {
    return getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findNamedNotificationIds", Long.class)
                             .setParameter(NOTIFICATION_IDS_PARAM, notificationIds)
                             .getResultList();
  }

  /**
   * Runs in the caller's transaction
   */
  public int deleteByIds(List<Long> ids, Calendar date) {
    return getEntityManager().createNamedQuery("NotificationsWebUsersEntity.deleteByIds")
                             .setParameter(IDS_PARAM, ids)
                             .setParameter(DATE_PARAM, date)
                             .executeUpdate();
  }

  @ExoTransactional
  public int getNumberOnBadge(String userId) {
    TypedQuery<Long> query = getEntityManager().createNamedQuery("NotificationsWebUsersEntity.getNumberOnBadge", Long.class)
                                               .setParameter(USER_ID_PARAM, userId);
    return query.getSingleResult().intValue();
  }

  public Map<String, Integer> countUnreadByPlugin(String userId) {
    TypedQuery<Tuple> query = getEntityManager().createNamedQuery("NotificationsWebUsersEntity.countUnreadByPlugin", Tuple.class)
                                                .setParameter(USER_ID_PARAM, userId);
    List<Tuple> result = query.getResultList();
    if (CollectionUtils.isEmpty(result)) {
      return Collections.emptyMap();
    } else {
      return result.stream().collect(Collectors.toMap(t -> t.get(0, String.class), t -> t.get(1, Long.class).intValue()));
    }
  }

  /**
   * Takes every notification of a user that is still counted out of the badge
   * number, in one statement. Entities already loaded in the persistence context
   * keep their former value.
   *
   * @param userId the receiver of the notifications
   * @return the number of notifications changed
   */
  @ContainerTransactional(atomic = true)
  public int resetNumberOnBadge(String userId) {
    return getEntityManager().createNamedQuery("NotificationsWebUsersEntity.resetNumberOnBadge")
                             .setParameter(USER_ID_PARAM, userId)
                             .executeUpdate();
  }

  /**
   * Same as {@link #resetNumberOnBadge(String)}, limited to the notifications of
   * some plugins.
   *
   * @param pluginIds the plugins of the notifications to reset
   * @param username the receiver of the notifications
   * @return the number of notifications changed
   */
  @ContainerTransactional(atomic = true)
  public int resetNumberOnBadgeByPlugins(List<String> pluginIds, String username) {
    return getEntityManager().createNamedQuery("NotificationsWebUsersEntity.resetNumberOnBadgeByPlugins")
                             .setParameter(USER_ID_PARAM, username)
                             .setParameter(PLUGIN_IDS_PARAM, pluginIds)
                             .executeUpdate();
  }

  /**
   * @param pluginIds the plugins of the notifications
   * @param username the receiver of the notifications
   * @return the ids of the unread notifications of those plugins
   */
  public List<Long> findUnreadIdsByUserAndPlugins(List<String> pluginIds, String username) {
    return getEntityManager().createNamedQuery("NotificationsWebUsersEntity.findUnreadIdsByUserAndPlugins", Long.class)
                             .setParameter(USER_ID_PARAM, username)
                             .setParameter(PLUGIN_IDS_PARAM, pluginIds)
                             .getResultList();
  }

  /**
   * Marks notifications as read and takes them out of the badge number, in one
   * transaction, with one statement for each slice of 1,000. Entities already
   * loaded in the persistence context keep their former values.
   *
   * @param ids the ids of the users' notifications to mark
   */
  @ContainerTransactional(atomic = true)
  public void markAsReadByIds(List<Long> ids) {
    for (int from = 0; from < ids.size(); from += IDS_SLICE_SIZE) {
      getEntityManager().createNamedQuery("NotificationsWebUsersEntity.markWebNotifsAsReadByIds")
                        .setParameter(IDS_PARAM, ids.subList(from, Math.min(from + IDS_SLICE_SIZE, ids.size())))
                        .executeUpdate();
    }
  }

  public List<WebUsersEntity> findWebNotificationsByFilter(WebNotificationFilter filter, int offset, int limit) {
    TypedQuery<WebUsersEntity> query = buildQueryFromFilter(filter, WebUsersEntity.class, false);
    if (offset > 0) {
      query.setFirstResult(offset);
    }
    if (limit > 0) {
      query.setMaxResults(limit);
    }
    List<WebUsersEntity> result = query.getResultList();
    if (CollectionUtils.isEmpty(result)) {
      return Collections.emptyList();
    } else {
      return result;
    }
  }

  public int countWebNotificationsByFilter(WebNotificationFilter filter) {
    TypedQuery<Long> query = buildQueryFromFilter(filter, Long.class, true);
    return query.getSingleResult().intValue();
  }

  private <T> TypedQuery<T> buildQueryFromFilter(WebNotificationFilter filter, Class<T> clazz, boolean count) {
    List<String> suffixes = new ArrayList<>();
    List<String> joins = new ArrayList<>();
    List<String> predicates = new ArrayList<>();
    buildPredicates(filter, suffixes, joins, predicates);

    TypedQuery<T> query;
    String queryName = getQueryFilterName(suffixes, count);
    if (filterNamedQueries.containsKey(queryName)) {
      query = getEntityManager().createNamedQuery(queryName, clazz);
    } else {
      String queryContent = getQueryFilterContent(joins, predicates, count);
      query = getEntityManager().createQuery(queryContent, clazz);
      getEntityManager().getEntityManagerFactory().addNamedQuery(queryName, query);
      filterNamedQueries.put(queryName, true);
    }

    addQueryFilterParameters(filter, query);
    return query;
  }

  private <T> void addQueryFilterParameters(WebNotificationFilter filter, TypedQuery<T> query) { // NOSONAR
    if (StringUtils.isNotBlank(filter.getUserId())) {
      query.setParameter(USER_ID_PARAM, filter.getUserId());
    }
    if (filter.getIsRead() != null) {
      query.setParameter(IS_READ_PARAM, filter.getIsRead());
    }
    if (CollectionUtils.isNotEmpty(filter.getPluginKeys())) {
      query.setParameter(PLUGIN_IDS_PARAM, filter.getPluginKeys().stream().map(PluginKey::getId).toList());
    }
    if (filter.getLimitDay() > 0) {
      Calendar cal = Calendar.getInstance();
      long delayTime = System.currentTimeMillis() - (filter.getLimitDay() * 86400000l);
      cal.setTimeInMillis(delayTime);
      query.setParameter(DATE_PARAM, delayTime);
    }
    if (filter.isOnPopover()) {
      query.setParameter(IS_ON_POPOVER_PARAM, filter.isOnPopover());
    }
    if (filter.getParameter() != null) {
      query.setParameter(PARAM_NAME, filter.getParameter().getKey());
      query.setParameter(PARAM_VALUE, filter.getParameter().getValue());
    }
  }

  private String getQueryFilterName(List<String> suffixes, boolean count) {
    String queryName;
    if (suffixes.isEmpty()) {
      queryName = count ? QUERY_FILTER_COUNT_PREFIX : QUERY_FILTER_FIND_PREFIX;
    } else {
      queryName = (count ? QUERY_FILTER_COUNT_PREFIX : QUERY_FILTER_FIND_PREFIX) + "By" + StringUtils.join(suffixes, "And");
    }
    return queryName;
  }

  private String getQueryFilterContent(List<String> joins, List<String> predicates, boolean count) {
    String querySelect = count ? "SELECT COUNT(u) FROM NotificationsWebUsersEntity u "
                               : "SELECT u FROM NotificationsWebUsersEntity u ";

    String queryContent;
    if (predicates.isEmpty() && joins.isEmpty()) {
      queryContent = querySelect;
    } else {
      queryContent = querySelect;
      if (!joins.isEmpty()) {
        queryContent += " " + StringUtils.join(joins, " ");
      }
      if (!predicates.isEmpty()) {
        queryContent += " WHERE " + StringUtils.join(predicates, " AND ");
      }
    }
    if (!count) {
      queryContent += " ORDER BY u.updateDate DESC ";
    }
    return queryContent;
  }

  private void buildPredicates(WebNotificationFilter filter, List<String> suffixes, List<String> joins, List<String> predicates) { // NOSONAR
    if (filter.getParameter() != null || CollectionUtils.isNotEmpty(filter.getPluginKeys())) {
      if (CollectionUtils.isNotEmpty(filter.getPluginKeys())) {
        joins.add("INNER JOIN u.webNotification w ON w.type IN (:" + PLUGIN_IDS_PARAM + ")");
        suffixes.add("PluginKeys");
      } else {
        joins.add("INNER JOIN u.webNotification w");
      }
      if (filter.getParameter() != null) {
        suffixes.add("Parameter");
        joins.add("INNER JOIN w.parameters p ON p.name = :" + PARAM_NAME + " AND p.value = :" + PARAM_VALUE);
      }
    }

    if (StringUtils.isNotBlank(filter.getUserId())) {
      suffixes.add("UserId");
      predicates.add("u.receiver = :" + USER_ID_PARAM);
    }
    if (filter.getIsRead() != null) {
      suffixes.add("IsRead");
      predicates.add("u.read = :" + IS_READ_PARAM);
    }
    if (filter.getLimitDay() > 0) {
      suffixes.add("LimitDay");
      predicates.add("u.updateDate < " + DATE_PARAM);
    }
    if (filter.isOnPopover()) {
      suffixes.add("IsOnPopover");
      predicates.add("u.showPopover = :" + IS_ON_POPOVER_PARAM);
    }
  }

}
