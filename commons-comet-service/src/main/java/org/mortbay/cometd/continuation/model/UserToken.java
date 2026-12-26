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
package org.mortbay.cometd.continuation.model;

/**
 * The token an id presents to the CometD server, with the time it was last
 * used.
 *
 * @param value the token
 * @param lastUsed the time it was last used, in milliseconds since the epoch
 */
public record UserToken(String value, long lastUsed) {

  /**
   * @param time a time, in milliseconds since the epoch
   * @return this token, last used at that time
   */
  public UserToken usedAt(long time) {
    return new UserToken(value, time);
  }
}
