/**
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2020 - 2026 Meeds Association contact@meeds.io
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

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.hibernate.dialect.HSQLDialect;
import org.hibernate.dialect.MySQLDialect;
import org.hibernate.dialect.PostgreSQLDialect;
import org.junit.jupiter.api.Test;

/**
 * The MySQL and PostgreSQL statements are compared as text here, and only the
 * HSQLDB one is run by the tests: a change to them has to be run on those
 * databases.
 */
public class WebParamsInsertSqlTest {

  @Test
  public void testTheIdIsLeftToTheColumnWhereTheEntityUsesAnIdentity() {
    String expected = "INSERT INTO NTF_WEB_NOTIFS_PARAMS (WEB_NOTIF_ID, PARAM_NAME, PARAM_VALUE)"
        + " VALUES (?, ?, ?), (?, ?, ?)";

    assertEquals(expected, WebParamsDAO.insertSql(new MySQLDialect(), 2));
  }

  @Test
  public void testEachRowTakesItsIdFromTheSequenceElsewhere() {
    String columns = "INSERT INTO NTF_WEB_NOTIFS_PARAMS (WEB_NOTIF_PARAMS_ID, WEB_NOTIF_ID, PARAM_NAME, PARAM_VALUE) VALUES ";

    assertEquals(columns + "(nextval('SEQ_NTF_WEB_PARAMS'), ?, ?, ?), (nextval('SEQ_NTF_WEB_PARAMS'), ?, ?, ?)",
                 WebParamsDAO.insertSql(new PostgreSQLDialect(), 2));
    assertEquals(columns + "(next value for SEQ_NTF_WEB_PARAMS, ?, ?, ?), (next value for SEQ_NTF_WEB_PARAMS, ?, ?, ?)",
                 WebParamsDAO.insertSql(new HSQLDialect(), 2));
  }
}
