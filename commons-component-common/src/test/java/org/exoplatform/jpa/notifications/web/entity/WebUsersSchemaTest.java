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
package org.exoplatform.jpa.notifications.web.entity;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.Map;
import java.util.TreeMap;

import javax.naming.InitialContext;
import javax.sql.DataSource;

import org.exoplatform.jpa.BaseTest;

/**
 * Checks the index Liquibase creates to read the web notifications of a member
 * (EXO-94753).
 */
public class WebUsersSchemaTest extends BaseTest {

  private static final String DATASOURCE_NAME = "java:/comp/env/exo-jpa_portal";

  private static final String TABLE_NAME      = "NTF_WEB_NOTIFS_USERS";

  private static final String INDEX_NAME      = "IDX_NTF_WEB_NOTIFS_USERS_01";

  public void testReceiverIndexIsCreated() throws Exception {
    DataSource dataSource = (DataSource) new InitialContext().lookup(DATASOURCE_NAME);
    Map<Short, String> columns = new TreeMap<>();
    try (Connection connection = dataSource.getConnection()) {
      DatabaseMetaData metaData = connection.getMetaData();
      try (ResultSet indexes = metaData.getIndexInfo(null, null, TABLE_NAME, false, false)) {
        while (indexes.next()) {
          if (INDEX_NAME.equalsIgnoreCase(indexes.getString("INDEX_NAME"))) {
            columns.put(indexes.getShort("ORDINAL_POSITION"), indexes.getString("COLUMN_NAME").toUpperCase());
          }
        }
      }
    }
    assertEquals("[RECEIVER, RESET_NUMBER_BADGE]", columns.values().toString());
  }

}
