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

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.hibernate.dialect.Dialect;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.query.NativeQuery;

import org.exoplatform.commons.notification.impl.jpa.web.entity.WebParamsEntity;
import org.exoplatform.commons.persistence.impl.GenericDAOJPAImpl;

public class WebParamsDAO extends GenericDAOJPAImpl<WebParamsEntity, Long> {

  private static final String SEQUENCE_NAME = "SEQ_NTF_WEB_PARAMS";

  /**
   * Deletes the parameters of the notifications, in the caller's transaction,
   * without loading them
   */
  public int deleteByNotificationIds(List<Long> notificationIds) {
    return getEntityManager().createNamedQuery("NotificationsWebParamsEntity.deleteByNotificationIds")
                             .setParameter("notificationIds", notificationIds)
                             .executeUpdate();
  }

  /**
   * Writes the parameters of a new notification with one statement, in the
   * caller's transaction. The notification row they refer to has to be in the
   * database already. The rows don't join the persistence context.
   *
   * @param webNotificationId id of the notification
   * @param parameters names and values of the parameters, at least one
   */
  public void insertAll(long webNotificationId, Map<String, String> parameters) {
    NativeQuery<?> query = getEntityManager().createNativeQuery(insertSql(getHibernateDialect(), parameters.size()))
                                             .unwrap(NativeQuery.class);
    int position = 1;
    for (Map.Entry<String, String> parameter : parameters.entrySet()) {
      query.setParameter(position++, webNotificationId, Long.class);
      query.setParameter(position++, parameter.getKey(), String.class);
      // The type is given so that a null value can be bound
      query.setParameter(position++, parameter.getValue(), String.class);
    }
    query.executeUpdate();
  }

  /**
   * Builds the INSERT of several parameter rows. The mapping is that of
   * {@link WebParamsEntity}: the id is left to the column where the entity's
   * generator uses an identity, and taken from its sequence elsewhere.
   */
  static String insertSql(Dialect dialect, int rows) {
    String columns = "WEB_NOTIF_ID, PARAM_NAME, PARAM_VALUE";
    String values = "?, ?, ?";
    if (!(dialect instanceof MySQLDialect)) {
      columns = "WEB_NOTIF_PARAMS_ID, " + columns;
      values = dialect.getSequenceSupport().getSelectSequenceNextValString(SEQUENCE_NAME) + ", " + values;
    }
    return "INSERT INTO NTF_WEB_NOTIFS_PARAMS (" + columns + ") VALUES "
        + String.join(", ", Collections.nCopies(rows, "(" + values + ")"));
  }
}
